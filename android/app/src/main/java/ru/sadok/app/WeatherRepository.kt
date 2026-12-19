package ru.sadok.app

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.time.Instant
import java.util.Locale
import java.util.concurrent.TimeUnit

/** Погода и геокодинг: Open-Meteo (без API-ключа), нормализация и кеш в SQLite. */
class WeatherRepository(private val store: Store, private val gson: Gson) {

    data class WeatherResult(
        val weather: JsonObject?,
        val error: String?,
        val stale: Boolean,
        val source: String, // "cache" | "network" | "none"
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .callTimeout(9, TimeUnit.SECONDS)
        .build()

    fun cacheKey(location: Location): String =
        String.format(Locale.US, "%.4f,%.4f", location.lat, location.lon)

    fun fetchForecast(location: Location): JsonObject {
        val url = "https://api.open-meteo.com/v1/forecast".toHttpUrl().newBuilder()
            .addQueryParameter("latitude", location.lat.toString())
            .addQueryParameter("longitude", location.lon.toString())
            .addQueryParameter("current", "temperature_2m,relative_humidity_2m,apparent_temperature,precipitation,weather_code,wind_speed_10m,cloud_cover,is_day")
            .addQueryParameter("hourly", "temperature_2m,relative_humidity_2m,precipitation_probability,precipitation,wind_speed_10m,cloud_cover,weather_code,is_day,et0_fao_evapotranspiration")
            .addQueryParameter("daily", "weather_code,temperature_2m_max,temperature_2m_min,precipitation_sum,precipitation_probability_max,wind_speed_10m_max,sunrise,sunset,uv_index_max")
            .addQueryParameter("timezone", "auto")
            .addQueryParameter("forecast_days", "7")
            .addQueryParameter("wind_speed_unit", "ms")
            .build()
        val request = Request.Builder().url(url).header("User-Agent", "SadokAndroid/1.0").build()
        client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) throw RuntimeException("Open-Meteo ответил HTTP ${resp.code}")
            val body = resp.body?.string() ?: throw RuntimeException("Пустой ответ Open-Meteo")
            val data = JsonParser.parseString(body)
            if (!data.isJsonObject) throw RuntimeException("Неожиданный формат ответа Open-Meteo")
            val obj = data.asJsonObject
            if (!obj.has("hourly") || !obj.has("current")) throw RuntimeException("Неожиданный формат ответа Open-Meteo")
            return obj
        }
    }

    fun geocode(query: String): List<JsonObject> {
        val q = query.trim()
        if (q.length < 2) return emptyList()
        val url = "https://geocoding-api.open-meteo.com/v1/search".toHttpUrl().newBuilder()
            .addQueryParameter("name", q)
            .addQueryParameter("count", "5")
            .addQueryParameter("language", "ru")
            .addQueryParameter("format", "json")
            .build()
        val request = Request.Builder().url(url).header("User-Agent", "SadokAndroid/1.0").build()
        val results = ArrayList<JsonObject>()
        client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) throw RuntimeException("Не удалось выполнить поиск места: HTTP ${resp.code}")
            val data = JsonParser.parseString(resp.body?.string() ?: "{}")
            val arr = data.asJsonObject.arr("results") ?: return emptyList()
            for (el in arr) {
                if (!el.isJsonObject) continue
                val o = el.asJsonObject
                val name = o.str("name") ?: ""
                val admin1 = o.str("admin1") ?: ""
                val country = o.str("country") ?: ""
                val label = listOf(name, admin1, country).filter { it.isNotBlank() }.joinToString(", ")
                results.add(
                    jsonObjectOf(
                        "name" to name, "country" to country, "admin1" to admin1,
                        "lat" to o.dbl("latitude"), "lon" to o.dbl("longitude"),
                        "timezone" to (o.str("timezone") ?: "Europe/Moscow"),
                        "population" to o.dbl("population"), "label" to label,
                    )
                )
            }
        }
        return results
    }

    private fun num(seq: JsonArray?, i: Int, default: Double? = null): Double? {
        if (seq == null || i >= seq.size()) return default
        val el: JsonElement = seq.get(i)
        if (el.isJsonNull || !el.isJsonPrimitive) return default
        return try {
            el.asDouble
        } catch (e: Exception) {
            default
        }
    }

    private fun rawEl(seq: JsonArray?, i: Int): JsonElement? {
        if (seq == null || i >= seq.size()) return null
        val el = seq.get(i)
        return if (el.isJsonNull) null else el
    }

    private fun addNum(target: JsonObject, key: String, value: Double?) {
        if (value == null) target.add(key, JsonNull.INSTANCE) else target.addProperty(key, value)
    }

    /** Приводит сырой ответ Open-Meteo к компактному предсказуемому виду (как в Python-версии). */
    fun normalize(raw: JsonObject): JsonObject {
        val curRaw = raw.obj("current") ?: JsonObject()
        val hourlyRaw = raw.obj("hourly") ?: JsonObject()
        val dailyRaw = raw.obj("daily") ?: JsonObject()

        val hourly = JsonArray()
        val hTimes = hourlyRaw.arr("time") ?: JsonArray()
        for (i in 0 until hTimes.size()) {
            val t = hTimes.get(i)
            if (t.isJsonNull) continue
            val item = JsonObject()
            item.addProperty("time", t.asString)
            addNum(item, "temperature_2m", num(hourlyRaw.arr("temperature_2m"), i))
            addNum(item, "humidity", num(hourlyRaw.arr("relative_humidity_2m"), i))
            addNum(item, "precip_prob", num(hourlyRaw.arr("precipitation_probability"), i, 0.0))
            addNum(item, "precip", num(hourlyRaw.arr("precipitation"), i, 0.0))
            addNum(item, "wind_speed", num(hourlyRaw.arr("wind_speed_10m"), i, 0.0))
            addNum(item, "cloud_cover", num(hourlyRaw.arr("cloud_cover"), i, 0.0))
            rawEl(hourlyRaw.arr("weather_code"), i)?.let { item.add("weather_code", it) } ?: item.add("weather_code", JsonNull.INSTANCE)
            rawEl(hourlyRaw.arr("is_day"), i)?.let { item.add("is_day", it) } ?: item.add("is_day", JsonNull.INSTANCE)
            addNum(item, "et0", num(hourlyRaw.arr("et0_fao_evapotranspiration"), i, 0.0))
            hourly.add(item)
        }

        val daily = JsonArray()
        val dTimes = dailyRaw.arr("time") ?: JsonArray()
        for (i in 0 until dTimes.size()) {
            val t = dTimes.get(i)
            if (t.isJsonNull) continue
            val item = JsonObject()
            item.addProperty("date", t.asString)
            addNum(item, "temp_max", num(dailyRaw.arr("temperature_2m_max"), i))
            addNum(item, "temp_min", num(dailyRaw.arr("temperature_2m_min"), i))
            addNum(item, "precip_sum", num(dailyRaw.arr("precipitation_sum"), i, 0.0))
            addNum(item, "precip_prob_max", num(dailyRaw.arr("precipitation_probability_max"), i, 0.0))
            addNum(item, "wind_max", num(dailyRaw.arr("wind_speed_10m_max"), i, 0.0))
            rawEl(dailyRaw.arr("sunrise"), i)?.let { item.add("sunrise", it) } ?: item.add("sunrise", JsonNull.INSTANCE)
            rawEl(dailyRaw.arr("sunset"), i)?.let { item.add("sunset", it) } ?: item.add("sunset", JsonNull.INSTANCE)
            rawEl(dailyRaw.arr("weather_code"), i)?.let { item.add("weather_code", it) } ?: item.add("weather_code", JsonNull.INSTANCE)
            addNum(item, "uv_index_max", num(dailyRaw.arr("uv_index_max"), i))
            daily.add(item)
        }

        val current = JsonObject()
        curRaw.get("time")?.let { if (!it.isJsonNull) current.add("time", it) else current.add("time", JsonNull.INSTANCE) } ?: current.add("time", JsonNull.INSTANCE)
        addNum(current, "temperature", num(JsonArray().apply { curRaw.get("temperature_2m")?.let { add(it) } }, 0))
        addNum(current, "feels_like", num(JsonArray().apply { curRaw.get("apparent_temperature")?.let { add(it) } }, 0))
        addNum(current, "humidity", num(JsonArray().apply { curRaw.get("relative_humidity_2m")?.let { add(it) } }, 0))
        addNum(current, "precipitation", num(JsonArray().apply { curRaw.get("precipitation")?.let { add(it) } }, 0, 0.0))
        curRaw.get("weather_code")?.let { current.add("weather_code", it) } ?: current.add("weather_code", JsonNull.INSTANCE)
        addNum(current, "wind_speed", num(JsonArray().apply { curRaw.get("wind_speed_10m")?.let { add(it) } }, 0, 0.0))
        addNum(current, "cloud_cover", num(JsonArray().apply { curRaw.get("cloud_cover")?.let { add(it) } }, 0, 0.0))
        curRaw.get("is_day")?.let { current.add("is_day", it) } ?: current.add("is_day", JsonNull.INSTANCE)

        val result = JsonObject()
        raw.get("timezone")?.let { result.add("timezone", it) } ?: result.add("timezone", JsonNull.INSTANCE)
        raw.get("utc_offset_seconds")?.let { result.add("utc_offset_seconds", it) } ?: result.add("utc_offset_seconds", JsonNull.INSTANCE)
        result.add("current", current)
        result.add("hourly", hourly)
        result.add("daily", daily)
        return result
    }

    /** Копия прогноза с текстовыми описаниями погодных кодов (для интерфейса). */
    fun enrich(weather: JsonObject): JsonObject {
        val result = weather.deepCopy()
        val cur = result.obj("current")
        if (cur != null) {
            val (text, emoji) = PlantLibrary.weatherCodeInfo(cur.int("weather_code"))
            cur.addProperty("description", text)
            cur.addProperty("emoji", emoji)
        }
        val daily = result.arr("daily")
        if (daily != null) {
            for (el in daily) {
                if (!el.isJsonObject) continue
                val o = el.asJsonObject
                val (text, emoji) = PlantLibrary.weatherCodeInfo(o.int("weather_code"))
                o.addProperty("description", text)
                o.addProperty("emoji", emoji)
            }
        }
        return result
    }

    /**
     * Возвращает прогноз с учётом кеша. При недоступности сети отдаёт устаревший кеш (stale=true).
     * Внимание: при протухшем кеше выполняет сетевой запрос — вызывать из фонового потока.
     */
    fun getWeather(location: Location, now: Instant, ttlSec: Int, force: Boolean = false): WeatherResult {
        val key = cacheKey(location)
        val cached = store.readWeatherCache(key)
        if (cached != null && !force) {
            val expires = TimeUtil.parseInstant(cached.str("expires_at"))
            if (expires != null && !now.isAfter(expires)) {
                cached.addProperty("stale", false)
                return WeatherResult(cached, null, false, "cache")
            }
        }
        return try {
            val raw = fetchForecast(location)
            val payload = normalize(raw)
            val fetchedAt = TimeUtil.iso(now)
            val expiresAt = TimeUtil.iso(now.plusSeconds(ttlSec.toLong()))
            store.writeWeatherCache(key, gson.toJson(location), fetchedAt, expiresAt, payload.toString())
            val stored = payload.deepCopy()
            stored.addProperty("fetched_at", fetchedAt)
            stored.addProperty("expires_at", expiresAt)
            stored.addProperty("stale", false)
            WeatherResult(stored, null, false, "network")
        } catch (e: Exception) {
            if (cached != null) {
                cached.addProperty("stale", true)
                WeatherResult(cached, e.message ?: "Не удалось получить прогноз погоды", true, "cache")
            } else {
                WeatherResult(null, e.message ?: "Не удалось получить прогноз погоды", true, "none")
            }
        }
    }
}
