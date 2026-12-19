package ru.sadok.app

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Форматирование и разбор времени. В БД и API время хранится в UTC как ISO-8601 со смещением +00:00. */
object TimeUtil {
    private val ISO_OFFSET: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx")
    private val HHMM: DateTimeFormatter = DateTimeFormatter.ofPattern("H:mm")

    fun iso(instant: Instant): String = ISO_OFFSET.format(instant.atOffset(ZoneOffset.UTC))

    fun parseInstant(value: String?): Instant? {
        if (value.isNullOrBlank()) return null
        val s = value.trim()
        return try {
            OffsetDateTime.parse(s).toInstant()
        } catch (e: Exception) {
            try {
                Instant.parse(s)
            } catch (e2: Exception) {
                try {
                    LocalDateTime.parse(s.replace("Z", "")).toInstant(ZoneOffset.UTC)
                } catch (e3: Exception) {
                    null
                }
            }
        }
    }

    /** Разбор локального «наивного» времени из ответа Open-Meteo: 2026-06-15T06:00. */
    fun parseLocalNaive(value: String): LocalDateTime? = try {
        LocalDateTime.parse(value.take(19))
    } catch (e: Exception) {
        try {
            LocalDateTime.parse(value.take(16))
        } catch (e2: Exception) {
            null
        }
    }

    fun zoneOf(name: String?): ZoneId = try {
        if (name.isNullOrBlank()) ZoneId.of("Europe/Moscow") else ZoneId.of(name)
    } catch (e: Exception) {
        ZoneOffset.ofHours(3)
    }

    fun parseHhMm(value: String?, default: LocalTime): LocalTime = try {
        if (value.isNullOrBlank()) default else LocalTime.parse(value.trim(), HHMM)
    } catch (e: Exception) {
        default
    }

    fun monthName(month: Int): String = listOf(
        "", "январь", "февраль", "март", "апрель", "май", "июнь",
        "июль", "август", "сентябрь", "октябрь", "ноябрь", "декабрь",
    )[month.coerceIn(1, 12)]

    fun weekdayShort(date: LocalDate): String = when (date.dayOfWeek) {
        DayOfWeek.MONDAY -> "Пн"
        DayOfWeek.TUESDAY -> "Вт"
        DayOfWeek.WEDNESDAY -> "Ср"
        DayOfWeek.THURSDAY -> "Чт"
        DayOfWeek.FRIDAY -> "Пт"
        DayOfWeek.SATURDAY -> "Сб"
        DayOfWeek.SUNDAY -> "Вс"
    }
}

/** Метки времени в формате ЧЧ:ММ. */
fun LocalDateTime.hhmm(): String = "%02d:%02d".format(hour, minute)

/** Длительность в секундах → «1 мин 30 с». */
fun secLabel(sec: Int): String {
    val s = sec.coerceAtLeast(0)
    if (s < 60) return "$s с"
    val m = s / 60
    val rest = s % 60
    return if (rest > 0) "$m мин $rest с" else "$m мин"
}

/** Температура: +28°, −3°, 0°. */
fun fmtTemp(value: Double?): String {
    if (value == null || value.isNaN()) return "—"
    val r = Math.round(value)
    return when {
        r > 0 -> "+$r°"
        r < 0 -> "−${-r}°"
        else -> "0°"
    }
}

fun fmtC(value: Double?): String {
    if (value == null || value.isNaN()) return "—"
    val r = Math.round(value)
    return when {
        r > 0 -> "+$r °C"
        r < 0 -> "−${-r} °C"
        else -> "0 °C"
    }
}

fun fmtNum(value: Double?, digits: Int = 0): String {
    if (value == null || value.isNaN()) return "—"
    if (digits > 0) {
        // фиксированное число знаков после запятой — как в Python-версии («9.0», «0.0»)
        return String.format(java.util.Locale.US, "%.${digits}f", value)
    }
    return Math.round(value).toString()
}

fun russianPlural(n: Int, one: String, few: String, many: String): String {
    val n10 = n % 10
    val n100 = n % 100
    return when {
        n10 == 1 && n100 != 11 -> one
        n10 in 2..4 && n100 !in 12..14 -> few
        else -> many
    }
}
