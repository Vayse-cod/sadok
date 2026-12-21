package ru.sadok.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.util.Log
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.ByteArrayInputStream
import java.io.File

/**
 * Локальный распознаватель агронома: LiteRT-модель PlantVillage (MobileNetV2, 38 классов,
 * 14 культур) работает целиком на телефоне. Фото никуда не отправляется, интернет не нужен.
 *
 * Чтобы не выдавать уверенный ответ на скриншот или нечёткий кадр, каждый снимок прогоняется
 * в 5 вариантах (оригинал, зеркало, два масштаба, затемнение) и результаты усредняются:
 * если варианты расходятся или средняя уверенность низкая — диагноз помечается ненадёжным.
 */
class AgroDiagnoser(private val context: Context) {

    private val lock = Any()
    private var interpreter: Interpreter? = null
    private var modelSize: Int = 224
    private var classCount: Int = 0

    /** Классы в порядке выхода модели (из assets/agro/classes_ru.json). */
    private fun classes(): List<AgroClass> = AgroKnowledge.load(context)

    private fun ensureInterpreter(): Interpreter {
        interpreter?.let { return it }
        synchronized(lock) {
            interpreter?.let { return it }
            val file = modelFile()
            val interp = try {
                Interpreter(file)
            } catch (e: Exception) {
                throw IllegalStateException("Встроенная модель агронома не загрузилась: ${e.message}", e)
            }
            val input = interp.getInputTensor(0)
            val output = interp.getOutputTensor(0)
            val shape = input.shape()
            if (input.dataType() != DataType.FLOAT32 || output.dataType() != DataType.FLOAT32) {
                interp.close()
                throw IllegalStateException("Формат встроенной модели не поддерживается (нужен float32)")
            }
            if (shape.size != 4 || shape[0] != 1 || shape[3] != 3 || shape[1] != shape[2]) {
                interp.close()
                throw IllegalStateException("Неожиданная форма входа модели: ${shape.joinToString("×")}")
            }
            val n = output.shape().lastOrNull() ?: 0
            if (n != classes().size) {
                interp.close()
                throw IllegalStateException("Модель вернула $n классов, справочник — ${classes().size}")
            }
            modelSize = shape[1]
            classCount = n
            interpreter = interp
            return interp
        }
    }

    /** Копирует модель из assets во внутреннюю папку (LiteRT читает файл или прямой буфер). */
    private fun modelFile(): File {
        val dir = File(context.filesDir, "agro").apply { mkdirs() }
        val target = File(dir, "plantvillage.tflite")
        val expected = AGRO_MODEL_BYTES
        if (target.exists() && target.length() == expected) return target
        val tmp = File(dir, "plantvillage.tflite.tmp")
        context.assets.open(AgroKnowledge.MODEL_ASSET_PATH).use { input ->
            tmp.outputStream().use { out -> input.copyTo(out, 64 * 1024) }
        }
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
        if (target.length() != expected) throw IllegalStateException("Модель агронома скопирована не полностью")
        return target
    }

    /**
     * Диагностика JPEG/PNG-снимка: ансамбль по 5 вариантам кадра (топ-3 классов, уверенность,
     * согласие). Бросает IllegalArgumentException с понятным текстом, если фото не читается.
     */
    fun diagnose(imageBytes: ByteArray): AgroKnowledge.AgroEnsemble {
        if (imageBytes.isEmpty()) throw IllegalArgumentException("Пустой файл фото")
        val bitmap = decodeOriented(imageBytes)
            ?: throw IllegalArgumentException("Не удалось прочитать фото. Сделайте снимок ещё раз или выберите другой файл.")
        val interp = ensureInterpreter()
        val n = classCount
        val size = modelSize
        val scaled = centerSquare(bitmap, size)
        val pixels = IntArray(size * size)
        scaled.getPixels(pixels, 0, size, 0, 0, size, size)
        if (scaled !== bitmap) scaled.recycle()
        bitmap.recycle()

        // 5 вариантов кадра: оригинал, зеркало, кроп 80% и 62%, затемнение 0.7
        val variants = listOf(
            flatRgb(pixels, size, flip = false, scale = 1.0f),
            flatRgb(pixels, size, flip = true, scale = 1.0f),
            zoomRgb(pixels, size, frac = 0.80),
            zoomRgb(pixels, size, frac = 0.62),
            flatRgb(pixels, size, flip = false, scale = 0.70f),
        )
        val input = Array(1) { Array(size) { Array(size) { FloatArray(3) } } }
        val output = Array(1) { FloatArray(n) }
        val scores = ArrayList<DoubleArray>(variants.size)
        synchronized(lock) {
            for (variant in variants) {
                var idx = 0
                for (y in 0 until size) {
                    val row = input[0][y]
                    for (x in 0 until size) {
                        val cell = row[x]
                        cell[0] = variant[idx]
                        cell[1] = variant[idx + 1]
                        cell[2] = variant[idx + 2]
                        idx += 3
                    }
                }
                interp.run(input, output)
                scores.add(DoubleArray(n) { output[0][it].toDouble() })
            }
        }
        return AgroKnowledge.ensemble(scores, classes())
    }

    /** Пиксели квадрата → плоский массив RGB [0..1]; при необходимости зеркалит и затемняет. */
    private fun flatRgb(pixels: IntArray, size: Int, flip: Boolean, scale: Float): FloatArray {
        val out = FloatArray(size * size * 3)
        var o = 0
        for (y in 0 until size) {
            val rowOff = y * size
            for (x in 0 until size) {
                val p = pixels[rowOff + if (flip) size - 1 - x else x]
                out[o++] = ((p shr 16) and 0xFF) / 255f * scale
                out[o++] = ((p shr 8) and 0xFF) / 255f * scale
                out[o++] = (p and 0xFF) / 255f * scale
            }
        }
        return out
    }

    /** Увеличенный центр кадра: берём frac×frac от центра и растягиваем билинейно до size×size. */
    private fun zoomRgb(pixels: IntArray, size: Int, frac: Double): FloatArray {
        val out = FloatArray(size * size * 3)
        val c = (size - 1) / 2.0
        var o = 0
        for (y in 0 until size) {
            val sy = (c + (y - c) * frac).coerceIn(0.0, (size - 1).toDouble())
            val y0 = sy.toInt()
            val y1 = minOf(y0 + 1, size - 1)
            val fy = sy - y0
            for (x in 0 until size) {
                val sx = (c + (x - c) * frac).coerceIn(0.0, (size - 1).toDouble())
                val x0 = sx.toInt()
                val x1 = minOf(x0 + 1, size - 1)
                val fx = sx - x0
                val p00 = pixels[y0 * size + x0]
                val p01 = pixels[y0 * size + x1]
                val p10 = pixels[y1 * size + x0]
                val p11 = pixels[y1 * size + x1]
                for (shift in CHANNEL_SHIFTS) {
                    val a = ((p00 shr shift) and 0xFF).toDouble()
                    val b = ((p01 shr shift) and 0xFF).toDouble()
                    val d = ((p10 shr shift) and 0xFF).toDouble()
                    val e = ((p11 shr shift) and 0xFF).toDouble()
                    val top = a + (b - a) * fx
                    val bottom = d + (e - d) * fx
                    out[o++] = ((top + (bottom - top) * fy) / 255.0).toFloat().coerceIn(0f, 1f)
                }
            }
        }
        return out
    }

    private fun decodeOriented(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        // Большие снимки декодируем с понижением в 2–4 раза — быстрее и без лишней памяти.
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, 1024)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bmp = try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (e: OutOfMemoryError) {
            null
        } catch (e: Exception) {
            Log.w("SadokAgro", "Декодирование фото: ${e.message}")
            null
        } ?: return null
        val orientation = try {
            ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(
                ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL,
            )
        } catch (e: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
        return rotateByExif(bmp, orientation)
    }

    private fun rotateByExif(src: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f); matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f); matrix.postScale(-1f, 1f)
            }
            else -> return src
        }
        return try {
            val out = Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
            if (out !== src) src.recycle()
            out
        } catch (e: Exception) {
            src
        }
    }

    /** Квадрат по центру + масштабирование до входа модели (без искажения пропорций листа). */
    private fun centerSquare(src: Bitmap, size: Int): Bitmap {
        val side = minOf(src.width, src.height)
        val x = (src.width - side) / 2
        val y = (src.height - side) / 2
        val cropped = if (side == src.width && side == src.height) src else Bitmap.createBitmap(src, x, y, side, side)
        val scaled = Bitmap.createScaledBitmap(cropped, size, size, true)
        if (cropped !== src && cropped !== scaled) cropped.recycle()
        return scaled
    }

    private fun sampleSize(w: Int, h: Int, target: Int): Int {
        var s = 1
        val maxSide = maxOf(w, h)
        while (maxSide / s > target * 2) s *= 2
        return s
    }

    companion object {
        /** Точный размер assets/agro/plantvillage.tflite (проверяется тестом). */
        const val AGRO_MODEL_BYTES = 6_498_416L
        private val CHANNEL_SHIFTS = intArrayOf(16, 8, 0)
    }
}
