package ru.sadok.app

import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonObject
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** Настройки MQTT-ретранслятора (хранятся в settings["relay_config"]). */
data class RelayConfig(
    val enabled: Boolean = false,
    val host: String = "",
    val port: Int = 8883,
    val tls: Boolean = true,
    val username: String = "",
    val password: String = "",
    val clientId: String = "",
)

/** Чтение, валидация и маскирование настроек ретранслятора. Пароль никогда не возвращается наружу. */
object RelaySettings {
    const val KEY = "relay_config"
    const val DEFAULT_PORT_TLS = 8883
    const val DEFAULT_PORT_PLAIN = 1883
    private const val MAX_HOST_LEN = 253
    private const val MAX_CRED_LEN = 256
    private val HOST_CHARS = Regex("^[A-Za-z0-9._:\\-\\[\\]]+$")
    private val gson = Gson()

    fun load(store: Store): RelayConfig {
        val raw = store.getSetting(KEY) ?: return RelayConfig()
        return try {
            gson.fromJson(raw, RelayConfig::class.java) ?: RelayConfig()
        } catch (e: Exception) {
            RelayConfig()
        }
    }

    fun storedJson(cfg: RelayConfig): String = gson.toJson(cfg)

    fun save(store: Store, cfg: RelayConfig) {
        store.setSetting(KEY, storedJson(cfg))
    }

    /** Несекретный идентификатор MQTT-клиента: "sadok-" + 16 hex. */
    fun newClientId(): String {
        val bytes = ByteArray(8)
        SecureRandom().nextBytes(bytes)
        val sb = StringBuilder("sadok-")
        for (b in bytes) sb.append(String.format("%02x", b.toInt() and 0xFF))
        return sb.toString()
    }

    /** Ответ API без пароля: только признак password_set. */
    fun maskedJson(cfg: RelayConfig): JsonObject = jsonObjectOf(
        "enabled" to cfg.enabled,
        "host" to cfg.host,
        "port" to cfg.port,
        "tls" to cfg.tls,
        "username" to cfg.username,
        "password_set" to cfg.password.isNotEmpty(),
        "client_id" to cfg.clientId,
    )

    /** Проверка адреса брокера: пусто допустимо (для выключенной конфигурации), иначе hostname/IP без схемы и пути. */
    fun validateHost(raw: String): String {
        val h = raw.trim()
        if (h.isEmpty()) return ""
        if (h.length > MAX_HOST_LEN) throw ApiException(422, "host: адрес брокера длиннее $MAX_HOST_LEN символов")
        if (h.any { it.isWhitespace() }) throw ApiException(422, "host: адрес не должен содержать пробелы")
        if (h.contains("://") || h.contains("/")) throw ApiException(422, "host: укажите только имя хоста или IP, без схемы и пути")
        if (!HOST_CHARS.matches(h)) throw ApiException(422, "host: недопустимые символы в адресе брокера")
        return h
    }

    /**
     * Частичное обновление настроек. Пароль: null/пустая строка — сохранить прежний,
     * password_clear=true — очистить. Порт по умолчанию только для первой конфигурации:
     * 8883 при TLS, 1883 без TLS.
     */
    fun applyPatch(store: Store, cur: RelayConfig, body: JsonObject): RelayConfig {
        val first = store.getSetting(KEY) == null
        var enabled = cur.enabled
        var host = cur.host
        var tls = cur.tls
        var port = if (first) (if (cur.tls) DEFAULT_PORT_TLS else DEFAULT_PORT_PLAIN) else cur.port
        var portProvided = false
        var username = cur.username
        var password = cur.password
        var clientId = cur.clientId

        if (body.has("enabled") && !body.get("enabled").isJsonNull) {
            val el = body.get("enabled")
            if (!el.isJsonPrimitive || !el.asJsonPrimitive.isBoolean) {
                throw ApiException(422, "enabled: ожидается true или false")
            }
            enabled = el.asBoolean
        }
        if (body.has("tls") && !body.get("tls").isJsonNull) {
            val el = body.get("tls")
            if (!el.isJsonPrimitive || !el.asJsonPrimitive.isBoolean) {
                throw ApiException(422, "tls: ожидается true или false")
            }
            tls = el.asBoolean
        }
        if (body.has("host") && !body.get("host").isJsonNull) {
            val el = body.get("host")
            if (!el.isJsonPrimitive || !el.asJsonPrimitive.isString) {
                throw ApiException(422, "host: ожидается строка")
            }
            host = validateHost(el.asString)
        }
        if (body.has("port") && !body.get("port").isJsonNull) {
            val el = body.get("port")
            if (!el.isJsonPrimitive || !el.asJsonPrimitive.isNumber) {
                throw ApiException(422, "port: ожидается число от 1 до 65535")
            }
            val d = try {
                el.asDouble
            } catch (e: Exception) {
                Double.NaN
            }
            if (d.isNaN() || d != Math.floor(d) || d < 1.0 || d > 65535.0) {
                throw ApiException(422, "port: ожидается число от 1 до 65535")
            }
            port = d.toInt()
            portProvided = true
        }
        if (body.has("username") && !body.get("username").isJsonNull) {
            val el = body.get("username")
            if (!el.isJsonPrimitive || !el.asJsonPrimitive.isString) {
                throw ApiException(422, "username: ожидается строка")
            }
            username = el.asString
        }
        if (username.length > MAX_CRED_LEN) throw ApiException(422, "username: не длиннее $MAX_CRED_LEN символов")
        if (body.has("password") && !body.get("password").isJsonNull) {
            val el = body.get("password")
            if (!el.isJsonPrimitive || !el.asJsonPrimitive.isString) {
                throw ApiException(422, "password: ожидается строка")
            }
            val pw = el.asString
            if (pw.isNotEmpty()) {
                if (pw.length > MAX_CRED_LEN) throw ApiException(422, "password: не длиннее $MAX_CRED_LEN символов")
                password = pw
            }
        }
        if (body.bool("password_clear") == true) password = ""
        if (first && !portProvided) port = if (tls) DEFAULT_PORT_TLS else DEFAULT_PORT_PLAIN
        if (enabled && host.isEmpty()) throw ApiException(422, "host: укажите адрес MQTT-брокера")
        if (clientId.isBlank()) clientId = newClientId()
        return RelayConfig(enabled = enabled, host = host, port = port, tls = tls, username = username, password = password, clientId = clientId)
    }
}

/**
 * Владелец MQTT-ретранслятора в процессе: лениво создаёт [MqttConnection] + [RelayManager]
 * по настройкам из Store, раз в секунду обновляет список устройств и отправляет команды.
 *
 * Поток команд: pending-команды и неподтверждённые stop-команды (`water_off`/`stop_all`)
 * публикуются в `.../cmd`; `water_on` — только если устройство недавно выходило на связь
 * через ретранслятор. Статус sent ставится только после успешной записи в сокет.
 */
class RelayController(private val engine: Engine) : RelayEvents {

    companion object {
        private const val TAG = "SadokRelay"
        private const val TICK_MS = 1000L
    }

    private val controlLock = Any()
    private var configured = false
    private var appliedConfig: RelayConfig? = null
    private var started = false
    private var scheduler: ScheduledExecutorService? = null

    @Volatile private var manager: RelayManager? = null

    /** Применить настройки из Store, если они изменились (или запустить при первом вызове). */
    fun ensureRunning() {
        val cfg = RelaySettings.load(engine.store)
        synchronized(controlLock) {
            if (configured && appliedConfig == cfg) return
            applyLocked(cfg)
        }
    }

    /** Перезапустить ретранслятор с новыми настройками (после PUT /api/v1/relay). */
    fun applyConfig(cfg: RelayConfig) {
        synchronized(controlLock) { applyLocked(cfg) }
    }

    private fun applyLocked(cfg: RelayConfig) {
        stopLocked()
        appliedConfig = cfg
        configured = true
        if (!cfg.enabled || cfg.host.isBlank()) return
        val conn = MqttConnection(
            MqttConnectConfig(
                host = cfg.host,
                port = cfg.port,
                tls = cfg.tls,
                username = cfg.username,
                password = cfg.password,
                clientId = cfg.clientId.ifBlank { RelaySettings.newClientId() },
            )
        )
        val mgr = RelayManager(conn, this)
        manager = mgr
        started = true
        // Список устройств загружаем до старта, чтобы onConnected сразу подписался на все темы.
        try {
            refreshDevices(mgr)
        } catch (e: Exception) {
            Log.w(TAG, "Первичная загрузка устройств: ${e.message}")
        }
        mgr.start()
        val exec = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "sadok-relay").apply { isDaemon = true }
        }
        scheduler = exec
        exec.scheduleWithFixedDelay({
            try {
                tick(mgr, cfg)
            } catch (e: Exception) {
                Log.w(TAG, "Фоновый цикл ретранслятора: ${e.message}")
            }
        }, TICK_MS, TICK_MS, TimeUnit.MILLISECONDS)
    }

    private fun stopLocked() {
        scheduler?.shutdownNow()
        scheduler = null
        val mgr = manager
        try {
            mgr?.stop()
        } catch (e: Exception) {
            Log.w(TAG, "Остановка MQTT: ${e.message}")
        }
        mgr?.markDisabled()
        started = false
    }

    /** Снимок статуса для API: state/last_error/last_connected_at/devices_online/subscriptions/errors. */
    fun statusJson(): JsonObject {
        val mgr = manager ?: return RelayStatus(RelayManager.STATE_DISABLED, null, null, 0, 0, 0).toJson()
        val timeoutSec = try {
            engine.store.getConfig().onlineTimeoutSec
        } catch (e: Exception) {
            120
        }
        return mgr.status(timeoutSec).toJson()
    }

    // ---------- фоновый цикл ----------

    private fun tick(mgr: RelayManager, cfg: RelayConfig) {
        synchronized(controlLock) {
            if (!started || manager !== mgr) return
            refreshDevices(mgr)
            pumpCommands(mgr)
        }
    }

    private fun refreshDevices(mgr: RelayManager) {
        val devices = engine.store.listDevices()
        mgr.updateDevices(devices.map { RelayDevice(it.id, it.tokenHash) })
    }

    private fun pumpCommands(mgr: RelayManager) {
        val targets = mgr.targetsSnapshot()
        if (targets.isEmpty()) return
        val now = engine.now()
        val nowIso = TimeUtil.iso(now)
        val timeoutMs = try {
            engine.store.getConfig().onlineTimeoutSec.coerceAtLeast(0) * 1000L
        } catch (e: Exception) {
            120_000L
        }
        for ((hash16, deviceId) in targets) {
            val cmds = try {
                engine.store.commandsForDeviceDelivery(deviceId) +
                    // QoS 0: единственный PUBLISH water_on мог потеряться. Повторяем уже отправленный
                    // water_on, только если устройство выходило на связь через relay ПОСЛЕ отправки
                    // (и команда ещё не истекла); ESP32 отбрасывает дубли по id.
                    engine.store.sentWaterOnCommands(deviceId)
            } catch (e: Exception) {
                Log.w(TAG, "Команды устройства #$deviceId: ${e.message}")
                continue
            }
            for (cmd in cmds) {
                if (cmd.type !in Irrigation.SUPPORTED_COMMANDS) continue
                val expiresAt = TimeUtil.parseInstant(cmd.expiresAt)
                if (expiresAt != null && !expiresAt.isAfter(now)) continue
                // Безопасность: water_on — только устройству, которое недавно выходило на связь через relay.
                if (cmd.type == "water_on" && !mgr.isRecentlySeen(hash16, timeoutMs)) continue
                if (cmd.status == "sent") {
                    val sentMs = TimeUtil.parseInstant(cmd.sentAt)?.toEpochMilli() ?: continue
                    if (!mgr.seenSince(hash16, sentMs)) continue
                }
                val payload = jsonObjectOf(
                    "id" to cmd.id, "type" to cmd.type, "payload" to Store.parseJsonSafe(cmd.payload),
                    "expires_at" to cmd.expiresAt, "created_at" to cmd.createdAt,
                )
                val ok = mgr.publishCommand(hash16, payload)
                if (!ok) return // нет связи — повторим на следующем такте
                if (cmd.status == "pending") {
                    try {
                        engine.store.markCommandSent(cmd.id, nowIso)
                    } catch (e: Exception) {
                        Log.w(TAG, "markCommandSent: ${e.message}")
                    }
                }
            }
        }
    }

    // ---------- входящие сообщения устройств ----------

    override fun onTelemetry(hash16: String, payload: JsonObject) {
        try {
            val device = deviceFor(hash16) ?: return
            val now = engine.now()
            synchronized(engine.lock) { engine.handleTelemetry(device, payload, "mqtt", now) }
        } catch (e: Exception) {
            Log.w(TAG, "Телеметрия через MQTT (${hash16.take(8)}…): ${e.message ?: e.javaClass.simpleName}")
        }
    }

    override fun onStatus(hash16: String, payload: JsonObject) {
        try {
            if (payload.bool("online") == false) return
            val device = deviceFor(hash16) ?: return
            val now = engine.now()
            val fw = payload.str("fw")?.trim().orEmpty()
            synchronized(engine.lock) {
                engine.store.updateDeviceStatus(device.id, TimeUtil.iso(now), "mqtt", fw)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Статус через MQTT (${hash16.take(8)}…): ${e.message ?: e.javaClass.simpleName}")
        }
    }

    override fun onAck(hash16: String, payload: JsonObject) {
        try {
            val id = payload.str("id")?.trim().orEmpty()
            if (id.isEmpty()) return
            val device = deviceFor(hash16) ?: return
            val statusIn = payload.str("status") ?: ""
            val status = if (statusIn == "done") "done" else "failed"
            val result = payload.obj("result")?.deepCopy() ?: JsonObject()
            val error = payload.str("error")
            if (!error.isNullOrBlank() && !result.has("error")) result.addProperty("error", error)
            val now = engine.now()
            synchronized(engine.lock) {
                val cmd = engine.store.getCommandByDevice(device.id, id) ?: return
                if (cmd.type !in Irrigation.SUPPORTED_COMMANDS) return
                engine.ackCommand(cmd, status, result, now)
            }
        } catch (e: Exception) {
            Log.w(TAG, "ACK через MQTT (${hash16.take(8)}…): ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun deviceFor(hash16: String): Device? {
        val mgr = manager ?: return null
        val deviceId = mgr.deviceIdFor(hash16) ?: return null
        return engine.store.getDevice(deviceId)
    }
}
