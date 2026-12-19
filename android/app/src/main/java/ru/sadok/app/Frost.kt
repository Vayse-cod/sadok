package ru.sadok.app

/** Пороги заморозков для активной вегетации/цветения (чистые данные, без Android-зависимостей). */
object FrostThresholds {
    /** Критическая температура для активных частей растения весной и летом, °C. */
    val ACTIVE_C: Map<String, Double> = mapOf(
        "apple" to -4.0, "pear" to -3.0, "cherry" to -2.0, "plum" to -3.0, "apricot" to -1.0, "peach" to -1.0,
        "blackcurrant" to -3.0, "redcurrant" to -3.0, "gooseberry" to -3.0, "raspberry" to -2.0,
        "blackberry" to -2.0, "honeysuckle" to -4.0, "blueberry" to -3.0, "strawberry" to -1.0,
        "grapes" to -2.0, "clematis" to -2.0, "actinidia" to -2.0,
        "tomato" to 0.0, "cucumber" to 0.0, "pepper" to 1.0, "eggplant" to 1.0, "zucchini" to 0.0,
        "potato" to -1.0, "carrot" to -3.0, "beet" to -2.0, "cabbage" to -3.0, "onion" to -3.0,
        "garlic" to -4.0, "peas" to -2.0,
        "dill" to -2.0, "parsley" to -3.0, "basil" to 2.0, "mint" to -3.0, "thyme" to -2.0,
        "cilantro" to -2.0, "lettuce" to -2.0,
        "rose" to -2.0, "hydrangea" to -1.0, "lilac" to -3.0, "spirea" to -3.0, "forsythia" to -3.0,
        "barberry" to -4.0, "rhododendron" to -3.0, "thuja" to -4.0,
        "peony" to -3.0, "phlox" to -3.0, "iris" to -3.0, "hosta" to -2.0, "daylily" to -3.0,
        "astilbe" to -2.0, "echinacea" to -3.0, "lavender" to -3.0,
        "petunia" to 2.0, "marigolds" to 1.0, "zinnia" to 1.0, "calendula" to -2.0, "nasturtium" to 1.0,
        "pelargonium" to 2.0,
    )

    val GROUP_DEFAULT_C: Map<String, Double> = mapOf(
        "fruit_trees" to -3.0, "berry_plants" to -2.0, "vines" to -2.0, "ornamental_shrubs" to -2.0,
        "perennials" to -2.0, "vegetables" to 0.0, "herbs" to -1.0, "annuals" to 1.0,
    )

    fun activeThreshold(plant: Plant): Double =
        ACTIVE_C[plant.id] ?: GROUP_DEFAULT_C[plant.group] ?: -1.0
}
