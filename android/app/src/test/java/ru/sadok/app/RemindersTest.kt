package ru.sadok.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class RemindersTest {
    private val msk = "Europe/Moscow"

    private fun instant(iso: String): Instant = Instant.parse(iso)

    private fun rec(
        rule: String = "r",
        category: String = "care",
        title: String = "Дело",
        detail: String = "Подробности",
        doneKind: String? = null,
        zoneId: Int? = null,
        plants: List<String> = emptyList(),
        timeWindow: String? = null,
        dueStart: String? = null,
        dueEnd: String? = null,
    ): Recommendation = Recommendation(
        rule = rule, priority = 2, priorityLabel = "P2", category = category, categoryLabel = category,
        title = title, detail = detail, reason = "r", actions = emptyList(), plants = plants,
        plantNames = plants, zoneId = zoneId, zoneName = null, timeWindow = timeWindow, doneKind = doneKind,
        date = "2026-06-15", dueStart = dueStart, dueEnd = dueEnd,
    )

    private fun zone(
        id: Int = 1,
        deviceId: Int? = 5,
        autoEnabled: Boolean = true,
        w1s: String = "06:00", w1e: String = "09:00",
        w2s: String = "18:00", w2e: String = "21:00",
    ): Zone = Zone(
        id = id, name = "Зона $id", deviceId = deviceId, autoEnabled = autoEnabled,
        window1Start = w1s, window1End = w1e, window2Start = w2s, window2End = w2e,
    )

    private fun wateringCard(zoneId: Int = 1, timeWindow: String? = "сегодня 06:00–09:00") =
        rec(rule = "watering_need", category = "watering", title = "Полейте зону", zoneId = zoneId, timeWindow = timeWindow)

    private fun task(
        notifyAt: String = "2026-06-15T03:00:00Z",
        hourNotifyAt: String? = null,
        deadlineAt: String = "2026-06-15T06:00:00Z",
        localDate: String = "2026-06-15",
        kind: String = "watering",
        target: String = "zone:1",
    ): ReminderTask {
        val n = instant(notifyAt)
        val d = instant(deadlineAt)
        return ReminderTask(
            key = "watering:zone:1:$deadlineAt", kind = kind, rule = "watering_need", target = target,
            plantIds = emptyList(), zoneId = 1, title = "Полейте зону", body = "Влажность низкая",
            localDate = localDate, notifyAt = n,
            hourNotifyAt = hourNotifyAt?.let { instant(it) } ?: ReminderRules.hourNotifyAt(n, d), deadlineAt = d,
        )
    }

    // ---------- полив ----------

    @Test
    fun wateringManualWhenAutoDisabledInConfig() {
        val now = instant("2026-06-15T04:00:00Z") // 07:00 МСК
        val cards = listOf(wateringCard())
        val zones = listOf(zone(autoEnabled = true, deviceId = 5))
        val cfg = WateringConfig(enabled = false)
        val tasks = ReminderRules.build(cards, zones, cfg, now, msk)
        assertEquals(1, tasks.size)
        val t = tasks[0]
        assertEquals("watering", t.kind)
        assertEquals("zone:1", t.target)
        assertEquals(1, t.zoneId)
        assertEquals("2026-06-15", t.localDate)
        assertEquals("watering:zone:1:2026-06-15T06:00:00Z", t.key)
        assertEquals(instant("2026-06-15T03:00:00Z"), t.notifyAt)
        assertEquals(instant("2026-06-15T06:00:00Z"), t.deadlineAt)
        assertEquals(instant("2026-06-15T05:00:00Z"), t.hourNotifyAt)
    }

    @Test
    fun wateringSkippedWhenAutoActiveWithDevice() {
        val now = instant("2026-06-15T04:00:00Z")
        val cards = listOf(wateringCard())
        val tasks = ReminderRules.build(cards, listOf(zone(autoEnabled = true, deviceId = 5)), WateringConfig(enabled = true), now, msk)
        assertTrue(tasks.isEmpty())
    }

    @Test
    fun wateringIncludedWhenZoneAutoDisabled() {
        val now = instant("2026-06-15T04:00:00Z")
        val tasks = ReminderRules.build(
            listOf(wateringCard()), listOf(zone(autoEnabled = false, deviceId = 5)), WateringConfig(enabled = true), now, msk,
        )
        assertEquals(1, tasks.size)
        assertEquals("watering", tasks[0].kind)
    }

    @Test
    fun wateringIncludedWhenNoControllerBound() {
        val now = instant("2026-06-15T04:00:00Z")
        val tasks = ReminderRules.build(
            listOf(wateringCard()), listOf(zone(autoEnabled = true, deviceId = null)), WateringConfig(enabled = true), now, msk,
        )
        assertEquals(1, tasks.size)
    }

    @Test
    fun rainSkipWateringCardIgnored() {
        val now = instant("2026-06-15T04:00:00Z")
        val card = rec(rule = "rain_skip_watering", category = "watering", zoneId = 1)
        val tasks = ReminderRules.build(listOf(card), listOf(zone(autoEnabled = false)), WateringConfig(enabled = false), now, msk)
        assertTrue(tasks.isEmpty())
    }

    @Test
    fun wateringChoosesEveningWindowAfterMorningEnded() {
        val now = instant("2026-06-15T07:00:00Z") // 10:00 МСК, утреннее окно закончилось
        val cards = listOf(wateringCard(timeWindow = "сегодня 18:00–21:00"))
        val tasks = ReminderRules.build(cards, listOf(zone(autoEnabled = false)), WateringConfig(), now, msk)
        assertEquals(1, tasks.size)
        assertEquals(instant("2026-06-15T15:00:00Z"), tasks[0].notifyAt)
        assertEquals(instant("2026-06-15T18:00:00Z"), tasks[0].deadlineAt)
        assertEquals("watering:zone:1:2026-06-15T18:00:00Z", tasks[0].key)
    }

    @Test
    fun wateringWindowMismatchWithExplicitRangeSkipped() {
        val now = instant("2026-06-15T04:00:00Z") // 07:00 МСК → выбрано утреннее окно
        val cards = listOf(wateringCard(timeWindow = "сегодня 18:00–21:00"))
        val tasks = ReminderRules.build(cards, listOf(zone(autoEnabled = false)), WateringConfig(), now, msk)
        assertTrue(tasks.isEmpty())
    }

    @Test
    fun wateringNoTaskAfterLastWindowEnds() {
        val now = instant("2026-06-15T18:30:00Z") // 21:30 МСК
        val cards = listOf(wateringCard(timeWindow = null))
        val tasks = ReminderRules.build(cards, listOf(zone(autoEnabled = false)), WateringConfig(), now, msk)
        assertTrue(tasks.isEmpty())
    }

    @Test
    fun wateringCustomZoneWindows() {
        val now = instant("2026-06-15T05:00:00Z") // 08:00 МСК
        val z = zone(autoEnabled = false, w1s = "07:00", w1e = "08:30", w2s = "19:00", w2e = "20:00")
        val tasks = ReminderRules.build(listOf(wateringCard(timeWindow = null)), listOf(z), WateringConfig(), now, msk)
        assertEquals(1, tasks.size)
        assertEquals(instant("2026-06-15T04:00:00Z"), tasks[0].notifyAt)
        assertEquals(instant("2026-06-15T05:30:00Z"), tasks[0].deadlineAt)
    }

    // ---------- дела по карточкам ----------

    @Test
    fun feedingProducesTaskPerPlantFromDueWindow() {
        val now = instant("2026-06-15T04:00:00Z")
        val card = rec(
            rule = "feeding", doneKind = "feeding", plants = listOf("p1", "p2"), zoneId = 3,
            title = "Подкормите растения", detail = "Азот и калий",
            dueStart = "2026-06-15T03:00:00Z", dueEnd = "2026-06-15T18:00:00Z",
        )
        val tasks = ReminderRules.build(listOf(card), emptyList(), WateringConfig(), now, msk)
        assertEquals(listOf("plant:p1", "plant:p2"), tasks.map { it.target })
        for (t in tasks) {
            assertEquals("feeding", t.kind)
            assertEquals(3, t.zoneId)
            assertEquals("2026-06-15", t.localDate)
            assertEquals(instant("2026-06-15T03:00:00Z"), t.notifyAt)
            assertEquals(instant("2026-06-15T18:00:00Z"), t.deadlineAt)
            assertEquals(instant("2026-06-15T17:00:00Z"), t.hourNotifyAt)
            assertEquals("Подкормите растения", t.title)
            assertEquals("Азот и калий", t.body)
        }
        assertEquals("feeding:plant:p1:2026-06-15T18:00:00Z", tasks[0].key)
        assertEquals(listOf("p1"), tasks[0].plantIds)
    }

    @Test
    fun taskTargetsZoneWhenNoPlantsAndGardenWhenNoZone() {
        val now = instant("2026-06-15T04:00:00Z")
        val zoneCard = rec(
            rule = "pruning", doneKind = "pruning", zoneId = 4,
            dueStart = "2026-06-15T06:00:00Z", dueEnd = "2026-06-15T15:00:00Z",
        )
        val gardenCard = rec(
            rule = "cover", doneKind = "cover",
            dueStart = "2026-06-15T15:00:00Z", dueEnd = "2026-06-15T17:00:00Z",
        )
        val tasks = ReminderRules.build(listOf(zoneCard, gardenCard), emptyList(), WateringConfig(), now, msk)
        assertEquals(setOf("zone:4", "garden"), tasks.map { it.target }.toSet())
        val zt = tasks.first { it.target == "zone:4" }
        assertEquals("pruning", zt.kind)
        assertEquals(4, zt.zoneId)
        assertTrue(zt.plantIds.isEmpty())
        val gt = tasks.first { it.target == "garden" }
        assertEquals("cover", gt.kind)
        assertNull(gt.zoneId)
    }

    @Test
    fun treatmentAndCoverFromDueFields() {
        val now = instant("2026-06-15T04:00:00Z")
        val spray = rec(
            rule = "fungal_prevention", doneKind = "treatment", plants = listOf("apple"),
            title = "Профилактика болезней", dueStart = "2026-06-15T15:00:00Z", dueEnd = "2026-06-15T19:00:00Z",
        )
        val cover = rec(
            rule = "frost", doneKind = "cover", plants = listOf("tomato"),
            title = "Укройте нежные растения", dueStart = "2026-06-15T15:00:00Z", dueEnd = "2026-06-15T17:00:00Z",
        )
        val tasks = ReminderRules.build(listOf(spray, cover), emptyList(), WateringConfig(), now, msk)
        assertEquals(2, tasks.size)
        val tr = tasks.first { it.kind == "treatment" }
        assertEquals("plant:apple", tr.target)
        assertEquals(instant("2026-06-15T15:00:00Z"), tr.notifyAt)
        assertEquals(instant("2026-06-15T19:00:00Z"), tr.deadlineAt)
        val cv = tasks.first { it.kind == "cover" }
        assertEquals("plant:tomato", cv.target)
        assertEquals(instant("2026-06-15T17:00:00Z"), cv.deadlineAt)
    }

    @Test
    fun taskEndingOnAnotherLocalDayIsSkipped() {
        val now = instant("2026-06-15T04:00:00Z")
        val tomorrowSpray = rec(
            rule = "fungal_prevention", doneKind = "treatment", plants = listOf("apple"),
            dueStart = "2026-06-16T15:00:00Z", dueEnd = "2026-06-16T19:00:00Z",
        )
        // Окно заканчивается в 00:30 МСК следующего дня — не сегодняшняя задача.
        val afterMidnight = rec(
            rule = "feeding", doneKind = "feeding", plants = listOf("p1"),
            dueStart = "2026-06-15T18:00:00Z", dueEnd = "2026-06-15T21:30:00Z",
        )
        val tasks = ReminderRules.build(listOf(tomorrowSpray, afterMidnight), emptyList(), WateringConfig(), now, msk)
        assertTrue(tasks.isEmpty())
    }

    @Test
    fun keysAreStableAcrossCardReorder() {
        val now = instant("2026-06-15T04:00:00Z")
        val a = wateringCard(timeWindow = "сегодня 06:00–09:00")
        val b = rec(
            rule = "feeding", doneKind = "feeding", plants = listOf("p1"), title = "Подкормка",
            dueStart = "2026-06-15T03:00:00Z", dueEnd = "2026-06-15T18:00:00Z",
        )
        val c = rec(
            rule = "pruning", doneKind = "pruning", plants = listOf("p2"), title = "Обрезка",
            dueStart = "2026-06-15T06:00:00Z", dueEnd = "2026-06-15T15:00:00Z",
        )
        val zones = listOf(zone(autoEnabled = false))
        val cfg = WateringConfig()
        val t1 = ReminderRules.build(listOf(a, b, c), zones, cfg, now, msk).associateBy { it.key }
        val t2 = ReminderRules.build(listOf(c, a, b), zones, cfg, now, msk).associateBy { it.key }
        assertEquals(t1.keys, t2.keys)
        assertEquals(3, t1.size)
        // Позиционный id рекомендации не влияет на ключ.
        val aWithId = a.copy(id = "rec-999")
        val t3 = ReminderRules.build(listOf(aWithId), zones, cfg, now, msk)
        assertEquals("watering:zone:1:2026-06-15T06:00:00Z", t3[0].key)
    }

    @Test
    fun hourNotifyAtClampedForShortWindow() {
        val now = instant("2026-06-15T04:00:00Z")
        val card = rec(
            rule = "debug", doneKind = "treatment", plants = listOf("p1"),
            dueStart = "2026-06-15T05:00:00Z", dueEnd = "2026-06-15T05:30:00Z",
        )
        val tasks = ReminderRules.build(listOf(card), emptyList(), WateringConfig(), now, msk)
        assertEquals(1, tasks.size)
        assertEquals(instant("2026-06-15T05:00:00Z"), tasks[0].notifyAt)
        assertEquals(instant("2026-06-15T05:00:00Z"), tasks[0].hourNotifyAt)
        assertEquals(instant("2026-06-15T05:30:00Z"), tasks[0].deadlineAt)
    }

    // ---------- разбор timeWindow (запасной путь) ----------

    private fun dueOf(text: String?, kind: String, nowIso: String = "2026-06-15T04:00:00Z"): Pair<Instant, Instant>? {
        val card = rec(doneKind = kind, plants = listOf("p1"), timeWindow = text)
        val now = instant(nowIso)
        val tasks = ReminderRules.build(listOf(card), emptyList(), WateringConfig(), now, msk)
        return tasks.firstOrNull()?.let { it.notifyAt to it.deadlineAt }
    }

    @Test
    fun timeWindowExplicitRange() {
        val due = dueOf("Сегодня вечером 18:00–20:00", "cover")
        assertNotNull(due)
        assertEquals(instant("2026-06-15T15:00:00Z"), due!!.first)
        assertEquals(instant("2026-06-15T17:00:00Z"), due.second)
    }

    @Test
    fun timeWindowMorningOrEveningFallsBackByKind() {
        val feeding = dueOf(Rules.MORNING_OR_EVENING, "feeding")
        assertEquals(instant("2026-06-15T03:00:00Z"), feeding!!.first) // 06:00 МСК
        assertEquals(instant("2026-06-15T18:00:00Z"), feeding.second) // 21:00 МСК
        val pruning = dueOf(Rules.MORNING_OR_EVENING, "pruning")
        assertEquals(instant("2026-06-15T06:00:00Z"), pruning!!.first) // 09:00 МСК
        assertEquals(instant("2026-06-15T15:00:00Z"), pruning.second) // 18:00 МСК
        val treatment = dueOf(Rules.MORNING_OR_EVENING, "treatment")
        assertEquals(instant("2026-06-15T06:00:00Z"), treatment!!.first)
        assertEquals(instant("2026-06-15T17:00:00Z"), treatment.second) // 20:00 МСК
    }

    @Test
    fun timeWindowMorningOnly() {
        val due = dueOf("Утром до 11:00", "treatment")
        assertEquals(instant("2026-06-15T04:00:00Z"), due!!.first) // начало — сейчас (07:00 МСК)
        assertEquals(instant("2026-06-15T08:00:00Z"), due.second) // дедлайн 11:00 МСК
    }

    @Test
    fun timeWindowEveningOnly() {
        val due = dueOf("Вечером в безветренную погоду", "treatment")
        assertEquals(instant("2026-06-15T15:00:00Z"), due!!.first) // 18:00 МСК
        assertEquals(instant("2026-06-15T18:00:00Z"), due.second) // 21:00 МСК
    }

    @Test
    fun timeWindowUntilAndTwilight() {
        val until = dueOf("В сухой день до 18:00", "pruning")
        assertEquals(instant("2026-06-15T04:00:00Z"), until!!.first) // now 07:00 МСК
        assertEquals(instant("2026-06-15T15:00:00Z"), until.second) // 18:00 МСК
        val twilight = dueOf("До наступления темноты", "cover")
        assertEquals(instant("2026-06-15T04:00:00Z"), twilight!!.first)
        assertEquals(instant("2026-06-15T17:00:00Z"), twilight.second) // 20:00 МСК
    }

    @Test
    fun timeWindowAfterAndToday() {
        val after = dueOf("Вечером после 18:00", "treatment")
        assertEquals(instant("2026-06-15T15:00:00Z"), after!!.first) // 18:00 МСК
        assertEquals(instant("2026-06-15T18:00:00Z"), after.second) // +3 часа
        val today = dueOf("Сегодня", "treatment")
        assertEquals(instant("2026-06-15T04:00:00Z"), today!!.first)
        assertEquals(instant("2026-06-15T18:00:00Z"), today.second) // 21:00 МСК
    }

    @Test
    fun timeWindowFallbackPerKindWithoutText() {
        val cover = dueOf(null, "cover")
        assertEquals(instant("2026-06-15T15:00:00Z"), cover!!.first) // 18:00 МСК
        assertEquals(instant("2026-06-15T17:00:00Z"), cover.second) // 20:00 МСК
        val pruning = dueOf(null, "pruning")
        assertEquals(instant("2026-06-15T06:00:00Z"), pruning!!.first)
        assertEquals(instant("2026-06-15T15:00:00Z"), pruning.second)
    }

    // ---------- часовые пояса ----------

    @Test
    fun localDateFollowsTimezone() {
        // 22:00 UTC 15 июня = 01:00 МСК 16 июня → локальная дата уже 16-е.
        val now = instant("2026-06-15T22:00:00Z")
        val z = zone(autoEnabled = false)
        val tasks = ReminderRules.build(listOf(wateringCard(timeWindow = null)), listOf(z), WateringConfig(), now, msk)
        assertEquals(1, tasks.size)
        assertEquals("2026-06-16", tasks[0].localDate)
        assertEquals(instant("2026-06-16T03:00:00Z"), tasks[0].notifyAt) // 06:00 МСК 16-го
        assertEquals(instant("2026-06-16T06:00:00Z"), tasks[0].deadlineAt)
        // В UTC это всё ещё 15 июня: карточка с окном, закончившимся 15 июня по UTC (18:00Z),
        // по МСК закончилась уже 16-го в 21:00 — поэтому окно «вчерашнее» относительно now (22:00Z).
        val yesterdays = rec(
            rule = "feeding", doneKind = "feeding", plants = listOf("p1"),
            dueStart = "2026-06-15T15:00:00Z", dueEnd = "2026-06-15T18:00:00Z",
        )
        assertTrue(ReminderRules.build(listOf(yesterdays), emptyList(), WateringConfig(), now, msk).isEmpty())
        // А окно, закончившееся в 21:30Z (00:30 МСК 16-го), — уже «сегодняшнее» по МСК.
        val late = rec(
            rule = "feeding", doneKind = "feeding", plants = listOf("p2"),
            dueStart = "2026-06-15T20:00:00Z", dueEnd = "2026-06-15T21:30:00Z",
        )
        val lateTasks = ReminderRules.build(listOf(late), emptyList(), WateringConfig(), now, msk)
        assertEquals(1, lateTasks.size)
        assertEquals("2026-06-16", lateTasks[0].localDate)
    }

    @Test
    fun sameInstantDifferentTimezoneDifferentLocalDay() {
        // 20:00 UTC = 23:00 МСК 15-го, но в UTC ещё 15-е; в Asia/Vladivostok (UTC+10) уже 16-е 06:00.
        val now = instant("2026-06-15T20:00:00Z")
        val card = rec(
            rule = "feeding", doneKind = "feeding", plants = listOf("p1"),
            dueStart = "2026-06-15T03:00:00Z", dueEnd = "2026-06-15T18:00:00Z",
        )
        // По МСК сейчас 23:00 15-го, дедлайн был в 21:00 15-го — тот же локальный день, задача ещё кандидат.
        val mskTasks = ReminderRules.build(listOf(card), emptyList(), WateringConfig(), now, msk)
        assertEquals(1, mskTasks.size)
        assertEquals("2026-06-15", mskTasks[0].localDate)
        // А в Алматы (UTC+5) полночь уже прошла: дедлайн был 23:00 15-го, сейчас 01:00 16-го — «вчера».
        assertTrue(ReminderRules.build(listOf(card), emptyList(), WateringConfig(), now, "Asia/Almaty").isEmpty())
        assertEquals("2026-06-16", ReminderRules.localDate(now, "Asia/Almaty"))
        assertEquals("2026-06-15", ReminderRules.localDate(now, msk))
        assertEquals("2026-06-16", ReminderRules.localDate(now, "Asia/Vladivostok"))
        assertEquals("2026-06-15", ReminderRules.localDate(now, "UTC"))
        assertEquals(ZoneId.of("Europe/Moscow"), TimeUtil.zoneOf(msk))
    }

    // ---------- машина состояний уведомлений ----------

    private fun stage(
        nowIso: String,
        first: String? = null, hour: String? = null, overdue: String? = null,
        status: String = "pending", enabled: Boolean = true,
        task: ReminderTask = task(),
    ): ReminderStage? = ReminderDispatch.stage(task, status, first, hour, overdue, instant(nowIso), msk, enabled)

    @Test
    fun stageBeforeNotifyWindow() {
        assertNull(stage("2026-06-15T02:59:59Z"))
    }

    @Test
    fun stageFirstOnce() {
        assertEquals(ReminderStage.FIRST, stage("2026-06-15T03:00:00Z"))
        assertEquals(ReminderStage.FIRST, stage("2026-06-15T04:59:59Z"))
        assertNull(stage("2026-06-15T04:00:00Z", first = "2026-06-15T03:00:00Z"))
    }

    @Test
    fun stageHourAfterFirstSent() {
        val firstSent = "2026-06-15T03:00:00Z"
        assertEquals(ReminderStage.HOUR, stage("2026-06-15T05:00:00Z", first = firstSent))
        assertNull(stage("2026-06-15T05:00:00Z", first = firstSent, hour = "2026-06-15T05:00:00Z"))
        assertNull(stage("2026-06-15T05:30:00Z", first = firstSent, hour = "2026-06-15T05:00:00Z"))
    }

    @Test
    fun stageHourOnlyWhenThresholdsPassedAndNoFirst() {
        val s = stage("2026-06-15T05:30:00Z")
        assertEquals(ReminderStage.HOUR, s)
        assertNull(stage("2026-06-15T05:30:00Z", first = "2026-06-15T05:30:00Z", hour = "2026-06-15T05:30:00Z"))
    }

    @Test
    fun stageShortWindowSendsHourOnlyNeverFirst() {
        val short = task(notifyAt = "2026-06-15T03:00:00Z", deadlineAt = "2026-06-15T03:40:00Z")
        assertEquals(instant("2026-06-15T03:00:00Z"), short.hourNotifyAt)
        assertEquals(ReminderStage.HOUR, stage("2026-06-15T03:00:00Z", task = short))
        assertNull(stage("2026-06-15T03:00:00Z", first = "x", hour = "x", task = short))
    }

    @Test
    fun stageOverdueOnlyOnceAndOnlyIfNothingSent() {
        assertEquals(ReminderStage.OVERDUE, stage("2026-06-15T06:00:00Z"))
        assertNull(stage("2026-06-15T06:00:00Z", overdue = "2026-06-15T06:00:00Z"))
        assertNull(stage("2026-06-15T06:00:00Z", first = "2026-06-15T03:00:00Z"))
        assertNull(stage("2026-06-15T06:00:00Z", first = "x", hour = "x"))
        assertNull(stage("2026-06-15T06:00:00Z", hour = "x"))
    }

    @Test
    fun stageOverdueUntilEndOfLocalDay() {
        // 20:59Z = 23:59 МСК 15-го — ещё тот же локальный день.
        assertEquals(ReminderStage.OVERDUE, stage("2026-06-15T20:59:59Z"))
        // 21:00Z = 00:00 МСК 16-го — следующий день, догоняющее не шлём.
        assertNull(stage("2026-06-15T21:00:00Z"))
    }

    @Test
    fun stageNoneWhenCompletedOrDisabled() {
        assertNull(stage("2026-06-15T03:00:00Z", status = "completed"))
        assertNull(stage("2026-06-15T03:00:00Z", status = "canceled"))
        assertNull(stage("2026-06-15T03:00:00Z", enabled = false))
        assertNull(stage("2026-06-15T06:00:00Z", enabled = false))
    }

    @Test
    fun keyFormatIsDeterministic() {
        val deadline = instant("2026-06-15T06:00:00Z")
        val k1 = ReminderRules.makeKey("watering", "zone:7", deadline)
        val k2 = ReminderRules.makeKey("watering", "zone:7", Instant.parse("2026-06-15T06:00:00.900Z"))
        assertEquals("watering:zone:7:2026-06-15T06:00:00Z", k1)
        assertEquals(k1, k2)
        assertFalse(k1 == ReminderRules.makeKey("treatment", "zone:7", deadline))
    }

    @Test
    fun kindLabels() {
        assertEquals("Полив", ReminderRules.kindLabel("watering"))
        assertEquals("Обработка", ReminderRules.kindLabel("treatment"))
        assertEquals("Подкормка", ReminderRules.kindLabel("feeding"))
        assertEquals("Обрезка", ReminderRules.kindLabel("pruning"))
        assertEquals("Укрытие", ReminderRules.kindLabel("cover"))
    }
}
