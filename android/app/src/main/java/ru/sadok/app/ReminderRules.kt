package ru.sadok.app

import java.time.Instant
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

/**
 * Напоминания о делах в саду: чистая логика (без Android), пригодная для JVM-тестов.
 *
 * Задача напоминания строится из карточек рекомендаций [Rules.buildRecommendations]:
 *  - полив зоны, если ручной полив актуален и у зоны нет активного автополива;
 *  - обработка / подкормка / обрезка / укрытие по карточкам с [Recommendation.doneKind].
 *
 * Ключ задачи стабилен и не зависит от порядка карточек и позиционного id рекомендации:
 * `"<kind>:<target>:<deadline UTC ISO>"`.
 */
data class ReminderTask(
    val key: String,
    val kind: String,
    val rule: String,
    val target: String,
    val plantIds: List<String>,
    val zoneId: Int?,
    val title: String,
    val body: String,
    val localDate: String,
    val notifyAt: Instant,
    val hourNotifyAt: Instant,
    val deadlineAt: Instant,
)

/** Строка таблицы reminders (SQLite). Время — ISO UTC строки. */
data class ReminderRow(
    val key: String,
    val kind: String,
    val rule: String?,
    val target: String?,
    val plantIds: List<String>,
    val zoneId: Int?,
    val title: String,
    val body: String,
    val localDate: String,
    val notifyAt: String,
    val hourNotifyAt: String,
    val deadlineAt: String,
    val status: String,
    val notifiedFirstAt: String?,
    val notifiedHourAt: String?,
    val notifiedOverdueAt: String?,
    val completedAt: String?,
    val createdAt: String,
) {
    val done: Boolean get() = status == "completed"
    val pending: Boolean get() = status == "pending"
    val anyNotified: Boolean get() = notifiedFirstAt != null || notifiedHourAt != null || notifiedOverdueAt != null

    fun toTask(): ReminderTask = ReminderTask(
        key = key, kind = kind, rule = rule ?: "", target = target ?: "", plantIds = plantIds, zoneId = zoneId,
        title = title, body = body, localDate = localDate,
        notifyAt = Instant.parse(notifyAt), hourNotifyAt = Instant.parse(hourNotifyAt), deadlineAt = Instant.parse(deadlineAt),
    )
}

/** Этап уведомления по задаче напоминания. */
enum class ReminderStage { FIRST, HOUR, OVERDUE }

/** Чистая машина состояний уведомлений: что (если что-то) отправить сейчас. */
object ReminderDispatch {
    /**
     * Возвращает этап, который нужно отправить в момент [now], или null.
     * Флаги (`notifiedFirstAt` и т.п.) — ISO-строки из БД (null — ещё не отправляли).
     */
    fun stage(
        task: ReminderTask,
        status: String,
        notifiedFirstAt: String?,
        notifiedHourAt: String?,
        notifiedOverdueAt: String?,
        now: Instant,
        tzName: String? = null,
        enabled: Boolean = true,
    ): ReminderStage? {
        if (!enabled) return null
        if (status != "pending") return null
        if (now.isBefore(task.notifyAt)) return null
        if (now.isBefore(task.hourNotifyAt)) {
            return if (notifiedFirstAt == null) ReminderStage.FIRST else null
        }
        if (now.isBefore(task.deadlineAt)) {
            // В последний час: если первое ещё не отправляли — отправляем только «через час»
            // (движок выставит оба флага), иначе — «через час», если ещё не отправляли.
            return if (notifiedHourAt == null) ReminderStage.HOUR else null
        }
        // Дедлайн прошёл: одно догоняющее уведомление, только если ничего ещё не отправляли
        // и всё ещё идёт тот же локальный день задачи.
        if (notifiedFirstAt == null && notifiedHourAt == null && notifiedOverdueAt == null) {
            val zone = TimeUtil.zoneOf(tzName)
            val today = now.atZone(zone).toLocalDate().toString()
            if (today == task.localDate) return ReminderStage.OVERDUE
        }
        return null
    }
}

object ReminderRules {
    private val KIND_LABELS = mapOf(
        "watering" to "Полив",
        "treatment" to "Обработка",
        "feeding" to "Подкормка",
        "pruning" to "Обрезка",
        "cover" to "Укрытие",
    )
    private val DONE_KINDS = setOf("treatment", "feeding", "pruning", "cover")
    private val RANGE_RE = Regex("(\\d{1,2}):(\\d{2})\\s*[–—-]\\s*(\\d{1,2}):(\\d{2})")
    private val UNTIL_RE = Regex("до\\s+(\\d{1,2}):(\\d{2})", RegexOption.IGNORE_CASE)
    private val AFTER_RE = Regex("после\\s+(\\d{1,2}):(\\d{2})", RegexOption.IGNORE_CASE)

    fun kindLabel(kind: String): String = KIND_LABELS[kind] ?: kind

    fun makeKey(kind: String, target: String, deadlineAt: Instant): String =
        "$kind:$target:${deadlineAt.truncatedTo(ChronoUnit.SECONDS)}"

    fun hourNotifyAt(notifyAt: Instant, deadlineAt: Instant): Instant =
        maxOf(notifyAt, deadlineAt.minusSeconds(3600L))

    /**
     * Строит список задач напоминаний на локальный день [now] в часовом поясе [tzName].
     * Кандидаты — только карточки, окно которых ЗАКАНЧИВАЕТСЯ сегодня (по локальному календарю).
     */
    fun build(
        cards: List<Recommendation>,
        zones: List<Zone>,
        cfg: WateringConfig,
        now: Instant,
        tzName: String?,
    ): List<ReminderTask> {
        val zoneId = TimeUtil.zoneOf(tzName)
        val nowLocal = now.atZone(zoneId)
        val today = nowLocal.toLocalDate()
        val todayIso = today.toString()
        val zoneMap = zones.associateBy { it.id }
        val out = LinkedHashMap<String, ReminderTask>()

        fun add(
            kind: String, rule: String, target: String, plantIds: List<String>, zoneZid: Int?,
            title: String, body: String, start: ZonedDateTime, end: ZonedDateTime,
        ) {
            val notifyAt = start.toInstant()
            var deadline = end.toInstant()
            if (!deadline.isAfter(notifyAt)) deadline = notifyAt.plusSeconds(60)
            if (deadline.atZone(zoneId).toLocalDate() != today) return
            val key = makeKey(kind, target, deadline)
            if (out.containsKey(key)) return
            out[key] = ReminderTask(
                key = key, kind = kind, rule = rule, target = target, plantIds = plantIds, zoneId = zoneZid,
                title = title, body = body, localDate = todayIso,
                notifyAt = notifyAt, hourNotifyAt = hourNotifyAt(notifyAt, deadline), deadlineAt = deadline,
            )
        }

        for (card in cards) {
            if (card.category == "watering") {
                if (card.rule == "rain_skip_watering") continue // информационная карточка «после дождя»
                val zid = card.zoneId ?: continue
                val zone = zoneMap[zid]
                // Ручной полив не нужен, если автополив включён и зона привязана к контроллеру.
                if (zone != null && cfg.enabled && zone.autoEnabled && zone.deviceId != null) continue
                val windows = if (zone != null) Rules.zoneWindows(zone) else DEFAULT_WINDOWS
                val win = chooseWindow(windows, nowLocal) ?: continue
                val range = parseRange(card.timeWindow)
                if (range != null && (range.first != win.first.toLocalTime() || range.second != win.second.toLocalTime())) continue
                add(
                    kind = "watering", rule = card.rule, target = "zone:$zid", plantIds = card.plants,
                    zoneZid = zid, title = card.title, body = card.detail,
                    start = win.first, end = win.second,
                )
                continue
            }
            val kind = card.doneKind ?: continue
            if (kind !in DONE_KINDS) continue
            val (start, end) = dueWindow(card, nowLocal, kind) ?: continue
            val targets: List<Pair<String, List<String>>> = if (card.plants.isNotEmpty()) {
                card.plants.distinct().map { pid -> "plant:$pid" to listOf(pid) }
            } else if (card.zoneId != null) {
                listOf("zone:${card.zoneId}" to emptyList())
            } else {
                listOf("garden" to emptyList())
            }
            for ((target, pids) in targets) {
                add(
                    kind = kind, rule = card.rule, target = target, plantIds = pids, zoneZid = card.zoneId,
                    title = card.title, body = card.detail, start = start, end = end,
                )
            }
        }
        return out.values.sortedWith(compareBy({ it.notifyAt }, { it.key }))
    }

    /** Окно по умолчанию, если зона не найдена (совпадает с настройками по умолчанию). */
    private val DEFAULT_WINDOWS: List<Pair<LocalTime, LocalTime>> = listOf(
        LocalTime.of(6, 0) to LocalTime.of(9, 0),
        LocalTime.of(18, 0) to LocalTime.of(21, 0),
    )

    /** Ближайшее окно, которое ещё не закончилось и заканчивается сегодня. */
    private fun chooseWindow(
        windows: List<Pair<LocalTime, LocalTime>>,
        nowLocal: ZonedDateTime,
    ): Pair<ZonedDateTime, ZonedDateTime>? {
        val today = nowLocal.toLocalDate()
        for ((s, e) in windows.sortedBy { it.first }) {
            val start = today.atTime(s).atZone(nowLocal.zone)
            val end = today.atTime(e).atZone(nowLocal.zone)
            if (!end.isAfter(start)) continue
            if (end.isAfter(nowLocal)) return start to end
        }
        return null
    }

    private fun parseRange(text: String?): Pair<LocalTime, LocalTime>? {
        if (text.isNullOrBlank()) return null
        val m = RANGE_RE.find(text) ?: return null
        return try {
            val s = LocalTime.of(m.groupValues[1].toInt(), m.groupValues[2].toInt())
            val e = LocalTime.of(m.groupValues[3].toInt(), m.groupValues[4].toInt())
            s to e
        } catch (ex: Exception) {
            null
        }
    }

    /** Окно выполнения из dueStart/dueEnd карточки, иначе — разбор текста timeWindow. */
    private fun dueWindow(
        card: Recommendation,
        nowLocal: ZonedDateTime,
        kind: String,
    ): Pair<ZonedDateTime, ZonedDateTime>? {
        val ds = card.dueStart?.let { runCatching { Instant.parse(it) }.getOrNull() }
        val de = card.dueEnd?.let { runCatching { Instant.parse(it) }.getOrNull() }
        if (ds != null && de != null) {
            return ds.atZone(nowLocal.zone) to maxOf(de.atZone(nowLocal.zone), ds.atZone(nowLocal.zone).plusSeconds(60))
        }
        val range = parseRange(card.timeWindow)
        if (range != null) {
            val today = nowLocal.toLocalDate()
            val start = today.atTime(range.first).atZone(nowLocal.zone)
            var end = today.atTime(range.second).atZone(nowLocal.zone)
            if (!end.isAfter(start)) end = end.plusDays(1)
            return start to end
        }
        return parseTextWindow(card.timeWindow, nowLocal, kind)
    }

    /** Разбор текстовых окон из timeWindow (запасной путь для карточек без dueStart/dueEnd). */
    fun parseTextWindow(
        text: String?,
        nowLocal: ZonedDateTime,
        kind: String,
    ): Pair<ZonedDateTime, ZonedDateTime> {
        val zone = nowLocal.zone
        val today = nowLocal.toLocalDate()
        fun at(hour: Int, minute: Int = 0): ZonedDateTime = today.atTime(hour, minute).atZone(zone)
        fun clampEnd(e: ZonedDateTime): ZonedDateTime {
            val dayEnd = at(23, 59)
            return if (e.isAfter(dayEnd)) dayEnd else e
        }
        fun nowToEnd(end: ZonedDateTime): Pair<ZonedDateTime, ZonedDateTime> {
            val start = nowLocal
            var e = end
            if (!e.isAfter(start)) e = clampEnd(start.plusSeconds(3600))
            return start to e
        }
        val t = (text ?: "").lowercase()
        if (t.isNotBlank()) {
            if (t.contains("темнот")) return nowToEnd(at(20))
            if (t.contains("сегодня")) return nowToEnd(at(21))
            val until = UNTIL_RE.find(t)
            val after = AFTER_RE.find(t)
            if (until != null && after == null) {
                val e = at(until.groupValues[1].toInt(), until.groupValues[2].toInt())
                return nowToEnd(e)
            }
            if (after != null && until == null) {
                val s = at(after.groupValues[1].toInt(), after.groupValues[2].toInt())
                val start = if (s.isAfter(nowLocal)) s else nowLocal
                return start to clampEnd(start.plusSeconds(3 * 3600L))
            }
            val morning = t.contains("утр")
            val evening = t.contains("вечер")
            if (morning && !evening) return at(6) to at(10)
            if (evening && !morning) return at(18) to at(21)
        }
        return when (kind) {
            "feeding" -> at(6) to at(21)
            "pruning" -> at(9) to at(18)
            "cover" -> if (nowLocal.isBefore(at(20))) {
                (if (nowLocal.isAfter(at(18))) nowLocal else at(18)) to at(20)
            } else {
                nowLocal to clampEnd(nowLocal.plusSeconds(3600))
            }
            else -> at(9) to at(20)
        }
    }

    /** Локальная дата YYYY-MM-DD для момента [now] в поясе [tzName]. */
    fun localDate(now: Instant, tzName: String?): String =
        now.atZone(TimeUtil.zoneOf(tzName)).toLocalDate().toString()
}
