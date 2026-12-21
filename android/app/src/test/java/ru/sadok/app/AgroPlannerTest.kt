package ru.sadok.app

import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime

class AgroPlannerTest {
    private val classes: List<AgroClass> by lazy {
        val f = assetFile("classes_ru.json")
        AgroKnowledge.parse(f.readText(Charsets.UTF_8))
    }

    private fun assetFile(name: String): File {
        val candidates = listOf(File("src/main/assets/agro/$name"), File("app/src/main/assets/agro/$name"))
        return candidates.firstOrNull { it.exists() } ?: error("Не найден ассет agro/$name")
    }

    private fun cls(label: String): AgroClass = classes.first { it.label == label }

    /** Нормализованный ответ Open-Meteo — тот же формат, что кладёт в кеш WeatherRepository.normalize. */
    private fun weather(
        startDate: String = "2026-07-10",
        days: Int = 7,
        tmin: (Int) -> Double = { 14.0 },
        tmax: (Int) -> Double = { 24.0 },
        precipSum: (Int) -> Double = { 0.0 },
        precipProb: (Int) -> Double = { 10.0 },
        windMax: (Int) -> Double = { 3.0 },
        code: Int = 1,
        hourTemp: ((Int) -> Double)? = null,
        hourPrecip: (Int) -> Double = { 0.0 },
        hourProb: (Int) -> Double = { 10.0 },
        hourWind: (Int) -> Double = { 2.0 },
    ): JsonObject {
        val daily = JsonArray()
        val hourly = JsonArray()
        val base = LocalDate.parse(startDate)
        for (i in 0 until days) {
            val d = base.plusDays(i.toLong())
            daily.add(
                jsonObjectOf(
                    "date" to d.toString(), "temp_max" to tmax(i), "temp_min" to tmin(i),
                    "precip_sum" to precipSum(i), "precip_prob_max" to precipProb(i), "wind_max" to windMax(i),
                    "weather_code" to code,
                ),
            )
            val mid = (tmin(i) + tmax(i)) / 2.0
            for (h in 0..23) {
                hourly.add(
                    jsonObjectOf(
                        "time" to d.atTime(h, 0).toString().take(16),
                        "temperature_2m" to (hourTemp?.invoke(h) ?: mid),
                        "precip" to hourPrecip(h), "precip_prob" to hourProb(h),
                        "wind_speed" to hourWind(h), "weather_code" to code,
                    ),
                )
            }
        }
        return jsonObjectOf("hourly" to hourly, "daily" to daily)
    }

    private fun day(plan: JsonObject, i: Int): JsonObject = plan.arr("days")!![i].asJsonObject

    private fun tasks(plan: JsonObject, i: Int): List<JsonObject> =
        day(plan, i).arr("tasks")!!.map { it.asJsonObject }

    private fun hasTask(plan: JsonObject, i: Int, kind: String): Boolean = tasks(plan, i).any { it.str("kind") == kind }

    private fun taskText(plan: JsonObject, i: Int, kind: String): String =
        tasks(plan, i).filter { it.str("kind") == kind }.joinToString(" | ") { (it.str("title") ?: "") + ": " + (it.str("detail") ?: "") }

    private fun notes(plan: JsonObject): String = plan.arr("notes")!!.joinToString("\n") { it.asString }

    private fun allTaskTexts(plan: JsonObject): String =
        (0 until AgroPlanner.HORIZON_DAYS).joinToString("\n") { i ->
            tasks(plan, i).joinToString("\n") { (it.str("title") ?: "") + ": " + (it.str("detail") ?: "") }
        }

    /* ---------------- разбор прогноза ---------------- */

    @Test
    fun parseForecastReadsDailyAndHourly() {
        val forecast = AgroPlanner.parseForecast(weather())
        assertEquals(7, forecast.size)
        val d0 = forecast[0]
        assertEquals(LocalDate.parse("2026-07-10"), d0.date)
        assertEquals(14.0, d0.tmin!!, 0.001)
        assertEquals(24.0, d0.tmax!!, 0.001)
        assertEquals(24, d0.hours.size)
        assertEquals(0, d0.hours[0].time.hour)
        assertEquals(19.0, d0.hours[0].temp!!, 0.001)
        assertTrue(d0.description.isNotBlank())
        assertTrue(d0.emoji.isNotBlank())
    }

    @Test
    fun parseForecastHandlesMissingWeather() {
        assertTrue(AgroPlanner.parseForecast(null).isEmpty())
        assertTrue(AgroPlanner.parseForecast(JsonObject()).isEmpty())
    }

    /* ---------------- окно обработки ---------------- */

    @Test
    fun sprayWindowMorningThenEveningThenClosed() {
        val d = AgroPlanner.parseForecast(weather())[0]
        assertEquals("утро (07:00–10:00)", AgroPlanner.findSprayWindow(d, LocalDateTime.parse("2026-07-10T05:00")))
        assertEquals("вечер (18:00–21:00)", AgroPlanner.findSprayWindow(d, LocalDateTime.parse("2026-07-10T11:00")))
        assertNull(AgroPlanner.findSprayWindow(d, LocalDateTime.parse("2026-07-10T21:00")))
    }

    @Test
    fun sprayWindowRejectsRainWindColdAndHighProbability() {
        val now = LocalDateTime.parse("2026-07-10T11:00") // утро уже прошло, проверяем вечер
        val windy = AgroPlanner.parseForecast(weather(hourWind = { if (it == 19) 7.0 else 2.0 }))[0]
        assertNull(AgroPlanner.findSprayWindow(windy, now))

        val rainy = AgroPlanner.parseForecast(weather(precipSum = { 5.0 }))[0]
        assertNull(AgroPlanner.findSprayWindow(rainy, now))

        val cold = AgroPlanner.parseForecast(weather(hourTemp = { 4.0 }))[0]
        assertNull(AgroPlanner.findSprayWindow(cold, now))

        val hot = AgroPlanner.parseForecast(weather(hourTemp = { 30.0 }))[0]
        assertNull(AgroPlanner.findSprayWindow(hot, now))

        val rainyHour = AgroPlanner.parseForecast(weather(hourPrecip = { if (it == 19) 0.5 else 0.0 }))[0]
        assertNull(AgroPlanner.findSprayWindow(rainyHour, now))

        val likelyRain = AgroPlanner.parseForecast(weather(hourProb = { if (it == 19) 80.0 else 10.0 }))[0]
        assertNull(AgroPlanner.findSprayWindow(likelyRain, now))
    }

    @Test
    fun sprayWindowRejectsRainInHoursAfterTreatment() {
        val d = AgroPlanner.parseForecast(
            weather(
                precipSum = { 0.0 },
                hourPrecip = { if (it == 22) 3.0 else 0.0 },
            ),
        )[0]
        // Вечернее окно 18–21: через час после обработки ливень 2 мм/ч (за 4 часа ≥ 3 мм)
        assertNull(AgroPlanner.findSprayWindow(d, LocalDateTime.parse("2026-07-10T11:00")))
    }

    /* ---------------- план: открытый грунт, лето ---------------- */

    @Test
    fun summerOutdoorPlanSchedulesTreatmentFeedWaterAndControl() {
        // День 0 дождливый (8 мм), дни 1–6 сухие и тёплые
        val forecast = AgroPlanner.parseForecast(
            weather(
                startDate = "2026-07-10",
                tmin = { 15.0 },
                tmax = { if (it == 0) 18.0 else 27.0 },
                precipSum = { if (it == 0) 8.0 else 0.0 },
            ),
        )
        val now = LocalDateTime.parse("2026-07-10T09:00")
        val c = cls("Tomato___Late_blight")
        val plan = AgroPlanner.build(c, AgroMode.OUTDOOR, now, forecast, "Москва")

        assertEquals("outdoor", plan.str("mode"))
        assertEquals("summer", plan.str("season"))
        assertTrue(plan.bool("has_weather")!!)
        assertEquals("Москва", plan.str("place"))
        assertEquals(7, plan.arr("days")!!.size())
        assertEquals("Сегодня", day(plan, 0).str("day_label"))
        assertEquals("Завтра", day(plan, 1).str("day_label"))

        // День 0: санитарные меры, без обработки (дождь)
        assertTrue(tasks(plan, 0).isNotEmpty())
        assertFalse(hasTask(plan, 0, "treat"))
        // Обработка — в первое подходящее окно (день 1, утро), с шагом препарата
        assertTrue(hasTask(plan, 1, "treat"))
        val treatText = taskText(plan, 1, "treat")
        assertTrue(treatText.contains("Ревус") || treatText.contains("Профит Голд") || treatText.contains("Ордан"))
        assertTrue(treatText.contains("Окно по погоде"))
        val treatTask = tasks(plan, 1).first { it.str("kind") == "treat" }
        assertEquals("утро (07:00–10:00)", treatTask.str("window"))
        assertEquals("2026-07-11", plan.str("treatment_date"))
        assertEquals("2026-07-16", plan.str("repeat_date"))

        // Контроль/повтор через 5 дней после обработки
        assertTrue(hasTask(plan, 6, "control"))
        assertTrue(taskText(plan, 6, "control").contains("повтор"))

        // Подкормка через 2 дня после обработки
        assertTrue(hasTask(plan, 3, "feed"))
        val feedText = taskText(plan, 3, "feed")
        assertTrue(feedText.contains("Акварин") || feedText.contains("Кристалон"))
        assertTrue(feedText.contains("после обработки"))

        // Полив — после двух сухих дней (день 2), под корень
        assertTrue(hasTask(plan, 2, "water"))
        val waterText = taskText(plan, 2, "water")
        assertTrue(waterText.contains("под корень"))
        assertTrue(waterText.contains("не смачивая листья"))

        // Никаких «зимних» заметок летом
        assertFalse(notes(plan).contains("период покоя"))
        assertFalse(notes(plan).contains("недоступен"))
    }

    @Test
    fun treatmentIsNotScheduledAfterItsWindowHasPassedToday() {
        // День 0 сухой, но сейчас 21:30 — окна на сегодня уже нет, обработка уходит на завтра
        val forecast = AgroPlanner.parseForecast(weather(startDate = "2026-07-10"))
        val now = LocalDateTime.parse("2026-07-10T21:30")
        val plan = AgroPlanner.build(cls("Tomato___Late_blight"), AgroMode.OUTDOOR, now, forecast, "Москва")
        assertFalse(hasTask(plan, 0, "treat"))
        assertTrue(hasTask(plan, 1, "treat"))
        assertEquals("2026-07-11", plan.str("treatment_date"))
    }

    /* ---------------- план: зима, открытый грунт ---------------- */

    @Test
    fun winterOutdoorPlanNotesDormancyAndOffersIndoorTreatment() {
        val forecast = AgroPlanner.parseForecast(
            weather(startDate = "2026-12-21", tmin = { -8.0 }, tmax = { -1.0 }, windMax = { 4.0 }),
        )
        val now = LocalDateTime.parse("2026-12-21T12:00")
        val plan = AgroPlanner.build(cls("Tomato___Late_blight"), AgroMode.OUTDOOR, now, forecast, "Москва")

        assertEquals("winter", plan.str("season"))
        assertTrue(plan.bool("has_weather")!!)
        // Заморозки зимой не дают окна для обработки на улице
        assertTrue(plan.get("treatment_date") == null || plan.get("treatment_date").isJsonNull)
        assertFalse((0 until 7).any { hasTask(plan, it, "treat") && tasks(plan, it).first { t -> t.str("kind") == "treat" }.str("window") != null })
        // Но в карточке дня 0 есть рекомендация обработать в помещении/теплице
        assertTrue(hasTask(plan, 0, "treat"))
        assertTrue(taskText(plan, 0, "treat").contains("в теплице или дома"))
        assertTrue(notes(plan).contains("период покоя"))
        assertTrue(notes(plan).contains("Обработка на открытом грунте не запланирована"))
        // Полив и подкормки на улице зимой не планируются
        assertFalse((0 until 7).any { hasTask(plan, it, "water") || hasTask(plan, it, "feed") })
    }

    @Test
    fun winterOutdoorPerennialGetsSnowAndFrostTasks() {
        val forecast = AgroPlanner.parseForecast(
            weather(
                startDate = "2026-12-21",
                tmin = { if (it == 2) -18.0 else -9.0 },
                tmax = { -4.0 },
                precipSum = { if (it == 1) 6.0 else 0.0 },
                code = 73,
            ),
        )
        val plan = AgroPlanner.build(
            cls("Apple___healthy"), AgroMode.OUTDOOR, LocalDateTime.parse("2026-12-21T12:00"), forecast, "Москва",
        )
        assertTrue(hasTask(plan, 1, "snow"))
        assertTrue(taskText(plan, 1, "snow").contains("Стряхните снег"))
        assertTrue(hasTask(plan, 2, "cold"))
        assertTrue(taskText(plan, 2, "cold").contains("Мороз"))
        // Для однолетника (томат) зимой таких задач на улице нет
        val tomatoPlan = AgroPlanner.build(
            cls("Tomato___healthy"), AgroMode.OUTDOOR, LocalDateTime.parse("2026-12-21T12:00"), forecast, "Москва",
        )
        assertFalse(hasTask(tomatoPlan, 1, "snow"))
        assertFalse(hasTask(tomatoPlan, 2, "cold"))
    }

    /* ---------------- план: теплица / дом ---------------- */

    @Test
    fun indoorWinterPlanTreatsTodayFeedsInTwoDaysAndWaters() {
        val forecast = AgroPlanner.parseForecast(
            weather(startDate = "2026-12-21", tmin = { -6.0 }, tmax = { 2.0 }, precipSum = { 3.0 }),
        )
        val now = LocalDateTime.parse("2026-12-21T12:00")
        val plan = AgroPlanner.build(cls("Tomato___Late_blight"), AgroMode.INDOOR, now, forecast, "Москва")

        assertEquals("indoor", plan.str("mode"))
        assertEquals("В теплице / дома", plan.str("mode_label"))
        assertTrue(hasTask(plan, 0, "treat"))
        val t = tasks(plan, 0).first { it.str("kind") == "treat" }
        assertEquals("вечер (18:00–21:00)", t.str("window"))
        assertTrue((t.str("detail") ?: "").contains("в помещении или теплице"))
        assertEquals("2026-12-21", plan.str("treatment_date"))
        assertEquals("2026-12-26", plan.str("repeat_date"))

        // Подкормка через 2 дня после обработки, без оглядки на мороз
        assertTrue(hasTask(plan, 2, "feed"))
        assertTrue(taskText(plan, 2, "feed").contains("Акварин") || taskText(plan, 2, "feed").contains("Кристалон"))

        // Полив в помещении: день 1 и день 4
        assertTrue(hasTask(plan, 1, "water"))
        assertTrue(hasTask(plan, 4, "water"))
        assertFalse(hasTask(plan, 2, "water"))

        // Ночные заморозки — закрыть теплицу на ночь
        assertTrue(hasTask(plan, 0, "cold"))
        assertTrue(taskText(plan, 0, "cold").contains("Закройте теплицу"))
        // Уличных «снежных» задач и заметок о периоде покоя в режиме теплицы нет
        assertFalse(hasTask(plan, 0, "snow"))
        assertFalse(notes(plan).contains("период покоя"))
    }

    @Test
    fun indoorPlanAfterLateEveningMovesTreatmentToTomorrow() {
        val forecast = AgroPlanner.parseForecast(weather(startDate = "2026-12-21", tmin = { 3.0 }, tmax = { 8.0 }))
        val plan = AgroPlanner.build(
            cls("Tomato___Late_blight"), AgroMode.INDOOR, LocalDateTime.parse("2026-12-21T22:10"), forecast, "Москва",
        )
        assertFalse(hasTask(plan, 0, "treat"))
        assertTrue(hasTask(plan, 1, "treat"))
        assertEquals("2026-12-22", plan.str("treatment_date"))
        // Подкормка = день обработки + 2
        assertTrue(hasTask(plan, 3, "feed"))
    }

    @Test
    fun indoorHeatAddsVentilationTask() {
        val forecast = AgroPlanner.parseForecast(weather(startDate = "2026-07-10", tmin = { 21.0 }, tmax = { 31.0 }))
        val plan = AgroPlanner.build(
            cls("Tomato___healthy"), AgroMode.INDOOR, LocalDateTime.parse("2026-07-10T09:00"), forecast, "Москва",
        )
        assertTrue((0 until 7).any { hasTask(plan, it, "air") })
        assertTrue(taskText(plan, 0, "air").contains("Проветрите теплицу"))
    }

    /* ---------------- план: здоровое растение, весна ---------------- */

    @Test
    fun healthySpringPlanHasInspectFeedAndWeatherAlerts() {
        val forecast = AgroPlanner.parseForecast(
            weather(
                startDate = "2026-05-10",
                tmin = { if (it == 1) -1.5 else 6.0 },
                tmax = { if (it == 2) 31.0 else 20.0 },
                precipSum = { if (it == 3) 20.0 else 0.0 },
            ),
        )
        val now = LocalDateTime.parse("2026-05-10T09:00")
        val plan = AgroPlanner.build(cls("Apple___healthy"), AgroMode.OUTDOOR, now, forecast, "Тверь")

        assertEquals("spring", plan.str("season"))
        // День 0 — плановый осмотр; обработки нет
        assertTrue(hasTask(plan, 0, "inspect"))
        assertFalse((0 until 7).any { hasTask(plan, it, "treat") })
        assertTrue(plan.get("treatment_date") == null || plan.get("treatment_date").isJsonNull)
        // Подкормка на 2-й день (сухой)
        assertTrue(hasTask(plan, 2, "feed"))
        assertTrue(taskText(plan, 2, "feed").contains("Азофоску") || taskText(plan, 2, "feed").contains("Акварином"))
        // Заморозок ночью, жара и сильный дождь
        assertTrue(hasTask(plan, 1, "frost"))
        assertTrue(taskText(plan, 1, "frost").contains("Заморозок"))
        assertTrue(hasTask(plan, 2, "heat"))
        assertTrue(taskText(plan, 2, "heat").contains("Жара"))
        assertTrue(hasTask(plan, 3, "rain"))
        assertTrue(taskText(plan, 3, "rain").contains("Сильные дожди"))
        // При жаре 31° обработка не ставится, но здоровому она и не нужна
        assertFalse(hasTask(plan, 0, "water"))
    }

    @Test
    fun feedingShiftsFromRainyDayToNextDryDay() {
        // День 2 (куда попадает подкормка) дождливый, день 3 сухой → перенос на день 3
        val forecast = AgroPlanner.parseForecast(
            weather(startDate = "2026-05-10", precipSum = { if (it == 2) 12.0 else 0.0 }, precipProb = { if (it == 2) 90.0 else 10.0 }),
        )
        val plan = AgroPlanner.build(
            cls("Apple___healthy"), AgroMode.OUTDOOR, LocalDateTime.parse("2026-05-10T09:00"), forecast, "Тверь",
        )
        assertFalse(hasTask(plan, 2, "feed"))
        assertTrue(hasTask(plan, 3, "feed"))
    }

    @Test
    fun mineralFeedIsSkippedWhenWholeWeekIsRainy() {
        val forecast = AgroPlanner.parseForecast(weather(startDate = "2026-05-10", precipSum = { 6.0 }))
        val plan = AgroPlanner.build(
            cls("Apple___healthy"), AgroMode.OUTDOOR, LocalDateTime.parse("2026-05-10T09:00"), forecast, "Тверь",
        )
        assertFalse((0 until 7).any { hasTask(plan, it, "feed") })
        assertTrue(notes(plan).contains("Подкормка отложена"))
    }

    /* ---------------- план без прогноза ---------------- */

    @Test
    fun noWeatherBuildsSeasonalPlanAndExplainsIt() {
        val now = LocalDateTime.parse("2026-07-10T09:00")
        val healthy = AgroPlanner.build(cls("Apple___healthy"), AgroMode.OUTDOOR, now, emptyList(), null)
        assertFalse(healthy.bool("has_weather")!!)
        assertNull(healthy.str("place"))
        assertTrue(notes(healthy).contains("недоступен"))
        assertFalse(hasTask(healthy, 0, "water"))
        assertTrue(hasTask(healthy, 2, "feed"))
        assertEquals(false, day(healthy, 0).bool("has_weather"))
        assertTrue(healthy.arr("notes")!!.size() >= 1)

        val sick = AgroPlanner.build(cls("Tomato___Late_blight"), AgroMode.OUTDOOR, now, emptyList(), null)
        assertTrue(hasTask(sick, 0, "treat"))
        assertTrue(taskText(sick, 0, "treat").contains("нет данных прогноза погоды"))
        assertFalse((0 until 7).any { hasTask(sick, it, "feed") })
        assertTrue(notes(sick).contains("Обработка на открытом грунте не запланирована"))
    }

    @Test
    fun indoorHealthyPlantIsNotFedInWinter() {
        val forecast = AgroPlanner.parseForecast(weather(startDate = "2026-12-21", tmin = { 2.0 }, tmax = { 8.0 }))
        val plan = AgroPlanner.build(
            cls("Tomato___healthy"), AgroMode.INDOOR, LocalDateTime.parse("2026-12-21T12:00"), forecast, "Москва",
        )
        assertFalse((0 until 7).any { hasTask(plan, it, "feed") })
        assertTrue(notes(plan).contains("не подкармливают"))
    }

    @Test
    fun outdoorHealthyPlantIsNotFedInLateAutumnAndGetsSummerTipInJuly() {
        val october = AgroPlanner.parseForecast(weather(startDate = "2026-10-15", tmin = { 6.0 }, tmax = { 13.0 }))
        val planOct = AgroPlanner.build(
            cls("Tomato___healthy"), AgroMode.OUTDOOR, LocalDateTime.parse("2026-10-15T09:00"), october, "Москва",
        )
        assertFalse((0 until 7).any { hasTask(planOct, it, "feed") })
        assertTrue(notes(planOct).contains("Поздней осенью"))

        val july = AgroPlanner.parseForecast(weather(startDate = "2026-07-10", tmin = { 16.0 }, tmax = { 26.0 }))
        val planJul = AgroPlanner.build(
            cls("Tomato___healthy"), AgroMode.OUTDOOR, LocalDateTime.parse("2026-07-10T09:00"), july, "Москва",
        )
        assertTrue(hasTask(planJul, 2, "feed"))
        val feedJul = taskText(planJul, 2, "feed")
        assertTrue(feedJul, feedJul.contains("цветения") && !feedJul.contains("Весной"))
    }

    @Test
    fun springHealthyTomatoUsesSpringFeedingTip() {
        val may = AgroPlanner.parseForecast(weather(startDate = "2026-05-10", tmin = { 8.0 }, tmax = { 18.0 }))
        val plan = AgroPlanner.build(
            cls("Tomato___healthy"), AgroMode.OUTDOOR, LocalDateTime.parse("2026-05-10T09:00"), may, "Москва",
        )
        assertTrue(hasTask(plan, 2, "feed"))
        val feed = taskText(plan, 2, "feed")
        assertTrue(feed, feed.contains("Весной") && feed.contains("Азофоск"))
    }

    @Test
    fun libraryDiseaseWithoutProductGetsCareStepsAndCustomFeedTip() {
        val forecast = AgroPlanner.parseForecast(weather(startDate = "2026-07-10", tmin = { 16.0 }, tmax = { 26.0 }))
        val libClass = AgroClass(
            label = "lib:tomato:disease:Фитофтороз",
            crop = "Томат", cropLatin = "Solanum lycopersicum", plantId = "tomato",
            condition = "Фитофтороз", kind = "disease",
            summary = "Быстро развивается во влажную погоду.",
            symptoms = "Бурые пятна на листьях и плодах.",
            treatment = listOf("Срежьте поражённые листья и уничтожьте их.", "Проветрите посадки и не допускайте застоя воды у корней.", "Полейте под корень по мере подсыхания почвы."),
            prevention = listOf("Соблюдайте севооборот.", "Мульчируйте почву."),
            fertilizing = listOf("Акварин — подкормка по инструкции"),
        )
        val plan = AgroPlanner.build(
            libClass, AgroMode.OUTDOOR, LocalDateTime.parse("2026-07-10T09:00"), forecast, "Москва",
            feedTipOverride = "Акварин — поддержите растения после лечения",
        )
        // Нет разрешённого препарата защиты → нет окна опрыскивания, но шаги лечения есть в день 0
        assertTrue(plan.get("treatment_date") == null || plan.get("treatment_date").isJsonNull)
        assertFalse((0 until 7).any { hasTask(plan, it, "treat") && tasks(plan, it).first { t -> t.str("kind") == "treat" }.str("window") != null })
        assertTrue(hasTask(plan, 0, "treat"))
        val care = taskText(plan, 0, "treat")
        assertTrue(care, care.contains("Лечение растения") && care.contains("Проветрите посадки"))
        // Подкормка — на 2-й день, текст из переданного совета, без «после обработки»
        assertTrue(hasTask(plan, 2, "feed"))
        val feed = taskText(plan, 2, "feed")
        assertTrue(feed, feed.contains("Акварин — поддержите растения после лечения"))
        assertFalse(feed, feed.contains("после обработки"))
    }

    @Test
    fun deficiencyKindSkipsChemicalWindowAndFeedsNextDay() {
        val forecast = AgroPlanner.parseForecast(weather(startDate = "2026-07-10", tmin = { 16.0 }, tmax = { 26.0 }))
        val defClass = AgroClass(
            label = "lib:tomato:deficiency:Хлороз", crop = "Томат", cropLatin = "Solanum lycopersicum", plantId = "tomato",
            condition = "Хлороз (дефицит железа)", kind = "deficiency",
            summary = "Молодые листья желтеют при нехватке железа.",
            symptoms = "Межжилковый хлороз молодых листьев.",
            treatment = listOf("Проверьте полив и кислотность почвы.", "Опрыскайте листья Хелатом железа по инструкции производителя."),
            prevention = listOf("Не переувлажняйте почву."),
            fertilizing = listOf("Хелат железа — при хлорозе листьев"),
        )
        val plan = AgroPlanner.build(
            defClass, AgroMode.OUTDOOR, LocalDateTime.parse("2026-07-10T09:00"), forecast, "Москва",
            feedTipOverride = "Хелат железа — опрыскайте листья по инструкции",
        )
        assertTrue(hasTask(plan, 0, "inspect"))
        assertTrue(taskText(plan, 0, "inspect").contains("Осмотр и уход при дефиците"))
        assertFalse((0 until 7).any { hasTask(plan, it, "treat") })
        assertTrue(hasTask(plan, 1, "feed"))
        assertTrue(taskText(plan, 1, "feed").contains("Подкормка при дефиците"))
        assertTrue(taskText(plan, 1, "feed").contains("Хелат железа — опрыскайте листья"))
        assertTrue(plan.get("treatment_date") == null || plan.get("treatment_date").isJsonNull)
    }

    @Test
    fun libraryCropRequirementsShapeWeatherTasksAndSoilNote() {
        // Хвойное из знаний агронома: морозостойкое (не тревожим при −2), но теплолюбивое к жаре выше +26 и кислым почвам
        val conifer = AgroClass(
            label = "lib:spruce_blue:healthy", crop = "Ель колючая (голубая)", cropLatin = "Picea pungens", plantId = "spruce_blue",
            condition = "Здоровое растение", kind = "healthy", summary = "Хвойное дерево.", symptoms = "",
            treatment = listOf("Поливайте в засуху под корень.", "Мульчируйте корой.", "Готовьте к зиме."),
            prevention = listOf("Не загущайте посадки."), fertilizing = listOf("Акварин — весной"),
            frostC = -38.0, heatC = 26.0, phMin = 5.0, phMax = 6.5, phLabel = "слабокислая",
            careTip = "Мульчируйте приствольный круг корой или хвойным опадом.",
        )
        val forecast = AgroPlanner.parseForecast(
            weather(startDate = "2026-05-10", tmin = { if (it == 1) -2.0 else 6.0 }, tmax = { if (it == 2) 27.0 else 18.0 }),
        )
        val plan = AgroPlanner.build(conifer, AgroMode.OUTDOOR, LocalDateTime.parse("2026-05-10T09:00"), forecast, "Москва")
        // −2 °C для ели колючей не заморозок (порог −6), а +27 °C уже выше heat_c = 26 → задача «Жара»
        assertFalse(hasTask(plan, 1, "frost"))
        assertTrue(hasTask(plan, 2, "heat"))
        assertTrue(taskText(plan, 2, "heat").contains("плохо переносит жару выше +26°"))
        assertTrue(notes(plan), notes(plan).contains("слабокислая") && notes(plan).contains("Мульчируйте приствольный круг корой"))

        // Теплолюбивый томат из библиотеки: заморозок −1 °C — тревога, жара +29 °C — ещё нет (heat_c = 32)
        val tomato = AgroClass(
            label = "lib:tomato:healthy", crop = "Томат", cropLatin = "Solanum lycopersicum", plantId = "tomato",
            condition = "Здоровое растение", kind = "healthy", summary = "Томат.", symptoms = "",
            treatment = listOf("Поливайте под корень."), prevention = listOf("Севооборот."),
            fertilizing = listOf("Акварин — при цветении"), frostC = 0.0, heatC = 32.0,
        )
        val f2 = AgroPlanner.parseForecast(weather(startDate = "2026-05-10", tmin = { if (it == 1) -1.0 else 6.0 }, tmax = { if (it == 2) 29.0 else 20.0 }))
        val plan2 = AgroPlanner.build(tomato, AgroMode.OUTDOOR, LocalDateTime.parse("2026-05-10T09:00"), f2, "Москва")
        assertTrue(hasTask(plan2, 1, "frost"))
        assertFalse(hasTask(plan2, 2, "heat"))
    }

    @Test
    fun emptyDayGetsHumanEmptyNote() {
        val forecast = AgroPlanner.parseForecast(
            weather(startDate = "2026-12-21", tmin = { -12.0 }, tmax = { -5.0 }),
        )
        // Здоровый однолетник зимой на улице: только осмотр в день 0, остальные дни пустые
        val plan = AgroPlanner.build(
            cls("Tomato___healthy"), AgroMode.OUTDOOR, LocalDateTime.parse("2026-12-21T12:00"), forecast, "Москва",
        )
        assertTrue(tasks(plan, 1).isEmpty())
        assertNotNull(day(plan, 1).str("empty_note"))
        assertTrue((day(plan, 1).str("empty_note") ?: "").contains("Плановых работ нет"))
        // В JSON пустой день отдаётся null-заметкой только если задачи есть
        assertNull(day(plan, 0).str("empty_note"))
    }

    @Test
    fun generatedLabelAndDatesAreFilled() {
        val forecast = AgroPlanner.parseForecast(weather(startDate = "2026-07-10"))
        val plan = AgroPlanner.build(
            cls("Apple___healthy"), AgroMode.OUTDOOR, LocalDateTime.parse("2026-07-10T08:05"), forecast, "Москва",
        )
        assertEquals("10.07 08:05", plan.str("generated_label"))
        assertEquals("10.07", day(plan, 0).str("date_label"))
        assertEquals("11.07", day(plan, 1).str("date_label"))
        assertEquals("2026-07-10", day(plan, 0).str("date"))
        assertEquals("2026-07-16", day(plan, 6).str("date"))
        assertTrue(day(plan, 0).bool("is_today")!!)
        assertFalse(day(plan, 1).bool("is_today")!!)
        assertNotNull(day(plan, 0).str("emoji"))
        assertNotNull(day(plan, 0).str("description"))
    }
}
