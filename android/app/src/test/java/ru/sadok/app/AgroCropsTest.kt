package ru.sadok.app

import com.google.gson.FieldNamingPolicy
import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AgroCropsTest {
    private fun asset(name: String): File {
        val candidates = listOf(File("src/main/assets/$name"), File("app/src/main/assets/$name"))
        return candidates.firstOrNull { it.exists() } ?: error("Не найден ассет $name")
    }

    private fun sampleCrop(): AgroCrop = AgroCrop(
        id = "tomato", name = "Томат", latin = "Solanum lycopersicum", group = "vegetables",
        groupName = "Овощные культуры", summary = "Теплолюбивая культура.",
        photo = "img/plants/tomato.jpg", photoCredit = "Фото: тест, iNaturalist, CC0",
        photoClasses = listOf("Tomato___Late_blight", "Tomato___healthy"),
        requirements = AgroRequirements(
            phMin = 6.0, phMax = 6.8, phLabel = "нейтральная", moistureNeed = "high", drainage = "medium",
            droughtTolerance = "low", waterloggingTolerance = "low", windTolerance = "low", frostC = 0.0, heatC = 30.0,
            moistureNote = "Поливайте регулярно под корень, не допускайте переувлажнения.", weatherNote = "Теплолюбив, боится заморозков.",
            careTip = "Поддерживайте pH около 6,0–6,8.", subtypes = listOf(
                AgroSubtype("Индетерминантные", "Неограниченный рост, для теплиц."),
                AgroSubtype("Детерминантные", "Компактные, для открытого грунта."),
            ),
        ),
        care = AgroCareBlock(
            watering = "Поливайте под корень тёплой водой утром.",
            pruning = AgroPruning(listOf(6, 7), "Удаляйте пасынки и нижние листья."),
            mulching = "Мульчируйте соломой.",
            winterizing = "В средней полосе выращивают через рассаду.",
        ),
        feeding = listOf(
            AgroFeedRec(listOf(3, 4, 5), "Весной заправьте грядку Азофоской", "по инструкции производителя"),
            AgroFeedRec(listOf(6, 7, 8), "В период цветения подкармливайте Акварином", "по инструкции производителя"),
            AgroFeedRec(listOf(7), "При хлорозе применяйте Хелат железа", "по инструкции производителя"),
        ),
        seasonal = listOf(
            AgroSeasonalBlock(listOf(3, 4, 5), listOf("Посейте рассаду в марте.", "Высадите в теплицу в мае.")),
            AgroSeasonalBlock(listOf(7, 8, 9), listOf("Подвяжите кусты.", "Собирайте плоды по мере созревания.")),
        ),
        diseases = listOf(
            AgroIssueRec(
                "Фитофтороз", "Бурые пятна на листьях и плодах.", listOf("Удалите поражённые листья.", "Обработайте Ревусом по инструкции производителя.", "Проветрите теплицу."),
                listOf("Соблюдайте севооборот.", "Мульчируйте почву."), "img/diseases/leaf_spot.jpg",
            ),
        ),
        pests = listOf(
            AgroIssueRec(
                "Паутинный клещ", "Тонкая паутинка и светлые точки на листьях.", listOf("Повысьте влажность воздуха.", "Обработайте Фитовермом по инструкции производителя.", "Повторите через 5–7 дней."),
                listOf("Осматривайте нижнюю сторону листьев.", "Удаляйте сорняки."), "img/diseases/spider_mite.jpg",
            ),
        ),
    )

    @Test
    fun libraryHealthyCardBuildsCareAndSeasonalAdviceWithCurrentFeedTip() {
        val crop = sampleCrop()
        val built = AgroCropKnowledge.build(crop, 6, "healthy", null)
        val k = built.agroClass
        assertEquals("healthy", k.kind)
        assertEquals("Здоровое растение", k.condition)
        assertEquals("lib:tomato:healthy", k.label)
        assertEquals("Томат", k.crop)
        assertEquals("tomato", k.plantId)
        assertEquals(3, k.treatment.size)
        assertTrue(k.treatment.first().contains("Поливайте под корень"))
        assertTrue(k.treatment.any { it.contains("Мульчируйте соломой") })
        assertTrue(k.prevention.any { it.contains("Высадите в теплицу") })
        assertTrue(k.prevention.any { it.contains("Соблюдайте севооборот") })
        // Подкормка: июньский совет идёт первым
        assertEquals(3, k.fertilizing.size)
        assertTrue(k.fertilizing.first().contains("цветения"))
        assertTrue(built.feedTip!!.contains("Период цветения") || built.feedTip!!.contains("цветения"))
        assertEquals(null, built.issue)
        // Расширенные агротребования переданы в класс агронома
        assertEquals(0.0, k.frostC!!, 1e-9)
        assertEquals(30.0, k.heatC!!, 1e-9)
        assertEquals(6.0, k.phMin!!, 1e-9)
        assertEquals(6.8, k.phMax!!, 1e-9)
        assertEquals("нейтральная", k.phLabel)
        assertTrue(k.careTip!!.contains("pH"))
        assertTrue(k.subtypesNote!!.contains("Индетерминантные"))
        assertTrue(k.moistureNote!!.contains("Поливайте"))
    }

    @Test
    fun libraryDiseaseAndPestCardsUseIssueTreatmentAndPrevention() {
        val crop = sampleCrop()
        val dis = AgroCropKnowledge.build(crop, 7, "disease", "Фитофтороз")
        assertEquals("Фитофтороз", dis.agroClass.condition)
        assertEquals("disease", dis.agroClass.kind)
        assertEquals("lib:tomato:disease:Фитофтороз", dis.agroClass.label)
        assertEquals("Бурые пятна на листьях и плодах.", dis.agroClass.summary)
        assertEquals(3, dis.agroClass.treatment.size)
        assertTrue(dis.agroClass.treatment[1].contains("Ревусом"))
        assertEquals(2, dis.agroClass.prevention.size)
        assertEquals("Фитофтороз", dis.issue!!.name)
        assertTrue(dis.feedTip!!.contains("цветения"))

        val pest = AgroCropKnowledge.build(crop, 10, "pest", "Паутинный клещ")
        assertEquals("pest", pest.agroClass.kind)
        assertEquals("Паутинный клещ", pest.agroClass.condition)
        assertEquals(3, pest.agroClass.treatment.size)
        // В октябре текущего совета нет — берётся первый доступный (подкормки остаются в карточке)
        assertNotNull(pest.feedTip)
        assertTrue(pest.feedTip!!.contains("Азофоской"))
    }

    @Test
    fun libraryBuildValidatesKindAndIssueName() {
        val crop = sampleCrop()
        var threw = false
        try {
            AgroCropKnowledge.build(crop, 7, "disease", "Ржавчина")
        } catch (e: IllegalArgumentException) {
            threw = true
            assertTrue(e.message!!.contains("нет такой болезни"))
        }
        assertTrue(threw)
        threw = false
        try {
            AgroCropKnowledge.build(crop, 7, "weird", null)
        } catch (e: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
        threw = false
        try {
            AgroCropKnowledge.build(crop, 7, "disease", null)
        } catch (e: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun bundledAgroCropsAssetCoversEveryLibraryCulture() {
        val root = JsonParser.parseString(asset("agro/crops_ru.json").readText(Charsets.UTF_8)).asJsonObject
        val total = root.get("total").asInt
        val gson = GsonBuilder().setFieldNamingPolicy(FieldNamingPolicy.LOWER_CASE_WITH_UNDERSCORES).create()
        val type = object : TypeToken<List<AgroCrop>>() {}.type
        val crops: List<AgroCrop> = gson.fromJson(root.getAsJsonArray("crops"), type)
        assertEquals("В знаниях агронома должны быть все культуры библиотеки", total, crops.size)
        assertEquals("Ожидается 317 культур (220 из 1.6 + 97 новых в 1.7)", 317, crops.size)
        assertEquals(crops.size, crops.map { it.id }.distinct().size)

        val index = JsonParser.parseString(asset("plants/index.json").readText(Charsets.UTF_8)).asJsonObject
        val libraryIds = index.getAsJsonObject("plant_group").entrySet().map { it.key }.toSet()
        assertEquals(317, libraryIds.size)
        assertEquals(libraryIds, crops.map { it.id }.toSet())

        // Связь с фото-моделью: 38 классов по 14 культурам
        val classes = JsonParser.parseString(asset("agro/classes_ru.json").readText(Charsets.UTF_8)).asJsonArray
            .map { it.asJsonObject.get("label").asString }
        val modelCrops = crops.filter { it.photoClasses.isNotEmpty() }
        assertEquals("Фото-модель привязана к 14 культурам", 14, modelCrops.size)
        assertEquals(38, modelCrops.sumOf { it.photoClasses.size })
        assertEquals(classes.toSet(), modelCrops.flatMap { it.photoClasses }.toSet())
        assertTrue(crops.first { it.id == "tomato" }.photoClasses.contains("Tomato___Late_blight"))
        assertTrue(crops.first { it.id == "apple" }.photoClasses.contains("Apple___Apple_scab"))
    }

    @Test
    fun bundledAgroCropsAssetHasCompleteAdviceForEveryCulture() {
        val root = JsonParser.parseString(asset("agro/crops_ru.json").readText(Charsets.UTF_8)).asJsonObject
        val gson = GsonBuilder().setFieldNamingPolicy(FieldNamingPolicy.LOWER_CASE_WITH_UNDERSCORES).create()
        val type = object : TypeToken<List<AgroCrop>>() {}.type
        val crops: List<AgroCrop> = gson.fromJson(root.getAsJsonArray("crops"), type)
        var issues = 0
        for (c in crops) {
            assertTrue("${c.id}: name", c.name.isNotBlank())
            assertTrue("${c.id}: latin", c.latin.isNotBlank())
            assertTrue("${c.id}: group", c.group.isNotBlank() && c.groupName.isNotBlank())
            assertTrue("${c.id}: summary", c.summary.length >= 60)
            assertTrue("${c.id}: photo", c.photo == "img/plants/${c.id}.jpg")
            val req = c.requirements
            assertNotNull("${c.id}: requirements", req)
            assertTrue("${c.id}: ph", req!!.phMin != null && req.phMax != null && req.phMin!! <= req.phMax!! && req.phLabel.isNotBlank())
            assertTrue("${c.id}: moisture/weather notes", req.moistureNote.length >= 30 && req.weatherNote.length >= 30 && req.careTip.length >= 15)
            assertTrue("${c.id}: watering", c.care.watering.length >= 30)
            assertTrue("${c.id}: feeding", c.feeding.size >= 3)
            assertTrue("${c.id}: seasonal", c.seasonal.isNotEmpty())
            assertTrue("${c.id}: diseases", c.diseases.size >= 3)
            assertTrue("${c.id}: pests", c.pests.size >= 3)
            for (it in c.diseases + c.pests) {
                issues++
                assertTrue("${c.id}: ${it.name}", it.name.isNotBlank() && it.symptoms.isNotBlank() && it.photo.isNotBlank())
                assertTrue("${c.id}: ${it.name} treatment", it.treatment.size >= 2)
                assertTrue("${c.id}: ${it.name} prevention", it.prevention.size >= 2)
            }
        }
        assertTrue("Болезней/вредителей в знаниях агронома: $issues", issues > 2100)
        // Новые группы культур доступны в знаниях
        assertTrue(crops.any { it.group == "field_crops" && it.id == "wheat" })
        assertTrue(crops.any { it.group == "southern_crops" && it.id == "lemon" })
        assertTrue(crops.any { it.id == "watermelon" } && crops.any { it.id == "peking_cabbage" })
        assertTrue(crops.any { it.id == "sunflower" })
        // Группы не пустые
        assertEquals(12, crops.map { it.group }.distinct().size)
    }
}
