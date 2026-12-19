package ru.sadok.app

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/** Токен демо-контроллера (используется только отладочным seed-эндпоинтом и QA-скриптами). */
const val DEMO_TOKEN = "sdk_demo_local_token_for_qa_0001"

/** Летний демо-момент: 15 июня 2026, 06:30 МСК. */
val SUMMER_NOW: Instant = Instant.parse("2026-06-15T03:30:00Z")

private data class ZoneSpec(
    val name: String, val relay: Int, val sensor: Int, val min: Double, val target: Double,
    val pulse: Int, val daily: Int, val note: String, val moisture: Double,
)

private data class DemoPlant(val plantId: String, val zoneIdx: Int, val nick: String, val plantedOn: String, val qty: Int, val notes: String)

private val DEMO_ZONES = listOf(
    ZoneSpec("Теплица", 1, 1, 35.0, 60.0, 60, 360, "томаты, огурцы, перец", 22.0),
    ZoneSpec("Ягодник", 2, 2, 30.0, 45.0, 90, 540, "земляника, смородина, малина", 34.0),
    ZoneSpec("Клумба у дома", 3, 3, 28.0, 42.0, 90, 600, "розы, гортензии, многолетники", 25.0),
    ZoneSpec("Плодовый сад", 4, 4, 30.0, 45.0, 120, 720, "яблоня, груша", 41.0),
)

private val DEMO_PLANTS = listOf(
    DemoPlant("apple", 3, "Антоновка", "2021-04-25", 2, "У забора, две яблони"),
    DemoPlant("pear", 3, "Чижовская", "2022-04-30", 1, ""),
    DemoPlant("tomato", 0, "Черри и сливка", "2026-05-18", 8, "Индетерминантные, подвязаны"),
    DemoPlant("cucumber", 0, "Зозуля", "2026-05-20", 6, ""),
    DemoPlant("pepper", 0, "Калифорнийское чудо", "2026-05-22", 5, ""),
    DemoPlant("strawberry", 1, "Альбион", "2025-08-15", 24, "Ремонтантная грядка"),
    DemoPlant("blackcurrant", 1, "Дачница", "2022-09-10", 3, ""),
    DemoPlant("raspberry", 1, "Гусар", "2023-04-15", 5, ""),
    DemoPlant("rose", 2, "Чайно-гибридные", "2023-05-01", 4, "Укрывные"),
    DemoPlant("hydrangea", 2, "Метельчатая Грандифлора", "2022-09-01", 2, ""),
    DemoPlant("peony", 2, "Ито-гибриды", "2021-08-20", 3, ""),
    DemoPlant("phlox", 2, "Метельчатые", "2023-05-10", 5, ""),
    DemoPlant("lavender", 2, "Узколистная", "2024-05-05", 3, "Сухое солнечное место"),
    DemoPlant("hosta", 2, "Голубая", "2023-08-12", 6, "Тенистая часть клумбы"),
    DemoPlant("petunia", 2, "Ампельная", "2026-05-25", 10, "В кашпо"),
)

private fun r1(v: Double): Double = (v * 10.0).roundToInt() / 10.0

/** Наполняет БД демонстрационным садом (аналог scripts/seed_demo.py). Только для отладки/демо. */
fun Engine.seedDemo(summer: Boolean) = synchronized(lock) {
    val d = store.db
    for (t in listOf("readings", "commands", "watering_events", "care_log", "events", "zones", "garden_plants", "devices", "weather_cache", "settings")) {
        d.execSQL("DELETE FROM $t")
    }
    clock = if (summer) ({ SUMMER_NOW }) else ({ Instant.now() })
    val now = now()
    val nowIso = TimeUtil.iso(now)
    val twentyDaysAgo = TimeUtil.iso(now.minusSeconds(20 * 86400L))
    val location = Location("Москва (демо-сад)", 55.7558, 37.6173, "Europe/Moscow")
    store.setLocation(location)
    store.setConfig(WateringConfig())

    val deviceId = store.insertDevice("ESP32 в беседке", "esp32", Store.sha256Hex(DEMO_TOKEN), twentyDaysAgo)
    val state = jsonObjectOf(
        "relays" to jsonObjectOf("1" to "off", "2" to "off", "3" to "off", "4" to "off"),
        "rssi" to -54, "seq" to 142, "uptime_sec" to 98640, "faults" to JsonArray(), "updated_at" to nowIso,
    )
    store.updateDeviceTelemetry(deviceId, nowIso, null, "sadik-simulator/1.0", state.toString())

    val zoneIds = ArrayList<Int>()
    for ((order, zs) in DEMO_ZONES.withIndex()) {
        val zid = store.insertZone(
            Zone(
                name = zs.name, deviceId = deviceId, relayChannel = zs.relay, sensorChannel = zs.sensor,
                moistureMin = zs.min, moistureTarget = zs.target, pulseSec = zs.pulse, maxDailySec = zs.daily,
                cropNote = zs.note, sortOrder = order, createdAt = twentyDaysAgo,
            )
        )
        zoneIds.add(zid)
        for (k in 8 downTo 1) {
            val ts = now.minusSeconds(k * 300L)
            val value = r1(zs.moisture + k * 0.3 + (order - 1.5) * 0.1)
            store.insertReading(deviceId, zs.sensor, "soil_moisture", max(5.0, min(95.0, value)), TimeUtil.iso(ts))
        }
    }
    val fifteenDaysAgo = TimeUtil.iso(now.minusSeconds(15 * 86400L))
    for (p in DEMO_PLANTS) {
        if (library.get(p.plantId) == null) continue
        store.insertGarden(p.plantId, zoneIds[p.zoneIdx], p.nick, p.plantedOn, p.qty, p.notes, fifteenDaysAgo)
    }
    val logs = listOf(
        Triple("feeding", "Подкормка томатов комплексным удобрением", Triple("tomato", "Растворин", "по инструкции, 3 дня назад")) to (3 to zoneIds[0]),
        Triple("treatment", "Профилактическая обработка роз от чёрной пятнистости", Triple("rose", "Фитоспорин-М", "2 дня назад, вечером")) to (2 to zoneIds[2]),
        Triple("pruning", "Обрезка сирени после цветения", Triple("lilac", "", "")) to (12 to null),
        Triple("watering", "Полив ягодника вручную", Triple("strawberry", "", "10 л/м²")) to (5 to zoneIds[1]),
    )
    for ((info, whenInfo) in logs) {
        store.insertCare(
            info.first, info.second, info.third.first, whenInfo.second, info.third.second, info.third.third,
            TimeUtil.iso(now.minusSeconds(whenInfo.first * 86400L)),
        )
    }
    store.logEvent(twentyDaysAgo, "system", "Демо-данные загружены (seedDemo)")
    if (summer) {
        val payload = demoSummerWeather(now)
        store.writeWeatherCache(
            weatherRepo.cacheKey(location), gson.toJson(location),
            TimeUtil.iso(now.minusSeconds(8 * 60L)), TimeUtil.iso(now.plusSeconds(20 * 3600L)), payload.toString(),
        )
    }
}

/** Синтетический тёплый летний прогноз (аналог tests/helpers.make_weather). */
fun demoSummerWeather(nowUtc: Instant): JsonObject {
    val tz = ZoneId.of("Europe/Moscow")
    val baseLocal = nowUtc.atZone(tz)
    val baseBucket = baseLocal.truncatedTo(java.time.temporal.ChronoUnit.HOURS)
    val start = baseBucket.minusHours(2)
    val tmin = 16.0
    val tmax = 28.0
    val humidity = 62.0
    val wind = 2.0
    val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm")
    val hourly = JsonArray()
    val bucketList = ArrayList<Pair<ZonedDateTime, JsonObject>>()
    for (i in 0 until 170) {
        val t = start.plusHours(i.toLong())
        val hh = t.hour
        var curve = if (hh in 7..23) sin(PI * (hh - 7) / 16.0) else 0.0
        curve = max(0.0, curve)
        val temp = r1(tmin + (tmax - tmin) * curve)
        val hum = min(100.0, humidity + if (curve == 0.0) 15.0 else 0.0)
        val item = JsonObject()
        item.addProperty("time", fmt.format(t))
        item.addProperty("temperature_2m", temp)
        item.addProperty("humidity", hum)
        item.addProperty("precip_prob", 5.0)
        item.addProperty("precip", 0.0)
        item.addProperty("wind_speed", wind)
        item.addProperty("cloud_cover", 30.0)
        item.addProperty("weather_code", if (curve > 0.5) 1 else 2)
        item.addProperty("is_day", if (hh in 5..20) 1 else 0)
        item.addProperty("et0", r2(0.25 * curve))
        hourly.add(item)
        bucketList.add(t to item)
    }
    val nowBucket = bucketList[2].second
    val current = JsonObject()
    current.addProperty("time", nowBucket.str("time"))
    current.addProperty("temperature", nowBucket.dbl("temperature_2m"))
    current.addProperty("feels_like", nowBucket.dbl("temperature_2m"))
    current.addProperty("humidity", nowBucket.dbl("humidity"))
    current.addProperty("precipitation", 0.0)
    current.addProperty("weather_code", nowBucket.int("weather_code"))
    current.addProperty("wind_speed", wind)
    current.addProperty("cloud_cover", 30.0)
    current.addProperty("is_day", nowBucket.int("is_day"))

    val byDate = HashMap<String, MutableList<JsonObject>>()
    for ((t, item) in bucketList) {
        val d = fmt.format(t).substring(0, 10)
        byDate.getOrPut(d) { ArrayList() }.add(item)
    }
    val dayFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd")
    val daily = JsonArray()
    for (k in 0..6) {
        val d = dayFmt.format(baseLocal.toLocalDate().plusDays(k.toLong()))
        val items = byDate[d] ?: emptyList()
        val temps = items.mapNotNull { it.dbl("temperature_2m") }.ifEmpty { listOf(tmin, tmax) }
        val item = JsonObject()
        item.addProperty("date", d)
        item.addProperty("temp_max", temps.maxOrNull() ?: tmax)
        item.addProperty("temp_min", temps.minOrNull() ?: tmin)
        item.addProperty("precip_sum", r1(items.sumOf { it.dblOr("precip", 0.0) }))
        item.addProperty("precip_prob_max", items.maxOfOrNull { it.dblOr("precip_prob", 0.0) } ?: 0.0)
        item.addProperty("wind_max", items.maxOfOrNull { it.dblOr("wind_speed", 0.0) } ?: wind)
        item.addProperty("sunrise", "${d}T04:40")
        item.addProperty("sunset", "${d}T21:10")
        item.addProperty("weather_code", 1)
        item.addProperty("uv_index_max", 5.0)
        daily.add(item)
    }
    return jsonObjectOf(
        "timezone" to "Europe/Moscow", "utc_offset_seconds" to 10800,
        "current" to current, "hourly" to hourly, "daily" to daily,
    )
}

private fun r2(v: Double): Double = (v * 100.0).roundToInt() / 100.0
