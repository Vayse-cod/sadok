package ru.sadok.app

import android.content.Context
import com.google.gson.FieldNamingPolicy
import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import java.util.Locale

/** Знание агронома по одному классу встроенной модели PlantVillage (38 классов, 14 культур). */
data class AgroClass(
    val label: String = "",
    val crop: String = "",
    val cropLatin: String = "",
    val plantId: String? = null,
    val condition: String = "",
    val kind: String = "healthy", // healthy | disease | pest
    val summary: String = "",
    val symptoms: String = "",
    val treatment: List<String> = emptyList(),
    val prevention: List<String> = emptyList(),
    val fertilizing: List<String> = emptyList(),
    val libraryAliases: List<String> = emptyList(),
    // Расширенные агротребования (заполняются для культур из знаний агронома; у классов фото-модели — null)
    val frostC: Double? = null,
    val heatC: Double? = null,
    val phMin: Double? = null,
    val phMax: Double? = null,
    val phLabel: String? = null,
    val moistureNote: String? = null,
    val weatherNote: String? = null,
    val careTip: String? = null,
    val subtypesNote: String? = null,
)

/** Результат классификатора: класс и уверенность (0..1). */
data class AgroPrediction(val agroClass: AgroClass, val confidence: Double)

/** Справочник агронома и разбор ответа on-device модели. Без сети и платных API. */
object AgroKnowledge {
    const val ASSET_PATH = "agro/classes_ru.json"
    const val LABELS_ASSET_PATH = "agro/plantvillage_labels.txt"
    const val MODEL_ASSET_PATH = "agro/plantvillage.tflite"
    const val MODEL_NAME = "PlantVillage · MobileNetV2 (38 классов, 14 культур)"
    const val MODEL_LICENSE = "Apache-2.0"
    const val TOP_K = 3

    /** Ниже этого порога диагноз считается ненадёжным и показывается как «не уверен». */
    const val CONFIDENT_THRESHOLD = 0.60
    const val TENTATIVE_THRESHOLD = 0.40

    /** Минимальная доля вариантов кадра (TTA), согласных с итоговым ответом. */
    const val MIN_AGREEMENT = 0.80

    /**
     * Препараты защиты растений, разрешённые в рознице РФ (аудит 19.12.2026, docs/products-audit.md).
     * Основы названий; проверка в тексте — по границам слова с типичными русскими окончаниями,
     * чтобы «Скорректируйте» не считалось упоминанием «Скор».
     */
    val PROTECTION_PRODUCTS: List<String> = listOf(
        "фитоверм", "актар", "танрек", "биотлин", "битоксибациллин", "лепидоцид", "фуфанон-нова",
        "кинмикс", "алатар", "абига-пик", "хом", "ордан", "ревус", "профит голд", "раек", "скор",
        "топаз", "хорус", "тиовит джет", "превикур энерджи", "фитоспорин-м", "алирин-б", "гамаир",
        "трихоцин", "глиокладин", "фитолавин", "гроза-6", "слизнеед нео", "профилактин био",
        "бордоск", "купорос",
    )

    /** Удобрения и подкормки, доступные в рознице РФ (для выбора шага подкормки в плане). */
    val FERTILIZER_PRODUCTS: List<String> = listOf(
        "хелат", "акварин", "кристалон", "фертик", "нитроаммофоск", "азофоск", "суперфосфат",
        "калимагнези", "селитр", "кали", "мочевин", "зол", "перегно", "компост", "доломит",
        "сульфат калия",
    )

    val KNOWN_PRODUCTS: List<String> = PROTECTION_PRODUCTS + FERTILIZER_PRODUCTS

    private fun regexesFor(products: List<String>): List<Regex> {
        val endings = "(?:а|я|у|ю|ой|ей|ою|ею|ом|ем|ый|им|ым|ого|ому|ая|ую|ое|ые|ых|ыми|ы|и|е|й|ь)?"
        return products.map { raw ->
            val stem = Regex.escape(raw.lowercase(Locale.ROOT).replace('ё', 'е'))
            Regex("(?<![\\p{L}\\p{N}])$stem$endings(?![\\p{L}\\p{N}])")
        }
    }

    private val protectionRegexes: List<Regex> by lazy { regexesFor(PROTECTION_PRODUCTS) }
    private val fertilizerRegexes: List<Regex> by lazy { regexesFor(FERTILIZER_PRODUCTS) }
    private val allProductRegexes: List<Regex> by lazy { regexesFor(KNOWN_PRODUCTS) }

    @Volatile
    private var cached: List<AgroClass>? = null

    @Volatile
    private var cachedByLabel: Map<String, AgroClass>? = null

    fun load(context: Context): List<AgroClass> {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val text = context.assets.open(ASSET_PATH).bufferedReader(Charsets.UTF_8).use { it.readText() }
            val list = parse(text)
            cached = list
            cachedByLabel = list.associateBy { it.label }
            return list
        }
    }

    fun parse(json: String): List<AgroClass> {
        val type = object : TypeToken<List<AgroClass>>() {}.type
        val gson = GsonBuilder().setFieldNamingPolicy(FieldNamingPolicy.LOWER_CASE_WITH_UNDERSCORES).create()
        val list: List<AgroClass> = gson.fromJson(json, type)
        if (list.isEmpty()) throw IllegalStateException("Пустой справочник агронома")
        return list
    }

    fun find(context: Context, label: String): AgroClass? {
        load(context)
        return cachedByLabel?.get(label)
    }

    /** Топ-K предсказаний по массиву вероятностей; порядок классов = порядок строк labels. */
    fun rank(scores: DoubleArray, classes: List<AgroClass>, topK: Int = TOP_K): List<AgroPrediction> {
        if (scores.size != classes.size) {
            throw IllegalStateException("Модель вернула ${scores.size} классов, в справочнике ${classes.size}")
        }
        return scores.indices
            .sortedByDescending { scores[it] }
            .take(topK.coerceAtLeast(1))
            .map { AgroPrediction(classes[it], scores[it].coerceIn(0.0, 1.0)) }
    }

    private fun matchesAny(text: String, regexes: List<Regex>): Boolean {
        val low = text.lowercase(Locale.ROOT).replace('ё', 'е')
        return regexes.any { it.containsMatchIn(low) }
    }

    /** Упоминание препарата защиты растений (не удобрения). */
    fun mentionsProtection(text: String): Boolean = matchesAny(text, protectionRegexes)

    /** Упоминание удобрения/подкормки. */
    fun mentionsFertilizer(text: String): Boolean = matchesAny(text, fertilizerRegexes)

    /** Упоминание любого препарата или удобрения из справочника. */
    fun mentionsProduct(text: String): Boolean = matchesAny(text, allProductRegexes)

    /** Шаг лечения с разрешённым препаратом защиты (для окна обработки по погоде); null, если такого нет. */
    fun treatmentProductStep(agroClass: AgroClass): String? =
        agroClass.treatment.firstOrNull { mentionsProtection(it) }

    /**
     * Подкормка (для плана по дням). Для больного растения — поддерживающая после лечения;
     * для здорового — по сезону месяца: весной весенняя заправка, летом подкормка в цветение/
     * налив, осенью фосфорно-калийная; без привязки к месяцу — первый совет с удобрением.
     */
    fun fertilizingStep(agroClass: AgroClass, month: Int? = null): String? {
        val tips = agroClass.fertilizing.map { it.trim() }.filter { it.isNotEmpty() }
        if (tips.isEmpty()) return null
        if (agroClass.kind != "healthy") {
            return tips.firstOrNull { it.contains("после лечения", true) || it.contains("поддерж", true) }
                ?: tips.firstOrNull { mentionsFertilizer(it) || mentionsProtection(it) }
                ?: tips.first()
        }
        val withProduct = { t: String -> mentionsFertilizer(t) || mentionsProtection(t) }
        if (month == null) return tips.firstOrNull(withProduct) ?: tips.first()
        val spring = month in 3..5
        val summer = month in 6..8
        val autumn = month in 9..11
        val seasonal = when {
            spring -> tips.firstOrNull { it.contains("весн", true) || it.contains("бутониз", true) }
            summer -> tips.firstOrNull {
                it.contains("цветен", true) || it.contains("налив", true) || it.contains("плод", true) ||
                    it.contains("бутониз", true) || it.contains("подкорм", true)
            }
            autumn -> tips.firstOrNull {
                it.contains("осен", true) || it.contains("фосфорно-калий", true) ||
                    it.contains("калийно-фосфор", true) || it.contains("вызрев", true)
            }
            else -> null
        }
        if (seasonal != null) return seasonal
        // Осенью здоровые растения подкармливают только фосфорно-калием; если такого совета нет — не планируем
        if (autumn) return null
        // Не предлагаем «весенний» совет в другой сезон, если есть нейтральный с удобрением
        val neutral = tips.firstOrNull { !it.contains("весн", true) && withProduct(it) }
        return if (spring) (tips.firstOrNull(withProduct) ?: tips.first())
        else (neutral ?: tips.firstOrNull(withProduct) ?: tips.first())
    }

    fun kindLabel(kind: String): String = when (kind) {
        "disease" -> "Болезнь"
        "pest" -> "Вредитель"
        else -> "Здорово"
    }

    /** Локализованная подпись уверенности (с учётом проверки несколькими вариантами кадра). */
    fun confidenceLabel(confidence: Double, confident: Boolean = confidence >= CONFIDENT_THRESHOLD): String {
        val pct = Math.round(confidence * 100).toInt()
        return when {
            confident -> "$pct% · уверенно"
            confidence >= TENTATIVE_THRESHOLD -> "$pct% · предположительно"
            else -> "$pct% · низкая уверенность"
        }
    }

    /** Итог ансамбля по нескольким вариантам кадра (оригинал, отражение, масштаб, яркость). */
    data class AgroEnsemble(
        val top: List<AgroPrediction>,
        val confidence: Double,
        val agreement: Double,
        val variants: Int,
        val confident: Boolean,
    )

    /**
     * Усредняет вероятности вариантов кадра и считает согласие: если варианты дали разные
     * классы или средняя уверенность низкая, диагноз помечается как ненадёжный. Это ловит
     * скриншоты и нечёткие фото, на которых обычный softmax бывает обманчиво высоким.
     */
    fun ensemble(
        variantScores: List<DoubleArray>,
        classes: List<AgroClass>,
        minAgreement: Double = MIN_AGREEMENT,
    ): AgroEnsemble {
        if (variantScores.isEmpty()) throw IllegalArgumentException("Нет вариантов кадра для ансамбля")
        val n = classes.size
        val mean = DoubleArray(n)
        val winnerVotes = IntArray(n)
        for (scores in variantScores) {
            if (scores.size != n) throw IllegalStateException("Модель вернула ${scores.size} классов, в справочнике $n")
            var best = 0
            for (i in 0 until n) {
                mean[i] += scores[i]
                if (scores[i] > scores[best]) best = i
            }
            winnerVotes[best]++
        }
        for (i in 0 until n) mean[i] /= variantScores.size
        val topIdx = (0 until n).maxByOrNull { mean[it] } ?: 0
        val confidence = mean[topIdx].coerceIn(0.0, 1.0)
        val agreement = winnerVotes[topIdx].toDouble() / variantScores.size
        val confident = confidence >= CONFIDENT_THRESHOLD && agreement >= minAgreement
        return AgroEnsemble(rank(mean, classes), confidence, agreement, variantScores.size, confident)
    }

    data class LibraryLink(
        val plantId: String,
        val plantName: String,
        val diseaseName: String? = null,
        val photo: String? = null,
        val symptoms: String? = null,
    )

    /** Поиск болезни/вредителя из библиотеки по алиасам класса (без Android-зависимостей, для тестов). */
    fun matchDisease(agroClass: AgroClass, plant: Plant): DiseasePest? {
        if (agroClass.kind == "healthy") return null
        val aliases = agroClass.libraryAliases.map { it.lowercase(Locale.ROOT).replace('ё', 'е') }.filter { it.length >= 3 }
        if (aliases.isEmpty()) return null
        var best: DiseasePest? = null
        var bestScore = 0
        for (d in plant.diseases + plant.pests) {
            val name = d.name.lowercase(Locale.ROOT).replace('ё', 'е')
            for (a in aliases) {
                if (name.contains(a) || a.contains(name)) {
                    if (a.length > bestScore) {
                        bestScore = a.length
                        best = d
                    }
                }
            }
        }
        return best
    }

    /** Связь класса модели с карточкой растения (и, если повезло, болезнью/вредителем) в библиотеке. */
    fun libraryLink(agroClass: AgroClass, library: PlantLibrary): LibraryLink? {
        val plant = agroClass.plantId?.let { library.get(it) } ?: return null
        val best = matchDisease(agroClass, plant)
        return LibraryLink(
            plantId = plant.id,
            plantName = plant.name,
            diseaseName = best?.name,
            photo = best?.photo,
            symptoms = best?.symptoms,
        )
    }

    /** JSON диагноза без плана (его добавляет AgroPlanner). */
    fun diagnosisJson(
        agroClass: AgroClass,
        confidence: Double,
        top: List<AgroPrediction>,
        link: LibraryLink?,
        confident: Boolean = confidence >= CONFIDENT_THRESHOLD,
    ): JsonObject {
        val topArr = JsonArray()
        for (p in top) {
            topArr.add(
                jsonObjectOf(
                    "label" to p.agroClass.label,
                    "crop" to p.agroClass.crop,
                    "condition" to p.agroClass.condition,
                    "kind" to p.agroClass.kind,
                    "confidence" to p.confidence,
                ),
            )
        }
        return jsonObjectOf(
            "label" to agroClass.label,
            "crop" to agroClass.crop,
            "crop_latin" to agroClass.cropLatin,
            "plant_id" to agroClass.plantId,
            "condition" to agroClass.condition,
            "kind" to agroClass.kind,
            "kind_label" to kindLabel(agroClass.kind),
            "confidence" to confidence,
            "confidence_label" to confidenceLabel(confidence, confident),
            "confident" to confident,
            "summary" to agroClass.summary,
            "symptoms" to agroClass.symptoms,
            "treatment" to jsonArrayOfStrings(agroClass.treatment),
            "prevention" to jsonArrayOfStrings(agroClass.prevention),
            "fertilizing" to jsonArrayOfStrings(agroClass.fertilizing),
            "library" to (link?.let {
                jsonObjectOf(
                    "plant_id" to it.plantId,
                    "plant_name" to it.plantName,
                    "disease_name" to it.diseaseName,
                    "photo" to it.photo,
                    "symptoms" to it.symptoms,
                )
            } ?: JsonObject()),
            "top" to topArr,
        )
    }
}
