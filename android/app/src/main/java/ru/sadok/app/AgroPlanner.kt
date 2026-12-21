package ru.sadok.app

import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import java.time.LocalDate
import java.time.LocalDateTime

/** Час прогноза (локальное время сада). */
data class AgroHour(
    val time: LocalDateTime,
    val temp: Double?,
    val precip: Double,
    val precipProb: Double?,
    val wind: Double?,
)

/** День прогноза в виде, удобном для планировщика агронома. */
data class AgroDayWeather(
    val date: LocalDate,
    val tmin: Double?,
    val tmax: Double?,
    val precipSum: Double,
    val precipProb: Double?,
    val windMax: Double?,
    val code: Int?,
    val hours: List<AgroHour> = emptyList(),
) {
    val description: String get() = PlantLibrary.weatherCodeInfo(code).first
    val emoji: String get() = PlantLibrary.weatherCodeInfo(code).second
}

/** Где растёт растение: открытый грунт или помещение/теплица. */
enum class AgroMode(val key: String, val label: String) {
    OUTDOOR("outdoor", "На участке"),
    INDOOR("indoor", "В теплице / дома");

    companion object {
        fun parse(value: String?): AgroMode = if (value == "indoor") INDOOR else OUTDOOR
    }
}

enum class AgroSeason(val key: String, val label: String) {
    WINTER("winter", "Зима"),
    SPRING("spring", "Весна"),
    SUMMER("summer", "Лето"),
    AUTUMN("autumn", "Осень"),
}

/**
 * Планировщик агронома: расписывает уход по дням на 7 дней вперёд с учётом диагноза,
 * сезона и прогноза погоды в точке сада. Чистые функции — тестируются JVM-тестами.
 */
object AgroPlanner {
    const val HORIZON_DAYS = 7

    private const val SPRAY_MIN_T = 8.0
    private const val SPRAY_MAX_T = 26.0
    private const val SPRAY_MAX_WIND = 5.0
    private const val SPRAY_MAX_PRECIP_H = 0.3
    private const val SPRAY_MAX_PROB_H = 50.0

    private val SPRAY_WINDOWS: List<Pair<String, IntArray>> = listOf(
        "утро (07:00–10:00)" to intArrayOf(7, 8, 9),
        "вечер (18:00–21:00)" to intArrayOf(18, 19, 20),
    )

    /** Культуры, зимующие в открытом грунте (для зимних погодных задач). */
    private val PERENNIAL_CROPS = setOf("apple", "blueberry", "cherry", "grapes", "peach", "raspberry", "strawberry")

    /* ---------------- разбор прогноза ---------------- */

    fun parseForecast(weather: JsonObject?): List<AgroDayWeather> {
        if (weather == null) return emptyList()
        val hoursByDate = HashMap<LocalDate, MutableList<AgroHour>>()
        weather.arr("hourly")?.forEach { el ->
            if (!el.isJsonObject) return@forEach
            val h = el.asJsonObject
            val time = TimeUtil.parseLocalNaive(h.str("time") ?: "") ?: return@forEach
            hoursByDate.getOrPut(time.toLocalDate()) { ArrayList() }.add(
                AgroHour(
                    time = time,
                    temp = h.dbl("temperature_2m"),
                    precip = h.dbl("precip") ?: 0.0,
                    precipProb = h.dbl("precip_prob"),
                    wind = h.dbl("wind_speed"),
                ),
            )
        }
        val out = ArrayList<AgroDayWeather>()
        weather.arr("daily")?.forEach { el ->
            if (!el.isJsonObject) return@forEach
            val d = el.asJsonObject
            val date = try {
                LocalDate.parse(d.str("date") ?: "")
            } catch (e: Exception) {
                return@forEach
            }
            out.add(
                AgroDayWeather(
                    date = date,
                    tmin = d.dbl("temp_min"),
                    tmax = d.dbl("temp_max"),
                    precipSum = d.dbl("precip_sum") ?: 0.0,
                    precipProb = d.dbl("precip_prob_max"),
                    windMax = d.dbl("wind_max"),
                    code = d.int("weather_code"),
                    hours = hoursByDate[date] ?: emptyList(),
                ),
            )
        }
        return out.sortedBy { it.date }
    }

    fun seasonOf(month: Int): AgroSeason = when (month) {
        12, 1, 2 -> AgroSeason.WINTER
        3, 4, 5 -> AgroSeason.SPRING
        6, 7, 8 -> AgroSeason.SUMMER
        else -> AgroSeason.AUTUMN
    }

    /** Лучшее сухое безветренное окно дня для обработки (только будущие часы). */
    fun findSprayWindow(day: AgroDayWeather, now: LocalDateTime): String? {
        if (day.precipSum >= 3.0) return null
        val byHour = day.hours.associateBy { it.time.hour }
        for ((label, hours) in SPRAY_WINDOWS) {
            var ok = true
            var checked = 0
            for (h in hours) {
                val at = day.date.atTime(h, 0)
                // окно должно начинаться не раньше чем через час после «сейчас» (время на подготовку)
                if (!at.isAfter(now.plusMinutes(30))) continue
                val hd = byHour[h]
                if (hd == null) {
                    ok = false; break
                }
                checked++
                val t = hd.temp
                val wind = hd.wind
                if (t == null || t < SPRAY_MIN_T || t > SPRAY_MAX_T) {
                    ok = false; break
                }
                if (wind == null || wind > SPRAY_MAX_WIND) {
                    ok = false; break
                }
                if (hd.precip > SPRAY_MAX_PRECIP_H) {
                    ok = false; break
                }
                if ((hd.precipProb ?: 0.0) > SPRAY_MAX_PROB_H) {
                    ok = false; break
                }
            }
            if (!ok || checked == 0) continue
            val lastH = hours.last()
            var afterPrecip = 0.0
            var afterProb = 0.0
            for (k in 1..4) {
                val hd = byHour[lastH + k] ?: continue
                afterPrecip += hd.precip
                afterProb = maxOf(afterProb, hd.precipProb ?: 0.0)
            }
            if (afterPrecip >= 3.0 || afterProb > 60.0) continue
            return label
        }
        return null
    }

    /* ---------------- сборка плана ---------------- */

    fun build(
        agroClass: AgroClass,
        mode: AgroMode,
        now: LocalDateTime,
        forecast: List<AgroDayWeather>,
        place: String?,
        feedTipOverride: String? = null,
    ): JsonObject {
        val today = now.toLocalDate()
        val byDate = forecast.associateBy { it.date }
        val windowDays = (0 until HORIZON_DAYS).map { i ->
            val date = today.plusDays(i.toLong())
            date to byDate[date]
        }
        val hasWeather = windowDays.any { it.second != null }
        val season = seasonOf(today.monthValue)
        val indoor = mode == AgroMode.INDOOR
        val winterOutdoor = !indoor && season == AgroSeason.WINTER
        val healthy = agroClass.kind == "healthy"
        val deficiency = agroClass.kind == "deficiency"
        // Химическая обработка по погоде нужна только для болезни/вредителя; дефицит лечится уходом и подкормкой
        val needsTreatment = !healthy && !deficiency
        val productStep = if (needsTreatment) AgroKnowledge.treatmentProductStep(agroClass) else null
        val feedTip = feedTipOverride ?: AgroKnowledge.fertilizingStep(agroClass, today.monthValue)
        val notes = ArrayList<String>()

        val tasks: List<MutableList<JsonObject>> = List(HORIZON_DAYS) { ArrayList() }

        /* 1. Сегодня: осмотр / санитарные меры */
        if (healthy) {
            tasks[0].add(
                task(
                    "inspect", "🔍", "Плановый осмотр",
                    "Растение выглядит здоровым. Осмотрите нижнюю сторону листьев и верхушки побегов — ранние признаки болезней и вредителей; уберите сорняки рядом.",
                ),
            )
        } else if (deficiency) {
            val careStep = agroClass.treatment.firstOrNull { !AgroKnowledge.mentionsProtection(it) }
                ?: "Проверьте свет, полив и кислотность почвы; устраните причину дефицита и внесите подкормку по инструкции."
            tasks[0].add(task("inspect", "🔍", "Осмотр и уход при дефиците", careStep))
        } else {
            val sanitary = agroClass.treatment.firstOrNull { it != productStep && !AgroKnowledge.mentionsProduct(it) }
            val (icon, title, fallback) = when (agroClass.kind) {
                "pest" -> Triple("🔍", "Осмотр и удаление вредителя", "Осмотрите нижнюю сторону листьев и молодые побеги, удалите колонии вредителя и сильно поражённые листья; изолируйте растение.")
                else -> Triple("🧹", "Изоляция и санитарные меры", "Отделите растение от здоровых. Срежьте и уничтожьте поражённые листья и побеги (не в компост), продезинфицируйте инструмент.")
            }
            tasks[0].add(task(if (agroClass.kind == "pest") "inspect" else "sanitize", icon, title, sanitary ?: fallback))
        }

        /* 2. Обработка: ближайшее подходящее окно по погоде */
        var treatDay: Int? = null
        var treatWindow: String? = null
        var noWindowReason: String? = null
        if (needsTreatment && productStep != null) {
            if (indoor) {
                if (now.hour < 21) {
                    treatDay = 0
                    treatWindow = if (now.hour < 18) "вечер (18:00–21:00)" else "в ближайшие часы"
                } else {
                    treatDay = 1
                    treatWindow = "вечер (18:00–21:00)"
                }
            } else {
                for (i in 0 until HORIZON_DAYS) {
                    val fd = windowDays[i].second ?: continue
                    val w = findSprayWindow(fd, now)
                    if (w != null) {
                        treatDay = i
                        treatWindow = w
                        break
                    }
                }
                if (treatDay == null) {
                    noWindowReason = noWindowReason(windowDays.map { it.second }, hasWeather)
                }
            }
            val td = treatDay
            if (td != null) {
                val fd = windowDays[td].second
                val detail = if (indoor) {
                    "$productStep Обработайте в помещении или теплице, соблюдая меры безопасности."
                } else {
                    "$productStep Окно по погоде: $treatWindow, ${weatherBrief(fd)}."
                }
                tasks[td].add(task("treat", "🧪", if (indoor) "Обработка в помещении / теплице" else "Обработка растения", detail, treatWindow))
            } else {
                val where = if (indoor) "" else " На открытом грунте подходящего окна на 7 дней нет ($noWindowReason). Если растение в теплице или дома — обработайте там сегодня; на улице дождитесь температуры не ниже +$SPRAY_MIN_T °C без дождя и сильного ветра."
                tasks[0].add(
                    task(
                        "treat", "🧪", "Обработка — в помещении или по погоде",
                        "$productStep$where",
                    ),
                )
            }
        } else if (needsTreatment) {
            // В лечении нет разрешённого препарата из справочника — даём шаги ухода/лечения без окна опрыскивания
            val sanitary = agroClass.treatment.firstOrNull { !AgroKnowledge.mentionsProtection(it) }
            val steps = agroClass.treatment.filter { it != sanitary && !AgroKnowledge.mentionsProtection(it) }.take(2)
            if (steps.isNotEmpty()) {
                tasks[0].add(task("treat", "🧪", "Лечение растения", steps.joinToString(" ")))
            }
        }

        /* 3. Контроль после обработки (через 5 дней) */
        if (needsTreatment) {
            val td = treatDay
            if (td != null && td + 5 < HORIZON_DAYS) {
                val control = agroClass.treatment.firstOrNull { it.contains("повтор", ignoreCase = true) }
                    ?: "Осмотрите растение через 5 дней после обработки. Если симптомы сохраняются — повторите обработку по инструкции производителя, чередуя препараты."
                tasks[td + 5].add(task("control", "👁", "Контроль и повторная обработка", control))
            }
        }

        /* 4. Подкормка (совет подбирается по сезону месяца или передан явно) */
        val lateAutumn = today.monthValue == 10 || today.monthValue == 11
        if (!indoor && lateAutumn && healthy && !winterOutdoor) {
            // Осенью совета с фосфорно-калием для этой культуры может не быть — тогда просто не подкармливаем
            notes.add("Поздней осенью здоровые растения не подкармливают — идёт подготовка к зиме (советы по удобрениям остаются в карточке диагноза).")
        }
        if (feedTip != null) {
            if (winterOutdoor) {
                // Общий зимний вывод добавится ниже одной заметкой (без дублей)
            } else if (indoor && season == AgroSeason.WINTER && healthy) {
                notes.add("Зимой в помещении или теплице здоровые растения обычно не подкармливают — возобновите подкормки с началом роста (весной), по инструкции к удобрению.")
            } else if (!indoor && lateAutumn && healthy) {
                // уже отмечено выше: осенняя подкормка здоровых растений не планируется
            } else {
                var fdIdx: Int? = when {
                    needsTreatment -> if (indoor) (treatDay ?: 0) + 2 else (treatDay?.plus(2) ?: if (productStep == null) 2 else -1)
                    deficiency -> 1
                    indoor -> 1
                    else -> 2
                }
                if (fdIdx != null && fdIdx in 0 until HORIZON_DAYS) {
                    // outdoors сдвигаем подкормку с дождливого дня на ближайший сухой
                    if (!indoor) {
                        var shifted: Int? = null
                        for (i in fdIdx until HORIZON_DAYS) {
                            val fd = windowDays[i].second
                            if (fd == null) {
                                if (hasWeather) continue
                                shifted = i; break
                            }
                            val wet = fd.precipSum >= 3.0 || ((fd.precipProb ?: 0.0) >= 70.0 && fd.precipSum >= 0.5)
                            if (!wet) {
                                shifted = i; break
                            }
                        }
                        fdIdx = shifted
                    }
                    if (fdIdx == null) {
                        notes.add("Подкормка отложена: в ближайшие дни дожди — подкормите по сухой почве, когда установится сухая погода.")
                    } else {
                        val i = fdIdx
                        val fd = windowDays[i].second
                        val detail = buildString {
                            append(feedTip)
                            if (needsTreatment && productStep != null) append(" Проводите после обработки, по влажной почве, не по листьям.")
                            if (!indoor && fd != null) append(" Погода: ${weatherBrief(fd)}.")
                        }
                        tasks[i].add(
                            task(
                                "feed", "🌿",
                                when {
                                    needsTreatment -> "Поддерживающая подкормка"
                                    deficiency -> "Подкормка при дефиците"
                                    indoor -> "Подкормка в помещении / теплице"
                                    else -> "Подкормка"
                                },
                                detail,
                                if (indoor) "утро" else "утро или вечер",
                            ),
                        )
                    }
                } else if (needsTreatment && treatDay == null && productStep != null) {
                    notes.add("Поддерживающая подкормка — после обработки (см. «Подкормка» в диагнозе).")
                }
            }
        }
        /* 5. Полив */
        if (indoor) {
            var day = 1
            while (day < HORIZON_DAYS) {
                val fd = windowDays[day].second
                val hot = fd?.tmax != null && fd.tmax >= 24.0
                val detail = if (fd != null && fd.tmax != null) {
                    "Проверьте почву на глубине 2–3 см: при сухости полейте тёплой водой под корень. Ожидается до ${fmtTemp(fd.tmax)}${if (hot) " — в жару проверяйте чаще и проветривайте" else ""}."
                } else {
                    "Проверьте почву на глубине 2–3 см: при сухости полейте тёплой водой под корень, не по листьям."
                }
                tasks[day].add(task("water", "💧", "Полив и осмотр почвы", detail, "утро"))
                day += 3
            }
        } else if (season != AgroSeason.WINTER) {
            var dryDays = 0
            for (i in 1 until HORIZON_DAYS) {
                val fd = windowDays[i].second ?: continue
                if (fd.precipSum >= 3.0) {
                    dryDays = 0
                    continue
                }
                if (fd.precipSum < 1.0) dryDays++
                if (dryDays >= 2 && fd.tmax != null && fd.tmax >= 15.0) {
                    val detail = buildString {
                        append("Дождей нет $dryDays дн., ожидается до ${fmtTemp(fd.tmax)}. Полейте под корень утром или вечером (5–10 л на куст/м²)")
                        if (needsTreatment) append(", не смачивая листья")
                        append(".")
                    }
                    tasks[i].add(task("water", "💧", "Полив", detail, "утро или вечер"))
                    dryDays = 0
                }
            }
        }

        /* 6. Погодные задачи и предупреждения */
        for (i in 0 until HORIZON_DAYS) {
            val fd = windowDays[i].second ?: continue
            val tmin = fd.tmin
            val tmax = fd.tmax
            if (indoor) {
                if (tmin != null && tmin <= 0.0) {
                    tasks[i].add(
                        task(
                            "cold", "🥶", "Закройте теплицу на ночь (${fmtTemp(tmin)})",
                            "Ночью ожидается ${fmtC(tmin)} — закройте форточки и двери, проверьте укрытие; растения у холодного стекла отодвиньте вглубь.",
                        ),
                    )
                }
                if (tmax != null && tmax >= 28.0) {
                    tasks[i].add(
                        task(
                            "air", "🪟", "Проветрите теплицу (${fmtTemp(tmax)})",
                            "Днём до ${fmtC(tmax)} — откройте двери/форточки для проветривания, избегая сквозняка; полейте утром.",
                        ),
                    )
                }
                continue
            }
            // открытый грунт
            if (season == AgroSeason.WINTER) {
                if (PERENNIAL_CROPS.contains(agroClass.plantId)) {
                    if (fd.precipSum >= 3.0) {
                        tasks[i].add(
                            task(
                                "snow", "🌨️", "Стряхните снег с ветвей и укрытий",
                                "Ожидается ${fmtNum(fd.precipSum, 0)} мм осадков — аккуратно стряхните мокрый снег, чтобы не сломались побеги, и подсыпьте снег к приствольному кругу.",
                            ),
                        )
                    }
                    if (tmin != null && tmin <= -15.0) {
                        tasks[i].add(
                            task(
                                "cold", "🥶", "Мороз ${fmtTemp(tmin)} — проверьте укрытие",
                                "Проверьте снежный покров и укрытие: подсыпьте снег, при оголённых корнях укройте приствольный круг лапником или агроволокном.",
                            ),
                        )
                    }
                }
                continue
            }
            val frostC = agroClass.frostC
            val frostAlertBelow = when {
                frostC == null -> 0.0
                frostC >= 0.0 -> frostC + 0.5
                frostC <= -30.0 -> -6.0
                frostC <= -20.0 -> -3.0
                else -> 0.0
            }
            if (tmin != null && tmin <= frostAlertBelow && (season == AgroSeason.SPRING || season == AgroSeason.AUTUMN)) {
                val hardy = frostC != null && frostC <= -15.0
                val detail = if (hardy) {
                    "Ночью ожидается ${fmtC(tmin)}: взрослое растение морозостойко, но молодым побегам и распустившимся цветкам может повредить заморозок — укройте их спанбондом или лапником; горшечные перенесите в тепло."
                } else {
                    "Укройте теплолюбивые растения спанбондом или лапником на ночь; горшечные перенесите в тепло. Накануне вечером полейте — влажная почва остывает медленнее."
                }
                tasks[i].add(
                    task(
                        "frost", "🥶", "Заморозок ночью (${fmtTemp(tmin)})",
                        detail,
                    ),
                )
            }
            val heatLimit = agroClass.heatC ?: 30.0
            if (tmax != null && tmax >= heatLimit) {
                val heatPrefix = if (agroClass.heatC != null) "Культура плохо переносит жару выше ${fmtTemp(heatLimit)} — " else ""
                tasks[i].add(
                    task(
                        "heat", "🔥", "Жара ${fmtTemp(tmax)}",
                        "${heatPrefix}полейте утром до 10:00 или вечером после 18:00, замульчируйте почву и притените в полдень. Не опрыскивайте в жару.",
                    ),
                )
            }
            if (fd.precipSum >= 15.0) {
                tasks[i].add(
                    task(
                        "rain", "🌧️", "Сильные дожди (${fmtNum(fd.precipSum, 0)} мм)",
                        "Проверьте дренаж и уберите лишнюю воду у корней" +
                            (if (needsTreatment) "; не допускайте застоя воды и смачивания листьев" else "") +
                            ". После дождя осмотрите листья — сырость способствует грибным болезням.",
                    ),
                )
            }
        }

        /* 7. Заметки (в т.ч. кислотность/уход из расширенных агротребований культуры) */
        val phMinVal = agroClass.phMin
        val phMaxVal = agroClass.phMax
        if (phMinVal != null && phMaxVal != null) {
            val tip = agroClass.careTip?.takeIf { it.isNotBlank() }?.let { " $it" } ?: ""
            notes.add("Почва для культуры: ${agroClass.phLabel ?: "pH"} (pH ${fmtNum(phMinVal, 1)}–${fmtNum(phMaxVal, 1)}).$tip")
        }
        val tdFinal = treatDay
        if (needsTreatment && productStep != null && tdFinal == null && !indoor) {
            notes.add("Обработка на открытом грунте не запланирована: $noWindowReason. Обработайте растение в помещении или теплице, либо повторите план, когда потеплеет.")
        }
        if (winterOutdoor) {
            val fd0 = windowDays[0].second
            val weatherPart = if (fd0?.tmax != null) {
                " на улице днём ${fmtTemp(fd0.tmax)}" + (fd0.tmin?.let { ", ночью ${fmtTemp(it)}" } ?: "") + "."
            } else "."
            notes.add("Сейчас период покоя открытого грунта (${season.label.lowercase()}): обработки, полив и подкормки на улице не планируются$weatherPart Если растение в теплице или дома — переключите место и обновите план.")
        }
        if (!hasWeather) {
            notes.add("Прогноз погоды недоступен — план составлен по сезону, без привязки к погоде. Проверьте место сада в «Настройках» и обновите план.")
        } else {
            val daysWithWeather = windowDays.count { it.second != null }
            if (daysWithWeather < HORIZON_DAYS) notes.add("Прогноз есть на $daysWithWeather ${russianDays(daysWithWeather)} из $HORIZON_DAYS — остальные дни без погодных задач.")
        }

        /* 8. Сборка JSON */
        val daysArr = JsonArray()
        for (i in 0 until HORIZON_DAYS) {
            val (date, fd) = windowDays[i]
            val dayLabel = when (i) {
                0 -> "Сегодня"
                1 -> "Завтра"
                else -> TimeUtil.weekdayShort(date)
            }
            val weekday = TimeUtil.weekdayShort(date)
            val tasksArr = JsonArray()
            tasks[i].forEach { tasksArr.add(it) }
            val o = jsonObjectOf(
                "date" to date.toString(),
                "day_label" to dayLabel,
                "weekday" to weekday,
                "date_label" to "%02d.%02d".format(date.dayOfMonth, date.monthValue),
                "has_weather" to (fd != null),
                "tmin" to fd?.tmin,
                "tmax" to fd?.tmax,
                "precip" to fd?.precipSum,
                "precip_prob" to fd?.precipProb,
                "wind" to fd?.windMax,
                "code" to fd?.code,
                "emoji" to (fd?.emoji ?: "📅"),
                "description" to (fd?.description ?: "нет прогноза"),
                "tasks" to tasksArr,
                "empty_note" to if (tasksArr.size() == 0) "Плановых работ нет — наблюдайте за растением." else null,
                "is_today" to (i == 0),
            )
            daysArr.add(o)
        }
        val notesArr = JsonArray()
        notes.forEach { notesArr.add(it) }
        return jsonObjectOf(
            "mode" to mode.key,
            "mode_label" to mode.label,
            "horizon_days" to HORIZON_DAYS,
            "has_weather" to hasWeather,
            "place" to place,
            "source" to if (hasWeather) "Open-Meteo" else null,
            "season" to season.key,
            "season_label" to season.label,
            "generated_label" to "%02d.%02d %02d:%02d".format(today.dayOfMonth, today.monthValue, now.hour, now.minute),
            "generated_iso" to now.withSecond(0).withNano(0).toString(),
            "treatment_date" to (tdFinal?.let { windowDays[it].first.toString() } ?: JsonNull.INSTANCE),
            "repeat_date" to (tdFinal?.takeIf { it + 5 < HORIZON_DAYS }?.let { windowDays[it + 5].first.toString() } ?: JsonNull.INSTANCE),
            "days" to daysArr,
            "notes" to notesArr,
        )
    }

    private fun task(kind: String, icon: String, title: String, detail: String, window: String? = null): JsonObject =
        jsonObjectOf(
            "kind" to kind,
            "icon" to icon,
            "title" to title,
            "detail" to detail,
            "window" to window,
        )

    private fun weatherBrief(fd: AgroDayWeather?): String {
        if (fd == null) return "прогноз уточняется"
        val tempPart = if (fd.tmin != null && fd.tmax != null) "${fmtTemp(fd.tmin)}…${fmtTemp(fd.tmax)}" else "температура н/д"
        val rainPart = "осадки ${fmtNum(fd.precipSum, 1)} мм"
        val windPart = if (fd.windMax != null) ", ветер до ${fmtNum(fd.windMax, 0)} м/с" else ""
        return "$tempPart, $rainPart$windPart"
    }

    private fun noWindowReason(days: List<AgroDayWeather?>, hasWeather: Boolean): String {
        if (!hasWeather) return "нет данных прогноза погоды"
        val ds = days.filterNotNull()
        if (ds.isEmpty()) return "нет данных прогноза погоды"
        val cold = ds.count { (it.tmax ?: 0.0) < SPRAY_MIN_T }
        val wet = ds.count { it.precipSum >= 3.0 }
        val blanks = ds.count { it.tmax == null && it.precipSum < 3.0 }
        return when {
            blanks >= ds.size / 2 && cold == 0 && wet == 0 -> "в прогнозе нет данных о температуре и ветре"
            cold >= ds.size - 1 -> "по прогнозу холоднее +${SPRAY_MIN_T.toInt()} °C"
            wet >= ds.size - 1 -> "по прогнозу дожди или снег"
            cold >= ds.size / 2 -> "большую часть недели холоднее +${SPRAY_MIN_T.toInt()} °C"
            wet > 0 && cold > 0 -> "дожди и прохладная погода"
            else -> "нет сухого безветренного окна (дождь, ветер или температура вне +${SPRAY_MIN_T.toInt()}…+${SPRAY_MAX_T.toInt()} °C)"
        }
    }

    private fun russianDays(n: Int): String = russianPlural(n, "день", "дня", "дней")

    /** Локальное «сейчас» в часовом поясе сада. */
    fun localNow(now: java.time.Instant, tz: String?): LocalDateTime =
        now.atZone(TimeUtil.zoneOf(tz)).toLocalDateTime()

    /** Ближайшие 7 дат от today (для тестов/интерфейса). */
    fun dates(from: LocalDate): List<LocalDate> = (0 until HORIZON_DAYS).map { from.plusDays(it.toLong()) }
}
