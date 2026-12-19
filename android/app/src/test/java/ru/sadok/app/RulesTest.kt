package ru.sadok.app

import com.google.gson.JsonNull
import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

class RulesTest {
    private val tzName = "Europe/Moscow"
    private val tz: ZoneId = ZoneId.of(tzName)

    private fun testPlant(
        id: String, name: String = id, group: String = "fruit_trees", diseaseRisk: String = "medium",
        heatThreshold: Double = 32.0, waterNeed: String = "medium",
        diseases: List<DiseasePest> = listOf(DiseasePest("Парша", "пятна на листьях и плодах", listOf("Обработка по инструкции"), listOf("Профилактика"))),
        pests: List<DiseasePest> = listOf(DiseasePest("Тля", "скручивание листьев и побегов", listOf("Обработка по инструкции"), listOf("Профилактика"))),
        fertilizing: List<Fertilizing> = emptyList(), pruningMonths: List<Int> = emptyList(), pruningHow: String = "",
        seasonal: List<Seasonal> = emptyList(),
    ): Plant = Plant(
        id = id, name = name, latin = "Latin $id", group = group, summary = "Описание культуры $name для тестов",
        hardinessZone = "4-8", sun = "sun", water = WaterInfo(waterNeed, 3.5, "Полив по мере подсыхания почвы"),
        soil = "Плодородная почва", ph = "6.0-7.0", planting = Planting("апрель", 50.0, 20.0, "Посадка по схеме"),
        frostToleranceC = -30.0, heatSensitiveAboveC = heatThreshold, diseaseRisk = diseaseRisk,
        care = Care("Регулярный полив под корень", Pruning(pruningMonths, pruningHow), fertilizing, "Мульчирование", "Укрытие на зиму"),
        seasonal = seasonal, diseases = diseases, pests = pests, companionsGood = listOf("Укроп", "Бархатцы"),
        companionsBad = listOf("Фенхель"), tags = listOf("тест", "сад", "культура"),
    )

    private fun zoneInput(
        zoneId: Int? = 1, zoneName: String = "Зона 1", moisture: Double? = 22.0, age: Double? = 5.0,
        min: Double = 30.0, target: Double = 45.0, auto: Boolean = true, wateringNow: Boolean = false,
    ) = ZoneRuleInput(zoneId, zoneName, moisture, age, min, target, auto, wateringNow)

    private fun care(kind: String, plantId: String? = null, daysAgo: Double = 1.0, now: Instant = TEST_SUMMER_NOW) =
        CareEntry(kind = kind, title = kind, plantId = plantId, ts = TimeUtil.iso(now.minusSeconds((daysAgo * 86400).toLong())))

    private fun cardsFor(
        plants: List<Plant>,
        zones: List<ZoneRuleInput> = listOf(zoneInput(moisture = 50.0)),
        weather: JsonObject? = testWeather(),
        careLog: List<CareEntry> = emptyList(),
        now: Instant = TEST_SUMMER_NOW,
        cfg: WateringConfig = WateringConfig(),
        locationSet: Boolean = true,
        weatherError: String? = null,
    ): List<Recommendation> = Rules.buildRecommendations(
        plants = plants.mapIndexed { i, p -> EnginePlant(i + 1, p, 1, "Зона 1") },
        zones = zones, weather = weather, weatherError = weatherError, now = now, tzName = tzName,
        careLog = careLog, cfg = cfg, locationSet = locationSet,
    )

    private fun List<Recommendation>.byRule(rule: String) = filter { it.rule == rule }

    private fun ZonedDateTime.local(day: Int = 15, hour: Int, minute: Int = 0): ZonedDateTime =
        ZonedDateTime.of(2026, 6, day, hour, minute, 0, 0, tz)

    // ---------- метрики и окна ----------

    @Test
    fun metricsBasic() {
        val m = Rules.computeMetrics(testWeather(), TEST_SUMMER_NOW.atZone(tz), WateringConfig())
        assertEquals(15.0, m.tmin24h!!, 0.001)
        assertEquals(26.0, m.tmax24h!!, 0.001)
        assertEquals(0.0, m.precip12h, 0.001)
        assertFalse(m.rainSoon)
        assertNotNull(m.sprayWindow)
        assertEquals("Сегодня 18:00–22:00", m.sprayWindow!!.label)
    }

    @Test
    fun metricsRainSoon() {
        val weather = testWeather(overrides = hours(6..11) { rain(1.0, 75.0) })
        val m = Rules.computeMetrics(weather, TEST_SUMMER_NOW.atZone(tz), WateringConfig())
        assertEquals(6.0, m.precip12h, 0.001)
        assertEquals(75.0, m.prob12h, 0.001)
        assertTrue(m.rainSoon)
    }

    @Test
    fun sprayWindowMovesToTomorrowWhenEveningWindy() {
        val weather = testWeather(overrides = hours(12..16) { wind(8.0) })
        val m = Rules.computeMetrics(weather, TEST_SUMMER_NOW.atZone(tz), WateringConfig())
        assertEquals("Завтра 18:00–22:00", m.sprayWindow?.label)
    }

    @Test
    fun sprayWindowNoneWhenBothEveningsBad() {
        val overrides = hours(12..16) { wind(8.0) } + hours(36..40) { wind(8.0) }
        val m = Rules.computeMetrics(testWeather(overrides = overrides), TEST_SUMMER_NOW.atZone(tz), WateringConfig())
        assertNull(m.sprayWindow)
        assertTrue(m.sprayBlockReason.contains("ветер"))
    }

    @Test
    fun sprayWindowBlockedByNightRain() {
        val night = hours(16..19) { rain(1.2, 70.0) }
        val m = Rules.computeMetrics(testWeather(overrides = night), TEST_SUMMER_NOW.atZone(tz), WateringConfig())
        assertEquals("Завтра 18:00–22:00", m.sprayWindow?.label)
        val both = night + hours(40..43) { rain(1.2, 70.0) }
        val m2 = Rules.computeMetrics(testWeather(overrides = both), TEST_SUMMER_NOW.atZone(tz), WateringConfig())
        assertNull(m2.sprayWindow)
        assertTrue(m2.sprayBlockReason.contains("ночью"))
    }

    @Test
    fun sprayWindowBlockedByColdAndRain() {
        val cold = hours(12..16) { temp(4.0) } + hours(36..40) { temp(4.0) }
        val m = Rules.computeMetrics(testWeather(overrides = cold), TEST_SUMMER_NOW.atZone(tz), WateringConfig())
        assertNull(m.sprayWindow)
        assertTrue(m.sprayBlockReason.contains("температура"))
        val wet = hours(12..16) { rain(1.0, 80.0) } + hours(36..40) { rain(1.0, 80.0) }
        val m2 = Rules.computeMetrics(testWeather(overrides = wet), TEST_SUMMER_NOW.atZone(tz), WateringConfig())
        assertNull(m2.sprayWindow)
        assertTrue(m2.sprayBlockReason.contains("дождь") || m2.sprayBlockReason.contains("вероятность"))
    }

    @Test
    fun wateringWindowHelpers() {
        val zone = Zone()
        assertTrue(Rules.inWateringWindow(("06:30".let { ZonedDateTime.of(2026, 6, 15, 6, 30, 0, 0, tz) }), zone))
        assertFalse(Rules.inWateringWindow(ZonedDateTime.of(2026, 6, 15, 12, 0, 0, 0, tz), zone))
        assertFalse(Rules.inWateringWindow(ZonedDateTime.of(2026, 6, 15, 21, 0, 0, 0, tz), zone))
        assertEquals("сейчас (до 09:00)", Rules.nextWateringWindowLabel(ZonedDateTime.of(2026, 6, 15, 6, 30, 0, 0, tz), zone))
        assertEquals("сегодня 18:00–21:00", Rules.nextWateringWindowLabel(ZonedDateTime.of(2026, 6, 15, 12, 0, 0, 0, tz), zone))
        assertEquals("завтра 06:00–09:00", Rules.nextWateringWindowLabel(ZonedDateTime.of(2026, 6, 15, 22, 0, 0, 0, tz), zone))
        val midnight = Zone(window1Start = "22:00", window1End = "02:00", window2Start = "06:00", window2End = "07:00")
        assertTrue(Rules.inWateringWindow(ZonedDateTime.of(2026, 6, 15, 23, 0, 0, 0, tz), midnight))
        assertTrue(Rules.inWateringWindow(ZonedDateTime.of(2026, 6, 15, 1, 0, 0, 0, tz), midnight))
        assertFalse(Rules.inWateringWindow(ZonedDateTime.of(2026, 6, 15, 3, 0, 0, 0, tz), midnight))
    }

    // ---------- заморозки ----------

    @Test
    fun frostRuleAffectsOnlySensitivePlants() {
        val overrides = hours(16..26) { temp(-2.0) }
        val weather = testWeather(overrides = overrides)
        val cards = cardsFor(
            listOf(testPlant("apple"), testPlant("tomato", group = "vegetables"), testPlant("rose", group = "ornamental_shrubs"), testPlant("apricot")),
            weather = weather,
        )
        val frost = cards.byRule("frost")
        assertEquals(1, frost.size)
        val card = frost[0]
        assertEquals(1, card.priority)
        assertEquals("frost", card.category)
        assertEquals("cover", card.doneKind)
        assertEquals(setOf("tomato", "rose", "apricot"), card.plants.toSet())
        assertFalse(card.plants.contains("apple"))
        assertTrue(card.title.contains("−2 °C"))
        assertTrue(card.actions.any { it.lowercase().contains("укройте") })
        assertEquals("frost", cards[0].rule)
    }

    @Test
    fun noFrostWhenWarm() {
        val cards = cardsFor(listOf(testPlant("apple"), testPlant("tomato", group = "vegetables"), testPlant("rose", group = "ornamental_shrubs")))
        assertTrue(cards.byRule("frost").isEmpty())
    }

    @Test
    fun noFrostRuleInWinter() {
        val now = Instant.parse("2026-12-15T06:00:00Z")
        val weather = testWeather(nowUtc = now, tmin = -15.0, tmax = -8.0)
        val cards = cardsFor(listOf(testPlant("apple"), testPlant("tomato", group = "vegetables"), testPlant("rose", group = "ornamental_shrubs")), weather = weather, now = now)
        assertTrue(cards.byRule("frost").isEmpty())
    }

    // ---------- жара ----------

    @Test
    fun heatRuleSelectsSensitivePlants() {
        val weather = testWeather(tmin = 20.0, tmax = 33.0)
        val cards = cardsFor(
            listOf(testPlant("tomato", group = "vegetables", heatThreshold = 30.0), testPlant("apple", heatThreshold = 35.0), testPlant("hydrangea", group = "ornamental_shrubs", heatThreshold = 26.0)),
            weather = weather,
        )
        val heat = cards.byRule("heat")
        assertEquals(1, heat.size)
        val card = heat[0]
        assertEquals(2, card.priority)
        assertEquals(setOf("tomato", "hydrangea"), card.plants.toSet())
        assertFalse(card.plants.contains("apple"))
        assertTrue(card.title.contains("+33 °C"))
        assertTrue(card.actions.any { it.contains("Не подкармливайте") })
    }

    // ---------- полив ----------

    @Test
    fun wateringNeedCard() {
        val cards = cardsFor(listOf(testPlant("apple")), zones = listOf(zoneInput(moisture = 22.0, age = 5.0)))
        val watering = cards.byRule("watering_need")
        assertEquals(1, watering.size)
        val card = watering[0]
        assertEquals(1, card.priority)
        assertTrue(card.title.contains("Зона 1") && card.title.contains("22%"))
        assertTrue(card.detail.contains("Автополив включён"))
        assertEquals("сейчас (до 09:00)", card.timeWindow)
        assertNull(card.doneKind)
        assertTrue(card.detail.contains("на пороге или ниже"))
    }

    @Test
    fun wateringManualWhenAutoOffOrPaused() {
        val off = cardsFor(listOf(testPlant("apple")), zones = listOf(zoneInput(moisture = 22.0, auto = false)))
        assertTrue(off.byRule("watering_need")[0].detail.contains("выключен"))
        val paused = cardsFor(listOf(testPlant("apple")), zones = listOf(zoneInput(moisture = 22.0)), cfg = WateringConfig(enabled = false))
        assertTrue(paused.byRule("watering_need")[0].detail.contains("на паузе"))
    }

    @Test
    fun wateringNextWindowAfternoon() {
        val now = Instant.parse("2026-06-15T09:00:00Z") // 12:00 МСК
        val cards = cardsFor(listOf(testPlant("apple")), zones = listOf(zoneInput(moisture = 22.0)), weather = testWeather(nowUtc = now, tmin = 16.0, tmax = 27.0), now = now)
        assertEquals("сегодня 18:00–21:00", cards.byRule("watering_need")[0].timeWindow)
    }

    @Test
    fun rainSkipsWateringButNotVeryDrySoil() {
        val weather = testWeather(overrides = hours(6..11) { rain(1.5, 85.0) })
        val cards = cardsFor(listOf(testPlant("apple")), zones = listOf(zoneInput(moisture = 26.0)), weather = weather)
        assertTrue(cards.byRule("watering_need").isEmpty())
        val rainCards = cards.byRule("rain_skip_watering")
        assertEquals(1, rainCards.size)
        assertEquals(4, rainCards[0].priority)
        assertTrue(rainCards[0].detail.contains("9.0 мм"))
        val veryDry = cardsFor(listOf(testPlant("apple")), zones = listOf(zoneInput(moisture = 10.0)), weather = weather)
        assertEquals(1, veryDry.byRule("watering_need").size)
        assertTrue(veryDry.byRule("rain_skip_watering").isEmpty())
    }

    @Test
    fun wateringCardHiddenWhileWateringNow() {
        val cards = cardsFor(listOf(testPlant("apple")), zones = listOf(zoneInput(moisture = 22.0, wateringNow = true)))
        assertTrue(cards.byRule("watering_need").isEmpty())
        assertTrue(cards.byRule("rain_skip_watering").isEmpty())
        val cards2 = cardsFor(listOf(testPlant("apple")), zones = listOf(zoneInput(moisture = 22.0)))
        assertEquals(1, cards2.byRule("watering_need").size)
    }

    @Test
    fun overwaterCard() {
        val cards = cardsFor(listOf(testPlant("apple")), zones = listOf(zoneInput(moisture = 86.0)))
        val over = cards.byRule("overwater")
        assertEquals(1, over.size)
        assertEquals(2, over[0].priority)
        assertTrue(cards.byRule("watering_need").isEmpty())
    }

    @Test
    fun sensorStaleCard() {
        val cards = cardsFor(listOf(testPlant("apple")), zones = listOf(zoneInput(moisture = 20.0, age = 120.0)))
        assertEquals(1, cards.byRule("sensor_stale").size)
        assertTrue(cards.byRule("watering_need").isEmpty())
        assertTrue(cards.byRule("dry_period").isEmpty())
        assertTrue(cards.byRule("overwater").isEmpty())
    }

    @Test
    fun dryPeriodForecastWithoutSensor() {
        val weather = testWeather(tmin = 17.0, tmax = 28.0)
        val cards = cardsFor(listOf(testPlant("apple")), zones = listOf(zoneInput(moisture = null, age = null)), weather = weather)
        val dry = cards.byRule("dry_period")
        assertEquals(1, dry.size)
        assertEquals(3, dry[0].priority)
        assertTrue(dry[0].detail.contains("0.0 мм"))
        val rainyWeather = testWeather(tmin = 17.0, tmax = 28.0, overrides = hours(6..11) { rain(1.0, 70.0) })
        val cards2 = cardsFor(listOf(testPlant("apple")), zones = listOf(zoneInput(moisture = null, age = null)), weather = rainyWeather)
        assertTrue(cards2.byRule("dry_period").isEmpty())
    }

    @Test
    fun coolWeatherDoesNotTriggerDryPeriod() {
        val cards = cardsFor(listOf(testPlant("apple")), zones = listOf(zoneInput(moisture = null, age = null)), weather = testWeather(tmin = 10.0, tmax = 18.0))
        assertTrue(cards.byRule("dry_period").isEmpty())
    }

    // ---------- болезни и вредители ----------

    @Test
    fun fungalPreventionWithSprayWindow() {
        val weather = testWeather(overrides = hours(0..24) { humidity(92.0) })
        val cards = cardsFor(listOf(testPlant("tomato", group = "vegetables", diseaseRisk = "high"), testPlant("apple", diseaseRisk = "high")), weather = weather)
        val fungal = cards.byRule("fungal_prevention")
        assertEquals(1, fungal.size)
        val card = fungal[0]
        assertEquals(2, card.priority)
        assertEquals("treatment", card.doneKind)
        assertEquals("Сегодня 18:00–22:00", card.timeWindow)
        assertEquals(setOf("tomato", "apple"), card.plants.toSet())
        assertTrue(card.actions.any { it.lowercase().contains("по инструкции") })
    }

    @Test
    fun fungalPreventionRespectsRecentTreatment() {
        val weather = testWeather(overrides = hours(0..24) { humidity(92.0) })
        val plants = listOf(testPlant("tomato", group = "vegetables", diseaseRisk = "high"), testPlant("apple", diseaseRisk = "high"))
        val log = listOf(care("treatment", "tomato", 2.0))
        val cards = cardsFor(plants, weather = weather, careLog = log)
        val fungal = cards.byRule("fungal_prevention")
        assertEquals(1, fungal.size)
        assertEquals(listOf("apple"), fungal[0].plants)
        val log2 = log + care("treatment", "apple", 3.0)
        assertTrue(cardsFor(plants, weather = weather, careLog = log2).byRule("fungal_prevention").isEmpty())
        val old = listOf(care("treatment", "tomato", 11.0), care("treatment", "apple", 11.0))
        assertEquals(1, cardsFor(plants, weather = weather, careLog = old).byRule("fungal_prevention").size)
    }

    @Test
    fun fungalPreventionMediumRiskPriority() {
        val weather = testWeather(overrides = hours(0..24) { humidity(92.0) })
        val cards = cardsFor(listOf(testPlant("tomato", group = "vegetables", diseaseRisk = "medium")), weather = weather)
        assertEquals(3, cards.byRule("fungal_prevention")[0].priority)
    }

    @Test
    fun fungalPreventionWithoutSprayWindow() {
        val overrides = hours(0..24) { humidity(92.0) } + hours(12..16) { wind(8.0) } + hours(36..40) { wind(8.0) }
        val weather = testWeather(overrides = overrides)
        val cards = cardsFor(listOf(testPlant("tomato", group = "vegetables", diseaseRisk = "high"), testPlant("apple", diseaseRisk = "high")), weather = weather)
        assertTrue(cards.byRule("fungal_prevention").isEmpty())
        val fallback = cards.byRule("fungal_prevention_weather")
        assertEquals(1, fallback.size)
        assertEquals(3, fallback[0].priority)
        assertNull(fallback[0].doneKind)
        assertTrue(fallback[0].detail.contains("ветер"))
    }

    @Test
    fun noFungalCardWhenDry() {
        val cards = cardsFor(listOf(testPlant("tomato", group = "vegetables", diseaseRisk = "high"), testPlant("apple", diseaseRisk = "high")))
        assertTrue(cards.byRule("fungal_prevention").isEmpty())
        assertTrue(cards.byRule("fungal_prevention_weather").isEmpty())
    }

    @Test
    fun pestMonitorCard() {
        val cards = cardsFor(listOf(testPlant("apple"), testPlant("tomato", group = "vegetables")))
        val pest = cards.byRule("pest_monitor")
        assertEquals(1, pest.size)
        assertEquals(4, pest[0].priority)
        assertEquals(2, pest[0].plants.size)
        val detail = pest[0].detail.lowercase()
        assertTrue(detail.contains("осмотрите") && detail.contains("вредители активны"))
    }

    @Test
    fun pestMonitorSuppressedAfterTreatmentAndInCold() {
        val log = listOf(care("treatment", "apple", 2.0))
        val cards = cardsFor(listOf(testPlant("apple"), testPlant("tomato", group = "vegetables")), careLog = log)
        assertTrue(cards.byRule("pest_monitor").isEmpty())
        val cold = cardsFor(listOf(testPlant("apple"), testPlant("tomato", group = "vegetables")), weather = testWeather(tmin = 4.0, tmax = 11.0))
        assertTrue(cold.byRule("pest_monitor").isEmpty())
    }

    // ---------- подкормка и обрезка ----------

    private fun fertilizedPlant(id: String = "apple"): Plant = testPlant(
        id,
        fertilizing = listOf(Fertilizing(listOf(6), "Комплексное удобрение 20 г/м²", "рост и развитие")),
        seasonal = listOf(Seasonal(listOf(6), listOf("Подкормите растения комплексным удобрением", "Проверьте влажность почвы", "Удалите сорняки"))),
    )

    @Test
    fun feedingRule() {
        val cards = cardsFor(listOf(fertilizedPlant()))
        val feed = cards.byRule("feeding")
        assertEquals(1, feed.size)
        assertEquals(3, feed[0].priority)
        assertEquals("feeding", feed[0].doneKind)
        assertTrue(feed[0].detail.contains("Комплексное удобрение 20 г/м²"))
        assertFalse(feed[0].detail.contains("Ожидается дождь"))
        val seasonal = cards.byRule("seasonal")
        assertEquals(1, seasonal.size)
        assertFalse(seasonal[0].actions.any { it.lowercase().contains("подкорм") })
        assertEquals(2, seasonal[0].actions.size)
    }

    @Test
    fun feedingRainNoteAndSuppression() {
        val rainWeather = testWeather(overrides = hours(6..11) { rain(1.5, 80.0) })
        val cards = cardsFor(listOf(fertilizedPlant()), weather = rainWeather)
        assertTrue(cards.byRule("feeding")[0].detail.contains("Ожидается дождь"))
        val log = listOf(care("feeding", "apple", 3.0))
        val cards2 = cardsFor(listOf(fertilizedPlant()), weather = rainWeather, careLog = log)
        assertTrue(cards2.byRule("feeding").isEmpty())
        assertEquals(1, cards2.byRule("seasonal").size)
        val hot = cardsFor(listOf(fertilizedPlant()), weather = testWeather(tmin = 22.0, tmax = 34.0))
        assertTrue(hot.byRule("feeding").isEmpty())
    }

    @Test
    fun pruningRuleAndWeatherGuards() {
        val plant = testPlant("apple", pruningMonths = listOf(6), pruningHow = "Укоротите однолетние приросты на треть, удалите сухие ветви.")
        val cards = cardsFor(listOf(plant))
        val prune = cards.byRule("pruning")
        assertEquals(1, prune.size)
        assertEquals("pruning", prune[0].doneKind)
        assertEquals(3, prune[0].priority)
        assertTrue(prune[0].detail.contains("Укоротите"))
        val log = listOf(care("pruning", "apple", 5.0))
        assertTrue(cardsFor(listOf(plant), careLog = log).byRule("pruning").isEmpty())
        val frosty = testWeather(overrides = hours(14..23) { temp(-8.0) })
        assertTrue(cardsFor(listOf(plant), weather = frosty).byRule("pruning").isEmpty())
        val wet = testWeather(overrides = one(0) { rain(1.0, 90.0) })
        assertTrue(cardsFor(listOf(plant), weather = wet).byRule("pruning").isEmpty())
        val otherMonth = plant.copy(care = plant.care.copy(pruning = plant.care.pruning.copy(whenMonths = listOf(3, 4))))
        assertTrue(cardsFor(listOf(otherMonth)).byRule("pruning").isEmpty())
    }

    // ---------- сезонные работы и служебные карточки ----------

    @Test
    fun seasonalTasksForCurrentMonth() {
        val plant = testPlant("apple", seasonal = listOf(Seasonal(listOf(6, 7), listOf("Задача июня один", "Задача июня два")), Seasonal(listOf(9), listOf("Сентябрьская задача"))))
        val cards = cardsFor(listOf(plant))
        val seasonal = cards.byRule("seasonal")
        assertEquals(1, seasonal.size)
        assertEquals(listOf("Задача июня один", "Задача июня два"), seasonal[0].actions)
        assertTrue(seasonal[0].title.contains("июнь"))
    }

    @Test
    fun emptyGardenAndMissingLocation() {
        val empty = Rules.buildRecommendations(plants = emptyList(), zones = emptyList(), weather = testWeather(), now = TEST_SUMMER_NOW, tzName = tzName)
        assertEquals(1, empty.byRule("garden_empty").size)
        val plants = listOf(EnginePlant(1, testPlant("apple"), 1, "Зона 1"))
        val cards2 = Rules.buildRecommendations(plants = plants, zones = listOf(zoneInput()), weather = null, weatherError = "нет связи", now = TEST_SUMMER_NOW, tzName = tzName, locationSet = false)
        assertEquals(1, cards2.byRule("setup_location").size)
        assertTrue(cards2.byRule("weather_unavailable").isEmpty())
        val cards3 = Rules.buildRecommendations(plants = plants, zones = listOf(zoneInput()), weather = null, weatherError = "нет связи", now = TEST_SUMMER_NOW, tzName = tzName)
        val unavailable = cards3.byRule("weather_unavailable")
        assertEquals(1, unavailable.size)
        assertEquals(2, unavailable[0].priority)
        assertTrue(unavailable[0].detail.contains("нет связи"))
        assertEquals(1, cards3.byRule("watering_need").size) // полив по датчику работает и без погоды
    }

    @Test
    fun staleWeatherWarning() {
        val weather = testWeather()
        weather.addProperty("fetched_at", TimeUtil.iso(TEST_SUMMER_NOW.minusSeconds(3 * 3600)))
        weather.addProperty("expires_at", TimeUtil.iso(TEST_SUMMER_NOW.minusSeconds(2 * 3600)))
        val cards = cardsFor(listOf(testPlant("apple", diseaseRisk = "high")), weather = weather)
        val warn = cards.byRule("weather_stale")
        assertEquals(1, warn.size)
        assertEquals(4, warn[0].priority)
        assertTrue(warn[0].title.contains("устарел"))
    }

    @Test
    fun summaryCounts() {
        val cards = cardsFor(listOf(testPlant("apple")), zones = listOf(zoneInput(moisture = 22.0)))
        val s = Rules.summarize(cards)
        assertEquals(cards.size, s["total"])
        @Suppress("UNCHECKED_CAST")
        val bp = s["by_priority"] as Map<String, Int>
        assertEquals(cards.size, bp.values.sum())
        assertEquals(cards[0].title, s["most_important"])
        assertTrue((bp["1"] ?: 0) >= 1)
    }
}
