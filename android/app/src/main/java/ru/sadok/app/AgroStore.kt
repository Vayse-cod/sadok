package ru.sadok.app

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase

/** Запись журнала агронома (SQLite, таблица agro_diagnoses). */
data class AgroRecord(
    val id: Long,
    val createdAt: String,
    val label: String,
    val crop: String,
    val condition: String,
    val kind: String,
    val confidence: Double,
    val plantId: String?,
    val thumb: String,
    val resultJson: String,
)

/** Схема журнала агронома; вызывается из Db.onCreate / onUpgrade (идемпотентно). */
fun createAgroSchema(db: SQLiteDatabase) {
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS agro_diagnoses (
           id INTEGER PRIMARY KEY AUTOINCREMENT, created_at TEXT NOT NULL, label TEXT NOT NULL,
           crop TEXT NOT NULL, condition TEXT NOT NULL, kind TEXT NOT NULL DEFAULT 'healthy',
           confidence REAL NOT NULL, plant_id TEXT, thumb TEXT NOT NULL DEFAULT '', result_json TEXT NOT NULL)"""
    )
    db.execSQL("CREATE INDEX IF NOT EXISTS idx_agro_created ON agro_diagnoses(created_at)")
}

private fun Cursor.agroStr(name: String): String = getString(getColumnIndexOrThrow(name)) ?: ""
private fun Cursor.agroStrOrNull(name: String): String? {
    val i = getColumnIndexOrThrow(name)
    return if (isNull(i)) null else getString(i)
}

private fun Cursor.toAgroRecord(): AgroRecord = AgroRecord(
    id = getLong(getColumnIndexOrThrow("id")),
    createdAt = agroStr("created_at"),
    label = agroStr("label"),
    crop = agroStr("crop"),
    condition = agroStr("condition"),
    kind = agroStr("kind"),
    confidence = getDouble(getColumnIndexOrThrow("confidence")),
    plantId = agroStrOrNull("plant_id"),
    thumb = agroStr("thumb"),
    resultJson = agroStr("result_json"),
)

/** Сохранить диагноз; возвращает id записи журнала. */
fun Store.insertAgroDiagnosis(createdAt: String, result: com.google.gson.JsonObject, thumb: String): Long {
    val cv = ContentValues().apply {
        put("created_at", createdAt)
        put("label", result.str("label") ?: "")
        put("crop", result.str("crop") ?: "")
        put("condition", result.str("condition") ?: "")
        put("kind", result.str("kind") ?: "healthy")
        put("confidence", result.dbl("confidence") ?: 0.0)
        put("plant_id", result.str("plant_id"))
        put("thumb", thumb)
        put("result_json", result.toString())
    }
    return db.insertOrThrow("agro_diagnoses", null, cv)
}

fun Store.updateAgroDiagnosisResult(id: Long, result: com.google.gson.JsonObject): Int {
    val cv = ContentValues().apply { put("result_json", result.toString()) }
    return db.update("agro_diagnoses", cv, "id = ?", arrayOf(id.toString()))
}

fun Store.listAgroDiagnoses(limit: Int = 20): List<AgroRecord> {
    val out = ArrayList<AgroRecord>()
    db.rawQuery("SELECT * FROM agro_diagnoses ORDER BY id DESC LIMIT ?", arrayOf(limit.coerceIn(1, 100).toString())).use { c ->
        while (c.moveToNext()) out.add(c.toAgroRecord())
    }
    return out
}

fun Store.getAgroDiagnosis(id: Long): AgroRecord? {
    db.rawQuery("SELECT * FROM agro_diagnoses WHERE id = ?", arrayOf(id.toString())).use { c ->
        return if (c.moveToFirst()) c.toAgroRecord() else null
    }
}

fun Store.deleteAgroDiagnosis(id: Long): Int = db.delete("agro_diagnoses", "id = ?", arrayOf(id.toString()))

fun Store.clearAgroDiagnoses(): Int = db.delete("agro_diagnoses", null, null)

fun Store.countAgroDiagnoses(): Int {
    db.rawQuery("SELECT COUNT(*) FROM agro_diagnoses", null).use { c ->
        return if (c.moveToFirst()) c.getInt(0) else 0
    }
}
