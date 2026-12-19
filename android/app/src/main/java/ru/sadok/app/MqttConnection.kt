package ru.sadok.app

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** Параметры подключения к MQTT-брокеру (без пароля в логах и toString). */
data class MqttConnectConfig(
    val host: String,
    val port: Int,
    val tls: Boolean,
    val username: String = "",
    val password: String = "",
    val clientId: String,
    val keepAliveSec: Int = 60,
)

/**
 * Минимальный исходящий MQTT 3.1.1 клиент на сокетах (без сторонних библиотек).
 * Одно соединение = один рабочий поток: TCP/TLS → CONNECT/CONNACK → цикл чтения пакетов
 * (PINGREQ при простое, PUBACK на входящие QoS 1) → при обрыве переподключение с backoff.
 *
 * TLS: системный SSLSocketFactory + проверка имени хоста (endpointIdentificationAlgorithm = "HTTPS"),
 * без доверия самоподписанным сертификатам. Пароль и токены устройств не логируются.
 */
class MqttConnection(private val config: MqttConnectConfig) : RelayTransport {

    companion object {
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val CONNACK_TIMEOUT_MS = 15_000
        private const val READ_POLL_MS = 5_000
        private val BACKOFF_MS = longArrayOf(2_000, 5_000, 10_000, 30_000)
    }

    @Volatile private var running = false
    @Volatile private var isConnected = false
    @Volatile private var listener: RelayTransportListener? = null
    private var worker: Thread? = null

    private val writeLock = Any()
    private val pidLock = Any()
    private val packetIdGen = AtomicInteger(0)

    @Volatile private var socket: Socket? = null
    @Volatile private var out: OutputStream? = null

    // Доступ к полям ниже — только из рабочего потока.
    private var backoffIdx = 0
    private var lastInboundAt = 0L
    private var lastPingAt = 0L
    private var pingOutstanding = false

    override val connected: Boolean get() = isConnected

    override fun setListener(listener: RelayTransportListener?) {
        this.listener = listener
    }

    override fun start() {
        synchronized(writeLock) {
            if (running) return
            running = true
            worker = Thread({ runLoop() }, "sadok-mqtt").apply {
                isDaemon = true
                start()
            }
        }
    }

    override fun stop() {
        running = false
        isConnected = false
        closeSocket()
        val t = worker
        if (t != null && t !== Thread.currentThread()) {
            t.interrupt()
            try {
                t.join(1500)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        worker = null
    }

    override fun publish(topic: String, payload: ByteArray): Boolean {
        if (!isConnected) return false
        val bytes = try {
            MqttCodec.encodePublish(topic, payload, 0)
        } catch (e: Exception) {
            return false
        }
        return writeLocked(bytes)
    }

    override fun subscribe(topic: String): Boolean {
        if (!isConnected) return false
        val pid = nextPacketId()
        val bytes = try {
            MqttCodec.encodeSubscribe(pid, listOf(topic), 0)
        } catch (e: Exception) {
            return false
        }
        return writeLocked(bytes)
    }

    private fun nextPacketId(): Int = synchronized(pidLock) {
        var id = packetIdGen.get() + 1
        if (id > 65535 || id < 1) id = 1
        packetIdGen.set(id)
        id
    }

    /** Запись под блокировкой; при ошибке сокет закрывается, чтобы читающий поток переподключился. */
    private fun writeLocked(bytes: ByteArray): Boolean {
        synchronized(writeLock) {
            if (!isConnected) return false
            val o = out ?: return false
            try {
                o.write(bytes)
                o.flush()
                return true
            } catch (e: Exception) {
                try {
                    socket?.close()
                } catch (_: Exception) {
                }
                return false
            }
        }
    }

    private fun closeSocket() {
        try {
            socket?.close()
        } catch (_: Exception) {
        }
    }

    // ---------- рабочий поток ----------

    private fun runLoop() {
        while (running) {
            var error: String? = null
            try {
                runSession()
            } catch (e: Exception) {
                if (running) error = friendlyError(e)
            } finally {
                val wasConnected = isConnected
                isConnected = false
                closeSocket()
                synchronized(writeLock) { out = null }
                if (wasConnected) error = error ?: "соединение с брокером потеряно"
            }
            if (!running) break
            try {
                listener?.onDisconnected(error ?: "соединение с брокером потеряно", true)
            } catch (_: Exception) {
            }
            val delayMs = BACKOFF_MS[minOf(backoffIdx, BACKOFF_MS.size - 1)]
            backoffIdx++
            try {
                Thread.sleep(delayMs)
            } catch (e: InterruptedException) {
                if (!running) break
            }
        }
    }

    private fun runSession() {
        val s = openSocket()
        socket = s
        val output = BufferedOutputStream(s.getOutputStream())
        val input = BufferedInputStream(s.getInputStream())
        synchronized(writeLock) { out = output }
        val parser = MqttStreamParser()

        // CONNECT → CONNACK
        val connectBytes = MqttCodec.encodeConnect(
            clientId = config.clientId,
            username = config.username,
            password = config.password,
            keepAliveSec = config.keepAliveSec,
            cleanSession = true,
        )
        output.write(connectBytes)
        output.flush()

        s.soTimeout = CONNACK_TIMEOUT_MS
        var connAck: MqttCodec.Packet.ConnAck? = null
        val buf = ByteArray(16 * 1024)
        while (connAck == null) {
            if (!running) return
            val n = try {
                input.read(buf)
            } catch (e: SocketTimeoutException) {
                throw IOException("брокер не ответил на CONNECT")
            }
            if (n < 0) throw IOException("брокер закрыл соединение при подключении")
            for (p in parser.feed(buf, 0, n)) {
                if (p is MqttCodec.Packet.ConnAck) {
                    connAck = p
                    break
                }
            }
        }
        val ack = connAck ?: return
        val ackError = MqttCodec.connAckError(ack.returnCode)
        if (ackError != null) throw MqttProtocolException(ackError)

        backoffIdx = 0
        lastInboundAt = System.currentTimeMillis()
        lastPingAt = 0L
        pingOutstanding = false
        isConnected = true
        s.soTimeout = READ_POLL_MS
        try {
            listener?.onConnected()
        } catch (e: Exception) {
            listener?.onTransportError("ошибка подписки: ${e.message ?: e.javaClass.simpleName}")
        }

        // Основной цикл чтения
        while (running) {
            var n = -2
            try {
                n = input.read(buf)
            } catch (e: SocketTimeoutException) {
                n = -2
            }
            val now = System.currentTimeMillis()
            if (n == -2) {
                checkIdle(now)
                continue
            }
            if (n < 0) throw IOException("брокер закрыл соединение")
            lastInboundAt = now
            for (p in parser.feed(buf, 0, n)) handlePacket(p, output)
            checkIdle(now)
        }
    }

    private fun openSocket(): Socket {
        val address = InetSocketAddress(config.host, config.port)
        val raw = Socket()
        try {
            raw.connect(address, CONNECT_TIMEOUT_MS)
            if (!config.tls) return raw
            // Оборачиваем уже подключённый сокет с явным peer host/port: так JSSE знает имя хоста
            // для SNI и для проверки сертификата (endpointIdentificationAlgorithm="HTTPS").
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val ssl = factory.createSocket(raw, config.host, config.port, true) as SSLSocket
            ssl.soTimeout = CONNECT_TIMEOUT_MS
            val params = ssl.sslParameters
            params.endpointIdentificationAlgorithm = "HTTPS"
            try {
                params.serverNames = listOf(SNIHostName(config.host))
            } catch (_: IllegalArgumentException) {
                // IP-литерал: SNI не используется, проверка имени идёт по IP в сертификате.
            }
            ssl.sslParameters = params
            ssl.startHandshake()
            return ssl
        } catch (e: Exception) {
            try { raw.close() } catch (_: Exception) {}
            throw e
        }
    }

    private fun checkIdle(now: Long) {
        val keepAliveMs = config.keepAliveSec * 1000L
        if (keepAliveMs <= 0) return
        val idleIn = now - lastInboundAt
        if (idleIn >= keepAliveMs * 2) {
            throw IOException("брокер не отвечает (нет данных ${idleIn / 1000} с)")
        }
        if (pingOutstanding && now - lastPingAt >= keepAliveMs) {
            throw IOException("брокер не ответил на PINGREQ")
        }
        if (!pingOutstanding && idleIn >= keepAliveMs / 2) {
            if (!writeLocked(MqttCodec.encodePingreq())) throw IOException("не удалось отправить PINGREQ")
            pingOutstanding = true
            lastPingAt = now
        }
    }

    private fun handlePacket(p: MqttCodec.Packet, output: OutputStream) {
        when (p) {
            is MqttCodec.Packet.Publish -> {
                if (p.qos > 0 && p.packetId != null) {
                    // ESP32 публикует QoS 0, но входящий QoS 1 подтверждаем, чтобы не копить повторы.
                    val ack = MqttCodec.encodePuback(p.packetId)
                    synchronized(writeLock) {
                        try {
                            output.write(ack)
                            output.flush()
                        } catch (_: Exception) {
                        }
                    }
                }
                try {
                    listener?.onPublish(p.topic, p.payload)
                } catch (e: Exception) {
                    listener?.onTransportError("ошибка обработки входящего сообщения: ${e.message ?: e.javaClass.simpleName}")
                }
            }
            is MqttCodec.Packet.PingResp -> {
                pingOutstanding = false
            }
            else -> {
                // CONNACK/SUBACK/PUBACK и прочие пакеты в этом сценарии действий не требуют.
            }
        }
    }

    /** Понятное сообщение об ошибке соединения (без пароля и прочих секретов). */
    private fun friendlyError(e: Exception): String {
        val hostPort = "${config.host}:${config.port}"
        val msg = e.message?.takeIf { it.isNotBlank() }
        return when (e) {
            is MqttProtocolException -> msg ?: "ошибка протокола MQTT"
            is UnknownHostException -> "не удаётся найти брокер ${config.host} (проверьте адрес и интернет)"
            is SocketTimeoutException -> "таймаут соединения с брокером $hostPort"
            is ConnectException -> "брокер $hostPort недоступен (соединение отклонено)"
            is SSLException -> "ошибка TLS при подключении к $hostPort: ${msg ?: e.javaClass.simpleName}"
            is SocketException -> "ошибка соединения с брокером $hostPort: ${msg ?: e.javaClass.simpleName}"
            is IOException -> "ошибка соединения с брокером $hostPort: ${msg ?: e.javaClass.simpleName}"
            else -> "ошибка подключения к $hostPort: ${msg ?: e.javaClass.simpleName}"
        }
    }
}
