package ru.sadok.app

import com.google.gson.JsonObject
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import kotlin.math.roundToInt

/**
 * Рекомендательный движок «Садка»: чистая функция без БД и сети (порт backend/app/rules.py).
 * Вход: растения сада, зоны с влажностью, нормализованный прогноз (JsonObject), журнал ухода,
 * текущее время и часовой пояс. Выход: отсортированный список карточек-рекомендаций.
 */
object Rules {
    val PRIORITY_LABELS: Map<Int, String> = mapOf(1 to "Срочно", 2 to "Важно", 3 to "Рекомендуется", 4 to "К сведению")

    val CATEGORY_LABELS: Map<String, String> = mapOf(
        "frost" to "Заморозки", "heat" to "Жара", "watering" to "Полив", "soil" to "Почва", "sensor" to "Датчики",
        "disease" to "Болезни", "pest" to "Вредители", "feeding" to "Подкормка", "pruning" to "Обрезка",
        "seasonal" to "Сезонные работы", "weather" to "Погода", "settings" to "Настройки", "garden" to "Сад",
        "shelter" to "Укрытие",
    )

    private val CATEGORY_ORDER: Map<String, Int> = listOf(
        "frost", "watering", "heat", "disease", "soil", "sensor", "feeding", "pruning", "pest",
        "seasonal", "weather", "settings", "garden", "shelter",
    ).withIndex().associate { it.value to it.index }

    val MONTHS_NOM: List<String> = listOf(
        "", "январь", "февраль", "март", "апрель", "май", "июнь",
        "июль", "август", "сентябрь", "октябрь", "ноябрь", "декабрь",
    )

    val WATER_LITERS_PER_M2: Map<String, Int> = mapOf("high" to 15, "medium" to 10, "low" to 6)

    val ACTIVE_MONTHS: IntRange = 4..9
    val FROST_MONTHS: IntRange = 3..10
    const val OVERWATER_DEFAULT: Double = 75.0
    const val MORNING_OR_EVENING: String = "Утром (до 10:00) или вечером (после 18:00)"

    data class SprayWindow(val start: ZonedDateTime, val end: ZonedDateTime, val date: String, val label: String)

    data class Metrics(
        val tmin24h: Double? = null,
        val tmax24h: Double? = null,
        val tmin48h: Double? = null,
        val precip12h: Double = 0.0,
        val prob12h: Double = 0.0,
        val precip24h: Double = 0.0,
        val prob24h: Double = 0.0,
        val rainH: Double = 0.0,
        val rainProbH: Double = 0.0,
        val rainSoon: Boolean = false,
        val windMax12h: Double = 0.0,
        val rhMax24h: Double = 0.0,
        val currentTemp: Double? = null,
        val currentPrecip: Double = 0.0,
        val precipNext7d: Double = 0.0,
        val sprayWindow: SprayWindow? = null,
        val sprayBlockReason: String = "",
    )

    private data class HourPoint(val dt: ZonedDateTime, val h: JsonObject)

    private fun parseHourPoints(weather: JsonObject, zone: ZoneId): List<HourPoint> {
        val list = ArrayList<HourPoint>()
        weather.arr("hourly")?.forEach { el ->
            if (el.isJsonObject) {
                val h = el.asJsonObject
                val ldt = TimeUtil.parseLocalNaive(h.str("time") ?: "")
                if (ldt != null) list.add(HourPoint(ldt.atZone(zone), h))
            }
        }
        list.sortBy { it.dt }
        return list
    }

    private fun round2(v: Double): Double = (v * 100.0).roundToInt() / 100.0

    fun namesList(names: List<String>, limit: Int? = null): String {
        val clean = names.filter { it.isNotEmpty() }
        if (clean.isEmpty()) return ""
        if (limit != null && clean.size > limit) {
            return clean.take(limit).joinToString(", ") + " и ещё ${clean.size - limit}"
        }
        if (clean.size == 1) return clean[0]
        return clean.dropLast(1).joinToString(", ") + " и " + clean.last()
    }

    /** Поиск ближайшего сухого безветренного окна 18:00–22:00 (сегодня или завтра). */
    private fun findSprayWindow(hourly: List<HourPoint>, nowLocal: ZonedDateTime): Pair<SprayWindow?, String> {
        val zone = nowLocal.zone
        val byDt = HashMap<ZonedDateTime, JsonObject>()
        for (hp in hourly) byDt[hp.dt] = hp.h
        var lastReason = "нет подходящего окна в ближайшие 2 дня"
        for (dayOffset in 0..1) {
            val day = nowLocal.toLocalDate().plusDays(dayOffset.toLong())
            val blockStart = day.atTime(18, 0).atZone(zone)
            val blockEnd = day.atTime(22, 0).atZone(zone)
            if (!nowLocal.isBefore(blockEnd)) continue
            val buckets = (18..21).map { day.atTime(it, 0).atZone(zone) }
            val relevant = buckets.filter { it.plusHours(1).isAfter(nowLocal) }
            var ok = true
            var reason: String? = null
            for (b in relevant) {
                val h = byDt[b]
                if (h == null) {
                    ok = false; reason = "нет данных на вечер"; break
                }
                val t = h.dbl("temperature_2m")
                val wind = h.dblOr("wind_speed", 0.0)
                val pr = h.dblOr("precip", 0.0)
                val pp = h.dblOr("precip_prob", 0.0)
                if (t == null || t < 8.0 || t > 26.0) {
                    ok = false
                    reason = if (t != null) "температура " + fmtC(t) else "нет данных о температуре"
                    break
                }
                if (wind > 5.0) {
                    ok = false; reason = "ветер до ${wind.roundToInt()} м/с"; break
                }
                if (pr > 0.3) {
                    ok = false; reason = "дождь"; break
                }
                if (pp > 50.0) {
                    ok = false; reason = "вероятность дождя ${pp.roundToInt()}%"; break
                }
            }
            if (ok) {
                val after = (1..4).map { buckets.last().plusHours(it.toLong()) }
                var afterPrecip = 0.0
                var afterProb = 0.0
                for (b in after) {
                    val h = byDt[b]
                    if (h != null) {
                        afterPrecip += h.dblOr("precip", 0.0)
                        afterProb = maxOf(afterProb, h.dblOr("precip_prob", 0.0))
                    }
                }
                if (afterPrecip >= 3.0 || afterProb > 60.0) {
                    ok = false; reason = "ночью ожидается дождь"
                }
            }
            if (ok) {
                val labelDay = if (day == nowLocal.toLocalDate()) "Сегодня" else "Завтра"
                return Pair(SprayWindow(blockStart, blockEnd, day.toString(), "$labelDay 18:00–22:00"), "")
            }
            lastReason = reason ?: lastReason
        }
        return Pair(null, lastReason)
    }

    /** Погодные показатели для правил: минимумы/максимумы, осадки, окно обработки. */
    fun computeMetrics(weather: JsonObject?, nowLocal: ZonedDateTime, cfg: WateringConfig): Metrics {
        if (weather == null) return Metrics()
        val hourly = parseHourPoints(weather, nowLocal.zone)
        val rainH = cfg.rainLookaheadHours

        fun window(hoursAhead: Int): List<JsonObject> {
            val end = nowLocal.plusHours(hoursAhead.toLong())
            return hourly.filter { it.dt.plusHours(1).isAfter(nowLocal) && it.dt.isBefore(end) }.map { it.h }
        }

        val wRain = window(rainH)
        val w12 = window(12)
        val w24 = window(24)
        val w48 = window(48)

        fun temps(items: List<JsonObject>): List<Double> = items.mapNotNull { it.dbl("temperature_2m") }
        val daily = weather.arr("daily")?.filter { it.isJsonObject }?.map { it.asJsonObject } ?: emptyList()
        val todayIso = nowLocal.toLocalDate().toString()
        val today = daily.firstOrNull { it.str("date") == todayIso }

        val t24 = temps(w24)
        val t48 = temps(w48)
        val tmin24 = t24.minOrNull() ?: today?.dbl("temp_min")
        val tmax24 = t24.maxOrNull() ?: today?.dbl("temp_max")
        val tmin48 = t48.minOrNull() ?: daily.filter { (it.str("date") ?: "") >= todayIso }.take(2)
            .mapNotNull { it.dbl("temp_min") }.minOrNull() ?: tmin24

        val cur = weather.obj("current")

        fun total(items: List<JsonObject>): Double = round2(items.sumOf { it.dblOr("precip", 0.0) })
        fun prob(items: List<JsonObject>): Double = items.maxOfOrNull { it.dblOr("precip_prob", 0.0) } ?: 0.0
        fun wind(items: List<JsonObject>): Double = items.mapNotNull { it.dbl("wind_speed") }.maxOrNull() ?: 0.0
        fun humidity(items: List<JsonObject>): Double = items.mapNotNull { it.dbl("humidity") }.maxOrNull() ?: 0.0

        val precip12 = total(w12)
        val prob12 = prob(w12)
        val rainSoon = total(wRain) >= cfg.rainMmThreshold || prob(wRain) >= cfg.rainProbThreshold

        val upcoming = daily.filter { (it.str("date") ?: "") >= todayIso }.take(7)
        val precip7d = if (upcoming.isNotEmpty()) round2(upcoming.sumOf { it.dblOr("precip_sum", 0.0) }) else 0.0

        val (sprayWindow, sprayReason) = findSprayWindow(hourly, nowLocal)

        return Metrics(
            tmin24h = tmin24, tmax24h = tmax24, tmin48h = tmin48,
            precip12h = precip12, prob12h = prob12, precip24h = total(w24), prob24h = prob(w24),
            rainH = total(wRain), rainProbH = prob(wRain), rainSoon = rainSoon,
            windMax12h = wind(w12), rhMax24h = humidity(w24),
            currentTemp = cur?.dbl("temperature") ?: t24.firstOrNull(),
            currentPrecip = cur?.dblOr("precipitation", 0.0) ?: 0.0,
            precipNext7d = precip7d, sprayWindow = sprayWindow, sprayBlockReason = sprayReason,
        )
    }

    // ---------- журнал ухода ----------

    fun careHas(careLog: List<CareEntry>, kinds: Set<String>, since: Instant, plantId: String? = null): Boolean {
        for (entry in careLog) {
            if (entry.kind !in kinds) continue
            val ts = TimeUtil.parseInstant(entry.ts) ?: continue
            if (ts.isBefore(since)) continue
            if (plantId != null && entry.plantId != plantId) continue
            return true
        }
        return false
    }

    // ---------- окна полива ----------

    fun zoneWindows(zone: Zone): List<Pair<LocalTime, LocalTime>> {
        val defStart1 = LocalTime.of(6, 0)
        val defEnd1 = LocalTime.of(9, 0)
        val defStart2 = LocalTime.of(18, 0)
        val defEnd2 = LocalTime.of(21, 0)
        val windows = ArrayList<Pair<LocalTime, LocalTime>>()
        val s1 = TimeUtil.parseHhMm(zone.window1Start.ifBlank { "06:00" }, defStart1)
        val e1 = TimeUtil.parseHhMm(zone.window1End.ifBlank { "09:00" }, defEnd1)
        if (s1 != e1) windows.add(s1 to e1)
        val s2 = TimeUtil.parseHhMm(zone.window2Start.ifBlank { "18:00" }, defStart2)
        val e2 = TimeUtil.parseHhMm(zone.window2End.ifBlank { "21:00" }, defEnd2)
        if (s2 != e2) windows.add(s2 to e2)
        return windows
    }

    fun inWateringWindow(nowLocal: ZonedDateTime, zone: Zone): Boolean {
        val t = nowLocal.toLocalTime()
        for ((start, end) in zoneWindows(zone)) {
            if (start <= end) {
                if (!t.isBefore(start) && t.isBefore(end)) return true
            } else {
                if (!t.isBefore(start) || t.isBefore(end)) return true
            }
        }
        return false
    }

    /** «сейчас (до 09:00)» или «сегодня 18:00–21:00» / «завтра 06:00–09:00». */
    fun nextWateringWindowLabel(nowLocal: ZonedDateTime, zone: Zone): String {
        val windows = zoneWindows(zone)
        if (windows.isEmpty()) return "окна полива не заданы"
        val zoneId = nowLocal.zone
        val today = nowLocal.toLocalDate()
        data class Cand(val s: ZonedDateTime, val e: ZonedDateTime, val start: LocalTime, val end: LocalTime)
        val candidates = ArrayList<Cand>()
        for (dayOffset in 0..2) {
            val day = today.plusDays(dayOffset.toLong())
            for ((start, end) in windows) {
                val s = day.atTime(start).atZone(zoneId)
                var e = day.atTime(end).atZone(zoneId)
                if (!e.isAfter(s)) e = e.plusDays(1)
                if (nowLocal.isBefore(e)) candidates.add(Cand(s, e, start, end))
            }
        }
        if (candidates.isEmpty()) return "нет окна"
        val c = candidates.minByOrNull { it.s } ?: return "нет окна"
        if (!nowLocal.isBefore(c.s) && nowLocal.isBefore(c.e)) {
            return "сейчас (до ${"%02d:%02d".format(c.end.hour, c.end.minute)})"
        }
        val labelDay = if (c.s.toLocalDate() == today) "сегодня" else "завтра"
        return "$labelDay ${"%02d:%02d".format(c.start.hour, c.start.minute)}–${"%02d:%02d".format(c.end.hour, c.end.minute)}"
    }

    private fun monthsList(months: List<Int>): String = months.filter { it in 1..12 }.joinToString(", ") { MONTHS_NOM[it] }

    // ---------- основной движок ----------

    fun buildRecommendations(
        plants: List<EnginePlant>,
        zones: List<ZoneRuleInput> = emptyList(),
        weather: JsonObject? = null,
        weatherError: String? = null,
        now: Instant,
        tzName: String? = null,
        careLog: List<CareEntry> = emptyList(),
        cfg: WateringConfig = WateringConfig(),
        locationSet: Boolean = true,
    ): List<Recommendation> {
        val zoneIdObj = TimeUtil.zoneOf(tzName)
        val nowLocal = now.atZone(zoneIdObj)
        val today = nowLocal.toLocalDate()
        val month = nowLocal.monthValue
        val cards = ArrayList<Recommendation>()

        fun add(
            rule: String, priority: Int, category: String, title: String, detail: String, reason: String,
            actions: List<String> = emptyList(), plantIds: List<String> = emptyList(),
            plantNames: List<String> = emptyList(), zoneId: Int? = null, zoneName: String? = null,
            timeWindow: String? = null, doneKind: String? = null,
            dueStart: ZonedDateTime? = null, dueEnd: ZonedDateTime? = null,
        ) {
            cards.add(
                Recommendation(
                    rule = rule, priority = priority, priorityLabel = PRIORITY_LABELS[priority] ?: "",
                    category = category, categoryLabel = CATEGORY_LABELS[category] ?: category,
                    title = title, detail = detail, reason = reason, actions = actions,
                    plants = plantIds, plantNames = plantNames, zoneId = zoneId, zoneName = zoneName,
                    timeWindow = timeWindow, doneKind = doneKind, date = today.toString(),
                    dueStart = dueStart?.toInstant()?.toString(), dueEnd = dueEnd?.toInstant()?.toString(),
                )
            )
        }

        fun localAt(hour: Int, minute: Int = 0): ZonedDateTime = today.atTime(hour, minute).atZone(zoneIdObj)

        // уникальные растения сада (по видам)
        val unique = LinkedHashMap<String, Plant>()
        for (gp in plants) if (!unique.containsKey(gp.plant.id)) unique[gp.plant.id] = gp.plant
        val profiles = unique.values.toList()

        // зоны, включая «Без зоны» для растений без привязки
        val zoneMap = LinkedHashMap<Int?, ZoneRuleInput>()
        for (z in zones) zoneMap[z.zoneId] = z
        for (gp in plants) {
            if (!zoneMap.containsKey(gp.zoneId)) {
                val zname = gp.zoneName.ifBlank { if (gp.zoneId == null) "Без зоны" else "Зона ${gp.zoneId}" }
                zoneMap[gp.zoneId] = ZoneRuleInput(gp.zoneId, zname, null, null, 30.0, 45.0, true)
            }
        }

        // --- служебные карточки ---
        if (!locationSet) {
            add(
                "setup_location", 2, "settings", "Укажите место сада",
                "Без координат не получится построить прогноз погоды и рекомендации по поливу, обработкам и укрытию.",
                "Местоположение сада не задано.",
                listOf(
                    "Откройте «Настройки» → «Местоположение»",
                    "Найдите свой населённый пункт по названию или введите координаты вручную",
                ),
                timeWindow = "Пару минут",
            )
        }
        if (profiles.isEmpty()) {
            add(
                "garden_empty", 3, "garden", "Добавьте растения в «Мой сад»",
                "Пока в саду не отмечено ни одной культуры. Добавьте растения из библиотеки — и рекомендации станут персональными.",
                "Список растений сада пуст.",
                listOf(
                    "Откройте «Библиотека» и выберите культуры по группе",
                    "Нажмите «В мой сад» и укажите зону полива",
                    "Вернитесь на вкладку «Сегодня» — рекомендации обновятся",
                ),
                timeWindow = "С чего начать",
            )
        }
        if (locationSet && weather == null) {
            add(
                "weather_unavailable", 2, "weather", "Прогноз погоды недоступен",
                (weatherError ?: "Не удалось получить прогноз.") +
                    " Рекомендации по заморозкам, жаре, обработкам и болезням временно не рассчитываются.",
                "Нет данных Open-Meteo и нет сохранённого кеша.",
                listOf(
                    "Проверьте подключение телефона к интернету",
                    "Убедитесь, что координаты сада указаны верно",
                    "Нажмите «Обновить прогноз» чуть позже",
                ),
                timeWindow = "Проверьте настройки",
            )
        }
        if (weather != null) {
            val expires = TimeUtil.parseInstant(weather.str("expires_at"))
            val fetched = TimeUtil.parseInstant(weather.str("fetched_at"))
            var stale = weather.bool("stale") ?: false
            if (expires != null && now.isAfter(expires)) stale = true
            if (stale) {
                var whenTxt = ""
                if (fetched != null) {
                    val f = fetched.atZone(nowLocal.zone)
                    whenTxt = " Данные от ${"%02d.%02d %02d:%02d".format(f.dayOfMonth, f.monthValue, f.hour, f.minute)}."
                }
                add(
                    "weather_stale", 4, "weather", "Прогноз погоды устарел",
                    (weatherError ?: "Свежий прогноз получить не удалось.") + whenTxt +
                        " Рекомендации по погоде основаны на последнем доступном прогнозе.",
                    "Кеш прогноза старше допустимого срока.",
                    listOf("Проверьте интернет на телефоне", "Обновите прогноз на вкладке «Сегодня»"),
                    timeWindow = null,
                )
            }
        }

        val metrics = computeMetrics(weather, nowLocal, cfg)
        val hasWeather = weather != null && metrics.tmin24h != null
        val feedingCardsFor = HashSet<String>()
        val pruningCardsFor = HashSet<String>()

        // --- 1. Заморозки (P1) ---
        if (hasWeather && profiles.isNotEmpty() && month in FROST_MONTHS) {
            val tmin = metrics.tmin24h!!
            val affected = profiles.map { it to FrostThresholds.activeThreshold(it) }.filter { tmin <= it.second }
            if (affected.isNotEmpty()) {
                var night = if (nowLocal.hour < 18) "Сегодня вечером" else "В ближайшие часы"
                if (nowLocal.hour in 6..11) night = "Следующей ночью"
                add(
                    "frost", 1, "frost",
                    "Заморозок до ${fmtC(tmin)}: укройте растения (${affected.size})",
                    "Ночью ожидается до ${fmtC(tmin)}. Повреждаются активные побеги, цветы и завязи: " +
                        affected.joinToString("; ") { "${it.first.name} (порог ${fmtC(it.second)})" } + ".",
                    "Минимальная температура ближайших 24 часов: ${fmtC(tmin)}.",
                    listOf(
                        "На вечер укройте посадки агротканью (спанбонд 30–60 г/м²) или плёнкой на дугах",
                        "Контейнеры и горшки занесите в помещение или теплицу",
                        "Землянику, розы, виноград и молодые посадки укройте особенно тщательно",
                        "Утром снимите укрытие и проветрите растения, когда температура поднимется выше 0 °C",
                    ),
                    plantIds = affected.map { it.first.id }, plantNames = affected.map { it.first.name },
                    timeWindow = if (nowLocal.hour < 18) "$night 18:00–20:00" else "До наступления темноты",
                    doneKind = "cover",
                    // Окно укрытия: 18:00–20:00; если вечер уже наступил — до 20:00, а после 20:00 даём час на укрытие.
                    dueStart = if (nowLocal.isAfter(localAt(18))) nowLocal else localAt(18),
                    dueEnd = if (nowLocal.isBefore(localAt(20))) localAt(20) else minOf(nowLocal.plusMinutes(60), localAt(23, 59)),
                )
            }
        }

        // --- 2. Жара (P2) ---
        if (hasWeather && profiles.isNotEmpty()) {
            val tmax = metrics.tmax24h!!
            val heatAffected = profiles.filter { tmax >= it.heatSensitiveAboveC }.sortedBy { it.heatSensitiveAboveC }
            if (heatAffected.isNotEmpty()) {
                val parts = heatAffected.take(5).map { "${it.name} (порог ${fmtC(it.heatSensitiveAboveC)})" }
                val more = if (heatAffected.size > 5) " и ещё ${heatAffected.size - 5}" else ""
                add(
                    "heat", 2, "heat",
                    "Жара до ${fmtC(tmax)}: защитите ${heatAffected.size} ${russianPlural(heatAffected.size, "культуру", "культуры", "культур")}",
                    "Высокая температура угнетает: " + parts.joinToString(", ") + more + ". " +
                        (if (!metrics.rainSoon) "Дождя в ближайшие часы не ожидается. " else "") +
                        "Поливайте только утром или вечером, замульчируйте почву и притените теплицы.",
                    "Максимум ближайших 24 часов: ${fmtC(tmax)}; порог культуры — температура, выше которой растению нужна защита.",
                    listOf(
                        "Полейте утром до 10:00 или вечером после 18:00 — днём полив неэффективен и опасен для листьев",
                        "Замульчируйте почву соломой, скошенной травой или агротканью",
                        "Притените теплицы сеткой, проветривайте их утром и вечером",
                        "Не подкармливайте и не опрыскивайте растения в жару",
                    ),
                    plantIds = heatAffected.map { it.id }, plantNames = heatAffected.map { it.name },
                    timeWindow = "Сегодня до 10:00 или после 18:00",
                )
            }
        }

        // --- 3. Полив по датчикам / погоде ---
        val freshAgeMax = cfg.sensorMaxAgeMin.toDouble()
        val sortedZones = zoneMap.entries.sortedWith(compareBy({ it.key != null }, { it.key ?: 0 }))
        for ((zid, z) in sortedZones) {
            val zPlants = plants.filter { !it.plant.id.isNullOrEmpty() && it.zoneId == zid }.map { it.plant }
            if (zPlants.isEmpty() && zid == null) continue
            val zUnique = LinkedHashMap<String, Plant>()
            for (p in zPlants) if (!zUnique.containsKey(p.id)) zUnique[p.id] = p
            val zPlantList = zUnique.values.toList()
            val zPlantIds = zPlantList.map { it.id }
            val zPlantNames = zPlantList.map { it.name }
            val zname = z.zoneName.ifBlank { "Без зоны" }
            val mmin = z.moistureMin
            val target = z.moistureTarget
            val moisture = z.moisture
            val age = z.moistureAgeMin
            val fresh = moisture != null && age != null && age <= freshAgeMax
            val liters = (zPlantList.map { WATER_LITERS_PER_M2[it.water.need] ?: 10 }.maxOrNull()) ?: 10

            if (moisture != null && age != null && !fresh) {
                add(
                    "sensor_stale", 3, "sensor",
                    "Датчик влажности зоны «$zname» не передаёт данные",
                    "Последний замер был ${fmtNum(age, 0)} мин назад (допустимо не более ${fmtNum(freshAgeMax, 0)} мин). " +
                        "Автополив по датчику приостановлен, пока данные не обновятся.",
                    "Влажность ${fmtNum(moisture, 0)}%, но замер устарел.",
                    listOf(
                        "Проверьте питание контроллера и уровень сигнала Wi-Fi",
                        "Проверьте разъём и кабель датчика влажности",
                        "Перезагрузите контроллер, если телеметрия не появилась",
                    ),
                    zoneId = zid, zoneName = zname, timeWindow = "Проверьте сегодня",
                )
            }

            if (fresh) {
                val m = moisture!!
                val a = age!!
                val freshNote = "Датчик влажности (замер ${fmtNum(a, 0)} мин назад): ${fmtNum(m, 0)}%."
                if (m <= mmin) {
                    if (z.wateringNow) {
                        // полив уже идёт или команда в очереди — не дублируем карточку «Полейте»
                    } else if (metrics.rainSoon && m > mmin - 15) {
                        add(
                            "rain_skip_watering", 4, "watering",
                            "Дождь ожидается — полив зоны «$zname» можно отложить",
                            "Влажность почвы ${fmtNum(m, 0)}% при пороге ${fmtNum(mmin, 0)}%, но в ближайшие ${cfg.rainLookaheadHours} ч " +
                                "ожидается дождь до ${fmtNum(metrics.rainH, 1)} мм (вероятность до ${fmtNum(metrics.rainProbH, 0)}%). " +
                                "Проверьте влажность после дождя.",
                            freshNote + " Прогноз осадков: ${fmtNum(metrics.rainH, 1)} мм, вероятность ${fmtNum(metrics.rainProbH, 0)}%.",
                            listOf(
                                "Проверьте влажность почвы после дождя",
                                "Если дождя не будет, полейте зону «$zname» — ориентир $liters л/м²",
                            ),
                            plantIds = zPlantIds, plantNames = zPlantNames,
                            zoneId = zid, zoneName = zname, timeWindow = "После дождя",
                        )
                    } else {
                        val autoOn = z.autoEnabled && cfg.enabled
                        val win = nextWateringWindowLabel(nowLocal, zoneForWindows(z))
                        val autoText = when {
                            autoOn -> "Автополив включён: ближайшее окно — $win. Убедитесь, что контроллер онлайн и подача воды открыта."
                            !z.autoEnabled -> "Автополив для зоны выключен — полейте вручную."
                            else -> "Автополив сейчас на паузе — полейте вручную."
                        }
                        add(
                            "watering_need", 1, "watering",
                            "Полейте зону «$zname»: влажность ${fmtNum(m, 0)}%",
                            "Влажность почвы на пороге или ниже: ${fmtNum(m, 0)}% при пороге ${fmtNum(mmin, 0)}% (цель ${fmtNum(target, 0)}%). $autoText Ориентир обильного полива — $liters л/м².",
                            freshNote + " Порог для зоны — ${fmtNum(mmin, 0)}%, цель — ${fmtNum(target, 0)}%.",
                            listOf(
                                "Полейте под корень утром (до 10:00) или вечером (после 18:00)",
                                "Ориентир: $liters л/м²; для тяжёлой почвы лучше полить меньшим объёмом, но проверить влажность",
                                "Не лейте воду на листья — это провоцирует грибные болезни",
                                "После полива проверьте влажность через 15–30 минут",
                            ),
                            plantIds = zPlantIds, plantNames = zPlantNames,
                            zoneId = zid, zoneName = zname, timeWindow = win, doneKind = null,
                        )
                    }
                } else {
                    val over = maxOf(OVERWATER_DEFAULT, target + 15)
                    if (m >= over) {
                        add(
                            "overwater", 2, "soil",
                            "Переувлажнение почвы в зоне «$zname»: ${fmtNum(m, 0)}%",
                            "Влажность выше безопасного уровня (${fmtNum(over, 0)}%). Не поливайте: застой воды губит корни и провоцирует гнили. " +
                                "Если влажность не падает — проверьте дренаж и калибровку датчика.",
                            "Влажность ${fmtNum(m, 0)}% при цели ${fmtNum(target, 0)}%.",
                            listOf(
                                "Отключите автополив зоны до снижения влажности",
                                "Проверьте дренаж и не застаивается ли вода",
                                "Проверьте калибровку датчика («сухо/мокро»)",
                                "Временно прикройте посадки от дождя, если осадки затяжные",
                            ),
                            plantIds = zPlantIds, plantNames = zPlantNames,
                            zoneId = zid, zoneName = zname, timeWindow = "Сегодня",
                        )
                    }
                }
            } else if (moisture == null) {
                // Датчика нет вовсе — грубая оценка по погоде.
                if (hasWeather && month in ACTIVE_MONTHS && metrics.tmax24h != null) {
                    val tmax = metrics.tmax24h
                    if (tmax >= 22 && metrics.precipNext7d < 3.0) {
                        add(
                            "dry_period", 3, "watering",
                            "Сухо и тепло: проверьте влажность почвы в зоне «$zname»",
                            "За ближайшие 7 дней осадков почти не ожидается (${fmtNum(metrics.precipNext7d, 1)} мм), " +
                                "воздух прогреется до ${fmtC(tmax)}. Без датчика влажности ориентируйтесь на почву: " +
                                "если верхние 3–5 см сухие, пора поливать.",
                            "Прогноз осадков на 7 дней: ${fmtNum(metrics.precipNext7d, 1)} мм; максимум температуры: ${fmtC(tmax)}.",
                            listOf(
                                "Проверьте почву на глубине 5–10 см",
                                "Полейте утром или вечером — ориентир $liters л/м²",
                                "Замульчируйте посадки, чтобы сократить испарение влаги",
                            ),
                            plantIds = zPlantIds, plantNames = zPlantNames,
                            zoneId = zid, zoneName = zname, timeWindow = MORNING_OR_EVENING,
                        )
                    }
                }
            }
        }

        // --- 4. Профилактика грибных болезней ---
        if (hasWeather && profiles.isNotEmpty() && month in ACTIVE_MONTHS) {
            val humidRisk = metrics.rainSoon || metrics.rhMax24h >= 85.0 || metrics.precip24h >= 3.0
            if (humidRisk) {
                val sinceTreatment = now.minus(10, ChronoUnit.DAYS)
                val high = ArrayList<Plant>()
                val medium = ArrayList<Plant>()
                for (prof in profiles) {
                    if (careHas(careLog, setOf("treatment"), sinceTreatment, prof.id)) continue
                    when (prof.diseaseRisk) {
                        "high" -> high.add(prof)
                        "medium" -> medium.add(prof)
                    }
                }
                val affected = high + medium
                if (affected.isNotEmpty()) {
                    val window = metrics.sprayWindow
                    val riskText = "Ожидается влажная погода: осадки до ${fmtNum(metrics.rainH, 1)} мм, вероятность ${fmtNum(metrics.rainProbH, 0)}%, влажность воздуха до ${fmtNum(metrics.rhMax24h, 0)}%."
                    val examples = affected.take(4).mapNotNull { prof ->
                        val ds = prof.diseases.take(2).map { it.name }
                        if (ds.isNotEmpty()) "${prof.name} — ${ds.joinToString(", ")}" else null
                    }
                    val exText = if (examples.isNotEmpty()) " Чаще страдают: " + examples.joinToString("; ") + "." else ""
                    val ids = affected.map { it.id }
                    val names = affected.map { it.name }
                    if (window != null) {
                        add(
                            "fungal_prevention", if (high.isNotEmpty()) 2 else 3, "disease",
                            "Влажно и тепло: профилактика грибных болезней",
                            riskText + exText +
                                " Проведите профилактическую обработку в сухое безветренное окно; уже обработанные за последние 10 дней культуры не трогайте.",
                            riskText + " Подходящее окно для обработки: ${window.label}.",
                            listOf(
                                "В сухое окно обработайте профилактически: 1 % бордоская смесь или биопрепарат (Фитоспорин-М, Триходерма) — по инструкции производителя",
                                "Для культур с высоким риском используйте зарегистрированный фунгицид строго по инструкции и соблюдайте срок ожидания до сбора урожая",
                                "После дождя осмотрите листья и удалите поражённые — их нельзя оставлять в компост",
                                "Проветривайте теплицу и не допускайте загущения посадок",
                            ),
                            plantIds = ids, plantNames = names,
                            timeWindow = window.label, doneKind = "treatment",
                            dueStart = window.start, dueEnd = window.end,
                        )
                    } else {
                        add(
                            "fungal_prevention_weather", 3, "disease",
                            "Влажно: риск грибных болезней — осмотрите растения",
                            riskText + exText +
                                " Опрыскивание сейчас нежелательно: ${metrics.sprayBlockReason}. " +
                                "Пока установите сухую погоду, проветрите теплицу, уберите поражённые листья и порыхлите почву.",
                            riskText + " Окно обработки: ${metrics.sprayBlockReason}.",
                            listOf(
                                "Осмотрите листья и молодые побеги на пятна и налёт",
                                "Удалите и уничтожьте поражённые части растений",
                                "Проветрите теплицу, сократите полив по листьям",
                                "Обработайте фунгицидом, когда стихнет ветер и не будет дождя",
                            ),
                            plantIds = ids, plantNames = names, timeWindow = null, doneKind = null,
                        )
                    }
                }
            }
        }

        // --- 5. Осмотр на вредителей ---
        if (hasWeather && profiles.isNotEmpty() && month in ACTIVE_MONTHS && metrics.tmax24h != null) {
            if (metrics.tmax24h >= 15.0 && !careHas(careLog, setOf("treatment"), now.minus(7, ChronoUnit.DAYS))) {
                val pestPlants = profiles.filter { it.pests.isNotEmpty() }
                if (pestPlants.isNotEmpty()) {
                    val topPests = ArrayList<String>()
                    loop@ for (prof in pestPlants) {
                        for (pest in prof.pests.take(2)) {
                            val name = pest.name.lowercase()
                            if (name.isNotEmpty() && name !in topPests) topPests.add(name)
                            if (topPests.size >= 5) break@loop
                        }
                    }
                    add(
                        "pest_monitor", 4, "pest",
                        "Осмотрите растения на вредителей",
                        "Тепло (${fmtC(metrics.tmax24h)}) — вредители активны. Чаще всего встречаются: ${topPests.joinToString(", ")}. " +
                            "Осмотрите нижнюю сторону листьев, молодые побеги и бутоны; при обнаружении обработайте по карточке культуры.",
                        "Максимум температуры: ${fmtC(metrics.tmax24h)}; вредители активны при температуре выше +15 °C.",
                        listOf(
                            "Осмотрите 5–10 растений в разных зонах сада",
                            "Переверните листья и проверьте пазухи побегов и бутоны",
                            "При первых вредителях обработайте вечером в безветренную погоду (фитоверм, битоксибациллин, мыльный раствор — по инструкции)",
                            "Не опрыскивайте инсектицидами цветущие растения днём — это губит пчёл",
                        ),
                        plantIds = pestPlants.take(10).map { it.id }, plantNames = pestPlants.take(10).map { it.name },
                        timeWindow = "Сегодня",
                    )
                }
            }
        }

        // --- 6. Подкормка (P3) ---
        if (profiles.isNotEmpty() && month in ACTIVE_MONTHS) {
            val hotNow = hasWeather && metrics.tmax24h != null && metrics.tmax24h >= 32.0
            if (!hotNow) {
                val sinceFeed = now.minus(14, ChronoUnit.DAYS)
                for (prof in profiles) {
                    val pid = prof.id
                    if (careHas(careLog, setOf("feeding"), sinceFeed, pid)) continue
                    for (fert in prof.care.fertilizing) {
                        if (month !in fert.months) continue
                        val what = fert.what.trim()
                        val why = fert.why.trim()
                        var detail = what + if (why.isNotEmpty()) " Зачем: $why." else ""
                        if (hasWeather && metrics.rainSoon) {
                            detail += " Ожидается дождь: сухие гранулы внесите под рыхление или отложите на сухую погоду, жидкую подкормку — после дождя."
                        }
                        add(
                            "feeding", 3, "feeding",
                            "Подкормка: ${prof.name}",
                            detail,
                            "Календарь подкормок культуры: ${MONTHS_NOM[month]}. Последние 14 дней подкормка не отмечалась.",
                            listOf(
                                "Вносите удобрение по инструкции производителя, соблюдая дозу и сроки",
                                "Вносите во влажную почву или полейте после внесения сухих гранул",
                                "Не превышайте дозу: избыток азота усиливает рост листьев в ущерб плодоношению и цветению",
                            ),
                            plantIds = listOf(pid), plantNames = listOf(prof.name),
                            timeWindow = MORNING_OR_EVENING, doneKind = "feeding",
                            dueStart = localAt(6), dueEnd = localAt(21),
                        )
                        feedingCardsFor.add(pid)
                        break
                    }
                }
            }
        }

        // --- 7. Обрезка (P3) ---
        if (profiles.isNotEmpty()) {
            val sincePrune = now.minus(30, ChronoUnit.DAYS)
            var weatherOk = true
            if (hasWeather) {
                weatherOk = !((metrics.tmin24h != null && metrics.tmin24h < -5.0) || metrics.currentPrecip > 0.2)
            }
            if (weatherOk) {
                for (prof in profiles) {
                    val pruning = prof.care.pruning
                    if (month !in pruning.whenMonths || pruning.how.isBlank()) continue
                    if (careHas(careLog, setOf("pruning"), sincePrune, prof.id)) continue
                    add(
                        "pruning", 3, "pruning",
                        "Обрезка: ${prof.name}",
                        pruning.how,
                        "Календарь культуры: обрезка в ${monthsList(pruning.whenMonths)}; за последние 30 дней обрезка не отмечалась.",
                        listOf(
                            "Используйте острый продезинфицированный инструмент (спирт или хлоргексидин после каждого растения)",
                            "Срезы толще 2 см замажьте садовым варом",
                            "Не обрезайте в сильный мороз и под дождём",
                        ),
                        plantIds = listOf(prof.id), plantNames = listOf(prof.name),
                        timeWindow = "В сухой день до 18:00", doneKind = "pruning",
                        dueStart = localAt(9), dueEnd = localAt(18),
                    )
                    pruningCardsFor.add(prof.id)
                }
            }
        }

        // --- 8. Сезонные работы ---
        for (prof in profiles) {
            val pid = prof.id
            val tasks = ArrayList<String>()
            for (block in prof.seasonal) {
                if (month !in block.months) continue
                for (task in block.tasks) {
                    val text = task.trim()
                    if (text.isEmpty() || text in tasks) continue
                    val low = text.lowercase()
                    if (pid in feedingCardsFor && "подкорм" in low) continue
                    if (pid in pruningCardsFor && "обрез" in low) continue
                    tasks.add(text)
                }
            }
            if (tasks.isEmpty()) continue
            val limited = tasks.take(4)
            add(
                "seasonal", 4, "seasonal",
                "Сезонные работы: ${prof.name} (${MONTHS_NOM[month]})",
                "Календарь культуры на ${MONTHS_NOM[month]}: ${limited.size} ${russianPlural(limited.size, "задача", "задачи", "задач")}. Отмечайте выполненное в журнале ухода, чтобы не делать работу дважды.",
                "Календарь ухода культуры на ${MONTHS_NOM[month]}.",
                limited,
                plantIds = listOf(pid), plantNames = listOf(prof.name), timeWindow = null,
            )
        }

        // --- сортировка и идентификаторы ---
        val sorted = cards.sortedWith(
            compareBy({ it.priority }, { CATEGORY_ORDER[it.category] ?: 99 }, { it.title })
        )
        return sorted.mapIndexed { idx, c ->
            val suffix = if (c.plants.isNotEmpty()) c.plants.take(3).joinToString("-")
            else if (c.zoneId != null) "zone${c.zoneId}" else "all"
            c.copy(id = "${c.rule}:$suffix:$idx")
        }
    }

    private fun zoneForWindows(z: ZoneRuleInput): Zone = Zone(
        name = z.zoneName, relayChannel = 1, sensorChannel = 1,
        moistureMin = z.moistureMin, moistureTarget = z.moistureTarget,
        window1Start = z.window1Start, window1End = z.window1End,
        window2Start = z.window2Start, window2End = z.window2End,
    )

    /** Сводка по карточкам: {total, by_priority: {"1": n, ...}, most_important}. */
    fun summarize(cards: List<Recommendation>): Map<String, Any?> {
        val counts = LinkedHashMap<String, Int>()
        for (p in 1..4) counts[p.toString()] = 0
        for (c in cards) counts[c.priority.toString()] = (counts[c.priority.toString()] ?: 0) + 1
        return mapOf(
            "total" to cards.size,
            "by_priority" to counts,
            "most_important" to cards.firstOrNull()?.title,
        )
    }
}
