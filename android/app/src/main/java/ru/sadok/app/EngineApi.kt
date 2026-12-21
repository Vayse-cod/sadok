package ru.sadok.app

import android.content.pm.ApplicationInfo
import android.util.Log
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/** Ошибка API с HTTP-статусом и текстом для пользователя. */
class ApiException(val status: Int, val detail: String) : RuntimeException(detail)

data class ApiResult(val status: Int, val body: JsonObject)

/** Определение IP-адреса телефона в локальной сети (для инструкции по настройке ESP32). */
object NetworkUtil {
    fun wifiIp(): String? {
        try {
            var fallback: String? = null
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
            for (nif in ifaces) {
                if (!nif.isUp || nif.isLoopback) continue
                val name = nif.name.lowercase()
                if (name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("tun") || name.startsWith("p2p")) continue
                for (addr in nif.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        val host = addr.hostAddress ?: continue
                        if (name.startsWith("wlan") || name.startsWith("eth") || name.startsWith("swlan")) return host
                        if (fallback == null) fallback = host
                    }
                }
            }
            return fallback
        } catch (e: Exception) {
            return null
        }
    }
}

// =============================================================================
//  Валидация и JSON-хелперы
// =============================================================================

private fun bad(detail: String): Nothing = throw ApiException(422, detail)

private fun reqStr(o: JsonObject, key: String, min: Int = 1, max: Int = 500, label: String = key): String {
    val el = o.get(key)
    if (el == null || el.isJsonNull) bad("$label: обязательное поле")
    if (!el.isJsonPrimitive) bad("$label: ожидается строка")
    val s = el.asString.trim()
    if (s.length < min) bad("$label: минимум $min символов")
    if (s.length > max) bad("$label: максимум $max символов")
    return s
}

private fun optStr(o: JsonObject, key: String, max: Int = 500): String? {
    val el = o.get(key)
    if (el == null || el.isJsonNull) return null
    if (!el.isJsonPrimitive) bad("$key: ожидается строка")
    val s = el.asString.trim()
    if (s.length > max) bad("$key: максимум $max символов")
    return s
}

private fun reqNum(o: JsonObject, key: String, min: Double, max: Double, label: String = key): Double {
    val v = o.dbl(key) ?: bad("$label: обязательное числовое поле")
    if (v < min || v > max) bad("$label: допустимо от ${fmtNum(min)} до ${fmtNum(max)}")
    return v
}

private fun optNum(o: JsonObject, key: String, min: Double, max: Double, label: String = key): Double? {
    val el = o.get(key)
    if (el == null || el.isJsonNull) return null
    return reqNum(o, key, min, max, label)
}

private val HHMM_RE = Regex("^([01]\\d|2[0-3]):[0-5]\\d$")
private fun checkHhMm(v: String, label: String): String {
    if (!HHMM_RE.matches(v)) bad("$label: время должно быть в формате ЧЧ:ММ, например 06:00")
    return v
}

private fun validZoneIdOrBad(tz: String): String {
    try {
        ZoneId.of(tz)
    } catch (e: Exception) {
        bad("Неизвестный часовой пояс")
    }
    return tz
}

// =============================================================================
//  JSON-представления сущностей
// =============================================================================

fun Engine.deviceDto(d: Device, now: Instant, cfg: WateringConfig, withZones: Boolean = true): JsonObject {
    val o = JsonObject()
    o.addProperty("id", d.id)
    o.addProperty("name", d.name)
    o.addProperty("kind", d.kind)
    o.addProperty("last_seen_at", d.lastSeenAt)
    o.addProperty("last_ip", d.lastIp)
    o.addProperty("firmware", d.firmware)
    val state = deviceStateJson(d)
    if (state != null) o.add("state", state) else o.add("state", JsonObject())
    o.addProperty("created_at", d.createdAt)
    o.addProperty("online", deviceOnline(d, now, cfg))
    val ls = TimeUtil.parseInstant(d.lastSeenAt)
    o.addProperty("last_seen_age_sec", if (ls != null) maxOf(0L, ChronoUnit.SECONDS.between(ls, now)).toDouble() else null)
    if (withZones) {
        val za = JsonArray()
        for (z in store.listZones()) if (z.deviceId == d.id) za.add(jsonObjectOf("id" to z.id, "name" to z.name))
        o.add("zones", za)
    }
    return o
}

fun Engine.serverInfoJson(): JsonObject {
    val ip = NetworkUtil.wifiIp()
    val url = if (ip != null) "http://$ip:$serverPort" else null
    return jsonObjectOf(
        "native" to true, "port" to serverPort, "running" to serverRunning, "ip" to ip,
        "url" to url, "error" to serverError,
    )
}

fun Engine.settingsJson(now: Instant): JsonObject {
    val loc = store.getLocation()
    val tz = loc?.timezone ?: "Europe/Moscow"
    return jsonObjectOf(
        "location" to loc?.let { gson.toJsonTree(it) },
        "watering" to gson.toJsonTree(store.getConfig()),
        "reminders" to jsonObjectOf(
            "enabled" to remindersEnabled(),
            "notifications_allowed" to notificationsAllowed(),
        ),
        "password_set" to false,
        "version" to Engine.VERSION,
        "now" to TimeUtil.iso(now),
        "local_time" to localIso(now, tz),
        "timezone" to tz,
        "native_server" to true,
        "server" to serverInfoJson(),
    )
}

fun Engine.gardenItemJson(gp: GardenPlant): JsonObject {
    val o = gson.toJsonTree(gp).asJsonObject
    val plant = library.get(gp.plantId)
    if (plant != null) o.add("plant", gson.toJsonTree(library.summary(plant))) else o.add("plant", JsonNull.INSTANCE)
    o.addProperty("zone_name", gp.zoneName)
    return o
}

fun Engine.careJson(e: CareEntry): JsonObject {
    val o = gson.toJsonTree(e).asJsonObject
    o.addProperty("plant_name", e.plantId?.let { library.get(it)?.name })
    o.addProperty("zone_name", e.zoneId?.let { store.getZone(it)?.name })
    return o
}

// =============================================================================
//  Роутер /api/v1 и /api/auth
// =============================================================================

fun Engine.handleOwnerApi(method: String, path: String, query: Map<String, String>, bodyIn: JsonObject?, now: Instant, clientIp: String?): ApiResult {
    val m = method.uppercase()
    val body = bodyIn ?: JsonObject()
    return try {
        routeApi(m, path, query, body, now)
    } catch (e: ApiException) {
        ApiResult(e.status, jsonObjectOf("detail" to e.detail))
    } catch (e: Exception) {
        Log.e("SadokApi", "Ошибка ${m} $path", e)
        ApiResult(500, jsonObjectOf("detail" to ("Внутренняя ошибка: " + (e.message ?: e.toString()))))
    }
}

private fun Engine.ok(o: JsonObject) = ApiResult(200, o)
private fun Engine.created(o: JsonObject) = ApiResult(201, o)
private fun Engine.fail(status: Int, detail: String) = ApiResult(status, jsonObjectOf("detail" to detail))

private fun Engine.routeApi(m: String, path: String, query: Map<String, String>, body: JsonObject, now: Instant): ApiResult {
    // ---------- служебные ----------
    if (m == "GET" && path == "/api/auth/status") {
        return ok(jsonObjectOf("password_set" to false, "authenticated" to true, "csrf" to null))
    }
    if (m == "GET" && path == "/api/v1/health") {
        return ok(
            jsonObjectOf(
                "ok" to true, "version" to Engine.VERSION, "time" to TimeUtil.iso(now), "scheduler_enabled" to true,
                "last_tick_at" to lastTickSummary?.str("now"), "plants_in_library" to library.totalCount,
                "library_errors" to jsonArrayOfStrings(library.errors), "server" to serverInfoJson(),
            )
        )
    }
    if (m == "GET" && path == "/api/v1/settings") return ok(settingsJson(now))

    // ---------- библиотека ----------
    if (m == "GET" && path == "/api/v1/library/groups") {
        return ok(jsonObjectOf("groups" to gson.toJsonTree(library.groups())))
    }
    if (m == "GET" && path == "/api/v1/library/plants") {
        val items = library.listPlants(query["group"], query["q"])
        return ok(jsonObjectOf("plants" to gson.toJsonTree(items), "total" to items.size))
    }
    Regex("^/api/v1/library/plants/([^/]+)$").matchEntire(path)?.let { mt ->
        if (m == "GET") {
            val id = java.net.URLDecoder.decode(mt.groupValues[1], "UTF-8")
            val p = library.detail(id) ?: return fail(404, "Растение не найдено в библиотеке")
            return ok(gson.toJsonTree(p).asJsonObject)
        }
    }

    // ---------- местоположение и погода ----------
    if (m == "PUT" && path == "/api/v1/settings/location") {
        val name = (optStr(body, "name", 120) ?: "Мой сад").ifBlank { "Мой сад" }
        val lat = reqNum(body, "lat", -90.0, 90.0, "Широта")
        val lon = reqNum(body, "lon", -180.0, 180.0, "Долгота")
        val tz = validZoneIdOrBad(optStr(body, "timezone", 64)?.ifBlank { "Europe/Moscow" } ?: "Europe/Moscow")
        val loc = Location(name, lat, lon, tz)
        store.setLocation(loc)
        store.logEvent(TimeUtil.iso(now), "settings", "Указано местоположение сада: ${loc.name} (${loc.lat}, ${loc.lon})")
        return ok(jsonObjectOf("location" to gson.toJsonTree(loc)))
    }
    if (m == "GET" && path == "/api/v1/geocode") {
        val q = query["q"]?.trim() ?: ""
        if (q.length < 2) return fail(422, "Введите минимум 2 символа")
        return try {
            ok(jsonObjectOf("results" to gson.toJsonTree(weatherRepo.geocode(q))))
        } catch (e: Exception) {
            fail(502, "Не удалось выполнить поиск места: ${e.message}")
        }
    }
    if ((m == "GET" && path == "/api/v1/weather") || (m == "POST" && path == "/api/v1/weather/refresh")) {
        val location = store.getLocation() ?: return fail(400, "Сначала укажите местоположение сада в настройках")
        val res = weatherRepo.getWeather(location, now, Engine.WEATHER_TTL_SEC, force = m == "POST")
        val w = res.weather ?: return fail(502, res.error ?: "Не удалось получить прогноз погоды")
        val out = weatherRepo.enrich(w)
        out.addProperty("stale", res.stale)
        out.addProperty("source", res.source)
        out.add("location", jsonObjectOf("name" to location.name, "lat" to location.lat, "lon" to location.lon, "timezone" to location.timezone))
        out.addProperty("now", TimeUtil.iso(now))
        out.addProperty("error", res.error)
        return ok(out)
    }

    // ---------- рекомендации ----------
    if (m == "GET" && path == "/api/v1/advice") return ok(adviceJson(now))
    if (m == "POST" && path == "/api/v1/advice/complete") {
        val category = reqStr(body, "category", 2, 40, "Категория")
        val kind = when (category) {
            "frost", "shelter" -> "cover"
            "disease", "pest" -> "treatment"
            "feeding" -> "feeding"
            "pruning" -> "pruning"
            else -> bad("Эту рекомендацию нельзя отметить выполненной")
        }
        val title = reqStr(body, "title", 2, 200, "Заголовок")
        val zoneId = body.int("zone_id")
        val product = optStr(body, "product", 200) ?: ""
        val rawIds = body.arr("plant_ids")?.mapNotNull { if (it.isJsonPrimitive) it.asString else null }?.distinct() ?: emptyList()
        val ids = rawIds.filter { library.get(it) != null }
        if (rawIds.isNotEmpty() && ids.isEmpty()) bad("Растения не найдены в библиотеке")
        val targets: List<String?> = if (ids.isEmpty()) listOf(null) else ids
        val entries = JsonArray()
        synchronized(lock) {
            for (pid in targets) {
                val id = store.insertCare(kind, title, pid, zoneId, product, "Отмечено из рекомендации", TimeUtil.iso(now))
                store.getCare(id)?.let { entries.add(gson.toJsonTree(it)) }
            }
        }
        return created(jsonObjectOf("created" to targets.size, "entries" to entries))
    }

    // ---------- журнал ухода ----------
    if (m == "GET" && path == "/api/v1/care-log") {
        val limit = (query["limit"]?.toIntOrNull() ?: 50).coerceIn(1, 300)
        val items = store.listCare(limit).map { careJson(it) }
        return ok(jsonObjectOf("items" to gson.toJsonTree(items)))
    }
    if (m == "POST" && path == "/api/v1/care-log") {
        val kind = optStr(body, "kind", 32) ?: "other"
        if (kind !in setOf("watering", "treatment", "feeding", "pruning", "planting", "cover", "harvest", "other")) bad("kind: недопустимый тип работы")
        val title = reqStr(body, "title", 2, 200, "Заголовок")
        val plantId = optStr(body, "plant_id", 64)?.ifBlank { null }
        if (plantId != null && library.get(plantId) == null) bad("Растение не найдено в библиотеке")
        val zoneId = body.int("zone_id")
        if (zoneId != null && store.getZone(zoneId) == null) bad("Зона не найдена")
        val ts = optStr(body, "ts", 40)?.ifBlank { null }?.let { TimeUtil.parseInstant(it) ?: bad("Некорректная дата в поле ts") } ?: now
        val id = store.insertCare(kind, title, plantId, zoneId, optStr(body, "product", 200) ?: "", optStr(body, "note", 1000) ?: "", TimeUtil.iso(ts))
        return created(jsonObjectOf("entry" to gson.toJsonTree(store.getCare(id))))
    }
    Regex("^/api/v1/care-log/(\\d+)$").matchEntire(path)?.let { mt ->
        if (m == "DELETE") {
            val id = mt.groupValues[1].toInt()
            if (store.getCare(id) == null) return fail(404, "Запись журнала не найдена")
            store.deleteCare(id)
            return ok(jsonObjectOf("ok" to true))
        }
    }
    if (m == "GET" && path == "/api/v1/events") {
        val limit = (query["limit"]?.toIntOrNull() ?: 50).coerceIn(1, 300)
        return ok(jsonObjectOf("events" to gson.toJsonTree(store.listEvents(limit))))
    }

    // ---------- зоны ----------
    if (m == "GET" && path == "/api/v1/zones") {
        val cfg = store.getConfig()
        val tz = locationTz()
        val garden = store.listGarden()
        val arr = JsonArray()
        for (zone in store.listZones()) {
            val state = zoneState(zone, now, cfg, tz)
            val decision = Irrigation.decideZone(zone, state, null, now, tz, cfg)
            val item = gson.toJsonTree(zone).asJsonObject
            item.addProperty("device_name", state.device?.name)
            item.addProperty("device_online", state.online)
            item.addProperty("moisture", state.moisture)
            item.addProperty("moisture_age_min", state.moistureAgeMin)
            item.addProperty("plants_count", garden.count { it.zoneId == zone.id })
            item.add("active_event", state.activeEvent?.let { eventJson(it, zone.name, now) } ?: JsonNull.INSTANCE)
            item.add("decision", decisionJson(decision))
            arr.add(item)
        }
        return ok(jsonObjectOf("zones" to arr))
    }
    if (m == "POST" && path == "/api/v1/zones") {
        val zone = parseZoneForCreate(body, now)
        val id = synchronized(lock) { store.insertZone(zone) }
        return created(jsonObjectOf("zone" to gson.toJsonTree(store.getZone(id))))
    }
    Regex("^/api/v1/zones/(\\d+)$").matchEntire(path)?.let { mt ->
        val id = mt.groupValues[1].toInt()
        if (m == "PATCH") {
            val existing = store.getZone(id) ?: return fail(404, "Зона не найдена")
            val updated = applyZonePatch(existing, body)
            synchronized(lock) { store.updateZone(updated) }
            return ok(jsonObjectOf("zone" to gson.toJsonTree(store.getZone(id))))
        }
        if (m == "DELETE") {
            store.getZone(id) ?: return fail(404, "Зона не найдена")
            synchronized(lock) { store.deleteZone(id) }
            return ok(jsonObjectOf("ok" to true))
        }
    }

    // ---------- растения сада ----------
    if (m == "GET" && path == "/api/v1/garden") {
        val items = store.listGarden().map { gardenItemJson(it) }
        return ok(jsonObjectOf("items" to gson.toJsonTree(items)))
    }
    if (m == "POST" && path == "/api/v1/garden") {
        val plantId = reqStr(body, "plant_id", 1, 64, "Растение")
        if (library.get(plantId) == null) bad("Растение не найдено в библиотеке")
        val zoneId = body.int("zone_id")
        if (zoneId != null && store.getZone(zoneId) == null) return fail(404, "Зона не найдена")
        val plantedOn = optStr(body, "planted_on", 10)?.ifBlank { null }
        if (plantedOn != null) validateDate(plantedOn)
        val qty = (body.int("quantity") ?: 1).let { if (it < 1 || it > 9999) bad("Количество: от 1 до 9999") else it }
        val id = store.insertGarden(
            plantId, zoneId, optStr(body, "nickname", 80) ?: "", plantedOn, qty, optStr(body, "notes", 500) ?: "", TimeUtil.iso(now),
        )
        return created(jsonObjectOf("item" to gardenItemJson(store.getGarden(id)!!)))
    }
    Regex("^/api/v1/garden/(\\d+)$").matchEntire(path)?.let { mt ->
        val id = mt.groupValues[1].toInt()
        if (m == "PATCH") {
            val existing = store.getGarden(id) ?: return fail(404, "Растение в саду не найдено")
            var zoneId = existing.zoneId
            if (body.bool("clear_zone") == true) zoneId = null
            if (body.has("zone_id") && !body.get("zone_id").isJsonNull) {
                val z = body.int("zone_id") ?: bad("zone_id: некорректное значение")
                if (store.getZone(z) == null) return fail(404, "Зона не найдена")
                zoneId = z
            }
            val plantedOn = if (body.has("planted_on")) optStr(body, "planted_on", 10)?.ifBlank { null } else existing.plantedOn
            if (plantedOn != null) validateDate(plantedOn)
            val updated = existing.copy(
                zoneId = zoneId,
                nickname = optStr(body, "nickname", 80) ?: existing.nickname,
                plantedOn = plantedOn,
                quantity = body.int("quantity")?.also { if (it < 1 || it > 9999) bad("Количество: от 1 до 9999") } ?: existing.quantity,
                notes = optStr(body, "notes", 500) ?: existing.notes,
            )
            store.updateGarden(updated)
            return ok(jsonObjectOf("item" to gardenItemJson(store.getGarden(id)!!)))
        }
        if (m == "DELETE") {
            store.getGarden(id) ?: return fail(404, "Растение в саду не найдено")
            store.deleteGarden(id)
            return ok(jsonObjectOf("ok" to true))
        }
    }

    // ---------- устройства ----------
    if (m == "GET" && path == "/api/v1/devices") {
        val cfg = store.getConfig()
        val arr = JsonArray()
        for (d in store.listDevices()) arr.add(deviceDto(d, now, cfg))
        return ok(jsonObjectOf("devices" to arr, "server_time" to TimeUtil.iso(now), "online_timeout_sec" to cfg.onlineTimeoutSec))
    }
    if (m == "POST" && path == "/api/v1/devices") {
        val name = reqStr(body, "name", 1, 80, "Название")
        val kind = optStr(body, "kind", 16) ?: "esp32"
        if (kind !in setOf("esp32", "simulator")) bad("kind: допустимо esp32 или simulator")
        val token = Store.randomToken()
        val id = synchronized(lock) {
            val newId = store.insertDevice(name, kind, Store.sha256Hex(token), TimeUtil.iso(now))
            store.logEvent(TimeUtil.iso(now), "device", "Добавлен контроллер «$name» ($kind)", ref = newId.toString())
            newId
        }
        val dto = deviceDto(store.getDevice(id)!!, now, store.getConfig())
        return created(jsonObjectOf("device" to dto, "token" to token, "note" to "Сохраните токен: он показывается один раз и нужен для прошивки контроллера."))
    }
    Regex("^/api/v1/devices/(\\d+)/token$").matchEntire(path)?.let { mt ->
        if (m == "POST") {
            val id = mt.groupValues[1].toInt()
            store.getDevice(id) ?: return fail(404, "Контроллер не найден")
            val token = Store.randomToken()
            synchronized(lock) {
                store.updateDeviceToken(id, Store.sha256Hex(token))
                store.logEvent(TimeUtil.iso(now), "device", "Перевыпущен токен контроллера #$id", "warning", id.toString())
            }
            val dto = deviceDto(store.getDevice(id)!!, now, store.getConfig())
            return ok(jsonObjectOf("device" to dto, "token" to token, "note" to "Старый токен больше не действует. Обновите прошивку контроллера."))
        }
    }
    Regex("^/api/v1/devices/(\\d+)$").matchEntire(path)?.let { mt ->
        if (m == "DELETE") {
            val id = mt.groupValues[1].toInt()
            val d = store.getDevice(id) ?: return fail(404, "Контроллер не найден")
            synchronized(lock) {
                store.deleteDevice(id)
                store.logEvent(TimeUtil.iso(now), "device", "Удалён контроллер «${d.name}»", "warning", id.toString())
            }
            return ok(jsonObjectOf("ok" to true))
        }
    }

    // ---------- удалённое управление через MQTT-ретранслятор ----------
    if (path == "/api/v1/relay") {
        val relay = relayController()
        if (m == "GET") {
            try {
                relay.ensureRunning()
            } catch (e: Exception) {
                Log.w("SadokApi", "MQTT-ретранслятор: ${e.message}")
            }
            val cfg = RelaySettings.load(store)
            return ok(RelaySettings.maskedJson(cfg).apply { add("status", relay.statusJson()) })
        }
        if (m == "PUT") {
            val cur = RelaySettings.load(store)
            val cfg = RelaySettings.applyPatch(store, cur, body)
            synchronized(lock) { RelaySettings.save(store, cfg) }
            relay.applyConfig(cfg)
            return ok(RelaySettings.maskedJson(cfg).apply { add("status", relay.statusJson()) })
        }
    }

    // ---------- полив ----------
    if (m == "GET" && path == "/api/v1/watering/overview") return ok(overviewJson(now))
    if (m == "PUT" && path == "/api/v1/watering/config") {
        val cfg = applyConfigPatch(store.getConfig(), body)
        synchronized(lock) { store.setConfig(cfg) }
        return ok(jsonObjectOf("config" to gson.toJsonTree(cfg)))
    }
    if (m == "POST" && path == "/api/v1/watering/manual") {
        val zoneId = body.int("zone_id") ?: bad("zone_id: обязательное поле")
        val zone = store.getZone(zoneId) ?: return fail(404, "Зона не найдена")
        val duration = body.int("duration_sec") ?: bad("duration_sec: обязательное поле")
        if (duration < 5 || duration > 7200) bad("Длительность ручного полива — от 5 до 7200 с")
        val cmd = manualWater(zone, duration, now, store.getConfig())
        return ok(jsonObjectOf("command" to serializeCommand(cmd)))
    }
    if (m == "POST" && path == "/api/v1/watering/stop") {
        val zoneId = body.int("zone_id") ?: bad("zone_id: обязательное поле")
        val zone = store.getZone(zoneId) ?: return fail(404, "Зона не найдена")
        val cmd = stopZone(zone, now, store.getConfig())
        return ok(jsonObjectOf("command" to serializeCommand(cmd)))
    }
    if (m == "POST" && path == "/api/v1/watering/stop-all") {
        val cmds = stopAll(now)
        return ok(jsonObjectOf("commands" to gson.toJsonTree(cmds.map { serializeCommand(it) })))
    }
    if (m == "POST" && path == "/api/v1/watering/tick") return ok(tick(now))
    if (m == "GET" && path == "/api/v1/watering/events") {
        val limit = (query["limit"]?.toIntOrNull() ?: 50).coerceIn(1, 300)
        return ok(jsonObjectOf("events" to overviewEvents(limit, now)))
    }
    if (m == "GET" && path == "/api/v1/watering/commands") {
        val limit = (query["limit"]?.toIntOrNull() ?: 30).coerceIn(1, 200)
        return ok(jsonObjectOf("commands" to gson.toJsonTree(store.listCommandsLog(limit))))
    }

    // ---------- автообновления (GitHub Releases) ----------
    if (path.startsWith("/api/v1/update/")) {
        return when {
            m == "GET" && path == "/api/v1/update/status" -> ok(updateManager.currentStatusJson())
            m == "POST" && path == "/api/v1/update/check" -> ok(updateManager.checkForUpdate(force = body.bool("force") ?: true))
            m == "POST" && path == "/api/v1/update/download" -> ok(updateManager.downloadUpdate())
            m == "POST" && path == "/api/v1/update/install" -> ok(updateManager.installUpdate())
            else -> fail(404, "Метод API не найден: $m $path")
        }
    }

    // ---------- напоминания о делах в саду ----------
    if (m == "GET" && path == "/api/v1/reminders") {
        val date = (query["date"] ?: "").trim().ifBlank { null }
        if (date != null) {
            if (!Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(date)) bad("Дата должна быть в формате YYYY-MM-DD")
            try {
                LocalDate.parse(date)
            } catch (e: Exception) {
                bad("Некорректная дата")
            }
        }
        return ok(remindersJson(now, date))
    }
    if (m == "POST" && path == "/api/v1/reminders/complete") {
        val key = reqStr(body, "key", 1, 300, "Ключ напоминания")
        val res = completeReminder(key) ?: return fail(404, "Напоминание не найдено")
        return ok(res)
    }
    if (m == "PUT" && path == "/api/v1/reminders/settings") {
        val enabled = body.bool("enabled") ?: bad("Укажите enabled")
        store.setSetting("reminders_enabled", enabled.toString())
        reminderSettingsChanged(now)
        return ok(jsonObjectOf("enabled" to remindersEnabled(), "notifications_allowed" to notificationsAllowed()))
    }

    // ---------- отладочные напоминания (только debug-сборка) ----------
    if (m == "POST" && path == "/api/v1/reminders/_debug/seed") {
        if (!BuildConfig.DEBUG) return fail(404, "Метод API не найден: $m $path")
        val allowedKinds = setOf("watering", "treatment", "feeding", "pruning", "cover")
        val kind = (optStr(body, "kind", 30) ?: "watering").trim().lowercase()
        if (kind !in allowedKinds) bad("Неизвестный вид напоминания: $kind")
        val title = (optStr(body, "title", 200) ?: "").ifBlank {
            "Проверка напоминания (${ReminderRules.kindLabel(kind).lowercase()})"
        }
        val bodyText = (optStr(body, "body", 500) ?: "").ifBlank { "Тестовое напоминание из отладочной команды." }
        val notifyIn = (body.dbl("notify_in_sec") ?: 5.0).toLong().coerceIn(-86400L, 86400L)
        val deadlineIn = (body.dbl("deadline_in_sec") ?: 3665.0).toLong().coerceIn(-86400L, 86400L)
        val tz = store.getLocation()?.timezone ?: "Europe/Moscow"
        val notifyAt = now.plusSeconds(notifyIn)
        val deadlineAt = now.plusSeconds(maxOf(deadlineIn, notifyIn + 1))
        val target = "test"
        val key = "debug:$kind:$target:${deadlineAt.toString()}"
        val task = ReminderTask(
            key = key, kind = kind, rule = "debug", target = "debug:$target", plantIds = emptyList(), zoneId = null,
            title = title, body = bodyText, localDate = ReminderRules.localDate(now, tz),
            notifyAt = notifyAt, hourNotifyAt = ReminderRules.hourNotifyAt(notifyAt, deadlineAt), deadlineAt = deadlineAt,
        )
        store.upsertReminder(task, TimeUtil.iso(now))
        try {
            syncReminders(now, tz)
        } catch (e: Exception) {
            Log.w("SadokApi", "Отладочная синхронизация напоминаний: ${e.message}")
        }
        return ok(reminderJson(store.getReminder(key) ?: return fail(500, "Не удалось создать напоминание"), now))
    }
    if (m == "DELETE" && path == "/api/v1/reminders/_debug/clear") {
        if (!BuildConfig.DEBUG) return fail(404, "Метод API не найден: $m $path")
        val keys = store.listReminderKeysByPrefix("debug:")
        for (k in keys) ReminderNotifier.cancel(context, k)
        val removed = store.deleteRemindersByPrefix("debug:")
        return ok(jsonObjectOf("removed" to removed))
    }

    // ---------- агроном: офлайн-диагностика по фото и план ухода по погоде ----------
    if (path.startsWith("/api/v1/agro/")) {
        return try {
            routeAgro(m, path, query, body, now)
        } catch (e: ApiException) {
            throw e
        } catch (e: IllegalArgumentException) {
            bad(e.message ?: "Некорректные данные")
        }
    }

    // ---------- отладочный демо-режим (только debug-сборка) ----------
    if (m == "POST" && path == "/api/v1/dev/seed-demo") {
        val debuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!debuggable) return fail(404, "Недоступно")
        val summer = body.bool("summer") ?: false
        seedDemo(summer)
        return ok(jsonObjectOf("ok" to true, "summer" to summer, "token" to DEMO_TOKEN))
    }

    return fail(404, "Метод API не найден: $m $path")
}

private fun optId(body: JsonObject, key: String = "id"): Long? {
    val el = body.get(key) ?: return null
    if (el.isJsonNull || !el.isJsonPrimitive) return null
    val p = el.asJsonPrimitive
    return try {
        if (p.isNumber) p.asLong else p.asString.trim().toLongOrNull()
    } catch (e: Exception) {
        null
    }
}

// Маршруты /api/v1/agro/ *: вызываются из HttpServer вне общей блокировки движка.
private fun Engine.routeAgro(m: String, path: String, query: Map<String, String>, body: JsonObject, now: Instant): ApiResult {
    if (m == "GET" && path == "/api/v1/agro/info") return ok(agroInfoJson())

    if (m == "POST" && path == "/api/v1/agro/diagnose") {
        val image = body.str("image") ?: bad("Прикрепите фото растения")
        val thumb = optStr(body, "thumb", AgroApi.MAX_THUMB_CHARS) ?: ""
        val mode = AgroMode.parse(optStr(body, "mode", 16))
        return created(agroDiagnose(image, thumb, mode, now))
    }

    // ---- агроном по культуре из библиотеки (все культуры, подобранные по признакам) ----
    if (m == "GET" && path == "/api/v1/agro/crops") return ok(agroCropsList())
    if (m == "GET" && path == "/api/v1/agro/crop-groups") return ok(agroCropGroups())
    if (m == "GET" && path.startsWith("/api/v1/agro/crop/")) {
        val id = path.removePrefix("/api/v1/agro/crop/").trim('/')
        if (id == "result" || id.isEmpty()) return fail(404, "Культура не найдена")
        val crop = agroCropDetail(id) ?: return fail(404, "Культура не найдена в знаниях агронома")
        return ok(crop)
    }
    if (m == "POST" && path == "/api/v1/agro/crop/result") {
        val plantId = reqStr(body, "plant_id", 1, 60, "Культура")
        val kind = reqStr(body, "kind", 1, 20, "Тип")
        if (kind !in setOf("healthy", "disease", "pest")) bad("kind: выберите болезнь, вредителя или «здорово»")
        val issueName = optStr(body, "name", 160)?.trim()?.takeIf { it.isNotEmpty() }
        if (kind != "healthy" && issueName == null) bad("name: выберите болезнь или вредителя из списка культуры")
        val mode = AgroMode.parse(optStr(body, "mode", 16))
        return created(agroCropResult(plantId, kind, issueName, mode, now))
    }

    if (m == "GET" && path == "/api/v1/agro/history") {
        val limit = (query["limit"]?.toIntOrNull() ?: 20).coerceIn(1, 50)
        return ok(agroHistoryList(limit))
    }
    if (m == "DELETE" && path == "/api/v1/agro/history") {
        return ok(jsonObjectOf("ok" to true, "deleted" to agroHistoryClear()))
    }
    if (path.startsWith("/api/v1/agro/history/")) {
        val raw = path.removePrefix("/api/v1/agro/history/").trim('/')
        val id = raw.toLongOrNull() ?: return fail(404, "Запись журнала не найдена")
        if (m == "GET") {
            val rec = agroHistoryGet(id) ?: return fail(404, "Запись журнала не найдена")
            return ok(rec)
        }
        if (m == "DELETE") {
            return if (agroHistoryDelete(id)) ok(jsonObjectOf("ok" to true, "id" to id))
            else fail(404, "Запись журнала не найдена")
        }
    }

    if (m == "POST" && path == "/api/v1/agro/plan") {
        val label = reqStr(body, "label", 1, 120, "Класс растения")
        val mode = AgroMode.parse(optStr(body, "mode", 16))
        val id = optId(body)
        if (id != null && id <= 0) bad("id: некорректное значение")
        return ok(agroPlanRefresh(id, label, mode, now))
    }

    return fail(404, "Метод API не найден: $m $path")
}

private fun validateDate(value: String) {
    try {
        LocalDate.parse(value)
    } catch (e: Exception) {
        bad("Дата должна быть в формате ГГГГ-ММ-ДД")
    }
}

private fun Engine.parseZoneForCreate(body: JsonObject, now: Instant): Zone {
    val name = reqStr(body, "name", 1, 80, "Название")
    val deviceId = body.int("device_id")
    if (deviceId != null && store.getDevice(deviceId) == null) bad("Указанный контроллер не найден")
    val relay = (body.int("relay_channel") ?: 1).also { if (it !in 1..16) bad("Канал реле: от 1 до 16") }
    val sensor = (body.int("sensor_channel") ?: 1).also { if (it !in 1..16) bad("Канал датчика: от 1 до 16") }
    val mmin = optNum(body, "moisture_min", 5.0, 80.0, "Порог полива") ?: 30.0
    val mtarget = optNum(body, "moisture_target", 10.0, 95.0, "Целевая влажность") ?: 45.0
    if (mtarget < mmin) bad("Целевая влажность должна быть не меньше минимальной")
    val pulse = (body.int("pulse_sec") ?: 90).also { if (it !in 10..1800) bad("Пульс полива: от 10 до 1800 с") }
    val daily = (body.int("max_daily_sec") ?: 600).also { if (it !in 30..14400) bad("Суточный лимит: от 30 до 14400 с") }
    fun hh(key: String, def: String, label: String): String =
        body.str(key)?.let { checkHhMm(it, label) } ?: def
    return Zone(
        name = name, deviceId = deviceId, relayChannel = relay, sensorChannel = sensor,
        moistureMin = mmin, moistureTarget = mtarget, pulseSec = pulse, maxDailySec = daily,
        window1Start = hh("window1_start", "06:00", "Окно 1"), window1End = hh("window1_end", "09:00", "Окно 1"),
        window2Start = hh("window2_start", "18:00", "Окно 2"), window2End = hh("window2_end", "21:00", "Окно 2"),
        autoEnabled = body.bool("auto_enabled") ?: true, cropNote = optStr(body, "crop_note", 300) ?: "",
        sortOrder = body.int("sort_order") ?: 0, createdAt = TimeUtil.iso(now),
    )
}

private fun Engine.applyZonePatch(existing: Zone, body: JsonObject): Zone {
    var z = existing
    if (body.has("clear_device") && body.bool("clear_device") == true) z = z.copy(deviceId = null)
    if (body.has("device_id") && !body.get("device_id").isJsonNull) {
        val dev = body.int("device_id") ?: bad("device_id: некорректное значение")
        if (store.getDevice(dev) == null) bad("Указанный контроллер не найден")
        z = z.copy(deviceId = dev)
    }
    if (body.has("name") && !body.get("name").isJsonNull) z = z.copy(name = reqStr(body, "name", 1, 80, "Название"))
    if (body.has("relay_channel") && !body.get("relay_channel").isJsonNull) {
        val v = body.int("relay_channel") ?: bad("relay_channel: некорректное значение")
        if (v !in 1..16) bad("Канал реле: от 1 до 16")
        z = z.copy(relayChannel = v)
    }
    if (body.has("sensor_channel") && !body.get("sensor_channel").isJsonNull) {
        val v = body.int("sensor_channel") ?: bad("sensor_channel: некорректное значение")
        if (v !in 1..16) bad("Канал датчика: от 1 до 16")
        z = z.copy(sensorChannel = v)
    }
    optNum(body, "moisture_min", 5.0, 80.0, "Порог полива")?.let { z = z.copy(moistureMin = it) }
    optNum(body, "moisture_target", 10.0, 95.0, "Целевая влажность")?.let { z = z.copy(moistureTarget = it) }
    optNum(body, "pulse_sec", 10.0, 1800.0, "Пульс полива")?.let { z = z.copy(pulseSec = it.toInt()) }
    optNum(body, "max_daily_sec", 30.0, 14400.0, "Суточный лимит")?.let { z = z.copy(maxDailySec = it.toInt()) }
    if (body.has("window1_start") && !body.get("window1_start").isJsonNull) z = z.copy(window1Start = checkHhMm(body.str("window1_start") ?: "", "Окно 1"))
    if (body.has("window1_end") && !body.get("window1_end").isJsonNull) z = z.copy(window1End = checkHhMm(body.str("window1_end") ?: "", "Окно 1"))
    if (body.has("window2_start") && !body.get("window2_start").isJsonNull) z = z.copy(window2Start = checkHhMm(body.str("window2_start") ?: "", "Окно 2"))
    if (body.has("window2_end") && !body.get("window2_end").isJsonNull) z = z.copy(window2End = checkHhMm(body.str("window2_end") ?: "", "Окно 2"))
    if (body.has("auto_enabled") && !body.get("auto_enabled").isJsonNull) z = z.copy(autoEnabled = body.bool("auto_enabled") ?: true)
    if (body.has("crop_note") && !body.get("crop_note").isJsonNull) z = z.copy(cropNote = optStr(body, "crop_note", 300) ?: "")
    if (body.has("sort_order") && !body.get("sort_order").isJsonNull) z = z.copy(sortOrder = body.int("sort_order") ?: 0)
    if (z.moistureTarget < z.moistureMin) bad("Целевая влажность должна быть не меньше минимальной")
    return z
}

private fun Engine.applyConfigPatch(cur: WateringConfig, body: JsonObject): WateringConfig {
    var c = cur
    if (body.has("enabled") && !body.get("enabled").isJsonNull) c = c.copy(enabled = body.bool("enabled") ?: true)
    optNum(body, "min_interval_min", 0.0, 1440.0)?.let { c = c.copy(minIntervalMin = it.toInt()) }
    optNum(body, "settle_min", 0.0, 240.0)?.let { c = c.copy(settleMin = it.toInt()) }
    optNum(body, "sensor_max_age_min", 1.0, 720.0)?.let { c = c.copy(sensorMaxAgeMin = it.toInt()) }
    optNum(body, "rain_lookahead_hours", 1.0, 48.0)?.let { c = c.copy(rainLookaheadHours = it.toInt()) }
    optNum(body, "rain_mm_threshold", 0.0, 100.0)?.let { c = c.copy(rainMmThreshold = it) }
    optNum(body, "rain_prob_threshold", 0.0, 100.0)?.let { c = c.copy(rainProbThreshold = it.toInt()) }
    optNum(body, "command_ttl_sec", 15.0, 600.0)?.let { c = c.copy(commandTtlSec = it.toInt()) }
    optNum(body, "online_timeout_sec", 30.0, 3600.0)?.let { c = c.copy(onlineTimeoutSec = it.toInt()) }
    optNum(body, "max_manual_sec", 5.0, 3600.0)?.let { c = c.copy(maxManualSec = it.toInt()) }
    optNum(body, "device_max_sec", 5.0, 7200.0)?.let { c = c.copy(deviceMaxSec = it.toInt()) }
    optNum(body, "keep_readings_days", 1.0, 365.0)?.let { c = c.copy(keepReadingsDays = it.toInt()) }
    return c
}
