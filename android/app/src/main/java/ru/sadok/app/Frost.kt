package ru.sadok.app

/**
 * Пороги заморозков для активной вегетации/цветения (чистые данные, без Android-зависимостей).
 * Единственный источник данных — [PlantLibrary.FROST_ACTIVE_C] (все 118 культур, синхронно с backend/app/library.py);
 * дублирующая таблица удалена, чтобы пороги Android и Python не расходились.
 */
object FrostThresholds {
    /** Критическая температура для активных частей растения весной и летом, °C. */
    val ACTIVE_C: Map<String, Double>
        get() = PlantLibrary.FROST_ACTIVE_C

    /** Значение по умолчанию для группы, если культуры нет в таблице. */
    val GROUP_DEFAULT_C: Map<String, Double>
        get() = PlantLibrary.GROUP_FROST_DEFAULT_C

    fun activeThreshold(plant: Plant): Double = PlantLibrary.frostActiveThreshold(plant)
}
