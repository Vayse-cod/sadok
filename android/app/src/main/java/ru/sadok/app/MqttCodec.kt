package ru.sadok.app

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/** Ошибка протокола MQTT (некорректный пакет, отказ брокера и т. п.). */
class MqttProtocolException(message: String) : Exception(message)

/**
 * Темы MQTT-ретранслятора.
 *
 * Устройство идентифицируется по первым 16 hex-символам SHA-256 хэша его токена (Device.tokenHash):
 * `sadok/v1/<hash16>/telemetry`, `.../status`, `.../ack`, `.../cmd`.
 */
object RelayTopics {
    const val DEFAULT_PREFIX = "sadok/v1"
    const val MAX_INBOUND_PAYLOAD_BYTES = 32 * 1024
    const val MAX_PACKET_BYTES = 256 * 1024

    const val TELEMETRY = "telemetry"
    const val STATUS = "status"
    const val ACK = "ack"
    const val CMD = "cmd"

    /** Виды топиков, на которые подписывается приложение (команды только исходящие). */
    val SUBSCRIBED_KINDS: List<String> = listOf(TELEMETRY, STATUS, ACK)

    private val HEX64 = Regex("^[0-9a-fA-F]{64}$")
    private val HEX16 = Regex("^[0-9a-f]{16}$")

    /** Первые 16 hex-символов корректного 64-символьного SHA-256 хэша (в нижнем регистре) или null. */
    fun hash16(tokenHash: String?): String? {
        val h = tokenHash?.trim() ?: return null
        if (!HEX64.matches(h)) return null
        return h.substring(0, 16).lowercase()
    }

    fun isValidHash16(hash16: String?): Boolean = hash16 != null && HEX16.matches(hash16)

    fun normalizePrefix(prefix: String?): String {
        val p = prefix?.trim()?.trim('/') ?: ""
        return if (p.isEmpty()) DEFAULT_PREFIX else p
    }

    fun telemetryTopic(prefix: String, hash16: String): String = topic(prefix, hash16, TELEMETRY)
    fun statusTopic(prefix: String, hash16: String): String = topic(prefix, hash16, STATUS)
    fun ackTopic(prefix: String, hash16: String): String = topic(prefix, hash16, ACK)
    fun cmdTopic(prefix: String, hash16: String): String = topic(prefix, hash16, CMD)

    fun topic(prefix: String, hash16: String, kind: String): String = "${normalizePrefix(prefix)}/$hash16/$kind"

    data class Parsed(val hash16: String, val kind: String)

    /** Разбор топика `<prefix>/<hash16>/<kind>`; null, если топик не наш. */
    fun parse(prefix: String, topic: String): Parsed? {
        val base = normalizePrefix(prefix)
        if (!topic.startsWith("$base/")) return null
        val rest = topic.substring(base.length + 1)
        val slash = rest.indexOf('/')
        if (slash <= 0) return null
        val h = rest.substring(0, slash)
        val kind = rest.substring(slash + 1)
        if (!HEX16.matches(h)) return null
        if (kind != TELEMETRY && kind != STATUS && kind != ACK && kind != CMD) return null
        return Parsed(h, kind)
    }
}

/** Кодирование и разбор пакетов MQTT 3.1.1 (чистый JVM, без Android). */
object MqttCodec {
    const val TYPE_CONNECT = 1
    const val TYPE_CONNACK = 2
    const val TYPE_PUBLISH = 3
    const val TYPE_PUBACK = 4
    const val TYPE_SUBSCRIBE = 8
    const val TYPE_SUBACK = 9
    const val TYPE_PINGREQ = 12
    const val TYPE_PINGRESP = 13
    const val TYPE_DISCONNECT = 14

    sealed class Packet {
        data class ConnAck(val sessionPresent: Boolean, val returnCode: Int) : Packet()
        data class Publish(
            val topic: String,
            val payload: ByteArray,
            val qos: Int = 0,
            val dup: Boolean = false,
            val retain: Boolean = false,
            val packetId: Int? = null,
        ) : Packet()
        data class PubAck(val packetId: Int) : Packet()
        data class SubAck(val packetId: Int, val returnCodes: List<Int>) : Packet()
        object PingResp : Packet()
        data class Other(val type: Int) : Packet()
    }

    /** Код возврата CONNACK → понятная ошибка на русском (null — подключение принято). */
    fun connAckError(code: Int): String? = when (code) {
        0 -> null
        1 -> "брокер отклонил подключение: неподдерживаемая версия протокола MQTT"
        2 -> "брокер отклонил подключение: идентификатор клиента отклонён"
        3 -> "брокер отклонил подключение: сервис MQTT недоступен"
        4 -> "брокер отклонил подключение: неверный логин или пароль"
        5 -> "брокер отклонил подключение: нет авторизации"
        else -> "брокер отклонил подключение (код $code)"
    }

    /** Variable-length remaining length: 1–4 байта, старший бит — продолжение. */
    fun encodeRemainingLength(value: Int): ByteArray {
        require(value in 0..268_435_455) { "remaining length out of range" }
        val out = ByteArrayOutputStream(4)
        var x = value
        do {
            var b = x and 0x7F
            x = x ushr 7
            if (x > 0) b = b or 0x80
            out.write(b)
        } while (x > 0)
        return out.toByteArray()
    }

    private fun writeString(out: ByteArrayOutputStream, s: String) {
        val b = s.toByteArray(StandardCharsets.UTF_8)
        require(b.size <= 65535) { "MQTT string too long" }
        out.write((b.size ushr 8) and 0xFF)
        out.write(b.size and 0xFF)
        out.write(b, 0, b.size)
    }

    private fun packet(firstByte: Int, body: ByteArray): ByteArray {
        val len = encodeRemainingLength(body.size)
        val out = ByteArray(1 + len.size + body.size)
        out[0] = firstByte.toByte()
        System.arraycopy(len, 0, out, 1, len.size)
        System.arraycopy(body, 0, out, 1 + len.size, body.size)
        return out
    }

    /**
     * CONNECT: протокол "MQTT", уровень 4, clean session, keepalive.
     * Пароль без логина передаётся с пустым логином (флаг пароля без флага логина запрещён спецификацией).
     */
    fun encodeConnect(
        clientId: String,
        username: String? = null,
        password: String? = null,
        keepAliveSec: Int = 60,
        cleanSession: Boolean = true,
    ): ByteArray {
        require(clientId.isNotEmpty()) { "clientId must not be empty" }
        require(keepAliveSec in 0..65535) { "keepAlive out of range" }
        val user = username?.takeIf { it.isNotEmpty() }
        val pass = password?.takeIf { it.isNotEmpty() }
        val hasPassword = pass != null
        val hasUsername = user != null || hasPassword
        val body = ByteArrayOutputStream()
        writeString(body, "MQTT")
        body.write(4)
        var flags = 0
        if (hasUsername) flags = flags or 0x80
        if (hasPassword) flags = flags or 0x40
        if (cleanSession) flags = flags or 0x02
        body.write(flags)
        body.write((keepAliveSec ushr 8) and 0xFF)
        body.write(keepAliveSec and 0xFF)
        writeString(body, clientId)
        if (hasUsername) writeString(body, user ?: "")
        if (hasPassword) writeString(body, pass ?: "")
        return packet(0x10, body.toByteArray())
    }

    fun encodeSubscribe(packetId: Int, topics: List<String>, qos: Int = 0): ByteArray {
        require(packetId in 1..65535) { "packetId out of range" }
        require(topics.isNotEmpty()) { "topics must not be empty" }
        require(qos in 0..2) { "qos out of range" }
        val body = ByteArrayOutputStream()
        body.write((packetId ushr 8) and 0xFF)
        body.write(packetId and 0xFF)
        for (t in topics) {
            writeString(body, t)
            body.write(qos and 0x03)
        }
        return packet(0x82, body.toByteArray())
    }

    fun encodePublish(
        topic: String,
        payload: ByteArray,
        qos: Int = 0,
        packetId: Int? = null,
        retain: Boolean = false,
        dup: Boolean = false,
    ): ByteArray {
        require(topic.isNotEmpty()) { "topic must not be empty" }
        require(qos in 0..2) { "qos out of range" }
        val body = ByteArrayOutputStream()
        writeString(body, topic)
        if (qos > 0) {
            val pid = packetId ?: throw IllegalArgumentException("packetId required for QoS > 0")
            require(pid in 1..65535) { "packetId out of range" }
            body.write((pid ushr 8) and 0xFF)
            body.write(pid and 0xFF)
        }
        body.write(payload)
        var first = 0x30
        if (dup) first = first or 0x08
        first = first or ((qos and 0x03) shl 1)
        if (retain) first = first or 0x01
        return packet(first, body.toByteArray())
    }

    fun encodePublish(
        topic: String,
        payload: String,
        qos: Int = 0,
        packetId: Int? = null,
        retain: Boolean = false,
    ): ByteArray = encodePublish(topic, payload.toByteArray(StandardCharsets.UTF_8), qos, packetId, retain)

    fun encodePuback(packetId: Int): ByteArray {
        require(packetId in 1..65535) { "packetId out of range" }
        return byteArrayOf(0x40, 0x02, ((packetId ushr 8) and 0xFF).toByte(), (packetId and 0xFF).toByte())
    }

    fun encodePingreq(): ByteArray = byteArrayOf(0xC0.toByte(), 0x00)

    fun encodeDisconnect(): ByteArray = byteArrayOf(0xE0.toByte(), 0x00)

    internal fun decodeUtf8(data: ByteArray, offset: Int, length: Int): String {
        val dec = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        try {
            return dec.decode(ByteBuffer.wrap(data, offset, length)).toString()
        } catch (e: CharacterCodingException) {
            throw MqttProtocolException("некорректный UTF-8 в MQTT-пакете")
        }
    }
}

/**
 * Инкрементальный разбор потока MQTT: накапливает байты (в т. ч. разрезанные по TCP),
 * возвращает все полностью принятые пакеты из очередного куска. Некорректные и слишком
 * большие пакеты отклоняются исключением [MqttProtocolException].
 */
class MqttStreamParser(
    private val maxPacketBytes: Int = RelayTopics.MAX_PACKET_BYTES,
) {
    private var buf = ByteArray(8192)
    private var len = 0

    val bufferedBytes: Int get() = len

    fun reset() {
        len = 0
    }

    fun feed(data: ByteArray, offset: Int = 0, length: Int = data.size): List<MqttCodec.Packet> {
        if (length <= 0) return emptyList()
        append(data, offset, length)
        val out = ArrayList<MqttCodec.Packet>()
        var pos = 0
        while (true) {
            if (len - pos < 2) break
            val b0 = buf[pos].toInt() and 0xFF
            var multiplier = 1
            var remLen = 0
            var idx = pos + 1
            var complete = false
            var count = 0
            while (true) {
                if (idx >= len) break
                val eb = buf[idx].toInt() and 0xFF
                remLen += (eb and 0x7F) * multiplier
                multiplier *= 128
                count++
                idx++
                if ((eb and 0x80) == 0) {
                    complete = true
                    break
                }
                if (count == 4) throw MqttProtocolException("некорректная длина MQTT-пакета")
            }
            if (!complete) break
            if (remLen > maxPacketBytes) throw MqttProtocolException("MQTT-пакет превышает допустимый размер")
            val headerLen = idx - pos
            if (len - pos < headerLen + remLen) break
            val body = buf.copyOfRange(idx, idx + remLen)
            out.add(decode(b0, body))
            pos = idx + remLen
        }
        if (pos > 0) {
            System.arraycopy(buf, pos, buf, 0, len - pos)
            len -= pos
        }
        return out
    }

    private fun append(data: ByteArray, offset: Int, length: Int) {
        if (len + length > buf.size) {
            buf = buf.copyOf(maxOf(buf.size * 2, len + length))
        }
        System.arraycopy(data, offset, buf, len, length)
        len += length
    }

    private fun decode(first: Int, body: ByteArray): MqttCodec.Packet {
        val type = (first ushr 4) and 0x0F
        val flags = first and 0x0F
        return when (type) {
            MqttCodec.TYPE_CONNACK -> {
                if (body.size < 2) throw MqttProtocolException("некорректный CONNACK")
                val ackFlags = body[0].toInt() and 0xFF
                if (ackFlags and 0xFE != 0) throw MqttProtocolException("некорректный CONNACK")
                MqttCodec.Packet.ConnAck((ackFlags and 0x01) != 0, body[1].toInt() and 0xFF)
            }
            MqttCodec.TYPE_PUBLISH -> decodePublish(flags, body)
            MqttCodec.TYPE_PUBACK -> {
                if (body.size != 2) throw MqttProtocolException("некорректный PUBACK")
                val pid = ((body[0].toInt() and 0xFF) shl 8) or (body[1].toInt() and 0xFF)
                if (pid == 0) throw MqttProtocolException("некорректный PUBACK")
                MqttCodec.Packet.PubAck(pid)
            }
            MqttCodec.TYPE_SUBACK -> {
                if (body.size < 3) throw MqttProtocolException("некорректный SUBACK")
                val pid = ((body[0].toInt() and 0xFF) shl 8) or (body[1].toInt() and 0xFF)
                if (pid == 0) throw MqttProtocolException("некорректный SUBACK")
                val codes = (2 until body.size).map { body[it].toInt() and 0xFF }
                MqttCodec.Packet.SubAck(pid, codes)
            }
            MqttCodec.TYPE_PINGRESP -> {
                if (body.isNotEmpty()) throw MqttProtocolException("некорректный PINGRESP")
                MqttCodec.Packet.PingResp
            }
            else -> MqttCodec.Packet.Other(type)
        }
    }

    private fun decodePublish(flags: Int, body: ByteArray): MqttCodec.Packet.Publish {
        val dup = (flags and 0x08) != 0
        val qos = (flags ushr 1) and 0x03
        val retain = (flags and 0x01) != 0
        if (qos == 3) throw MqttProtocolException("некорректный QoS в PUBLISH")
        if (body.size < 2) throw MqttProtocolException("некорректный PUBLISH: нет топика")
        val tlen = ((body[0].toInt() and 0xFF) shl 8) or (body[1].toInt() and 0xFF)
        if (tlen == 0) throw MqttProtocolException("некорректный PUBLISH: пустой топик")
        if (2 + tlen > body.size) throw MqttProtocolException("некорректный PUBLISH: обрезан топик")
        val topic = MqttCodec.decodeUtf8(body, 2, tlen)
        if (topic.contains('\u0000') || topic.contains('#') || topic.contains('+')) {
            throw MqttProtocolException("некорректный топик PUBLISH")
        }
        var pos = 2 + tlen
        var pid: Int? = null
        if (qos > 0) {
            if (pos + 2 > body.size) throw MqttProtocolException("некорректный PUBLISH: нет packet id")
            pid = ((body[pos].toInt() and 0xFF) shl 8) or (body[pos + 1].toInt() and 0xFF)
            if (pid == 0) throw MqttProtocolException("некорректный PUBLISH: packet id 0")
            pos += 2
        }
        val payload = body.copyOfRange(pos, body.size)
        return MqttCodec.Packet.Publish(topic, payload, qos, dup, retain, pid)
    }
}
