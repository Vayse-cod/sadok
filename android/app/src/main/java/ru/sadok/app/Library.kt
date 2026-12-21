package ru.sadok.app

import android.content.res.AssetManager
import com.google.gson.Gson
import com.google.gson.JsonParser
import java.util.zip.GZIPInputStream

/**
 * Библиотека растений: в init читается только лёгкий index.json из assets/plants,
 * содержимое групп (<file>.jsonz, внутри gzip) загружается лениво и кэшируется (LRU на 2 группы).
 */
class PlantLibrary(private val assets: AssetManager, private val gson: Gson) {

    private val lock = Any()
    private val _errors = ArrayList<String>()
    val errors: List<String> get() = synchronized(lock) { _errors.toList() }

    private val files = HashMap<String, String>()
    private val counts = HashMap<String, Int>()
    private val plantGroup = HashMap<String, String>()
    val totalCount: Int

    private val cache = object : LinkedHashMap<String, Map<String, Plant>>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Map<String, Plant>>?): Boolean =
            size > CACHE_SIZE
    }

    init {
        var total = 0
        try {
            val text = assets.open("plants/index.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
            val root = JsonParser.parseString(text).asJsonObject
            val filesObj = root.getAsJsonObject("files")
            if (filesObj != null) {
                for ((k, v) in filesObj.entrySet()) {
                    if (v.isJsonPrimitive) files[k] = v.asString
                }
            }
            val countsObj = root.getAsJsonObject("counts")
            if (countsObj != null) {
                for ((k, v) in countsObj.entrySet()) {
                    if (v.isJsonPrimitive) counts[k] = v.asInt
                }
            }
            val pgObj = root.getAsJsonObject("plant_group")
            if (pgObj != null) {
                for ((k, v) in pgObj.entrySet()) {
                    if (v.isJsonPrimitive) plantGroup[k] = v.asString
                }
            }
            val totalEl = root.get("total")
            total = if (totalEl != null && totalEl.isJsonPrimitive) totalEl.asInt else plantGroup.size
            val errArr = root.getAsJsonArray("errors")
            if (errArr != null) {
                for (el in errArr) {
                    if (el != null && el.isJsonPrimitive) _errors.add("index.json: ${el.asString}")
                }
            }
        } catch (e: Exception) {
            _errors.add("assets/plants/index.json: ${e.message}")
            total = 0
        }
        totalCount = total
    }

    /** Загрузка группы из кэша или assets (вызывается под lock). */
    private fun loadGroupLocked(group: String): Map<String, Plant> {
        cache[group]?.let { return it }
        val file = files[group]
        val loaded: Map<String, Plant> = if (file == null) {
            _errors.add("$group: файл группы не указан в index.json")
            emptyMap()
        } else {
            try {
                val text = GZIPInputStream(assets.open("plants/$file")).bufferedReader(Charsets.UTF_8).use { it.readText() }
                val arr = JsonParser.parseString(text).asJsonArray
                val map = LinkedHashMap<String, Plant>()
                for (el in arr) {
                    val p = gson.fromJson(el, Plant::class.java)
                    if (p.id.isBlank() || p.group !in GROUP_IDS) {
                        _errors.add("$file: некорректное растение ${p.id}")
                        continue
                    }
                    if (map.containsKey(p.id) || (plantGroup[p.id] != null && plantGroup[p.id] != p.group)) {
                        _errors.add("$file: дублирующийся id ${p.id}")
                        continue
                    }
                    map[p.id] = p
                }
                map
            } catch (e: Exception) {
                _errors.add("$file: ${e.message}")
                emptyMap()
            }
        }
        cache[group] = loaded
        return loaded
    }

    fun get(id: String): Plant? = synchronized(lock) {
        val group = plantGroup[id] ?: return null
        loadGroupLocked(group)[id]
    }

    fun groups(): List<GroupInfo> = synchronized(lock) {
        GROUPS.map { g -> GroupInfo(g.id, g.name, g.icon, g.description, counts[g.id] ?: 0) }
    }

    fun listPlants(group: String? = null, query: String? = null): List<LibrarySummary> {
        val order = GROUPS.withIndex().associate { it.value.id to it.index }
        val q = query?.trim()?.lowercase().orEmpty()
        val words = if (q.isEmpty()) emptyList() else q.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val target = group?.trim()
        val allGroups = target.isNullOrBlank() || target == "all"
        val groupIds: List<String> = when {
            allGroups -> GROUPS.map { it.id }
            target != null && target in GROUP_IDS -> listOf(target)
            else -> return emptyList()
        }
        val result = ArrayList<LibrarySummary>()
        for (gid in groupIds) {
            val plants: List<Plant> = synchronized(lock) { loadGroupLocked(gid).values.toList() }
            for (p in plants) {
                if (!allGroups && p.group != target) continue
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
            watering = p.care.watering, imageEmoji = GROUP_ICONS[p.group] ?: "🌱", photo = p.photo,
        )
    }

    fun detail(id: String): Plant? {
        val p = get(id) ?: return null
        val g = GROUPS.firstOrNull { it.id == p.group }
        return p.copy(
            groupName = g?.name ?: p.group,
            groupIcon = g?.icon ?: "🌱",
            imageEmoji = GROUP_ICONS[p.group] ?: "🌱",
        )
    }

    companion object {
        /** Максимум одновременно удерживаемых групп в LRU-кэше. */
        const val CACHE_SIZE: Int = 2

        data class GroupDef(val id: String, val name: String, val icon: String, val description: String)

        val GROUP_IDS: Set<String> = setOf(
            "fruit_trees", "berry_plants", "southern_crops", "vines", "vegetables", "field_crops",
            "herbs", "ornamental_shrubs", "conifers", "perennials", "annuals", "houseplants",
        )

        val GROUPS: List<GroupDef> = listOf(
            GroupDef("fruit_trees", "Плодовые деревья", "🌳", "Яблони, груши, косточковые, орехи и редкие плодовые"),
            GroupDef("berry_plants", "Ягодные культуры", "🫐", "Смородина, крыжовник, малина, голубика, земляника"),
            GroupDef("southern_crops", "Южные культуры", "🍊", "Хурма, гранат, инжир, цитрусы, маслина, фейхоа"),
            GroupDef("vines", "Лианы и виноград", "🍇", "Виноград, клематис, актинидия"),
            GroupDef("vegetables", "Овощные культуры", "🥕", "Томаты, огурцы, корнеплоды, капуста, бахчевые, бобовые"),
            GroupDef("field_crops", "Полевые культуры", "🌾", "Зерновые, зернобобовые, масличные, технические и кормовые"),
            GroupDef("herbs", "Зелень и пряные травы", "🌿", "Укроп, петрушка, базилик, мята, салат, лекарственные травы"),
            GroupDef("ornamental_shrubs", "Декоративные кустарники", "🌹", "Розы, гортензии, сирень, барбарис, рододендрон"),
            GroupDef("conifers", "Хвойные растения", "🌲", "Ели, сосны, можжевельники, туи, пихты, лиственницы, тис"),
            GroupDef("perennials", "Многолетние цветы", "🌸", "Пионы, флоксы, ирисы, хосты, лаванда"),
            GroupDef("annuals", "Цветущие однолетники", "🌺", "Петунии, бархатцы, циннии, пеларгонии"),
            GroupDef("houseplants", "Комнатные растения", "🪴", "Фикус, монстера, орхидеи, сансевиерия, суккуленты"),
        )

        val GROUP_ICONS: Map<String, String> = GROUPS.associate { it.id to it.icon }

        /** Критическая температура для активной вегетации/цветения (весна–лето), °C. */
        val FROST_ACTIVE_C: Map<String, Double> = mapOf(
            "apple" to -4.0, "pear" to -3.0, "cherry" to -2.0, "plum" to -3.0, "apricot" to -1.0, "peach" to -1.0,
            "blackcurrant" to -3.0, "redcurrant" to -3.0, "gooseberry" to -3.0, "raspberry" to -2.0, "blackberry" to -2.0, "honeysuckle" to -4.0,
            "blueberry" to -3.0, "strawberry" to -1.0, "grapes" to -2.0, "clematis" to -2.0, "actinidia" to -2.0, "tomato" to 0.0,
            "cucumber" to 0.0, "pepper" to 1.0, "eggplant" to 1.0, "zucchini" to 0.0, "potato" to -1.0, "carrot" to -3.0,
            "beet" to -2.0, "cabbage" to -3.0, "onion" to -3.0, "garlic" to -4.0, "peas" to -2.0, "dill" to -2.0,
            "parsley" to -3.0, "basil" to 2.0, "mint" to -3.0, "thyme" to -2.0, "cilantro" to -2.0, "lettuce" to -2.0,
            "rose" to -2.0, "hydrangea" to -1.0, "lilac" to -3.0, "spirea" to -3.0, "forsythia" to -3.0, "barberry" to -4.0,
            "rhododendron" to -3.0, "thuja" to -4.0, "peony" to -3.0, "phlox" to -3.0, "iris" to -3.0, "hosta" to -2.0,
            "daylily" to -3.0, "astilbe" to -2.0, "echinacea" to -3.0, "lavender" to -3.0, "petunia" to 2.0, "marigolds" to 1.0,
            "zinnia" to 1.0, "calendula" to -2.0, "nasturtium" to 1.0, "pelargonium" to 2.0, "quince" to -2.0, "cherry_plum" to -2.0,
            "sweet_cherry" to -2.0, "walnut" to -2.0, "hazelnut" to -3.0, "sea_buckthorn" to -3.0, "viburnum" to -3.0, "dogwood" to -3.0,
            "aronia" to -3.0, "elderberry" to -2.0, "gumi" to -3.0, "yoshta" to -3.0, "cranberry" to -2.0, "schisandra" to -2.0,
            "virginia_creeper" to -3.0, "campsis" to -1.0, "wisteria" to -1.0, "ivy" to -1.0, "juniper" to -4.0, "boxwood" to -2.0,
            "weigela" to -2.0, "deutzia" to -2.0, "mock_orange" to -3.0, "cotoneaster" to -3.0, "hawthorn" to -3.0, "magnolia" to -1.0,
            "derain" to -3.0, "physocarpus" to -4.0, "pumpkin" to 0.0, "beans" to 0.0, "radish" to -3.0, "turnip" to -3.0,
            "daikon" to -3.0, "leek" to -3.0, "celery" to -1.0, "broccoli" to -2.0, "cauliflower" to -1.0, "corn" to 1.0,
            "asparagus" to -3.0, "rhubarb" to -4.0, "oregano" to -3.0, "sage" to -3.0, "rosemary" to 0.0, "tarragon" to -3.0,
            "lovage" to -3.0, "chamomile" to -3.0, "chrysanthemum" to -2.0, "rudbeckia" to -3.0, "primula" to -3.0, "lily" to -3.0,
            "tulip" to -4.0, "delphinium" to -3.0, "lupin" to -4.0, "heuchera" to -3.0, "sunflower" to 0.0, "sweet_pea" to -1.0,
            "lobelia" to 1.0, "begonia" to 1.0, "alyssum" to -1.0, "cosmos" to 0.0
        )

        val GROUP_FROST_DEFAULT_C: Map<String, Double> = mapOf(
            "fruit_trees" to -3.0, "berry_plants" to -2.0, "southern_crops" to 0.0, "vines" to -2.0,
            "vegetables" to 0.0, "field_crops" to -3.0, "herbs" to -1.0, "ornamental_shrubs" to -2.0,
            "conifers" to -5.0, "perennials" to -2.0, "annuals" to 1.0, "houseplants" to 3.0,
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
