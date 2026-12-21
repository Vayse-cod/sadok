package ru.sadok.app

import android.util.Base64
import android.util.Log
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.time.Instant

/**
 * Бэкенд встроенного агронома «Садка»:
 *  • фото-диагностика 38 состояний по 14 культурам (PlantVillage MobileNetV2 на LiteRT, офлайн, бесплатно);
 *  • знания по ВСЕМ культурам библиотеки (ассет agro/crops_ru.json): подбор болезни/вредителя по культуре
 *    и признакам, лечение, профилактика, подкормка;
 *  • план ухода на 7 дней по прогнозу Open-Meteo и журнал определений.
 * Все методы вызываются из HTTP-роутера вне общей блокировки движка (блокировка — только на коротких
 * операциях с БД; сеть/модель — без неё).
 */
object AgroApi {
    /** Ограничения согласованы с лимитом тела HTTP-запроса (2 МБ в HttpServer.kt). */
    const val MAX_IMAGE_CHARS = 1_900_000
    const val MAX_THUMB_CHARS = 200_000
    const val MAX_IMAGE_BYTES = 1_600_000

    fun decodeImage(dataUrl: String?): ByteArray {
        val raw = dataUrl?.trim().orEmpty()
        if (raw.isEmpty()) throw IllegalArgumentException("Прикрепите фото растения")
        if (raw.length > MAX_IMAGE_CHARS) throw IllegalArgumentException("Фото слишком большое — выберите снимок поменьше")
        val payload = if (raw.startsWith("data:")) {
            val comma = raw.indexOf(',')
            if (comma < 0) throw IllegalArgumentException("Некорректный формат фото")
            raw.substring(comma + 1)
        } else raw
        val bytes = try {
            Base64.decode(payload, Base64.DEFAULT)
        } catch (e: Exception) {
            throw IllegalArgumentException("Не удалось прочитать фото. Попробуйте другой снимок.")
        }
        if (bytes.size < 32) throw IllegalArgumentException("Файл фото пуст или повреждён")
        if (bytes.size > MAX_IMAGE_BYTES) throw IllegalArgumentException("Фото слишком большое — выберите снимок поменьше")
        return bytes
    }

    /** Миниатюра для журнала: только корректный data-URL картинки, иначе пустая строка. */
    fun cleanThumb(dataUrl: String?): String {
        val s = dataUrl?.trim().orEmpty()
        if (s.isEmpty() || s.length > MAX_THUMB_CHARS) return ""
        val ok = s.startsWith("data:image/jpeg;base64,") || s.startsWith("data:image/png;base64,") ||
            s.startsWith("data:image/webp;base64,")
        return if (ok) s else ""
    }
}

/** Справка о модели и покрытии — для экрана агронома. */
fun Engine.agroInfoJson(): JsonObject {
    val classes = AgroKnowledge.load(context)
    val crops = classes.map { it.crop }.distinct()
    return jsonObjectOf(
        "model" to AgroKnowledge.MODEL_NAME,
        "license" to AgroKnowledge.MODEL_LICENSE,
        "free" to true,
        "offline" to true,
        "classes_count" to classes.size,
        "crops_count" to crops.size,
        "crops" to jsonArrayOfStrings(crops),
        "confident_threshold" to AgroKnowledge.CONFIDENT_THRESHOLD,
        "top_k" to AgroKnowledge.TOP_K,
        "max_days" to AgroPlanner.HORIZON_DAYS,
    )
}

/** План ухода на 7 дней по текущему прогнозу погоды в точке сада. */
private fun Engine.agroPlanFor(
    agroClass: AgroClass,
    mode: AgroMode,
    now: Instant,
    feedTipOverride: String? = null,
): JsonObject {
    val location = synchronized(lock) { store.getLocation() }
    val tz = location?.timezone ?: "Europe/Moscow"
    val nowLocal = now.atZone(TimeUtil.zoneOf(tz)).toLocalDateTime()
    var forecast: List<AgroDayWeather> = emptyList()
    if (location != null) {
        val weather = try {
            weatherRepo.getWeather(location, now, Engine.WEATHER_TTL_SEC, force = false).weather
        } catch (e: Exception) {
            Log.w("SadokAgro", "Прогноз для плана: ${e.message}")
            synchronized(lock) { store.readWeatherCache(weatherRepo.cacheKey(location)) }
        }
        if (weather != null) forecast = AgroPlanner.parseForecast(weather)
    }
    return AgroPlanner.build(agroClass, mode, nowLocal, forecast, location?.name, feedTipOverride)
}

/** Диагностика фото (on-device модель) и сохранение в журнал. Фото обрабатывается только на устройстве. */
fun Engine.agroDiagnose(imageDataUrl: String, thumbDataUrl: String, mode: AgroMode, now: Instant): JsonObject {
    val bytes = AgroApi.decodeImage(imageDataUrl)
    val inf = agroDiagnoser.diagnose(bytes)
    val top = inf.top
    val best = top.first()
    val agroClass = best.agroClass
    val link = AgroKnowledge.libraryLink(agroClass, library)
    val diag = AgroKnowledge.diagnosisJson(agroClass, inf.confidence, top, link, inf.confident)
    link?.plantId?.let { pid -> agroCropBase.find(pid)?.requirements?.let { diag.add("requirements", gson.toJsonTree(it)) } }
    diag.add("plan", agroPlanFor(agroClass, mode, now))
    diag.addProperty("mode", mode.key)
    diag.addProperty("source", "photo")
    diag.addProperty("variants", inf.variants)
    diag.addProperty("agreement", inf.agreement)
    val thumb = AgroApi.cleanThumb(thumbDataUrl)
    diag.addProperty("thumb", thumb)
    val createdAt = TimeUtil.iso(now)
    diag.addProperty("created_at", createdAt)
    val id = synchronized(lock) { store.insertAgroDiagnosis(createdAt, diag, thumb) }
    diag.addProperty("id", id)
    synchronized(lock) { store.updateAgroDiagnosisResult(id, diag) }
    return diag
}

/* ---------------- агроном по культуре из библиотеки (все 220+ культур) ---------------- */

/** Список культур библиотеки для выбора вручную (компактно). */
fun Engine.agroCropsList(): JsonObject {
    val arr = JsonArray()
    for (c in agroCropBase.all()) {
        arr.add(
            jsonObjectOf(
                "id" to c.id,
                "name" to c.name,
                "latin" to c.latin,
                "group" to c.group,
                "group_name" to c.groupName,
                "photo" to c.photo,
                "photo_credit" to c.photoCredit,
                "photo_classes_count" to c.photoClasses.size,
                "diseases_count" to c.diseases.size,
                "pests_count" to c.pests.size,
                "subtypes_count" to (c.requirements?.subtypes?.size ?: 0),
            ),
        )
    }
    return jsonObjectOf("items" to arr, "total" to arr.size())
}

/** Полная карточка знаний агронома по культуре: уход, подкормки, сезон, болезни и вредители. */
fun Engine.agroCropDetail(id: String): JsonObject? {
    val crop = agroCropBase.find(id) ?: return null
    val obj = gson.toJsonTree(crop).asJsonObject
    obj.addProperty("total", agroCropBase.all().size)
    return obj
}

/** Группы культур для экрана выбора (иконки/порядок как в библиотеке). */
fun Engine.agroCropGroups(): JsonObject {
    val counts = agroCropBase.all().groupingBy { it.group }.eachCount()
    val arr = JsonArray()
    for (g in library.groups()) {
        if ((counts[g.id] ?: 0) == 0) continue
        arr.add(
            jsonObjectOf(
                "id" to g.id, "name" to g.name, "icon" to g.icon, "description" to g.description,
                "total" to counts[g.id],
            ),
        )
    }
    return jsonObjectOf("groups" to arr)
}

/**
 * Результат «подбора по культуре и признакам»: выбранная болезнь/вредитель (или «здорово») из
 * знаний агронома для любой культуры библиотеки + лечение, профилактика, подкормка и план по погоде.
 */
fun Engine.agroCropResult(plantId: String, kind: String, issueName: String?, mode: AgroMode, now: Instant): JsonObject {
    val crop = agroCropBase.find(plantId) ?: throw IllegalArgumentException("Культура не найдена в знаниях агронома")
    val location = synchronized(lock) { store.getLocation() }
    val tz = location?.timezone ?: "Europe/Moscow"
    val month = now.atZone(TimeUtil.zoneOf(tz)).toLocalDate().monthValue
    val built = AgroCropKnowledge.build(crop, month, kind, issueName)
    val klass = built.agroClass
    val issue = built.issue
    val isHealthy = kind == "healthy"
    val link = AgroKnowledge.LibraryLink(
        plantId = crop.id,
        plantName = crop.name,
        diseaseName = issue?.name,
        photo = issue?.photo,
        symptoms = issue?.symptoms,
    )
    val res = AgroKnowledge.diagnosisJson(klass, 1.0, listOf(AgroPrediction(klass, 1.0)), link, confident = true)
    res.addProperty("source", "library")
    res.addProperty("confidence_label", "подбор по культуре")
    res.addProperty("condition", if (isHealthy) "Здоровое растение" else klass.condition)
    res.addProperty("mode", mode.key)
    res.addProperty("feed_tip", built.feedTip)
    res.addProperty("crop_photo", crop.photo)
    res.addProperty("crop_photo_credit", crop.photoCredit)
    crop.requirements?.let { res.add("requirements", gson.toJsonTree(it)) }
    res.add("plan", agroPlanFor(klass, mode, now, built.feedTip))
    val thumb = ""
    res.addProperty("thumb", thumb)
    val createdAt = TimeUtil.iso(now)
    res.addProperty("created_at", createdAt)
    val id = synchronized(lock) { store.insertAgroDiagnosis(createdAt, res, thumb) }
    res.addProperty("id", id)
    synchronized(lock) { store.updateAgroDiagnosisResult(id, res) }
    return res
}

/* ---------------- журнал определений ---------------- */

/** Журнал определений (последние сверху), без тяжёлого result_json. */
fun Engine.agroHistoryList(limit: Int): JsonObject {
    val (rows, total) = synchronized(lock) {
        store.listAgroDiagnoses(limit) to store.countAgroDiagnoses()
    }
    val arr = JsonArray()
    for (r in rows) {
        var source = "photo"
        var confident = r.confidence >= AgroKnowledge.CONFIDENT_THRESHOLD
        try {
            val obj = JsonParser.parseString(r.resultJson).asJsonObject
            source = obj.str("source") ?: "photo"
            confident = obj.bool("confident") ?: confident
        } catch (e: Exception) {
            // старые записи без source — считаем фото-диагностикой
        }
        val label = if (source == "library") "подбор по культуре" else AgroKnowledge.confidenceLabel(r.confidence, confident)
        arr.add(
            jsonObjectOf(
                "id" to r.id,
                "created_at" to r.createdAt,
                "label" to r.label,
                "crop" to r.crop,
                "condition" to r.condition,
                "kind" to r.kind,
                "kind_label" to AgroKnowledge.kindLabel(r.kind),
                "confidence" to r.confidence,
                "confidence_label" to label,
                "source" to source,
                "plant_id" to r.plantId,
                "thumb" to r.thumb,
            ),
        )
    }
    return jsonObjectOf("items" to arr, "total" to total)
}

/** Полная запись журнала (диагноз + сохранённый план). */
fun Engine.agroHistoryGet(id: Long): JsonObject? {
    val rec = synchronized(lock) { store.getAgroDiagnosis(id) } ?: return null
    val obj = try {
        JsonParser.parseString(rec.resultJson).asJsonObject
    } catch (e: Exception) {
        JsonObject()
    }
    obj.addProperty("id", rec.id)
    obj.addProperty("created_at", rec.createdAt)
    obj.addProperty("thumb", rec.thumb)
    return obj
}

fun Engine.agroHistoryDelete(id: Long): Boolean = synchronized(lock) { store.deleteAgroDiagnosis(id) > 0 }

fun Engine.agroHistoryClear(): Int = synchronized(lock) { store.clearAgroDiagnoses() }

/** Восстановить класс агронома из сохранённого результата (для пересчёта плана по погоде). */
private fun classFromResult(obj: JsonObject): AgroClass {
    fun strings(key: String): List<String> = obj.arr(key)?.mapNotNull { if (it.isJsonPrimitive) it.asString else null } ?: emptyList()
    return AgroClass(
        label = obj.str("label") ?: "",
        crop = obj.str("crop") ?: "",
        cropLatin = obj.str("crop_latin") ?: "",
        plantId = obj.str("plant_id"),
        condition = obj.str("condition") ?: "",
        kind = obj.str("kind") ?: "healthy",
        summary = obj.str("summary") ?: "",
        symptoms = obj.str("symptoms") ?: "",
        treatment = strings("treatment"),
        prevention = strings("prevention"),
        fertilizing = strings("fertilizing"),
        libraryAliases = emptyList(),
    )
}

/** Пересчёт плана по свежему прогнозу; если передан id — обновляет и сохранённый результат. */
fun Engine.agroPlanRefresh(id: Long?, label: String, mode: AgroMode, now: Instant): JsonObject {
    val rec = id?.let { synchronized(lock) { store.getAgroDiagnosis(it) } }
    val savedObject = rec?.let {
        try {
            JsonParser.parseString(it.resultJson).asJsonObject
        } catch (e: Exception) {
            null
        }
    }
    val agroClass: AgroClass
    val feedTip: String?
    if (savedObject != null) {
        agroClass = classFromResult(savedObject)
        feedTip = savedObject.str("feed_tip")
    } else {
        val known = AgroKnowledge.find(context, label) ?: throw IllegalArgumentException("Неизвестный класс модели: $label")
        // Для классов модели подкормка подбирается планировщиком по сезону
        agroClass = known
        feedTip = null
    }
    val plan = agroPlanFor(agroClass, mode, now, feedTip)
    if (id != null && savedObject != null) {
        synchronized(lock) {
            savedObject.add("plan", plan)
            savedObject.addProperty("mode", mode.key)
            store.updateAgroDiagnosisResult(id, savedObject)
        }
    }
    return jsonObjectOf("id" to id, "label" to label, "mode" to mode.key, "plan" to plan)
}
