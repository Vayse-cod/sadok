package ru.sadok.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

class AgroKnowledgeTest {
    private fun asset(name: String): File {
        val candidates = listOf(File("src/main/assets/agro/$name"), File("app/src/main/assets/agro/$name"))
        return candidates.firstOrNull { it.exists() } ?: error("Не найден ассет agro/$name")
    }

    private val classes: List<AgroClass> by lazy { AgroKnowledge.parse(asset("classes_ru.json").readText(Charsets.UTF_8)) }
    private fun cls(label: String): AgroClass = classes.first { it.label == label }

    @Test
    fun bundledKnowledgeMatchesModelLabelsExactly() {
        val labels = asset("plantvillage_labels.txt").readLines().map { it.trim() }.filter { it.isNotEmpty() }
        assertEquals(38, labels.size)
        assertEquals(38, classes.size)
        assertEquals(labels, classes.map { it.label })
        assertEquals("Apple___Apple_scab", classes.first().label)
        assertEquals("Tomato___Late_blight", classes[classes.size - 8].label) // контроль порядка строк
        assertEquals("Tomato___Tomato_mosaic_virus", classes[classes.size - 2].label)
        assertEquals("Tomato___healthy", classes.last().label)
    }

    @Test
    fun knowledgeIsCompleteRussianExpertContent() {
        val kinds = classes.groupingBy { it.kind }.eachCount()
        assertEquals(12, kinds["healthy"])
        assertEquals(25, kinds["disease"])
        assertEquals(1, kinds["pest"])
        assertEquals("pest", cls("Tomato___Spider_mites Two-spotted_spider_mite").kind)
        assertTrue(cls("Apple___healthy").kind == "healthy")
        val validPlants = setOf("apple", "blueberry", "cherry", "corn", "grapes", "orange", "peach", "pepper", "potato", "raspberry", "soybean", "strawberry", "tomato", "zucchini")
        for (c in classes) {
            assertTrue("${c.label}: crop", c.crop.isNotBlank())
            assertTrue("${c.label}: crop_latin", c.cropLatin.isNotBlank())
            assertTrue("${c.label}: condition", c.condition.isNotBlank())
            assertTrue("${c.label}: summary", c.summary.length >= 60)
            assertTrue("${c.label}: symptoms", c.symptoms.length >= 40)
            assertTrue("${c.label}: treatment", c.treatment.size in 2..6)
            assertTrue("${c.label}: prevention", c.prevention.size >= 2)
            assertTrue("${c.label}: fertilizing", c.fertilizing.size >= 1)
            c.treatment.forEach { assertTrue("${c.label}: treatment item '$it'", it.length >= 25) }
            c.prevention.forEach { assertTrue("${c.label}: prevention item '$it'", it.length >= 18) }
            c.fertilizing.forEach { assertTrue("${c.label}: fertilizing item '$it'", it.length >= 20) }
            if (c.plantId != null) assertTrue("${c.label}: plant_id ${c.plantId}", c.plantId in validPlants)
            if (c.kind == "healthy") {
                assertTrue("${c.label}: healthy aliases", c.libraryAliases.isEmpty())
            } else {
                assertTrue("${c.label}: aliases", c.libraryAliases.isNotEmpty())
                c.libraryAliases.forEach { assertEquals("${c.label}: alias case", it.lowercase(), it) }
            }
        }
        // Культуры для справки в интерфейсе
        assertEquals(14, classes.map { it.crop }.distinct().size)
        assertTrue(classes.any { it.label == "Orange___Haunglongbing_(Citrus_greening)" && it.plantId == "orange" })
        assertTrue(classes.any { it.label == "Soybean___healthy" && it.plantId == "soybean" })
        assertEquals(14, classes.mapNotNull { it.plantId }.distinct().size)
        assertTrue(classes.any { it.label == "Squash___Powdery_mildew" && it.plantId == "zucchini" })
    }

    @Test
    fun bundledModelIsPinnedAndLicensed() {
        val model = asset("plantvillage.tflite")
        assertEquals(AgroDiagnoser.AGRO_MODEL_BYTES, model.length())
        val sha = MessageDigest.getInstance("SHA-256").digest(model.readBytes())
            .joinToString("") { "%02x".format(it) }
        assertEquals("83e44b045d601f9c8e878b89347570a1500a3adac164586cb3b8bdff54aded6e", sha)
        // Модель PlantVillage (Rishit Dagli) + конвертация AgroLoupe — Apache-2.0, атрибуция обязательна
        val notice = asset("NOTICE.txt").readText(Charsets.UTF_8)
        assertTrue(notice.contains("PlantVillage"))
        assertTrue(notice.contains("Apache"))
        assertTrue(notice.contains("Rishit Dagli"))
        assertTrue(asset("LICENSE-Apache-2.0.txt").readText(Charsets.UTF_8).contains("Apache License"))
        assertEquals("Apache-2.0", AgroKnowledge.MODEL_LICENSE)
        assertTrue(AgroKnowledge.MODEL_NAME.contains("PlantVillage"))
    }

    @Test
    fun knowledgeUsesOnlyRetailAvailableProductsInRussia() {
        // Тот же стоп-лист, что в backend/tests/test_library_data.py (аудит розницы РФ 19.12.2026)
        val forbidden = listOf(
            "Каратэ", "Актеллик", "Фалькон", "Свитч", "Санмайт", "Неорон", "Фундазол", "Строби(?!л)",
            "Децис(?:\\s+Профи)?", "Ридомил", "Топсин-?М", "Калипсо", "Маса(?:й|ем|я|ю|е)(?![а-яё])",
            "Акарин", "Антихлороз", "Гром-2(?!М)", "Гроза(?!-6)", "Грозы", "Слизнеед(?!\\s+Нео)",
            "Профилактин(?!\\s+Био)", "Бактофит", "(?<!Дачник )Максим(?! Дачник)", "(?<![а-яё])Гром(?![а-яё]|-2М)",
            "Базудин", "Тилт", "Консенто(?! Топ)", "Круйзер", "Акробат", "Боверин", "Акарой", "Моспилан",
            "Стоп-Улитка", "беномил", "ТМТД",
        ).map { Regex(it) }
        val bad = ArrayList<String>()
        val all = ArrayList<String>()
        for (c in classes) {
            val strings = c.treatment + c.prevention + c.fertilizing + listOf(c.summary, c.symptoms)
            for (s in strings) {
                all.add(s)
                for (re in forbidden) {
                    re.find(s)?.let { bad.add("${c.label}: '${it.value}' — $s") }
                }
            }
            // Любое упоминание препарата защиты в лечении — только «по инструкции производителя»
            for (t in c.treatment) {
                if (AgroKnowledge.mentionsProtection(t)) {
                    assertTrue("${c.label}: нет «по инструкции» в '$t'", t.lowercase().contains("по инструкции"))
                }
            }
        }
        assertTrue("Найдены недоступные препараты:\n" + bad.joinToString("\n"), bad.isEmpty())
        val full = all.joinToString("\n")
        // Проверенные замены/препараты из аудита присутствуют в справочнике
        for (needed in listOf("Фитоверм", "Акварин", "Кристалон", "Раёк", "Ордан", "Профит Голд", "бордоской")) {
            assertTrue("Нет ожидаемого препарата: $needed", full.contains(needed))
        }
    }

    @Test
    fun productStepAndFertilizingSelectionPreferProductMentions() {
        val late = cls("Tomato___Late_blight")
        val treatStep = AgroKnowledge.treatmentProductStep(late)!!
        assertTrue(AgroKnowledge.mentionsProduct(treatStep))
        assertTrue(treatStep.contains("Ревус") || treatStep.contains("Профит Голд") || treatStep.contains("Ордан"))
        val feed = AgroKnowledge.fertilizingStep(late)!!
        assertTrue(feed.contains("Акварин") || feed.contains("Кристалон"))
        assertTrue(AgroKnowledge.mentionsProtection("Опрыскайте Фитовермом"))
        assertTrue(AgroKnowledge.mentionsProtection("Обработайте Скором и Актарой"))
        assertFalse(AgroKnowledge.mentionsProtection("Удалите листья и не кладите их в компост"))
        assertTrue(AgroKnowledge.mentionsProduct("Опрыскайте Фитовермом"))
        assertTrue(AgroKnowledge.mentionsProduct("Обработайте Скором и Актарой"))
        assertTrue(AgroKnowledge.mentionsProduct("Подкормите Акварином, Кристалоном или Азофоской"))
        assertTrue(AgroKnowledge.mentionsProduct("Обработайте бордоской смесью и Хелатом железа"))
        assertFalse(AgroKnowledge.mentionsProduct("Просто удалите листья и полейте водой"))
        // «Скорректируйте» не должно считаться упоминанием препарата «Скор»
        assertFalse(AgroKnowledge.mentionsProduct("Скорректируйте полив: не допускайте переувлажнения"))
        assertFalse(AgroKnowledge.mentionsProduct("Калина и рябина рядом"))

        val mite = cls("Tomato___Spider_mites Two-spotted_spider_mite")
        val miteStep = AgroKnowledge.treatmentProductStep(mite)!!
        assertTrue(miteStep.contains("Фитоверм") || miteStep.contains("Битоксибациллин"))

        // Совет по подкормке здорового растения подбирается по сезону месяца
        val healthyTomato = cls("Tomato___healthy")
        val springTip = AgroKnowledge.fertilizingStep(healthyTomato, 3)!!
        assertTrue(springTip, springTip.contains("Весной") && springTip.contains("Азофоск"))
        val summerTip = AgroKnowledge.fertilizingStep(healthyTomato, 7)!!
        assertTrue(summerTip, summerTip.contains("цветения") && !summerTip.contains("Весной"))
        // Осенью у томата нет фосфорно-калийного совета — не подкармливаем
        assertNull(AgroKnowledge.fertilizingStep(healthyTomato, 10))
        // А больному и осенью показана поддерживающая подкормка после лечения
        val sickAutumn = AgroKnowledge.fertilizingStep(late, 10)!!
        assertTrue(sickAutumn, sickAutumn.contains("После лечения"))
        // Здоровое яблоко осенью — если есть осенний/фосфорно-калийный совет, он и выбирается
        val appleHealthy = cls("Apple___healthy")
        val appleAutumn = AgroKnowledge.fertilizingStep(appleHealthy, 10)
        if (appleAutumn != null) assertFalse(appleAutumn, appleAutumn.contains("Весной"))
    }

    @Test
    fun rankReturnsTopKDescendingAndValidatesSizes() {
        val scores = DoubleArray(classes.size) { 0.01 }
        val idxLate = classes.indexOfFirst { it.label == "Tomato___Late_blight" }
        val idxHealthy = classes.indexOfFirst { it.label == "Tomato___healthy" }
        val idxScab = classes.indexOfFirst { it.label == "Apple___Apple_scab" }
        scores[idxHealthy] = 0.20
        scores[idxScab] = 0.05
        scores[idxLate] = 0.74
        val top = AgroKnowledge.rank(scores, classes)
        assertEquals(3, top.size)
        assertEquals("Tomato___Late_blight", top[0].agroClass.label)
        assertEquals("Tomato___healthy", top[1].agroClass.label)
        assertEquals("Apple___Apple_scab", top[2].agroClass.label)
        assertEquals(0.74, top[0].confidence, 1e-9)
        assertEquals("Томат", top[0].agroClass.crop)

        var threw = false
        try {
            AgroKnowledge.rank(doubleArrayOf(0.5, 0.5), classes)
        } catch (e: IllegalStateException) {
            threw = true
        }
        assertTrue("Несоответствие размеров должно бросать IllegalStateException", threw)
    }

    @Test
    fun confidenceAndKindLabelsAreHumanReadable() {
        assertEquals("87% · уверенно", AgroKnowledge.confidenceLabel(0.87))
        assertEquals("60% · уверенно", AgroKnowledge.confidenceLabel(0.60))
        assertEquals("59% · предположительно", AgroKnowledge.confidenceLabel(0.59))
        assertEquals("40% · предположительно", AgroKnowledge.confidenceLabel(0.40))
        assertEquals("39% · низкая уверенность", AgroKnowledge.confidenceLabel(0.39))
        assertEquals("80% · уверенно", AgroKnowledge.confidenceLabel(0.80, true))
        assertEquals("80% · предположительно", AgroKnowledge.confidenceLabel(0.80, false))
        assertEquals("59% · предположительно", AgroKnowledge.confidenceLabel(0.59, false))
        assertEquals("Здорово", AgroKnowledge.kindLabel("healthy"))
        assertEquals("Болезнь", AgroKnowledge.kindLabel("disease"))
        assertEquals("Вредитель", AgroKnowledge.kindLabel("pest"))
    }

    @Test
    fun aliasesMatchRealLibraryDiseases() {
        val plant = Plant(
            id = "tomato", name = "Томат",
            diseases = listOf(DiseasePest(name = "Фитофтороз"), DiseasePest(name = "Альтернариоз")),
            pests = listOf(DiseasePest(name = "Паутинный клещ")),
        )
        val late = cls("Tomato___Late_blight")
        assertEquals("Фитофтороз", AgroKnowledge.matchDisease(late, plant)?.name)
        val mite = cls("Tomato___Spider_mites Two-spotted_spider_mite")
        assertEquals("Паутинный клещ", AgroKnowledge.matchDisease(mite, plant)?.name)
        val healthy = cls("Tomato___healthy")
        assertNull(AgroKnowledge.matchDisease(healthy, plant))
        val otherPlant = Plant(id = "apple", name = "Яблоня", diseases = listOf(DiseasePest(name = "Парша")))
        assertNull(AgroKnowledge.matchDisease(late, otherPlant))
        assertEquals("Парша", AgroKnowledge.matchDisease(cls("Apple___Apple_scab"), otherPlant)?.name)
    }

    @Test
    fun diagnosisJsonCarriesAllSectionsForUi() {
        val late = cls("Tomato___Late_blight")
        val top = listOf(AgroPrediction(late, 0.87), AgroPrediction(cls("Tomato___Early_blight"), 0.08))
        val link = AgroKnowledge.LibraryLink("tomato", "Томат", "Фитофтороз", "img/diseases/tomato_late_blight.jpg", "пятна")
        val json = AgroKnowledge.diagnosisJson(late, 0.87, top, link)
        assertEquals("Tomato___Late_blight", json.str("label"))
        assertEquals("Томат", json.str("crop"))
        assertEquals("Фитофтороз томата", json.str("condition"))
        assertEquals("disease", json.str("kind"))
        assertEquals("Болезнь", json.str("kind_label"))
        assertTrue(json.bool("confident")!!)
        assertNotNull(json.str("summary"))
        assertNotNull(json.str("symptoms"))
        assertEquals(late.treatment.size, json.arr("treatment")!!.size())
        assertEquals(late.prevention.size, json.arr("prevention")!!.size())
        assertEquals(late.fertilizing.size, json.arr("fertilizing")!!.size())
        assertEquals(2, json.arr("top")!!.size())
        val lib = json.obj("library")!!
        assertEquals("tomato", lib.str("plant_id"))
        assertEquals("Фитофтороз", lib.str("disease_name"))

        val low = AgroKnowledge.diagnosisJson(late, 0.42, top, null)
        assertFalse(low.bool("confident")!!)
        assertTrue(low.obj("library")!!.entrySet().isEmpty())
        // Высокая вероятность, но ансамбль вариантов кадра не согласился → не «уверенно»
        val split = AgroKnowledge.diagnosisJson(late, 0.88, top, link, confident = false)
        assertFalse(split.bool("confident")!!)
        assertEquals("88% · предположительно", split.str("confidence_label"))
    }

    @Test
    fun ensembleAveragesFiveFrameVariantsAndRequiresConsensus() {
        val n = classes.size
        fun scores(label: String, p: Double): DoubleArray {
            val arr = DoubleArray(n) { (1.0 - p) / (n - 1) }
            arr[classes.indexOfFirst { it.label == label }] = p
            return arr
        }
        val late = "Tomato___Late_blight"
        val early = "Tomato___Early_blight"
        val healthy = "Tomato___healthy"

        val consistent = AgroKnowledge.ensemble(List(5) { scores(late, 0.92) }, classes)
        assertTrue(consistent.confident)
        assertEquals(5, consistent.variants)
        assertEquals(1.0, consistent.agreement, 1e-9)
        assertEquals(0.92, consistent.confidence, 1e-9)
        assertEquals(late, consistent.top[0].agroClass.label)
        assertEquals(3, consistent.top.size)

        // 3 варианта за late, 2 за early: средняя вероятность падает, согласие 60% → не уверенно
        val split = AgroKnowledge.ensemble(
            listOf(scores(late, 0.90), scores(late, 0.90), scores(late, 0.90), scores(early, 0.85), scores(early, 0.85)),
            classes,
        )
        assertFalse(split.confident)
        assertEquals(0.6, split.agreement, 1e-9)
        assertEquals(late, split.top[0].agroClass.label)
        assertTrue("средняя вероятность ${split.confidence}", split.confidence in 0.53..0.56)

        // 4 из 5 согласны, средняя вероятность late ≈ 0.72 ≥ 0.6 и согласие 80% → уверенно
        val four = AgroKnowledge.ensemble(
            listOf(scores(late, 0.90), scores(late, 0.90), scores(late, 0.90), scores(late, 0.90), scores(healthy, 0.80)),
            classes,
        )
        assertTrue(four.confident)
        assertEquals(0.8, four.agreement, 1e-9)
        assertEquals(late, four.top[0].agroClass.label)
        assertTrue(four.confidence in 0.71..0.74)

        // 100% согласие, но средняя уверенность 0.55 → не уверенно
        val weak = AgroKnowledge.ensemble(List(5) { scores(late, 0.55) }, classes)
        assertFalse(weak.confident)
        assertEquals(1.0, weak.agreement, 1e-9)

        // Высокая уверенность, но согласие лишь 60% → не уверенно
        val splitStrong = AgroKnowledge.ensemble(
            listOf(scores(late, 1.0), scores(late, 1.0), scores(late, 1.0), scores(early, 1.0), scores(early, 1.0)),
            classes,
        )
        assertFalse(splitStrong.confident)
        assertEquals(0.6, splitStrong.agreement, 1e-9)
        assertTrue(splitStrong.confidence >= 0.59)

        var threw = false
        try {
            AgroKnowledge.ensemble(emptyList(), classes)
        } catch (e: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
        threw = false
        try {
            AgroKnowledge.ensemble(listOf(doubleArrayOf(0.5, 0.5)), classes)
        } catch (e: IllegalStateException) {
            threw = true
        }
        assertTrue(threw)
    }
}
