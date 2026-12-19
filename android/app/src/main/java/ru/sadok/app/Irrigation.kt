package ru.sadok.app

import com.google.gson.JsonObject
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * Чистая логика автополива (порт backend/app/irrigation.py: decide_zone).
 * Работа с БД, командами и событиями — в Store/Engine.
 */
object Irrigation {
    const val MIN_PULSE_SEC = 10
    const val EVENT_GRACE_SEC = 15
    const val RELAY_OFF_TOLERANCE_SEC = 5

    val SUPPORTED_COMMANDS: Set<String> = setOf("water_on", "water_off", "stop_all")
    val RESERVED_COMMANDS: Set<String> = setOf("dose", "spray", "set_config", "reboot", "calibrate")
    val TELEMETRY_TYPES: Set<String> = setOf(
        "soil_moisture", "soil_temp", "air_temp", "air_humidity",
        "flow_lpm", "leak", "tank_level", "rain", "battery",
    )
    val RANGE_0_100: Set<String> = setOf("soil_moisture", "air_humidity", "tank_level", "battery", "rain")

    /**
     * Решение автополива по одной зоне. Чистая функция (без записи в БД).
     * Возвращает Decision(action = "water"|"skip", reasonCode, reason, durationSec, nextWindow).
     */
    fun decideZone(
        zone: Zone,
        state: ZoneState,
        weather: JsonObject?,
        now: Instant,
        tzName: String?,
        cfg: WateringConfig,
    ): Decision {
        val nowLocal = now.atZone(TimeUtil.zoneOf(tzName))
        fun skip(code: String, reason: String, nextWindow: String? = null): Decision =
            Decision("skip", code, reason, null, nextWindow)

        if (!zone.autoEnabled) return skip("disabled", "Автополив зоны выключен")
        if (!cfg.enabled) return skip("paused", "Автополив на паузе")
        val device = state.device
        if (device == null || zone.deviceId == null) return skip("no_device", "Зона не привязана к контроллеру")
        if (!state.online) {
            val age = state.lastSeenAgeSec
            return if (age != null) skip("offline", "Контроллер не на связи ${fmtNum(age / 60.0, 1)} мин")
            else skip("offline", "Контроллер ни разу не выходил на связь")
        }
        if (state.activeEvent != null) return skip("watering", "Идёт полив")
        if (state.pendingCommand != null) return skip("command_pending", "Команда полива уже отправлена контроллеру")

        val moisture = state.moisture ?: return skip("no_sensor", "Нет данных датчика влажности")
        val ageMin = state.moistureAgeMin
        val maxAge = cfg.sensorMaxAgeMin.toDouble()
        if (ageMin == null || ageMin > maxAge) {
            return skip("sensor_stale", "Данные датчика устарели (${fmtNum(ageMin ?: 0.0, 0)} мин > ${fmtNum(maxAge, 0)} мин)")
        }
        if (!Rules.inWateringWindow(nowLocal, zone)) {
            val label = Rules.nextWateringWindowLabel(nowLocal, zone)
            return skip("outside_window", "Вне окна полива; ближайшее окно — $label", nextWindow = label)
        }

        val mmin = zone.moistureMin
        val target = zone.moistureTarget
        if (moisture > mmin) {
            return skip("moisture_ok", "Влажность ${fmtNum(moisture, 0)}% выше порога ${fmtNum(mmin, 0)}%")
        }

        if (weather != null) {
            val m = Rules.computeMetrics(weather, nowLocal, cfg)
            if (m.rainSoon) {
                return skip(
                    "rain_expected",
                    "Ожидается дождь: до ${fmtNum(m.rainH, 1)} мм, вероятность ${fmtNum(m.rainProbH, 0)}% — полив отложен",
                )
            }
        }

        val used = state.autoUsedTodaySec
        val budget = zone.maxDailySec
        val remaining = budget - used
        if (remaining < MIN_PULSE_SEC) {
            return skip("daily_limit", "Исчерпан суточный лимит автополива ($used из $budget с)")
        }

        val last = state.lastEvent
        if (last != null) {
            val stopped = TimeUtil.parseInstant(last.stoppedAt)
            if (stopped != null) {
                val minutesSince = ChronoUnit.SECONDS.between(stopped, now) / 60.0
                val minInterval = cfg.minIntervalMin.toDouble()
                if (minutesSince < minInterval) {
                    val until = stopped.plusSeconds((minInterval * 60).toLong()).atZone(nowLocal.zone)
                    return skip("cooldown", "Пауза после полива; следующая проверка после ${"%02d:%02d".format(until.hour, until.minute)}")
                }
                val settleUntil = stopped.plusSeconds(cfg.settleMin * 60L)
                val rts = TimeUtil.parseInstant(state.moistureTs)
                if (rts == null || rts.isBefore(settleUntil)) {
                    val until = settleUntil.atZone(nowLocal.zone)
                    return skip("settling", "Ждём новый замер влажности после полива (после ${"%02d:%02d".format(until.hour, until.minute)})")
                }
            }
        }

        val lastAuto = state.lastAutoEvents.take(2)
        if (lastAuto.size >= 2 && lastAuto.all { it.effectFinalized == 1 && it.effectLow == 1 }) {
            return skip("no_effect", "Два автополива подряд не повысили влажность — проверьте датчик и подачу воды")
        }

        val duration = minOf(zone.pulseSec, remaining, cfg.deviceMaxSec)
        if (duration < MIN_PULSE_SEC) {
            return skip("daily_limit", "Недостаточно суточного лимита для полива ($remaining с)")
        }
        return Decision(
            action = "water",
            reasonCode = "low_moisture",
            reason = "Влажность ${fmtNum(moisture, 0)}% не выше порога ${fmtNum(mmin, 0)}% (цель ${fmtNum(target, 0)}%)",
            durationSec = duration,
        )
    }
}
