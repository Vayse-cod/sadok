package ru.sadok.app

import android.content.Context
import com.google.gson.FieldNamingPolicy
import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken

/** Подкормка из справочника культуры (месяцы + что + зачем). */
data class AgroFeedRec(
    val months: List<Int> = emptyList(),
    val what: String = "",
    val why: String = "",
)

data class AgroPruning(val whenMonths: List<Int> = emptyList(), val how: String = "")

data class AgroCareBlock(
    val watering: String = "",
    val pruning: AgroPruning = AgroPruning(),
    val mulching: String = "",
    val winterizing: String = "",
)

data class AgroSeasonalBlock(val months: List<Int> = emptyList(), val tasks: List<String> = emptyList())

/** Болезнь или вредитель культуры в знаниях агронома. */
data class AgroIssueRec(
    val name: String = "",
    val symptoms: String = "",
    val treatment: List<String> = emptyList(),
    val prevention: List<String> = emptyList(),
    val photo: String = "",
)

/** Знания агронома по одной культуре библиотеки (ассет agro/crops_ru.json, все 220+ культур). */
data class AgroCrop(
    val id: String = "",
    val name: String = "",
    val latin: String = "",
    val group: String = "",
    val groupName: String = "",
    val summary: String = "",
    val photoClasses: List<String> = emptyList(),
    val care: AgroCareBlock = AgroCareBlock(),
    val feeding: List<AgroFeedRec> = emptyList(),
    val seasonal: List<AgroSeasonalBlock> = emptyList(),
    val diseases: List<AgroIssueRec> = emptyList(),
    val pests: List<AgroIssueRec> = emptyList(),
)

/** Загрузка знаний агронома по всем культурам (единый источник — библиотека, ассет собирает sync_assets.py). */
class AgroCropBase(private val context: Context) {
    @Volatile private var cache: List<AgroCrop>? = null
    @Volatile private var byId: Map<String, AgroCrop>? = null

    private val gson = GsonBuilder().setFieldNamingPolicy(FieldNamingPolicy.LOWER_CASE_WITH_UNDERSCORES).create()

    fun all(): List<AgroCrop> {
        cache?.let { return it }
        synchronized(this) {
            cache?.let { return it }
            val text = context.assets.open(ASSET_PATH).bufferedReader(Charsets.UTF_8).use { it.readText() }
            val root = JsonParser.parseString(text).asJsonObject
            val type = object : TypeToken<List<AgroCrop>>() {}.type
            val arr = root.getAsJsonArray("crops") ?: throw IllegalStateException("В crops_ru.json нет списка культур")
            val list: List<AgroCrop> = gson.fromJson(arr, type)
            cache = list
            byId = list.associateBy { it.id }
            return list
        }
    }

    fun find(id: String): AgroCrop? {
        all()
        return byId?.get(id)
    }

    companion object {
        const val ASSET_PATH = "agro/crops_ru.json"
    }
}

/** Превращение карточки культуры библиотеки в «класс агронома» для карточки результата и плана по погоде. */
object AgroCropKnowledge {
    data class Built(val agroClass: AgroClass, val feedTip: String?, val issue: AgroIssueRec?)

    fun feedingTips(crop: AgroCrop, month: Int): List<String> {
        val cur = crop.feeding.filter { month in it.months }
        val rest = crop.feeding.filter { month !in it.months }
        return (cur + rest).take(3).map { "${it.what.trim()} — ${it.why.trim()}".trim() }
    }

    fun feedTipForMonth(crop: AgroCrop, month: Int): String? {
        val cur = crop.feeding.firstOrNull { month in it.months } ?: crop.feeding.firstOrNull() ?: return null
        return "${cur.what.trim()} — ${cur.why.trim()}".trim()
    }

    /**
     * kind: "healthy" | "disease" | "pest"; issueName обязателен для disease/pest.
     * Для болезни/вредителя лечение и профилактика берутся из карточки культуры, для здоровой —
     * общий уход и сезонные задачи. Подкормка — по текущему месяцу (feedTip для планировщика).
     */
    fun build(crop: AgroCrop, month: Int, kindRaw: String, issueNameRaw: String?): Built {
        val kind = when (kindRaw) {
            "healthy" -> "healthy"
            "pest" -> "pest"
            "disease" -> "disease"
            else -> throw IllegalArgumentException("kind: выберите болезнь, вредителя или «здорово»")
        }
        val feedTip = feedTipForMonth(crop, month)
        val feeding = feedingTips(crop, month)
        if (kind == "healthy") {
            val seasonalAll = crop.seasonal.flatMap { it.tasks }.map { it.trim() }.filter { it.isNotEmpty() }
            val seasonalNow = crop.seasonal.filter { month in it.months }.flatMap { it.tasks }.map { it.trim() }.filter { it.isNotEmpty() }
            val seasonalPick = (if (seasonalNow.isNotEmpty()) seasonalNow else seasonalAll).take(2)
            val preventive = (crop.diseases.firstOrNull()?.prevention ?: emptyList()).take(1) +
                (crop.pests.firstOrNull()?.prevention ?: emptyList()).take(1)
            val careSteps = listOf(
                crop.care.watering.trim(),
                crop.care.mulching.trim(),
                "Подготовка к зиме: ${crop.care.winterizing.trim()}",
            ).filter { it.length > 8 }
            val klass = AgroClass(
                label = "lib:${crop.id}:healthy",
                crop = crop.name,
                cropLatin = crop.latin,
                plantId = crop.id,
                condition = "Здоровое растение",
                kind = "healthy",
                summary = crop.summary,
                symptoms = "",
                treatment = careSteps,
                prevention = (seasonalPick + preventive).distinct().take(4),
                fertilizing = feeding,
                libraryAliases = emptyList(),
            )
            return Built(klass, feedTip, null)
        }
        val name = issueNameRaw?.trim().orEmpty()
        val list = if (kind == "pest") crop.pests else crop.diseases
        val issue = list.firstOrNull { it.name == name }
            ?: throw IllegalArgumentException("У культуры «${crop.name}» нет ${if (kind == "pest") "такого вредителя" else "такой болезни"}: выберите из списка")
        val klass = AgroClass(
            label = "lib:${crop.id}:$kind:${issue.name.take(60)}",
            crop = crop.name,
            cropLatin = crop.latin,
            plantId = crop.id,
            condition = issue.name,
            kind = kind,
            summary = issue.symptoms,
            symptoms = issue.symptoms,
            treatment = issue.treatment,
            prevention = issue.prevention,
            fertilizing = feeding,
            libraryAliases = emptyList(),
        )
        return Built(klass, feedTip, issue)
    }
}
