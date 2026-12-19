package ru.sadok.app

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.nio.charset.StandardCharsets
import java.time.Instant

/**
 * Транспорт MQTT для [RelayManager]. В приложении — [MqttConnection] (сокеты/TLS),
 * в JVM-тестах — простая заглушка без сети.
 */
interface RelayTransport {
    val connected: Boolean
    fun setListener(listener: RelayTransportListener?)
    fun start()
    fun stop()

    /** PUBLISH QoS 0; false — нет соединения или ошибка записи (тогда транспорт сам инициирует переподключение). */
    fun publish(topic: String, payload: ByteArray): Boolean

    /** SUBSCRIBE QoS 0 на один топик; false — нет соединения или ошибка записи. */
    fun subscribe(topic: String): Boolean
}

/** События транспорта (вызываются из потока соединения). */
interface RelayTransportListener {
    fun onConnected()
    fun onDisconnected(error: String?, willRetry: Boolean)
    fun onPublish(topic: String, payload: ByteArray)
    fun onTransportError(message: String)
}

/** Прикладные события ретранслятора: разобранные сообщения устройств. */
interface RelayEvents {
    fun onTelemetry(hash16: String, payload: JsonObject)
    fun onStatus(hash16: String, payload: JsonObject)
    fun onAck(hash16: String, payload: JsonObject)
}

/** Устройство для ретрансляции: id в БД и сохранённый SHA-256 хэш токена. */
data class RelayDevice(val deviceId: Int, val tokenHash: String)

data class RelayStatus(
    val state: String,
    val lastError: String?,
    val lastConnectedAt: Long?,
    val devicesOnline: Int,
    val subscriptions: Int,
    val errors: Long,
) {
    fun toJson(): JsonObject = jsonObjectOf(
        "state" to state,
        "last_error" to lastError,
        "last_connected_at" to lastConnectedAt?.let { Instant.ofEpochMilli(it).toString() },
        "devices_online" to devicesOnline,
        "subscriptions" to subscriptions,
        "errors" to errors,
    )
}

/**
 * Чистая (без Android) логика MQTT-ретранслятора: какие устройства обслуживаются,
 * на какие топики подписываться, куда направить входящее сообщение, когда устройство
 * считается «виденным через ретранслятор» и что показывать в статусе.
 *
 * Все публичные методы потокобезопасны. Слушатель [events] вызывается ВНЕ внутренней
 * блокировки менеджера (чтобы его код мог брать свои блокировки без риска взаимной блокировки).
 */
class RelayManager(
    private val transport: RelayTransport,
    private val events: RelayEvents? = null,
    private val prefix: String = RelayTopics.DEFAULT_PREFIX,
    private val clock: () -> Long = { System.currentTimeMillis() },
) : RelayTransportListener {

    companion object {
        const val STATE_DISABLED = "disabled"
        const val STATE_CONNECTING = "connecting"
        const val STATE_CONNECTED = "connected"
        const val STATE_RECONNECTING = "reconnecting"
        const val STATE_ERROR = "error"
    }

    private val lock = Any()
    private val targets = LinkedHashMap<String, Int>() // hash16 -> deviceId
    private val subscribed = HashSet<String>()          // топики, подписанные в текущей сессии
    private val lastSeen = HashMap<String, Long>()      // hash16 -> ms (последнее сообщение через relay)

    private var state: String = STATE_CONNECTING
    private var lastError: String? = null
    private var lastConnectedAt: Long? = null
    private var errors: Long = 0

    init {
        transport.setListener(this)
    }

    // ---------- управление транспортом ----------

    fun start() {
        synchronized(lock) {
            if (state == STATE_DISABLED) state = STATE_CONNECTING
            transport.start()
        }
    }

    /** Остановить транспорт (соединение закрывается, переподключений не будет). */
    fun stop() {
        transport.stop()
    }

    /** Перевести менеджер в состояние "disabled" (после [stop]). */
    fun markDisabled() {
        synchronized(lock) {
            state = STATE_DISABLED
            lastError = null
            subscribed.clear()
            lastSeen.clear()
        }
    }

    // ---------- устройства и подписки ----------

    /**
     * Обновить список устройств. Некорректные/пустые хэши пропускаются, дубли hash16
     * (первые 16 символов совпали) обслуживаются один раз — первое устройство.
     */
    fun updateDevices(devices: List<RelayDevice>) {
        synchronized(lock) {
            val fresh = LinkedHashMap<String, Int>()
            for (d in devices) {
                val h = RelayTopics.hash16(d.tokenHash) ?: continue
                if (fresh.containsKey(h)) continue
                fresh[h] = d.deviceId
            }
            val removed = targets.keys.filter { it !in fresh }
            for (h in removed) {
                lastSeen.remove(h)
                for (k in RelayTopics.SUBSCRIBED_KINDS) subscribed.remove(RelayTopics.topic(prefix, h, k))
            }
            targets.clear()
            targets.putAll(fresh)
            if (transport.connected) subscribeAllLocked()
        }
    }

    private fun subscribeAllLocked() {
        for (h in targets.keys) {
            for (k in RelayTopics.SUBSCRIBED_KINDS) {
                val topic = RelayTopics.topic(prefix, h, k)
                if (subscribed.contains(topic)) continue
                val ok = try {
                    transport.subscribe(topic)
                } catch (e: Exception) {
                    false
                }
                if (ok) {
                    subscribed.add(topic)
                } else {
                    errors++
                    lastError = "не удалось подписаться на топик $topic"
                    return
                }
            }
        }
    }

    // ---------- события транспорта ----------

    override fun onConnected() {
        synchronized(lock) {
            if (state == STATE_DISABLED) return
            state = STATE_CONNECTED
            lastError = null
            lastConnectedAt = clock()
            subscribed.clear()
            subscribeAllLocked()
        }
    }

    override fun onDisconnected(error: String?, willRetry: Boolean) {
        synchronized(lock) {
            if (state == STATE_DISABLED) return
            subscribed.clear()
            state = if (willRetry) STATE_RECONNECTING else STATE_ERROR
            if (!error.isNullOrBlank()) lastError = error
        }
    }

    override fun onTransportError(message: String) {
        synchronized(lock) {
            errors++
            lastError = message
        }
    }

    override fun onPublish(topic: String, payload: ByteArray) {
        var hash16: String? = null
        var kind: String? = null
        var json: JsonObject? = null
        synchronized(lock) {
            val parsed = RelayTopics.parse(prefix, topic)
            if (parsed == null) {
                errors++
                return
            }
            if (!targets.containsKey(parsed.hash16)) {
                // чужое/удалённое устройство или дубль hash16 — не наше
                errors++
                return
            }
            if (parsed.kind == RelayTopics.CMD) return // команды только исходящие
            if (payload.size > RelayTopics.MAX_INBOUND_PAYLOAD_BYTES) {
                errors++
                lastError = "входящее сообщение превышает 32 КБ ($topic)"
                return
            }
            val parsedJson = try {
                val text = MqttCodec.decodeUtf8(payload, 0, payload.size)
                val el = JsonParser.parseString(text)
                if (el != null && el.isJsonObject) el.asJsonObject else null
            } catch (e: Exception) {
                null
            }
            if (parsedJson == null) {
                errors++
                return
            }
            val onlineFalse = parsed.kind == RelayTopics.STATUS && parsedJson.bool("online") == false
            // Will {"online":false} означает, что устройство отключилось: считаем его offline сразу,
            // чтобы не отправлять water_on в «мёртвый» канал.
            if (onlineFalse) lastSeen.remove(parsed.hash16) else lastSeen[parsed.hash16] = clock()
            hash16 = parsed.hash16
            kind = parsed.kind
            json = parsedJson
        }
        val h = hash16 ?: return
        val k = kind ?: return
        val body = json ?: return
        try {
            when (k) {
                RelayTopics.TELEMETRY -> events?.onTelemetry(h, body)
                RelayTopics.STATUS -> events?.onStatus(h, body)
                RelayTopics.ACK -> events?.onAck(h, body)
            }
        } catch (e: Exception) {
            synchronized(lock) {
                errors++
                lastError = "ошибка обработки сообщения $topic: ${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

    // ---------- исходящие команды ----------

    /** Опубликовать команду устройству в `.../cmd`. false — не отправлено (нет связи или ошибка записи). */
    fun publishCommand(hash16: String, payload: JsonObject): Boolean {
        synchronized(lock) {
            if (!transport.connected) return false
            if (!RelayTopics.isValidHash16(hash16)) return false
            val topic = RelayTopics.cmdTopic(prefix, hash16)
            val bytes = payload.toString().toByteArray(StandardCharsets.UTF_8)
            val ok = try {
                transport.publish(topic, bytes)
            } catch (e: Exception) {
                false
            }
            if (!ok) {
                errors++
                lastError = "не удалось отправить команду в $topic"
            }
            return ok
        }
    }

    // ---------- состояние ----------

    fun deviceIdFor(hash16: String): Int? = synchronized(lock) { targets[hash16] }

    /** Снимок обслуживаемых устройств: hash16 → deviceId. */
    fun targetsSnapshot(): Map<String, Int> = synchronized(lock) { LinkedHashMap(targets) }

    fun lastSeenAt(hash16: String): Long? = synchronized(lock) { lastSeen[hash16] }

    /** Устройство выходило на связь через ретранслятор не раньше, чем [maxAgeMs] назад. */
    fun isRecentlySeen(hash16: String, maxAgeMs: Long): Boolean {
        synchronized(lock) {
            val ts = lastSeen[hash16] ?: return false
            if (maxAgeMs < 0) return false
            return clock() - ts <= maxAgeMs
        }
    }

    /** Выходило ли устройство на связь через ретранслятор после момента [sinceMs] (мс эпохи). */
    fun seenSince(hash16: String, sinceMs: Long): Boolean {
        synchronized(lock) {
            val ts = lastSeen[hash16] ?: return false
            return ts > sinceMs
        }
    }

    fun status(onlineTimeoutSec: Int = 120): RelayStatus {
        synchronized(lock) {
            val now = clock()
            val maxAgeMs = onlineTimeoutSec.coerceAtLeast(0) * 1000L
            val online = targets.keys.count { h ->
                val ts = lastSeen[h]
                ts != null && now - ts <= maxAgeMs
            }
            val subs = targets.keys.sumOf { h ->
                RelayTopics.SUBSCRIBED_KINDS.count { k -> subscribed.contains(RelayTopics.topic(prefix, h, k)) }
            }
            return RelayStatus(
                state = state,
                lastError = lastError,
                lastConnectedAt = lastConnectedAt,
                devicesOnline = online,
                subscriptions = subs,
                errors = errors,
            )
        }
    }
}
