package com.example.autoshortcutmaker

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class CustomIconEntry(
    val id: String,
    val normalizedName: String,
    val bitmap: Bitmap,
    val shapeSignature: FloatArray,
    val edgeSignature: FloatArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CustomIconEntry) return false
        return id == other.id
    }

    override fun hashCode(): Int = id.hashCode()
}

object IconMatcher {
    private const val MIN_COMBINED_SIMILARITY = 0.80f

    fun prepareCustomIcon(raw: Bitmap, size: Int = 192): Bitmap {
        val argb = if (raw.config == Bitmap.Config.ARGB_8888) {
            raw
        } else {
            raw.copy(Bitmap.Config.ARGB_8888, false)
        }
        val cropped = cropOuterBlackOrTransparent(argb)
        val scaled = Bitmap.createScaledBitmap(cropped, size, size, true)

        // Оформляем в аккуратный скруглённый squircle с прозрачными углами,
        // чтобы на рабочем столе не было чёрных квадратных углов
        val output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val rect = RectF(0f, 0f, size.toFloat(), size.toFloat())
        val radius = size * 0.22f
        val path = Path().apply {
            addRoundRect(rect, radius, radius, Path.Direction.CW)
        }
        canvas.drawPath(path, paint)
        paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
        canvas.drawBitmap(scaled, 0f, 0f, paint)

        if (scaled !== cropped) scaled.recycle()
        if (cropped !== argb) cropped.recycle()
        if (argb !== raw) argb.recycle()
        return output
    }

    private fun cropOuterBlackOrTransparent(bmp: Bitmap): Bitmap {
        val w = bmp.width
        val h = bmp.height
        var minX = w
        var minY = h
        var maxX = -1
        var maxY = -1

        for (y in 0 until h) {
            for (x in 0 until w) {
                val p = bmp.getPixel(x, y)
                val a = Color.alpha(p)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                val isBackground = a < 20 || (r < 12 && g < 12 && b < 12)
                if (!isBackground) {
                    if (x < minX) minX = x
                    if (y < minY) minY = y
                    if (x > maxX) maxX = x
                    if (y > maxY) maxY = y
                }
            }
        }
        if (maxX <= minX || maxY <= minY) return bmp
        val cw = maxX - minX + 1
        val ch = maxY - minY + 1
        if (cw >= w - 2 && ch >= h - 2) return bmp
        return Bitmap.createBitmap(bmp, minX, minY, cw, ch)
    }

    fun matchIconForApp(
        packageName: String,
        appLabel: String,
        appIcon: Bitmap?,
        candidates: List<CustomIconEntry>,
        usedIconIds: MutableSet<String>
    ): CustomIconEntry? {
        val available = candidates.filter { it.id !in usedIconIds }
        if (available.isEmpty()) return null

        val normPkg = normalizeKey(packageName)
        val normLabel = normalizeKey(appLabel)
        val pkgTail = normalizeKey(packageName.substringAfterLast('.'))

        // 1. Точное совпадение по имени файла (например, mtbank / by.mtbank.mbank / beeline / yandex)
        available.firstOrNull { icon ->
            icon.normalizedName == normPkg ||
                icon.normalizedName == normLabel ||
                (pkgTail.length >= 3 && icon.normalizedName == pkgTail)
        }?.let { matched ->
            usedIconIds.add(matched.id)
            return matched
        }

        // 2. Вхождение названия приложения или хвоста пакета
        if (normLabel.length >= 3 || pkgTail.length >= 4) {
            available.firstOrNull { icon ->
                (normLabel.length >= 3 && (icon.normalizedName.contains(normLabel) || normLabel.contains(icon.normalizedName))) ||
                    (pkgTail.length >= 4 && (icon.normalizedName.contains(pkgTail) || pkgTail.contains(icon.normalizedName)))
            }?.let { matched ->
                usedIconIds.add(matched.id)
                return matched
            }
        }

        // 3. Сравнение внутреннего силуэта/контура символа (устойчиво к монохромным темам как на скриншотах)
        val sourceBitmap = appIcon ?: return null
        val (srcShape, srcEdge) = buildForegroundSignatures(sourceBitmap)

        val bestMatch = available
            .map { icon ->
                val s1 = cosineSimilarity(srcShape, icon.shapeSignature)
                val s2 = cosineSimilarity(srcEdge, icon.edgeSignature)
                val combined = 0.55f * s1 + 0.45f * s2
                icon to combined
            }
            .filter { (_, score) -> score >= MIN_COMBINED_SIMILARITY }
            .maxByOrNull { (_, score) -> score }
            ?.first

        if (bestMatch != null) {
            usedIconIds.add(bestMatch.id)
        }
        return bestMatch
    }

    fun normalizeKey(raw: String): String =
        raw.lowercase().replace(Regex("[^a-z0-9а-яё.]"), "")

    /**
     * Выделяет внутренний глиф/логотип независимо от цвета фона (работает для тематических паков
     * вроде коричнево-бежевых иконок из галереи) и строит 2 сигнатуры: силуэт глифа и градиент границ.
     */
    fun buildForegroundSignatures(bitmap: Bitmap, size: Int = 24): Pair<FloatArray, FloatArray> {
        val safeSource = if (bitmap.config == Bitmap.Config.HARDWARE) {
            bitmap.copy(Bitmap.Config.ARGB_8888, false)
        } else {
            bitmap
        }
        val scaled = Bitmap.createScaledBitmap(safeSource, size, size, true)

        // Определяем доминирующий цвет фона в кольце вокруг центра (исключая самые углы)
        val lumGrid = FloatArray(size * size)
        val alphaGrid = FloatArray(size * size)
        val bgSamples = mutableListOf<Float>()

        for (y in 0 until size) {
            for (x in 0 until size) {
                val p = scaled.getPixel(x, y)
                val a = Color.alpha(p) / 255f
                val lum = (0.299f * Color.red(p) + 0.587f * Color.green(p) + 0.114f * Color.blue(p)) / 255f
                lumGrid[y * size + x] = lum
                alphaGrid[y * size + x] = a

                val inRing = (x in 3..(size - 4) && y in 3..(size - 4)) &&
                    !(x in 6..(size - 7) && y in 6..(size - 7)) &&
                    a > 0.7f
                if (inRing) {
                    bgSamples.add(lum)
                }
            }
        }

        val bgLum = if (bgSamples.isNotEmpty()) {
            bgSamples.sorted()[bgSamples.size / 2]
        } else {
            0f
        }

        val shape = FloatArray(size * size)
        var shapeNormSq = 0f

        for (y in 0 until size) {
            for (x in 0 until size) {
                val idx = y * size + x
                val a = alphaGrid[idx]
                // Считаем контраст относительно фона и обрезаем края скругления
                val borderFade = if (x < 2 || x >= size - 2 || y < 2 || y >= size - 2) 0.2f else 1.0f
                val fgContrast = if (bgSamples.isNotEmpty()) {
                    abs(lumGrid[idx] - bgLum) * a * borderFade
                } else {
                    lumGrid[idx] * a * borderFade
                }
                shape[idx] = fgContrast
                shapeNormSq += fgContrast * fgContrast
            }
        }

        val edges = FloatArray(size * size)
        var edgeNormSq = 0f
        for (y in 1 until size - 1) {
            for (x in 1 until size - 1) {
                val idx = y * size + x
                val gx = abs(shape[idx + 1] - shape[idx - 1])
                val gy = abs(shape[idx + size] - shape[idx - size])
                val g = min(1f, max(gx, gy))
                edges[idx] = g
                edgeNormSq += g * g
            }
        }

        if (scaled !== safeSource) scaled.recycle()
        if (safeSource !== bitmap) safeSource.recycle()

        normalizeVector(shape, shapeNormSq)
        normalizeVector(edges, edgeNormSq)
        return shape to edges
    }

    private fun normalizeVector(vec: FloatArray, normSq: Float) {
        val norm = sqrt(normSq)
        if (norm > 1e-6f) {
            for (i in vec.indices) vec[i] /= norm
        }
    }

    private fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size) return 0f
        var dot = 0f
        for (i in a.indices) dot += a[i] * b[i]
        return dot.coerceIn(-1f, 1f)
    }
}
