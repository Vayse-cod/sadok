package ru.sadok.app

import android.content.Context
import android.util.Log
import com.google.gson.FieldNamingPolicy
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.math.roundToInt

/**
 * Движок «Садка» на телефоне: БД, библиотека, погода, рекомендации, автополив.
 * Один экземпляр на приложение (создаётся в SadokApp); используется и UI, и HTTP-сервером для ESP32.
 */
class Engine(val context: Context) {
    val gson: Gson = GsonBuilder()
        .setFieldNamingPolicy(FieldNamingPolicy.LOWER_CASE_WITH_UNDERSCORES)
        .create()
    val store = Store(context, gson)
    val library = PlantLibrary(context.assets, gson)
    val weatherRepo = WeatherRepository(store, gson)

    /** Бесплатный офлайн-агроном: on-device LiteRT-модель (создаётся лениво, при первом фото). */
    val agroDiagnoser: AgroDiagnoser by lazy { AgroDiagnoser(context) }

    /** Знания агронома по всем культурам библиотеки (болезни, вредители, уход, подкормки, сезон). */
    val agroCropBase: AgroCropBase by lazy { AgroCropBase(context) }

    /** Блокировка сериализует такты планировщика, ручные команды и операции с БД. */
    val lock = Any()

    @Volatile var serverRunning: Boolean = false
    @Volatile var serverPort: Int = 8000
    @Volatile var serverError: String? = null
    @Volatile var lastTickSummary: JsonObject? = null
    @Volatile var server: HttpServer? = null

    /** MQTT-ретранслятор (облачный транспорт для ESP32 вне домашней сети); создаётся лениво. */
    @Volatile private var relayCtrl: RelayController? = null

    fun relayController(): RelayController {
        relayCtrl?.let { return it }
        synchronized(lock) {
            relayCtrl?.let { return it }
            val c = RelayController(this)
            relayCtrl = c
            return c
        }
    }

    init {
        try {
            relayController().ensureRunning()
        } catch (e: Exception) {
            Log.w(TAG, "Запуск MQTT-ретранслятора: ${e.message}")
        }
    }

    /** Часы приложения (в демо-режиме могут быть фиксированными). */
    @Volatile var clock: () -> Instant = { Instant.now() }

    /** Автообновления из GitHub Releases. */
    val updateManager: UpdateManager = UpdateManager(this)

    companion object {
        /** Версия приложения (из BuildConfig, задаётся в gradle.properties). */
        val VERSION: String get() = BuildConfig.VERSION_NAME
        const val WEATHER_TTL_SEC = 1800
        private const val TAG = "SadokEngine"
    }

    fun now(): Instant = clock()

    private fun r1(v: Double): Double = (v * 10.0).roundToInt() / 10.0
    private fun r2(v: Double): Double = (v * 100.0).roundToInt() / 100.0

    fun deviceOnline(device: Device?, now: Instant, cfg: WateringConfig): Boolean {
        val ls = TimeUtil.parseInstant(device?.lastSeenAt) ?: return false
        return ChronoUnit.SECONDS.between(ls, now) <= cfg.onlineTimeoutSec
    }

    fun deviceStateJson(device: Device?): JsonObject? {
        val el = Store.parseJsonSafe(device?.state)
        return if (el.isJsonObject) el.asJsonObject else null
    }

    fun gardenEnginePlants(): List<EnginePlant> {
        val zones = store.listZones().associateBy { it.id }
        return store.listGarden().mapNotNull { gp ->
            val plant = library.get(gp.plantId) ?: return@mapNotNull null
            val zname = if (gp.zoneId == null) "Без зоны" else (gp.zoneName ?: zones[gp.zoneId]?.name ?: "Зона ${gp.zoneId}")
            EnginePlant(gp.id, plant, gp.zoneId, zname, gp.nickname)
        }
    }

    fun zoneState(zone: Zone, now: Instant, cfg: WateringConfig, tzName: String?): ZoneState {
        val device = store.getDevice(zone.deviceId)
        var deviceState: JsonElement? = null
        var online = false
        var lastSeenAge: Double? = null
        if (device != null) {
            deviceState = Store.parseJsonSafe(device.state)
            val ls = TimeUtil.parseInstant(device.lastSeenAt)
            if (ls != null) {
                val age = maxOf(0.0, ChronoUnit.MILLIS.between(ls, now) / 1000.0)
                lastSeenAge = r1(age)
                online = age <= cfg.onlineTimeoutSec
            }
        }
        var moisture: Double? = null
        var moistureTs: String? = null
        var moistureAgeMin: Double? = null
        if (device != null) {
            val r = store.latestReading(device.id, zone.sensorChannel, "soil_moisture")
            if (r != null) {
                val ts = TimeUtil.parseInstant(r.ts)
                if (ts != null) {
                    moisture = r2(r.value)
                    moistureTs = TimeUtil.iso(ts)
                    moistureAgeMin = r1(maxOf(0.0, ChronoUnit.MILLIS.between(ts, now) / 60000.0))
                }
            }
        }
        val active = store.getActiveEventForZone(zone.id)
        var pending = store.pendingWaterOnForZone(zone.id)
        if (pending != null && pending.expiresAt != null) {
            val exp = TimeUtil.parseInstant(pending.expiresAt)
            if (exp != null && !exp.isAfter(now)) pending = null
        }
        val recent = store.recentFinishedEvents(zone.id, 5)
        val lastEvent = recent.firstOrNull()
        val lastAuto = recent.filter { it.source == "auto" }.take(2)

        val zid = TimeUtil.zoneOf(tzName)
        val dayStart = now.atZone(zid).toLocalDate().atStartOfDay(zid).toInstant()
        val dayEnd = dayStart.plusSeconds(86400)
        var used = 0
        for (e in store.eventsForZoneForBudget(zone.id, TimeUtil.iso(dayStart), TimeUtil.iso(dayEnd))) {
            used += if (e.stoppedAt == null) e.plannedSec else (e.actualSec ?: e.plannedSec)
        }
        return ZoneState(
            zone = zone, device = device, deviceState = deviceState, online = online, lastSeenAgeSec = lastSeenAge,
            moisture = moisture, moistureTs = moistureTs, moistureAgeMin = moistureAgeMin,
            activeEvent = active, pendingCommand = pending, lastEvent = lastEvent, lastAutoEvents = lastAuto,
            autoUsedTodaySec = used,
        )
    }

    fun relayStateOf(zone: Zone, state: ZoneState): String? {
        val relays = state.deviceState?.takeIf { it.isJsonObject }?.asJsonObject?.obj("relays") ?: return null
        return relays.str(zone.relayChannel.toString())
    }

    fun zoneRuleInputs(now: Instant, cfg: WateringConfig, tzName: String?): List<ZoneRuleInput> =
        store.listZones().map { zone ->
            val st = zoneState(zone, now, cfg, tzName)
            ZoneRuleInput(
                zoneId = zone.id, zoneName = zone.name, moisture = st.moisture, moistureAgeMin = st.moistureAgeMin,
                moistureMin = zone.moistureMin, moistureTarget = zone.moistureTarget, autoEnabled = zone.autoEnabled,
                wateringNow = st.activeEvent != null || st.pendingCommand != null,
                window1Start = zone.window1Start, window1End = zone.window1End,
                window2Start = zone.window2Start, window2End = zone.window2End,
            )
        }

    fun locationTz(): String = store.getLocation()?.timezone ?: "Europe/Moscow"

    fun localIso(now: Instant, tzName: String?): String {
        val f = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mmxxx")
        return f.format(now.atZone(TimeUtil.zoneOf(tzName)))
    }

    // =========================================================================
    //  Команды и события полива
    // =========================================================================

    fun createCommand(
        deviceId: Int, type: String, payload: JsonObject, now: Instant,
        source: String = "auto", zoneId: Int? = null, idemKey: String? = null, ttlSec: Int? = null,
    ): Command {
        require(type in Irrigation.SUPPORTED_COMMANDS) { "Команда $type не поддерживается" }
        if (idemKey != null) store.getCommandByIdem(idemKey)?.let { return it }
        val cmd = Command(
            id = Store.newCommandId(), deviceId = deviceId, type = type, payload = payload.toString(), status = "pending",
            source = source, zoneId = zoneId, idemKey = idemKey, createdAt = TimeUtil.iso(now),
            expiresAt = ttlSec?.let { TimeUtil.iso(now.plusSeconds(it.toLong())) },
        )
        store.insertCommand(cmd)
        return store.getCommand(cmd.id) ?: cmd
    }

    fun expireStaleCommands(now: Instant): Int {
        val nowIso = TimeUtil.iso(now)
        val ids = store.commandsToExpire(nowIso)
        for (id in ids) {
            store.updateCommandExpired(id, nowIso)
            val cmd = store.getCommand(id)
            store.logEvent(nowIso, "irrigation", "Команда ${cmd?.type ?: "?"} истекла по сроку годности", "warning", id)
        }
        return ids.size
    }

    fun serializeCommand(cmd: Command): JsonObject {
        val o = gson.toJsonTree(cmd).asJsonObject
        o.add("payload", Store.parseJsonSafe(cmd.payload))
        if (cmd.result != null) o.add("result", Store.parseJsonSafe(cmd.result)) else o.add("result", JsonNull.INSTANCE)
        return o
    }

    fun commandsForDevice(device: Device, now: Instant): List<JsonObject> {
        expireStaleCommands(now)
        val out = ArrayList<JsonObject>()
        for (cmd in store.commandsForDeviceDelivery(device.id)) {
            if (cmd.status == "pending") store.markCommandSent(cmd.id, TimeUtil.iso(now))
            out.add(
                jsonObjectOf(
                    "id" to cmd.id, "type" to cmd.type, "payload" to Store.parseJsonSafe(cmd.payload),
                    "expires_at" to cmd.expiresAt, "created_at" to cmd.createdAt,
                )
            )
        }
        return out
    }

    private fun closeEvents(deviceId: Int, channel: Int?, now: Instant, status: String): Int {
        var closed = 0
        for ((ev, zone) in store.activeEventsWithZone()) {
            if (ev.deviceId != deviceId) continue
            if (channel != null && ev.channel != channel) continue
            finishEvent(ev, zone, now, status)
            closed++
        }
        return closed
    }

    private fun finishEvent(ev: WateringEvent, zone: Zone, stoppedAt: Instant, status: String) {
        val started = TimeUtil.parseInstant(ev.startedAt)
        val actual = if (started != null) maxOf(0L, ChronoUnit.SECONDS.between(started, stoppedAt)).toInt() else 0
        var after: Double? = null
        if (zone.deviceId != null && started != null) {
            val r = store.latestReading(zone.deviceId, zone.sensorChannel, "soil_moisture")
            val rts = TimeUtil.parseInstant(r?.ts)
            if (r != null && rts != null && !rts.isBefore(started)) after = r2(r.value)
        }
        store.finishEvent(ev.id, TimeUtil.iso(stoppedAt), actual, after, status)
    }

    /** Обработка ACK команды устройством. Идемпотентна. */
    fun ackCommand(command: Command, statusIn: String, result: JsonObject, now: Instant): Command {
        if (command.status in setOf("done", "failed", "expired", "cancelled")) return command
        val status = if (statusIn == "done") "done" else "failed"
        store.updateCommandStatus(command.id, status, TimeUtil.iso(now), result.toString(), null)
        val payload = Store.parseJsonSafe(command.payload).takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
        val nowIso = TimeUtil.iso(now)
        if (status == "done") {
            when (command.type) {
                "water_on" -> {
                    val zoneId = command.zoneId ?: payload.int("zone_id")
                    val zone = store.getZone(zoneId)
                    if (zone != null) {
                        val channel = payload.int("channel") ?: zone.relayChannel
                        val duration = payload.int("duration_sec") ?: zone.pulseSec
                        val reading = store.latestReading(zone.deviceId, zone.sensorChannel, "soil_moisture")
                        val before = reading?.let { r2(it.value) }
                        if (store.getActiveEventForZone(zone.id) == null) {
                            store.insertEvent(
                                zoneId = zone.id, deviceId = command.deviceId, channel = channel, commandId = command.id,
                                source = command.source, reason = payload.str("reason") ?: "Полив",
                                startedAt = nowIso, plannedSec = duration, moistureBefore = before, status = "active",
                            )
                            store.logEvent(nowIso, "irrigation", "Полив зоны «${zone.name}» начат: $duration с (источник: ${command.source})", ref = command.id)
                        }
                    }
                }
                "water_off" -> closeEvents(command.deviceId, payload.int("channel"), now, "stopped")
                "stop_all" -> closeEvents(command.deviceId, null, now, "stopped")
            }
        } else {
            store.logEvent(nowIso, "irrigation", "Устройство не выполнило команду ${command.type}: ${result.str("error") ?: "причина не указана"}", "warning", command.id)
        }
        return store.getCommand(command.id) ?: command.copy(status = status, ackedAt = nowIso)
    }

    /** Закрывает события полива по таймеру/телеметрии; при «залипшем» реле шлёт water_off. */
    fun finalizeActiveEvents(now: Instant, cfg: WateringConfig): List<String> {
        val results = ArrayList<String>()
        for ((ev, zone) in store.activeEventsWithZone()) {
            val started = TimeUtil.parseInstant(ev.startedAt) ?: continue
            val planned = ev.plannedSec
            val expectedEnd = started.plusSeconds(planned.toLong())
            val channel = ev.channel ?: zone.relayChannel
            val device = store.getDevice(ev.deviceId)
            val state = deviceStateJson(device)
            val relayState = state?.obj("relays")?.str(channel.toString())
            val lastSeen = TimeUtil.parseInstant(device?.lastSeenAt)
            val online = device != null && lastSeen != null && ChronoUnit.SECONDS.between(lastSeen, now) <= cfg.onlineTimeoutSec
            val observedOff = online && relayState == "off" && lastSeen != null && lastSeen.isAfter(started.plusSeconds(1))
            if (observedOff) {
                if (!now.isBefore(expectedEnd.minusSeconds(Irrigation.RELAY_OFF_TOLERANCE_SEC.toLong()))) {
                    finishEvent(ev, zone, expectedEnd, "done"); results.add("closed_done")
                } else {
                    finishEvent(ev, zone, now, "stopped"); results.add("closed_early")
                }
            } else if (!now.isBefore(expectedEnd.plusSeconds(Irrigation.EVENT_GRACE_SEC.toLong()))) {
                if (online && relayState == "on" && device != null) {
                    if (!store.hasOpenStopCommand(device.id)) {
                        createCommand(
                            device.id, "water_off",
                            jsonObjectOf("channel" to channel, "zone_id" to zone.id, "reason" to "Реле не выключилось по таймеру"),
                            now, "auto", zone.id,
                        )
                    }
                    store.logEvent(
                        TimeUtil.iso(now), "irrigation",
                        "Реле зоны «${zone.name}» осталось включённым после таймера — отправлена команда стоп",
                        "warning", ev.id.toString(),
                    )
                    finishEvent(ev, zone, now, "stopped"); results.add("forced_stop")
                } else {
                    finishEvent(ev, zone, expectedEnd, "done"); results.add("closed_timer")
                }
            }
        }
        return results
    }

    /** Когда после полива пришёл «устоявшийся» замер влажности — фиксируем эффект полива. */
    fun refreshEventEffect(zone: Zone, state: ZoneState, now: Instant, cfg: WateringConfig): Boolean {
        val last = state.lastEvent ?: return false
        if (last.effectFinalized == 1) return false
        val stopped = TimeUtil.parseInstant(last.stoppedAt) ?: return false
        val settleUntil = stopped.plusSeconds(cfg.settleMin * 60L)
        val reading = store.latestReading(zone.deviceId, zone.sensorChannel, "soil_moisture") ?: return false
        val rts = TimeUtil.parseInstant(reading.ts) ?: return false
        if (!rts.isAfter(stopped) || rts.isBefore(settleUntil)) return false
        var effect: Double? = null
        var low = 0
        if (last.moistureBefore != null) {
            effect = r2(reading.value - last.moistureBefore)
            low = if (effect < 2.0) 1 else 0
        }
        store.updateEventEffect(last.id, r2(reading.value), effect, low)
        return true
    }

    // =========================================================================
    //  Такт планировщика
    // =========================================================================

    fun tick(now: Instant = now()): JsonObject = synchronized(lock) {
        val cfg = store.getConfig()
        val location = store.getLocation()
        val tz = location?.timezone
        var weatherInfo = WeatherRepository.WeatherResult(null, null, true, "none")
        val weather = if (location != null) {
            weatherInfo = weatherRepo.getWeather(location, now, WEATHER_TTL_SEC)
            weatherInfo.weather
        } else null
        val expired = expireStaleCommands(now)
        val finalized = finalizeActiveEvents(now, cfg)
        val decisions = JsonArray()
        for (zone in store.listZones()) {
            var state = zoneState(zone, now, cfg, tz)
            if (refreshEventEffect(zone, state, now, cfg)) state = zoneState(zone, now, cfg, tz)
            val d = Irrigation.decideZone(zone, state, weather, now, tz, cfg)
            val dj = decisionJson(d)
            dj.addProperty("zone_id", zone.id)
            dj.addProperty("zone_name", zone.name)
            if (d.action == "water" && zone.deviceId != null) {
                val payload = jsonObjectOf(
                    "channel" to zone.relayChannel, "duration_sec" to d.durationSec,
                    "zone_id" to zone.id, "reason" to d.reason,
                )
                val cmd = createCommand(zone.deviceId, "water_on", payload, now, "auto", zone.id, null, cfg.commandTtlSec)
                dj.addProperty("command_id", cmd.id)
                store.logEvent(TimeUtil.iso(now), "irrigation", "Автополив зоны «${zone.name}»: ${d.durationSec} с — ${d.reason}", ref = cmd.id)
            }
            decisions.add(dj)
        }
        store.cleanupReadings(TimeUtil.iso(now.minusSeconds(cfg.keepReadingsDays * 86400L)))
        val finArr = JsonArray()
        finalized.forEach { finArr.add(it) }
        val summary = jsonObjectOf(
            "now" to TimeUtil.iso(now), "tz_name" to tz, "weather_source" to weatherInfo.source,
            "weather_error" to weatherInfo.error, "expired_commands" to expired, "finalized_events" to finArr,
            "decisions" to decisions,
        )
        lastTickSummary = summary
        // Напоминания не должны ломать такт планировщика.
        try {
            syncReminders(now)
        } catch (e: Exception) {
            Log.w(TAG, "Синхронизация напоминаний: ${e.message}")
        }
        // MQTT-ретранслятор запускается из init/настройки PUT /api/v1/relay (не из такта:
        // такт может выполняться в потоке MQTT-соединения, и перезапуск контроллера не должен
        // пытаться join-ить собственный поток).
        summary
    }

    fun decisionJson(d: Decision): JsonObject = jsonObjectOf(
        "action" to d.action, "reason_code" to d.reasonCode, "reason" to d.reason,
        "duration_sec" to d.durationSec, "next_window" to d.nextWindow,
    )

    // =========================================================================
    //  Телеметрия устройства
    // =========================================================================

    fun handleTelemetry(device: Device, body: JsonObject, clientIp: String?, now: Instant): JsonObject = synchronized(lock) {
        val nowIso = TimeUtil.iso(now)
        val valid = ArrayList<Triple<Int, String, Double>>()
        val problems = ArrayList<String>()
        body.arr("readings")?.forEach { el ->
            if (!el.isJsonObject) return@forEach
            val r = el.asJsonObject
            val ch = r.int("ch") ?: 0
            val type = r.str("type") ?: ""
            val value = r.dbl("value")
            if (type !in Irrigation.TELEMETRY_TYPES) {
                problems.add("неизвестный тип показателя «$type» (канал $ch)")
                return@forEach
            }
            if (value == null || value.isNaN() || value.isInfinite()) {
                problems.add("нечисловое значение (канал $ch)")
                return@forEach
            }
            if (type in Irrigation.RANGE_0_100 && (value < 0.0 || value > 100.0)) {
                problems.add("$type вне диапазона 0–100: $value (канал $ch)")
                return@forEach
            }
            if (ch < 1 || ch > 32) {
                problems.add("некорректный канал датчика: $ch")
                return@forEach
            }
            valid.add(Triple(ch, type, value))
        }
        val relays = JsonObject()
        body.obj("relays")?.entrySet()?.forEach { (k, v) ->
            val s = if (v.isJsonPrimitive) v.asString else "off"
            relays.addProperty(k, if (s == "on") "on" else "off")
        }
        val faultsArr = JsonArray()
        body.arr("faults")?.forEach { f -> if (f.isJsonPrimitive) { val s = f.asString.take(200); faultsArr.add(s); problems.add(s) } }
        val state = jsonObjectOf(
            "relays" to relays, "rssi" to body.int("rssi"), "seq" to body.int("seq"),
            "uptime_sec" to body.int("uptime_sec"), "faults" to faultsArr, "updated_at" to nowIso,
        )
        store.updateDeviceTelemetry(device.id, nowIso, clientIp, body.str("fw") ?: "", state.toString())
        for ((ch, type, value) in valid) store.insertReading(device.id, ch, type, value, nowIso)
        if (problems.isNotEmpty()) {
            val message = ("Контроллер «${device.name}»: " + problems.joinToString("; ")).take(500)
            val last = store.lastDeviceEvent(device.id)
            val lastTs = TimeUtil.parseInstant(last?.ts)
            val repeated = last != null && last.message == message && lastTs != null &&
                !lastTs.isBefore(now.minus(10, ChronoUnit.MINUTES))
            if (!repeated) store.logEvent(nowIso, "device", message, "warning", device.id.toString())
        }
        var tickError: String? = null
        try {
            tick(now)
        } catch (e: Exception) {
            tickError = e.message ?: e.toString()
        }
        expireStaleCommands(now)
        val ready = store.commandsForDeviceDelivery(device.id).size
        jsonObjectOf(
            "ok" to true, "server_time" to nowIso, "ack_seq" to body.int("seq"), "commands_ready" to ready,
            "warnings" to if (problems.isEmpty()) null else jsonArrayOfStrings(problems),
            "tick_error" to tickError, "poll_after_sec" to 2,
        )
    }

    // =========================================================================
    //  Ручное управление
    // =========================================================================

    @Throws(ApiException::class)
    fun manualWater(zone: Zone, durationSec: Int, now: Instant, cfg: WateringConfig): Command = synchronized(lock) {
        val device = store.getDevice(zone.deviceId)
            ?: throw ApiException(409, "Зона не привязана к контроллеру — ручной полив недоступен")
        if (!deviceOnline(device, now, cfg)) throw ApiException(409, "Контроллер не на связи — команда не отправлена")
        if (store.getActiveEventForZone(zone.id) != null) throw ApiException(409, "В зоне уже идёт полив — сначала остановите его или дождитесь окончания")
        if (store.pendingWaterOnForZone(zone.id) != null) throw ApiException(409, "Команда полива уже отправлена контроллеру — подождите несколько секунд")
        val maxSec = minOf(cfg.maxManualSec, cfg.deviceMaxSec)
        if (durationSec < 5 || durationSec > maxSec) throw ApiException(409, "Длительность ручного полива — от 5 до $maxSec с")
        val cmd = createCommand(
            device.id, "water_on",
            jsonObjectOf("channel" to zone.relayChannel, "duration_sec" to durationSec, "zone_id" to zone.id, "reason" to "Ручной полив из приложения"),
            now, "manual", zone.id, null, cfg.commandTtlSec,
        )
        store.logEvent(TimeUtil.iso(now), "irrigation", "Ручной полив зоны «${zone.name}»: $durationSec с", ref = cmd.id)
        cmd
    }

    @Throws(ApiException::class)
    fun stopZone(zone: Zone, now: Instant, cfg: WateringConfig): Command = synchronized(lock) {
        val device = store.getDevice(zone.deviceId) ?: throw ApiException(409, "Зона не привязана к контроллеру")
        if (!deviceOnline(device, now, cfg)) throw ApiException(409, "Контроллер не на связи — команда не доставлена. Закройте кран вручную.")
        store.cancelPendingWaterOnForZone(zone.id, TimeUtil.iso(now))
        val cmd = createCommand(
            device.id, "water_off",
            jsonObjectOf("channel" to zone.relayChannel, "zone_id" to zone.id, "reason" to "Остановка из приложения"),
            now, "manual", zone.id,
        )
        store.logEvent(TimeUtil.iso(now), "irrigation", "Команда остановки полива зоны «${zone.name}»", ref = cmd.id)
        cmd
    }

    fun stopAll(now: Instant): List<Command> = synchronized(lock) {
        val nowIso = TimeUtil.iso(now)
        val commands = ArrayList<Command>()
        for (d in store.listDevices()) {
            store.cancelPendingWaterOnForDevice(d.id, nowIso)
            commands.add(createCommand(d.id, "stop_all", jsonObjectOf("reason" to "Аварийная остановка из приложения"), now, "manual"))
        }
        if (commands.isNotEmpty()) store.logEvent(nowIso, "irrigation", "Отправлена команда «Стоп всё»", "warning")
        commands
    }

    // =========================================================================
    //  Сводка для интерфейса
    // =========================================================================

    /** Снимок входных данных и карточек рекомендаций на момент [now] (общий для /advice и напоминаний). */
    private data class AdviceBuild(
        val location: Location?,
        val tz: String,
        val cfg: WateringConfig,
        val cards: List<Recommendation>,
        val weatherRes: WeatherRepository.WeatherResult,
        val weather: JsonObject?,
    )

    private fun buildAdvice(now: Instant): AdviceBuild {
        val location = store.getLocation()
        val tz = location?.timezone ?: "Europe/Moscow"
        val cfg = store.getConfig()
        var weatherRes = WeatherRepository.WeatherResult(null, "Местоположение сада не задано", true, "none")
        val weather = if (location != null) {
            weatherRes = weatherRepo.getWeather(location, now, WEATHER_TTL_SEC)
            weatherRes.weather
        } else null
        val plants = gardenEnginePlants()
        val zones = zoneRuleInputs(now, cfg, tz)
        val careLog = store.listCare(300, TimeUtil.iso(now.minusSeconds(60 * 86400L)))
        val cards = Rules.buildRecommendations(
            plants = plants, zones = zones, weather = weather, weatherError = weatherRes.error,
            now = now, tzName = tz, careLog = careLog, cfg = cfg, locationSet = location != null,
        )
        return AdviceBuild(location, tz, cfg, cards, weatherRes, weather)
    }

    fun adviceJson(now: Instant = now()): JsonObject {
        val snap = buildAdvice(now)
        val location = snap.location
        val tz = snap.tz
        val cards = snap.cards
        val weatherRes = snap.weatherRes
        val weather = snap.weather
        var weatherOut: JsonElement? = null
        if (weather != null) {
            val slim = weather.deepCopy()
            slim.remove("hourly")
            val enriched = weatherRepo.enrich(slim)
            enriched.addProperty("stale", weatherRes.stale)
            weatherOut = enriched
        }
        return jsonObjectOf(
            "generated_at" to TimeUtil.iso(now),
            "local_time" to localIso(now, tz),
            "timezone" to tz,
            "location" to location?.let { jsonObjectOf("name" to it.name, "lat" to it.lat, "lon" to it.lon) },
            "weather" to weatherOut,
            "weather_info" to jsonObjectOf("error" to weatherRes.error, "stale" to weatherRes.stale, "source" to weatherRes.source),
            "recommendations" to gson.toJsonTree(cards),
            "summary" to gson.toJsonTree(Rules.summarize(cards)),
        )
    }

    fun commandBriefJson(cmd: Command): JsonObject {
        val o = serializeCommand(cmd)
        return o
    }

    fun eventJson(ev: WateringEvent, zoneName: String?, now: Instant): JsonObject {
        val o = gson.toJsonTree(ev).asJsonObject
        o.addProperty("zone_name", zoneName)
        var remaining: Int? = null
        if (ev.stoppedAt == null) {
            val started = TimeUtil.parseInstant(ev.startedAt)
            if (started != null) remaining = maxOf(0, ev.plannedSec - ChronoUnit.SECONDS.between(started, now).toInt())
        }
        o.addProperty("remaining_sec", remaining)
        o.addProperty("is_active", ev.stoppedAt == null)
        return o
    }

    fun overviewEvents(limit: Int, now: Instant): JsonArray {
        val arr = JsonArray()
        val events = store.eventsWithZoneNames(limit)
        for (o in events) {
            val stopped = o.str("stopped_at")
            val planned = o.int("planned_sec") ?: 0
            val started = TimeUtil.parseInstant(o.str("started_at"))
            var remaining: Int? = null
            if (stopped == null && started != null) remaining = maxOf(0, planned - ChronoUnit.SECONDS.between(started, now).toInt())
            o.addProperty("remaining_sec", remaining)
            o.addProperty("is_active", stopped == null)
            arr.add(o)
        }
        return arr
    }

    // =========================================================================
    //  Напоминания о делах в саду
    // =========================================================================

    /** Настройка reminders_enabled (в settings KV, по умолчанию true). */
    fun remindersEnabled(): Boolean =
        (store.getSetting("reminders_enabled")?.trim()?.lowercase() ?: "true") != "false"

    fun notificationsAllowed(): Boolean = ReminderNotifier.notificationsAllowed(context)

    /**
     * Синхронизирует таблицу reminders с актуальными рекомендациями и рассылает уведомления.
     * Возвращает краткую сводку (для отладки/тестов).
     */
    fun syncReminders(now: Instant = now(), tzOverride: String? = null): JsonObject = synchronized(lock) {
        val enabled = remindersEnabled()
        val allowed = notificationsAllowed()
        val tz = tzOverride ?: store.getLocation()?.timezone ?: "Europe/Moscow"
        val today = ReminderRules.localDate(now, tz)
        val nowIso = TimeUtil.iso(now)

        val advice = buildAdvice(now)
        val tasks = ReminderRules.build(advice.cards, store.listZones(), advice.cfg, now, tz)
        val candidateKeys = tasks.map { it.key }.toSet()
        // Незавершённые задачи прошлых дней больше не актуальны: снимаем уведомления и отменяем.
        for (row in store.listPendingRemindersBefore(today)) {
            ReminderNotifier.cancel(context, row.key)
            store.cancelReminder(row.key)
        }
        // Кандидаты дня: существующий ключ не пересоздаётся (insert-or-ignore); если он был
        // отменён до первой отправки (карточка временно пропадала), возвращаем в pending.
        for (t in tasks) {
            store.insertReminderIfAbsent(t, nowIso)
            store.reopenReminderIfUnsent(t.key)
        }
        // Пропавшие кандидаты (включая уже отправленные): уведомление устарело — снимаем и отменяем,
        // чтобы кнопка «Выполнено» на нём не создала повторную запись в care_log.
        for (row in store.listReminders(today)) {
            if (row.key.startsWith("debug:")) continue // отладочные задачи живут до дедлайна/очистки
            if (row.pending && row.key !in candidateKeys) {
                ReminderNotifier.cancel(context, row.key)
                store.cancelReminder(row.key)
            }
        }

        if (!enabled) {
            // Выключено: снимаем все показанные уведомления, флаги не трогаем.
            for (key in store.listNotifiedReminderKeys()) ReminderNotifier.cancel(context, key)
            return jsonObjectOf(
                "enabled" to false, "notifications_allowed" to allowed, "date" to today, "now" to nowIso,
                "candidates" to tasks.size, "sent" to 0,
            )
        }
        if (!allowed) {
            // Уведомления запрещены системой: флаги этапов не выставляем, чтобы отправить позже.
            return jsonObjectOf(
                "enabled" to true, "notifications_allowed" to false, "date" to today, "now" to nowIso,
                "candidates" to tasks.size, "sent" to 0,
            )
        }

        var sent = 0
        for (row in store.listReminders(today)) {
            val task = try {
                row.toTask()
            } catch (e: Exception) {
                continue
            }
            val stage = ReminderDispatch.stage(
                task, row.status, row.notifiedFirstAt, row.notifiedHourAt, row.notifiedOverdueAt,
                now, tz, enabled,
            ) ?: continue
            if (!ReminderNotifier.post(context, task, stage, tz)) continue
            when (stage) {
                ReminderStage.FIRST -> store.setReminderStage(row.key, "first", nowIso)
                ReminderStage.HOUR ->
                    if (row.notifiedFirstAt == null) store.setReminderNotifiedBoth(row.key, nowIso)
                    else store.setReminderStage(row.key, "hour", nowIso)
                ReminderStage.OVERDUE -> store.setReminderStage(row.key, "overdue", nowIso)
            }
            sent++
        }
        jsonObjectOf(
            "enabled" to true, "notifications_allowed" to true, "date" to today, "now" to nowIso,
            "candidates" to tasks.size, "sent" to sent,
        )
    }

    /** Реакция на смену настройки напоминаний из API: сразу пересчитать и снять/показать уведомления. */
    fun reminderSettingsChanged(now: Instant = now()) {
        try {
            syncReminders(now)
        } catch (e: Exception) {
            Log.w(TAG, "Смена настройки напоминаний: ${e.message}")
        }
    }

    fun reminderJson(row: ReminderRow, now: Instant): JsonObject {
        val kind = row.kind
        val ids = JsonArray()
        for (pid in row.plantIds) ids.add(pid)
        val names = JsonArray()
        for (pid in row.plantIds) names.add(library.get(pid)?.name ?: pid)
        val notifyAt = try { Instant.parse(row.notifyAt) } catch (e: Exception) { now }
        val deadline = try { Instant.parse(row.deadlineAt) } catch (e: Exception) { notifyAt }
        val remaining = deadline.epochSecond - now.epochSecond
        val overdue = row.pending && !now.isBefore(deadline)
        return jsonObjectOf(
            "key" to row.key, "kind" to kind, "kind_label" to ReminderRules.kindLabel(kind),
            "rule" to (row.rule ?: ""), "target" to (row.target ?: ""),
            "title" to row.title, "body" to row.body,
            "plant_ids" to ids, "plant_names" to names,
            "zone_id" to row.zoneId, "zone_name" to row.zoneId?.let { store.getZone(it)?.name },
            "local_date" to row.localDate,
            "window_start" to row.notifyAt, "notify_at" to row.notifyAt,
            "hour_notify_at" to row.hourNotifyAt, "deadline_at" to row.deadlineAt,
            "status" to row.status, "done" to row.done, "completed_at" to row.completedAt,
            "notified_first_at" to row.notifiedFirstAt, "notified_hour_at" to row.notifiedHourAt,
            "notified_overdue_at" to row.notifiedOverdueAt,
            "overdue" to overdue, "remaining_sec" to remaining,
        )
    }

    /**
     * Отмечает напоминание выполненным: в одной транзакции пишет care_log (по строке на растение
     * или одну без растения) и помечает задачу completed; затем снимает уведомления.
     * Идемпотентно: повторный вызов возвращает задачу без новых записей.
     */
    fun completeReminder(key: String): JsonObject? = synchronized(lock) {
        val now = now()
        val nowIso = TimeUtil.iso(now)
        val row = store.getReminder(key) ?: return null
        if (row.status == "canceled") return null // устаревшее уведомление/отменённая задача — не пишем care_log
        if (row.pending) {
            store.transaction {
                val plantIds: List<String?> = if (row.plantIds.isEmpty()) listOf(null) else row.plantIds
                for (pid in plantIds) {
                    store.insertCare(
                        row.kind, row.title, pid, row.zoneId, "", "Отмечено из напоминания", nowIso,
                    )
                }
                store.completeReminder(key, nowIso)
            }
            try {
                store.logEvent(nowIso, "care", "Напоминание выполнено: ${row.title}", ref = row.kind)
            } catch (e: Exception) {
                Log.w(TAG, "Журнал события напоминания: ${e.message}")
            }
        }
        ReminderNotifier.cancel(context, key)
        val fresh = store.getReminder(key) ?: row
        reminderJson(fresh, now)
    }

    /** GET /reminders: для сегодняшней даты сначала синхронизирует напоминания; для другой — только читает. */
    fun remindersJson(now: Instant = now(), date: String? = null): JsonObject = synchronized(lock) {
        val tz = store.getLocation()?.timezone ?: "Europe/Moscow"
        val today = ReminderRules.localDate(now, tz)
        val target = if (date.isNullOrBlank()) today else date.trim()
        if (target == today) syncReminders(now, tz)
        val arr = JsonArray()
        for (r in store.listReminders(target)) arr.add(reminderJson(r, now))
        jsonObjectOf(
            "enabled" to remindersEnabled(),
            "notifications_allowed" to notificationsAllowed(),
            "date" to target,
            "now" to TimeUtil.iso(now),
            "tasks" to arr,
        )
    }

    fun overviewJson(now: Instant = now()): JsonObject {
        val cfg = store.getConfig()
        val location = store.getLocation()
        val tz = location?.timezone ?: "Europe/Moscow"
        val weather = location?.let { store.readWeatherCache(weatherRepo.cacheKey(it)) }
        val zoneArr = JsonArray()
        for (zone in store.listZones()) {
            val state = zoneState(zone, now, cfg, tz)
            val decision = Irrigation.decideZone(zone, state, weather, now, tz, cfg)
            val item = gson.toJsonTree(zone).asJsonObject
            item.addProperty("relay_state", relayStateOf(zone, state))
            item.addProperty("device_name", state.device?.name)
            item.addProperty("device_online", state.online)
            item.addProperty("device_last_seen_age_sec", state.lastSeenAgeSec)
            item.addProperty("moisture", state.moisture)
            item.addProperty("moisture_ts", state.moistureTs)
            item.addProperty("moisture_age_min", state.moistureAgeMin)
            item.add("active_event", state.activeEvent?.let { eventJson(it, zone.name, now) } ?: JsonNull.INSTANCE)
            item.add("pending_command", state.pendingCommand?.let { commandBriefJson(it) } ?: JsonNull.INSTANCE)
            item.add("last_event", state.lastEvent?.let { eventJson(it, zone.name, now) } ?: JsonNull.INSTANCE)
            item.addProperty("auto_used_today_sec", state.autoUsedTodaySec)
            item.addProperty("auto_remaining_today_sec", maxOf(0, zone.maxDailySec - state.autoUsedTodaySec))
            item.add("decision", decisionJson(decision))
            zoneArr.add(item)
        }
        return jsonObjectOf(
            "now" to TimeUtil.iso(now), "local_time" to localIso(now, tz), "timezone" to tz,
            "config" to gson.toJsonTree(cfg), "zones" to zoneArr,
            "last_tick" to (lastTickSummary ?: JsonNull.INSTANCE),
            "events" to overviewEvents(20, now),
            "server" to serverInfoJson(),
        )
    }
}
