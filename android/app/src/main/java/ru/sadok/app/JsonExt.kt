package ru.sadok.app

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive

/** Безопасное чтение полей JsonObject (данные погоды и БД приходят как JSON). */
fun JsonObject.obj(key: String): JsonObject? {
    val el = get(key)
    return if (el != null && el.isJsonObject) el.asJsonObject else null
}

fun JsonObject.arr(key: String): JsonArray? {
    val el = get(key)
    return if (el != null && el.isJsonArray) el.asJsonArray else null
}

fun JsonObject.dbl(key: String): Double? {
    val el = get(key) ?: return null
    if (el.isJsonNull || !el.isJsonPrimitive) return null
    return try {
        val p = el.asJsonPrimitive
        if (p.isNumber) p.asDouble else p.asString.toDoubleOrNull()
    } catch (e: Exception) {
        null
    }
}

fun JsonObject.dblOr(key: String, default: Double): Double = dbl(key) ?: default

fun JsonObject.int(key: String): Int? = dbl(key)?.toInt()

fun JsonObject.str(key: String): String? {
    val el = get(key) ?: return null
    if (el.isJsonNull || !el.isJsonPrimitive) return null
    return try {
        el.asString
    } catch (e: Exception) {
        null
    }
}

fun JsonObject.bool(key: String): Boolean? {
    val el = get(key) ?: return null
    if (el.isJsonNull || !el.isJsonPrimitive) return null
    return try {
        el.asBoolean
    } catch (e: Exception) {
        null
    }
}

/** Универсальная запись значения в JsonObject (строки, числа, булевы, JsonElement, null). */
fun JsonObject.putAny(key: String, value: Any?): JsonObject {
    when (value) {
        null -> add(key, JsonNull.INSTANCE)
        is JsonElement -> add(key, value)
        is String -> addProperty(key, value)
        is Number -> addProperty(key, value)
        is Boolean -> addProperty(key, value)
        else -> addProperty(key, value.toString())
    }
    return this
}

fun JsonObject.putAll(map: Map<String, Any?>): JsonObject {
    for ((k, v) in map) putAny(k, v)
    return this
}

fun jsonObjectOf(vararg pairs: Pair<String, Any?>): JsonObject {
    val o = JsonObject()
    for ((k, v) in pairs) o.putAny(k, v)
    return o
}

fun jsonArrayOfStrings(values: Iterable<String>): JsonArray {
    val a = JsonArray()
    for (v in values) a.add(JsonPrimitive(v))
    return a
}
