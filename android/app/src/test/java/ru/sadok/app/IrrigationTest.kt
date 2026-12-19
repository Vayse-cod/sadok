package ru.sadok.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class IrrigationTest {
    private val tzName = "Europe/Moscow"
    private val cfg = WateringConfig()

    private fun zone(
        autoEnabled: Boolean = true, deviceId: Int? = 1, moistureMin: Double = 30.0, moistureTarget: Double = 45.0,
        pulseSec: Int = 90, maxDailySec: Int = 600,
    ) = Zone(
        id = 1, name = "Зона 1", deviceId = deviceId, relayChannel = 1, sensorChannel = 1,
        moistureMin = moistureMin, moistureTarget = moistureTarget, pulseSec = pulseSec, maxDailySec = maxDailySec,
        autoEnabled = autoEnabled,
    )

    private fun state(
        device: Device? = Device(id = 1, name = "ESP32"),
        online: Boolean = true, lastSeenAgeSec: Double? = 5.0, moisture: Double? = 22.0,
        moistureAgeMin: Double? = 5.0, moistureTs: String? = TimeUtil.iso(TEST_SUMMER_NOW.minusSeconds(300)),
        activeEvent: WateringEvent? = null, pendingCommand: Command? = null, lastEvent: WateringEvent? = null,
        lastAutoEvents: List<WateringEvent> = emptyList(), autoUsedTodaySec: Int = 0,
    ) = ZoneState(
        zone = zone(), device = device, deviceState = null, online = online, lastSeenAgeSec = lastSeenAgeSec,
        moisture = moisture, moistureTs = moistureTs, moistureAgeMin = moistureAgeMin, activeEvent = activeEvent,
        pendingCommand = pendingCommand, lastEvent = lastEvent, lastAutoEvents = lastAutoEvents,
        autoUsedTodaySec = autoUsedTodaySec,
    )

    private fun nowMsk(hour: Int, minute: Int = 0): Instant =
        Instant.parse("2026-06-15T%02d:%02d:00Z".format(hour - 3, minute))

    @Test
    fun watersWhenDryInWindow() {
        val d = Irrigation.decideZone(zone(), state(), testWeather(), TEST_SUMMER_NOW, tzName, cfg)
        assertEquals("water", d.action)
        assertEquals("low_moisture", d.reasonCode)
        assertEquals(90, d.durationSec)
    }

    @Test
    fun skipsWhenMoistureOkButWatersAtThreshold() {
        val d = Irrigation.decideZone(zone(), state(moisture = 35.0), testWeather(), TEST_SUMMER_NOW, tzName, cfg)
        assertEquals("skip", d.action)
        assertEquals("moisture_ok", d.reasonCode)
        val d2 = Irrigation.decideZone(zone(), state(moisture = 30.0), testWeather(), TEST_SUMMER_NOW, tzName, cfg)
        assertEquals("water", d2.action)
        assertTrue(d2.reason.contains("не выше порога"))
    }

    @Test
    fun skipsByState() {
        assertEquals("disabled", Irrigation.decideZone(zone(autoEnabled = false), state(), testWeather(), TEST_SUMMER_NOW, tzName, cfg).reasonCode)
        assertEquals("paused", Irrigation.decideZone(zone(), state(), testWeather(), TEST_SUMMER_NOW, tzName, WateringConfig(enabled = false)).reasonCode)
        assertEquals("no_device", Irrigation.decideZone(zone(deviceId = null), state(device = null), testWeather(), TEST_SUMMER_NOW, tzName, cfg).reasonCode)
        assertEquals("offline", Irrigation.decideZone(zone(), state(online = false, lastSeenAgeSec = 600.0), testWeather(), TEST_SUMMER_NOW, tzName, cfg).reasonCode)
        assertEquals("watering", Irrigation.decideZone(zone(), state(activeEvent = WateringEvent(id = 5)), testWeather(), TEST_SUMMER_NOW, tzName, cfg).reasonCode)
        assertEquals("command_pending", Irrigation.decideZone(zone(), state(pendingCommand = Command(id = "c1")), testWeather(), TEST_SUMMER_NOW, tzName, cfg).reasonCode)
        assertEquals("no_sensor", Irrigation.decideZone(zone(), state(moisture = null, moistureAgeMin = null), testWeather(), TEST_SUMMER_NOW, tzName, cfg).reasonCode)
        assertEquals("sensor_stale", Irrigation.decideZone(zone(), state(moistureAgeMin = 46.0), testWeather(), TEST_SUMMER_NOW, tzName, cfg).reasonCode)
    }

    @Test
    fun outsideWindowAndNextWindow() {
        val noon = Irrigation.decideZone(zone(), state(), testWeather(), nowMsk(12), tzName, cfg)
        assertEquals("outside_window", noon.reasonCode)
        assertEquals("сегодня 18:00–21:00", noon.nextWindow)
        val night = Irrigation.decideZone(zone(), state(), testWeather(), nowMsk(23), tzName, cfg)
        assertEquals("outside_window", night.reasonCode)
        assertEquals("завтра 06:00–09:00", night.nextWindow)
        val evening = Irrigation.decideZone(zone(), state(), testWeather(), nowMsk(19), tzName, cfg)
        assertEquals("water", evening.action)
    }

    @Test
    fun rainExpectedBlocks() {
        val weather = testWeather(overrides = hours(6..11) { rain(1.2, 80.0) })
        val d = Irrigation.decideZone(zone(), state(), weather, TEST_SUMMER_NOW, tzName, cfg)
        assertEquals("rain_expected", d.reasonCode)
        assertTrue(d.reason.contains("мм"))
    }

    @Test
    fun dailyLimitAndDurationClamping() {
        val d = Irrigation.decideZone(zone(maxDailySec = 600, pulseSec = 90), state(autoUsedTodaySec = 560), testWeather(), TEST_SUMMER_NOW, tzName, cfg)
        assertEquals("water", d.action)
        assertEquals(40, d.durationSec)
        val d2 = Irrigation.decideZone(zone(), state(autoUsedTodaySec = 595), testWeather(), TEST_SUMMER_NOW, tzName, cfg)
        assertEquals("daily_limit", d2.reasonCode)
        val d3 = Irrigation.decideZone(zone(pulseSec = 120), state(), testWeather(), TEST_SUMMER_NOW, tzName, cfg.copy(deviceMaxSec = 45))
        assertEquals("water", d3.action)
        assertEquals(45, d3.durationSec)
    }

    @Test
    fun cooldownAndSettling() {
        val stoppedRecent = TEST_SUMMER_NOW.minusSeconds(30 * 60)
        val last = WateringEvent(id = 1, stoppedAt = TimeUtil.iso(stoppedRecent), effectFinalized = 1, effectLow = 0)
        val st = state(lastEvent = last, moistureTs = TimeUtil.iso(stoppedRecent.plusSeconds(20 * 60)))
        val d = Irrigation.decideZone(zone(), st, testWeather(), TEST_SUMMER_NOW, tzName, cfg)
        assertEquals("cooldown", d.reasonCode)
        assertTrue(d.reason.contains("07:00"))

        val stoppedOld = TEST_SUMMER_NOW.minusSeconds(61 * 60)
        val lastOld = WateringEvent(id = 2, stoppedAt = TimeUtil.iso(stoppedOld), effectFinalized = 1, effectLow = 0)
        val staleSettle = state(lastEvent = lastOld, moistureTs = TimeUtil.iso(stoppedOld.plusSeconds(10 * 60)))
        assertEquals("settling", Irrigation.decideZone(zone(), staleSettle, testWeather(), TEST_SUMMER_NOW, tzName, cfg).reasonCode)

        val fresh = state(lastEvent = lastOld, moistureTs = TimeUtil.iso(stoppedOld.plusSeconds(16 * 60)), moistureAgeMin = 45.0)
        assertEquals("water", Irrigation.decideZone(zone(), fresh, testWeather(), TEST_SUMMER_NOW, tzName, cfg).action)
    }

    @Test
    fun noEffectGuard() {
        val e1 = WateringEvent(effectFinalized = 1, effectLow = 1)
        val e2 = WateringEvent(effectFinalized = 1, effectLow = 1)
        val d = Irrigation.decideZone(zone(), state(lastAutoEvents = listOf(e1, e2)), testWeather(), TEST_SUMMER_NOW, tzName, cfg)
        assertEquals("no_effect", d.reasonCode)
        val d2 = Irrigation.decideZone(zone(), state(lastAutoEvents = listOf(e1.copy(effectLow = 0), e2)), testWeather(), TEST_SUMMER_NOW, tzName, cfg)
        assertEquals("water", d2.action)
        val d3 = Irrigation.decideZone(zone(), state(lastAutoEvents = listOf(e1.copy(effectFinalized = 0), e2)), testWeather(), TEST_SUMMER_NOW, tzName, cfg)
        assertEquals("water", d3.action)
    }

    @Test
    fun decisionWithoutWeatherStillWorks() {
        val d = Irrigation.decideZone(zone(), state(), null, TEST_SUMMER_NOW, tzName, cfg)
        assertEquals("water", d.action)
        assertNull(d.nextWindow)
    }
}
