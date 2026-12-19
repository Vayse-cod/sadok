package ru.sadok.app

import android.content.res.AssetManager
import com.google.gson.Gson
import com.google.gson.JsonParser

/** Библиотека растений: загрузка JSON из assets/plants, группы, поиск, сводные карточки. */
class PlantLibrary(private val assets: AssetManager, private val gson: Gson) {

    val plants = LinkedHashMap<String, Plant>()
    val errors = mutableListOf<String>()

    init {
        load()
    }

    private fun load() {
        val files: List<String> = try {
            assets.list("plants")?.sorted() ?: emptyList()
        } catch (e: Exception) {
            errors.add("assets/plants: ${e.message}")
            emptyList()
        }
        for (file in files) {
            if (!file.endsWith(".json")) continue
            try {
                val text = assets.open("plants/$file").bufferedReader(Charsets.UTF_8).use { it.readText() }
                val arr = JsonParser.parseString(text).asJsonArray
                for (el in arr) {
                    val p = gson.fromJson(el, Plant::class.java)
                    if (p.id.isBlank() || p.group !in GROUP_IDS) {
                        errors.add("$file: некорректное растение ${p.id}")
                        continue
                    }
                    if (plants.containsKey(p.id)) {
                        errors.add("$file: дублирующийся id ${p.id}")
                        continue
                    }
                    plants[p.id] = p
                }
            } catch (e: Exception) {
                errors.add("$file: ${e.message}")
            }
        }
    }

    fun get(id: String): Plant? = plants[id]

    fun groups(): List<GroupInfo> {
        val counts = HashMap<String, Int>()
        for (p in plants.values) counts[p.group] = (counts[p.group] ?: 0) + 1
        return GROUPS.map { g -> GroupInfo(g.id, g.name, g.icon, g.description, counts[g.id] ?: 0) }
    }

    fun listPlants(group: String? = null, query: String? = null): List<LibrarySummary> {
        val order = GROUPS.withIndex().associate { it.value.id to it.index }
        val q = query?.trim()?.lowercase().orEmpty()
        val words = if (q.isEmpty()) emptyList() else q.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val result = ArrayList<LibrarySummary>()
        for (p in plants.values) {
            if (!group.isNullOrBlank() && p.group != group) continue
            if (words.isNotEmpty()) {
                val parts = ArrayList<String>()
                parts += p.name
                parts += p.latin
                parts += p.summary
                parts += p.tags.joinToString(" ")
                parts += p.care.watering
                for (d in p.diseases + p.pests) {
                    parts += d.name
                    parts += d.symptoms
                }
                val haystack = parts.joinToString(" ").lowercase()
                if (!words.all { haystack.contains(it) }) continue
            }
            result += summary(p)
        }
        return result.sortedWith(compareBy({ order[it.group] ?: 99 }, { it.name }))
    }

    fun summary(p: Plant): LibrarySummary {
        val seasonalMonths = p.seasonal.flatMap { it.months }.distinct().sorted()
        return LibrarySummary(
            id = p.id, name = p.name, latin = p.latin, group = p.group, summary = p.summary,
            tags = p.tags, sun = p.sun, waterNeed = p.water.need, mmPerDay = p.water.mmPerDay,
            hardinessZone = p.hardinessZone, frostToleranceC = p.frostToleranceC, diseaseRisk = p.diseaseRisk,
            seasonalMonths = seasonalMonths, pruningMonths = p.care.pruning.whenMonths,
            diseasesCount = p.diseases.size, pestsCount = p.pests.size,
            diseases = p.diseases.map { it.name }, pests = p.pests.map { it.name },
            watering = p.care.watering, imageEmoji = GROUP_ICONS[p.group] ?: "🌱",
        )
    }

    fun detail(id: String): Plant? {
        val p = plants[id] ?: return null
        val g = GROUPS.firstOrNull { it.id == p.group }
        return p.copy(
            groupName = g?.name ?: p.group,
            groupIcon = g?.icon ?: "🌱",
            imageEmoji = GROUP_ICONS[p.group] ?: "🌱",
        )
    }

    companion object {
        data class GroupDef(val id: String, val name: String, val icon: String, val description: String)

        val GROUP_IDS: Set<String> = setOf(
            "fruit_trees", "berry_plants", "vines", "vegetables", "herbs",
            "ornamental_shrubs", "perennials", "annuals",
        )

        val GROUPS: List<GroupDef> = listOf(
            GroupDef("fruit_trees", "Плодовые деревья", "🌳", "Яблони, груши, косточковые культуры"),
            GroupDef("berry_plants", "Ягодные культуры", "🫐", "Смородина, крыжовник, малина, голубика, земляника"),
            GroupDef("vines", "Лианы и виноград", "🍇", "Виноград, клематис, актинидия"),
            GroupDef("vegetables", "Овощные культуры", "🥕", "Томаты, огурцы, корнеплоды, капуста, картофель"),
            GroupDef("herbs", "Зелень и пряные травы", "🌿", "Укроп, петрушка, базилик, мята, салат"),
            GroupDef("ornamental_shrubs", "Декоративные кустарники", "🌹", "Розы, гортензии, сирень, хвойные"),
            GroupDef("perennials", "Многолетние цветы", "🌸", "Пионы, флоксы, ирисы, хосты, лаванда"),
            GroupDef("annuals", "Цветущие однолетники", "🌺", "Петунии, бархатцы, циннии, пеларгонии"),
        )

        val GROUP_ICONS: Map<String, String> = GROUPS.associate { it.id to it.icon }

        /** Критическая температура для активной вегетации/цветения (весна–лето), °C. */
        val FROST_ACTIVE_C: Map<String, Double> = mapOf(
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

        val GROUP_FROST_DEFAULT_C: Map<String, Double> = mapOf(
            "fruit_trees" to -3.0, "berry_plants" to -2.0, "vines" to -2.0, "ornamental_shrubs" to -2.0,
            "perennials" to -2.0, "vegetables" to 0.0, "herbs" to -1.0, "annuals" to 1.0,
        )

        fun frostActiveThreshold(plant: Plant): Double =
            FROST_ACTIVE_C[plant.id] ?: GROUP_FROST_DEFAULT_C[plant.group] ?: -1.0

        /** Коды погоды WMO: код → (описание, эмодзи). */
        val WMO: Map<Int, Pair<String, String>> = mapOf(
            0 to ("Ясно" to "☀️"), 1 to ("Преимущественно ясно" to "🌤️"), 2 to ("Переменная облачность" to "⛅"),
            3 to ("Пасмурно" to "☁️"), 45 to ("Туман" to "🌫️"), 48 to ("Туман с изморозью" to "🌫️"),
            51 to ("Слабая морось" to "🌦️"), 53 to ("Морось" to "🌦️"), 55 to ("Сильная морось" to "🌧️"),
            56 to ("Ледяная морось" to "🌧️"), 57 to ("Сильная ледяная морось" to "🌧️"),
            61 to ("Небольшой дождь" to "🌦️"), 63 to ("Дождь" to "🌧️"), 65 to ("Сильный дождь" to "🌧️"),
            66 to ("Ледяной дождь" to "🌧️"), 67 to ("Сильный ледяной дождь" to "🌧️"),
            71 to ("Небольшой снег" to "🌨️"), 73 to ("Снег" to "🌨️"), 75 to ("Сильный снег" to "❄️"),
            77 to ("Снежные зёрна" to "🌨️"), 80 to ("Небольшие ливни" to "🌦️"), 81 to ("Ливни" to "🌧️"),
            82 to ("Сильные ливни" to "⛈️"), 85 to ("Небольшие снегопады" to "🌨️"), 86 to ("Сильные снегопады" to "❄️"),
            95 to ("Гроза" to "⛈️"), 96 to ("Гроза с градом" to "⛈️"), 99 to ("Сильная гроза с градом" to "⛈️"),
        )

        fun weatherCodeInfo(code: Int?): Pair<String, String> = WMO[code] ?: ("Погода" to "🌡️")
    }
}
