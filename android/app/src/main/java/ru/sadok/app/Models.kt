package ru.sadok.app

import com.google.gson.JsonElement
import com.google.gson.annotations.SerializedName

/** Настройки места сада. */
data class Location(
    val name: String = "Мой сад",
    val lat: Double,
    val lon: Double,
    val timezone: String = "Europe/Moscow",
)

data class WaterInfo(
    val need: String = "medium",
    val mmPerDay: Double = 3.0,
    val notes: String = "",
)

data class Planting(
    val `when`: String = "",
    val spacingCm: Double = 50.0,
    val depthCm: Double = 30.0,
    val notes: String = "",
)

data class Pruning(
    val whenMonths: List<Int> = emptyList(),
    val how: String = "",
)

data class Fertilizing(
    val months: List<Int> = emptyList(),
    val what: String = "",
    val why: String = "",
)

data class Seasonal(
    val months: List<Int> = emptyList(),
    val tasks: List<String> = emptyList(),
)

data class DiseasePest(
    val name: String = "",
    val symptoms: String = "",
    val treatment: List<String> = emptyList(),
    val prevention: List<String> = emptyList(),
    /** Путь к фото относительно корня frontend, например "img/diseases/apple_scab.jpg". */
    val photo: String? = null,
    /** Подпись автора фото, например "Фото: Author, CC BY-SA 4.0". */
    val credit: String? = null,
)

data class Care(
    val watering: String = "",
    val pruning: Pruning = Pruning(),
    val fertilizing: List<Fertilizing> = emptyList(),
    val mulching: String = "",
    val winterizing: String = "",
)

/** Профиль растения из библиотеки (JSON-поля преобразуются в camelCase политикой Gson). */
data class Plant(
    val id: String = "",
    val name: String = "",
    val latin: String = "",
    val group: String = "",
    val summary: String = "",
    val hardinessZone: String = "",
    val sun: String = "sun",
    val water: WaterInfo = WaterInfo(),
    val soil: String = "",
    val ph: String = "",
    val planting: Planting = Planting(),
    val frostToleranceC: Double = -20.0,
    val heatSensitiveAboveC: Double = 32.0,
    val diseaseRisk: String = "medium",
    val care: Care = Care(),
    val seasonal: List<Seasonal> = emptyList(),
    val diseases: List<DiseasePest> = emptyList(),
    val pests: List<DiseasePest> = emptyList(),
    val companionsGood: List<String> = emptyList(),
    val companionsBad: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    // Добавляются только в детальном ответе /api/v1/library/plants/{id}
    val groupName: String? = null,
    val groupIcon: String? = null,
    val imageEmoji: String? = null,
    val photo: String = "",
    val photoCredit: String = "",
)

/** Краткая карточка растения для списка и поиска. */
data class LibrarySummary(
    val id: String,
    val name: String,
    val latin: String,
    val group: String,
    val summary: String,
    val tags: List<String>,
    val sun: String,
    val waterNeed: String,
    val mmPerDay: Double?,
    val hardinessZone: String,
    val frostToleranceC: Double?,
    val diseaseRisk: String,
    val seasonalMonths: List<Int>,
    val pruningMonths: List<Int>,
    val diseasesCount: Int,
    val pestsCount: Int,
    val diseases: List<String>,
    val pests: List<String>,
    val watering: String,
    val imageEmoji: String,
    val photo: String = "",
)

data class GroupInfo(
    val id: String,
    val name: String,
    val icon: String,
    val description: String,
    val count: Int,
)

data class WateringConfig(
    val enabled: Boolean = true,
    val minIntervalMin: Int = 60,
    val settleMin: Int = 15,
    val sensorMaxAgeMin: Int = 45,
    val rainLookaheadHours: Int = 12,
    val rainMmThreshold: Double = 5.0,
    val rainProbThreshold: Int = 60,
    val commandTtlSec: Int = 120,
    val onlineTimeoutSec: Int = 120,
    val maxManualSec: Int = 1800,
    val deviceMaxSec: Int = 1800,
    val keepReadingsDays: Int = 14,
)

data class Zone(
    val id: Int = 0,
    val name: String = "",
    val deviceId: Int? = null,
    val relayChannel: Int = 1,
    val sensorChannel: Int = 1,
    val moistureMin: Double = 30.0,
    val moistureTarget: Double = 45.0,
    val pulseSec: Int = 90,
    val maxDailySec: Int = 600,
    val window1Start: String = "06:00",
    val window1End: String = "09:00",
    val window2Start: String = "18:00",
    val window2End: String = "21:00",
    val autoEnabled: Boolean = true,
    val cropNote: String = "",
    val sortOrder: Int = 0,
    val createdAt: String = "",
)

data class Device(
    val id: Int = 0,
    val name: String = "",
    val kind: String = "esp32",
    @SerializedName("token_hash") val tokenHash: String = "",
    val lastSeenAt: String? = null,
    val lastIp: String? = null,
    val firmware: String? = null,
    val state: String = "{}",
    val createdAt: String = "",
)

data class GardenPlant(
    val id: Int = 0,
    val plantId: String = "",
    val zoneId: Int? = null,
    val nickname: String = "",
    val plantedOn: String? = null,
    val quantity: Int = 1,
    val notes: String = "",
    val createdAt: String = "",
    val zoneName: String? = null,
)

data class Reading(
    val value: Double,
    val ts: String,
)

data class Command(
    val id: String = "",
    val deviceId: Int = 0,
    val type: String = "",
    val payload: String = "{}",
    val status: String = "pending",
    val source: String = "auto",
    val zoneId: Int? = null,
    val idemKey: String? = null,
    val createdAt: String = "",
    val sentAt: String? = null,
    val ackedAt: String? = null,
    val expiresAt: String? = null,
    val result: String? = null,
    val error: String? = null,
)

data class WateringEvent(
    val id: Int = 0,
    val zoneId: Int = 0,
    val deviceId: Int? = null,
    val channel: Int? = null,
    val commandId: String? = null,
    val source: String = "auto",
    val reason: String = "",
    val startedAt: String = "",
    val stoppedAt: String? = null,
    val plannedSec: Int = 0,
    val actualSec: Int? = null,
    val moistureBefore: Double? = null,
    val moistureAfter: Double? = null,
    val effectPp: Double? = null,
    val effectLow: Int = 0,
    val effectFinalized: Int = 0,
    val status: String = "active",
    val zoneName: String? = null,
)

data class CareEntry(
    val id: Int = 0,
    val kind: String = "other",
    val title: String = "",
    val plantId: String? = null,
    val zoneId: Int? = null,
    val product: String = "",
    val note: String = "",
    val ts: String = "",
    val plantName: String? = null,
    val zoneName: String? = null,
)

data class EnginePlant(
    val instanceId: Int,
    val plant: Plant,
    val zoneId: Int?,
    val zoneName: String,
    val nickname: String = "",
)

data class SystemEvent(
    val id: Int = 0,
    val ts: String = "",
    val level: String = "info",
    val category: String = "system",
    val message: String = "",
    val ref: String? = null,
)

/** Решение автополива по зоне. */
data class Decision(
    val action: String,          // "water" | "skip"
    val reasonCode: String,
    val reason: String,
    val durationSec: Int? = null,
    val nextWindow: String? = null,
)

/** Состояние зоны для решения автополива и обзора. */
data class ZoneState(
    val zone: Zone,
    val device: Device?,
    val deviceState: JsonElement?,
    val online: Boolean,
    val lastSeenAgeSec: Double?,
    val moisture: Double?,
    val moistureTs: String?,
    val moistureAgeMin: Double?,
    val activeEvent: WateringEvent?,
    val pendingCommand: Command?,
    val lastEvent: WateringEvent?,
    val lastAutoEvents: List<WateringEvent>,
    val autoUsedTodaySec: Int,
)

/** Вход для правил рекомендаций по зоне. */
data class ZoneRuleInput(
    val zoneId: Int?,
    val zoneName: String,
    val moisture: Double?,
    val moistureAgeMin: Double?,
    val moistureMin: Double,
    val moistureTarget: Double,
    val autoEnabled: Boolean,
    val wateringNow: Boolean = false,
    val window1Start: String = "06:00",
    val window1End: String = "09:00",
    val window2Start: String = "18:00",
    val window2End: String = "21:00",
)

data class Recommendation(
    var id: String = "",
    val rule: String,
    val priority: Int,
    val priorityLabel: String,
    val category: String,
    val categoryLabel: String,
    val title: String,
    val detail: String,
    val reason: String,
    val actions: List<String>,
    val plants: List<String>,
    val plantNames: List<String>,
    val zoneId: Int?,
    val zoneName: String?,
    val timeWindow: String?,
    val doneKind: String?,
    val date: String,
    /** Срок выполнения (начало/конец окна) в ISO UTC для напоминаний; null — выводится из timeWindow. */
    val dueStart: String? = null,
    val dueEnd: String? = null,
)

data class ServerInfo(
    val native: Boolean = true,
    val port: Int = 8000,
    val running: Boolean = false,
    val ip: String? = null,
    val url: String? = null,
    val error: String? = null,
)
