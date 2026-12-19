package ru.sadok.app

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/** Летний момент для тестов: 15 июня 2026, 06:30 МСК (утреннее окно полива). */
val TEST_SUMMER_NOW: Instant = Instant.parse("2026-06-15T03:30:00Z")

fun JsonObject.temp(v: Double): JsonObject = apply { addProperty("temperature_2m", v) }
fun JsonObject.wind(v: Double): JsonObject = apply { addProperty("wind_speed", v) }
fun JsonObject.humidity(v: Double): JsonObject = apply { addProperty("humidity", v) }
fun JsonObject.rain(mm: Double, prob: Double = 80.0): JsonObject = apply {
    addProperty("precip", mm)
    addProperty("precip_prob", prob)
}

/**
 * Синтетический нормализованный прогноз (порт tests/helpers.make_weather).
 * Ключ overrides — смещение в часах от текущего часового слота (0 = текущий час, 12 = +12 часов).
 */
fun testWeather(
    nowUtc: Instant = TEST_SUMMER_NOW,
    tmin: Double = 15.0,
    tmax: Double = 26.0,
    humidity: Double = 65.0,
    wind: Double = 2.0,
    hours: Int = 168,
    tzName: String = "Europe/Moscow",
    overrides: Map<Int, JsonObject.() -> Unit> = emptyMap(),
): JsonObject {
    val tz = ZoneId.of(tzName)
    val baseLocal = nowUtc.atZone(tz)
    val baseBucket = baseLocal.truncatedTo(java.time.temporal.ChronoUnit.HOURS)
    val start = baseBucket.minusHours(2)
    val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm")
    val hourly = JsonArray()
    val buckets = ArrayList<Pair<java.time.ZonedDateTime, JsonObject>>()
    for (i in 0 until hours + 2) {
        val t = start.plusHours(i.toLong())
        val offset = i - 2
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
        overrides[offset]?.let { action -> action(item) }
        hourly.add(item)
        buckets.add(t to item)
    }
    val nowBucket = buckets[2].second
    val current = JsonObject()
    current.addProperty("time", nowBucket.str("time"))
    current.addProperty("temperature", nowBucket.dbl("temperature_2m"))
    current.addProperty("feels_like", nowBucket.dbl("temperature_2m"))
    current.addProperty("humidity", nowBucket.dbl("humidity"))
    current.addProperty("precipitation", nowBucket.dblOr("precip", 0.0))
    current.addProperty("weather_code", nowBucket.int("weather_code"))
    current.addProperty("wind_speed", nowBucket.dblOr("wind_speed", 0.0))
    current.addProperty("cloud_cover", nowBucket.dblOr("cloud_cover", 0.0))
    current.addProperty("is_day", nowBucket.int("is_day"))

    val byDate = HashMap<String, MutableList<JsonObject>>()
    for ((t, item) in buckets) {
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
        "timezone" to tzName, "utc_offset_seconds" to 10800,
        "current" to current, "hourly" to hourly, "daily" to daily,
    )
}

private fun r1(v: Double): Double = (v * 10.0).roundToInt() / 10.0
private fun r2(v: Double): Double = (v * 100.0).roundToInt() / 100.0

/** Набор переопределений погоды для диапазона часов. */
fun hours(range: IntRange, action: com.google.gson.JsonObject.() -> Unit): Map<Int, com.google.gson.JsonObject.() -> Unit> =
    range.associateWith { action }

/** Одно переопределение погоды для часа. */
fun one(offset: Int, action: com.google.gson.JsonObject.() -> Unit): Map<Int, com.google.gson.JsonObject.() -> Unit> =
    mapOf(offset to action)
