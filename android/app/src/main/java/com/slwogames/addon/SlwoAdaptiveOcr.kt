package com.slwogames.addon

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.tasks.await
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class AdaptiveTextBlock(
    val originalEnglish: String,
    val normX: Float,
    val normY: Float,
    val normW: Float,
    val normH: Float,
    val bgColorHex: String,
    val textColorHex: String,
    val bgAlpha: Int,
    val isBottomSubtitle: Boolean,
    val ocrConfidence: Float
)

/**
 * Advanced Game OCR with contrast preprocessing, line-to-sentence grouping,
 * and multi-point background/foreground reconstruction sampling.
 */
class SlwoAdaptiveOcr {
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    suspend fun scanFrame(bitmap: Bitmap, fullScreenAdaptive: Boolean): List<AdaptiveTextBlock> {
        val w = bitmap.width.toFloat().coerceAtLeast(1f)
        val h = bitmap.height.toFloat().coerceAtLeast(1f)

        val enhanced = enhanceContrastForOcr(bitmap)
        val result = runCatching {
            recognizer.process(InputImage.fromBitmap(enhanced, 0)).await()
        }.getOrNull()
        if (enhanced !== bitmap) enhanced.recycle()
        if (result == null) return emptyList()

        // Extract and merge nearby lines into coherent sentences/phrases
        val rawBoxes = mutableListOf<RawTextItem>()
        for (block in result.textBlocks) {
            val box = block.boundingBox ?: continue
            val text = cleanOcrText(block.text)
            if (!isValidEnglishGameText(text)) continue
            val normY = (box.top / h).coerceIn(0f, 0.98f)
            val isBottom = normY >= 0.70f
            if (!fullScreenAdaptive && !isBottom) continue
            rawBoxes.add(RawTextItem(text, Rect(box), estimateConfidence(text, block)))
        }

        val merged = mergeAdjacentBlocks(rawBoxes, bitmap.width, bitmap.height)
        return merged.map { item ->
            val box = item.rect
            val normY = (box.top / h).coerceIn(0f, 0.98f)
            val isBottom = normY >= 0.70f
            val (bgHex, fgHex, alpha) = sampleColorsAndAlpha(bitmap, box, isBottom)
            AdaptiveTextBlock(
                originalEnglish = item.text,
                normX = (box.left / w).coerceIn(0f, 0.95f),
                normY = normY,
                normW = (box.width() / w).coerceIn(0.04f, 0.96f),
                normH = (box.height() / h).coerceIn(0.025f, 0.50f),
                bgColorHex = bgHex,
                textColorHex = fgHex,
                bgAlpha = alpha,
                isBottomSubtitle = isBottom,
                ocrConfidence = item.confidence
            )
        }
    }

    private data class RawTextItem(val text: String, val rect: Rect, val confidence: Float)

    private fun mergeAdjacentBlocks(items: List<RawTextItem>, imgW: Int, imgH: Int): List<RawTextItem> {
        if (items.size <= 1) return items
        val sorted = items.sortedWith(compareBy({ it.rect.top }, { it.rect.left }))
        val out = mutableListOf<RawTextItem>()
        val used = BooleanArray(sorted.size)

        for (i in sorted.indices) {
            if (used[i]) continue
            var curText = sorted[i].text
            val curRect = Rect(sorted[i].rect)
            var confSum = sorted[i].confidence
            var count = 1
            used[i] = true

            var changed = true
            while (changed) {
                changed = false
                for (j in sorted.indices) {
                    if (used[j]) continue
                    val cand = sorted[j]
                    val sameRow = abs(cand.rect.centerY() - curRect.centerY()) <= max(curRect.height(), cand.rect.height()) * 0.55f
                    val closeHoriz = cand.rect.left - curRect.right in (-imgW * 0.02f).toInt()..(imgW * 0.035f).toInt()
                    val stackedSubtitle = curRect.top >= imgH * 0.68f &&
                        cand.rect.top >= curRect.bottom - 6 &&
                        cand.rect.top <= curRect.bottom + (curRect.height() * 0.75f).toInt() &&
                        abs(cand.rect.centerX() - curRect.centerX()) <= imgW * 0.15f

                    if ((sameRow && closeHoriz) || stackedSubtitle) {
                        curText = "$curText ${cand.text}".trim()
                        curRect.union(cand.rect)
                        confSum += cand.confidence
                        count++
                        used[j] = true
                        changed = true
                    }
                }
            }
            out.add(RawTextItem(curText, curRect, (confSum / count).coerceIn(0.3f, 0.99f)))
        }
        return out
    }

    private fun enhanceContrastForOcr(src: Bitmap): Bitmap {
        return runCatching {
            val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            val cm = ColorMatrix(
                floatArrayOf(
                    1.18f, 0f, 0f, 0f, -12f,
                    0f, 1.18f, 0f, 0f, -12f,
                    0f, 0f, 1.18f, 0f, -12f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            val paint = Paint().apply { colorFilter = ColorMatrixColorFilter(cm) }
            canvas.drawBitmap(src, 0f, 0f, paint)
            out
        }.getOrElse { src }
    }

    private fun cleanOcrText(raw: String): String =
        raw.replace(Regex("[\r\n]+"), " ").replace(Regex("\\s+"), " ").trim()

    private fun isValidEnglishGameText(text: String): Boolean {
        if (text.length < 2) return false
        val letters = text.count { it in 'A'..'Z' || it in 'a'..'z' }
        if (letters < 2) return false
        val noise = text.count { !it.isLetterOrDigit() && it !in " .,!?:;'\"-+/()%$" }
        return noise <= text.length * 0.35
    }

    private fun estimateConfidence(text: String, block: Text.TextBlock): Float {
        val alphaRatio = text.count { it.isLetterOrDigit() || it == ' ' }.toFloat() / text.length.coerceAtLeast(1)
        val lineFactor = if (block.lines.isNotEmpty()) 0.95f else 0.75f
        return (alphaRatio * lineFactor).coerceIn(0.35f, 0.99f)
    }

    private fun sampleColorsAndAlpha(bmp: Bitmap, box: Rect, isBottom: Boolean): Triple<String, String, Int> {
        val maxX = bmp.width - 1
        val maxY = bmp.height - 1
        if (maxX <= 1 || maxY <= 1) return Triple("#0A0E17", "#FFFFFF", 232)

        val pts = listOf(
            (box.left - 4).coerceIn(0, maxX) to box.centerY().coerceIn(0, maxY),
            (box.right + 4).coerceIn(0, maxX) to box.centerY().coerceIn(0, maxY),
            box.centerX().coerceIn(0, maxX) to (box.top - 4).coerceIn(0, maxY),
            box.centerX().coerceIn(0, maxX) to (box.bottom + 4).coerceIn(0, maxY),
            (box.left + 2).coerceIn(0, maxX) to (box.top + 2).coerceIn(0, maxY),
            (box.right - 2).coerceIn(0, maxX) to (box.top + 2).coerceIn(0, maxY),
            (box.left + 2).coerceIn(0, maxX) to (box.bottom - 2).coerceIn(0, maxY),
            (box.right - 2).coerceIn(0, maxX) to (box.bottom - 2).coerceIn(0, maxY)
        )

        var rSum = 0; var gSum = 0; var bSum = 0
        val luminances = DoubleArray(pts.size)
        for (i in pts.indices) {
            val px = bmp.getPixel(pts[i].first, pts[i].second)
            val r = Color.red(px); val g = Color.green(px); val b = Color.blue(px)
            rSum += r; gSum += g; bSum += b
            luminances[i] = 0.299 * r + 0.587 * g + 0.114 * b
        }
        val n = pts.size
        val r = (rSum / n).coerceIn(0, 255)
        val g = (gSum / n).coerceIn(0, 255)
        val b = (bSum / n).coerceIn(0, 255)

        val bgHex = String.format("#%02X%02X%02X", r, g, b)
        val avgLum = 0.299 * r + 0.587 * g + 0.114 * b
        val fgHex = if (avgLum > 142.0) "#0F172A" else "#FFFFFF"

        // Estimate background uniformity: solid menus/phones get higher opacity to cleanly mask English text
        val variance = luminances.map { abs(it - avgLum) }.average()
        val alpha = when {
            isBottom && variance > 32.0 -> 215
            variance < 18.0 -> 246
            else -> 232
        }
        return Triple(bgHex, fgHex, alpha)
    }

    fun close() { runCatching { recognizer.close() } }
}
