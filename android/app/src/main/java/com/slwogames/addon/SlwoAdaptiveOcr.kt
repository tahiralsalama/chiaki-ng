package com.slwogames.addon

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.tasks.await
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
    val isBottomSubtitle: Boolean
)

/**
 * Full-screen ML Kit OCR + Automatic Background Color Sampler.
 * Reads dialogues, GTA phone, in-game messages, notifications, and menus,
 * and samples the exact background RGB color around each text block so the Arabic
 * overlay blends seamlessly into the game's original UI.
 */
class SlwoAdaptiveOcr {
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    suspend fun scanFrame(bitmap: Bitmap, fullScreenAdaptive: Boolean): List<AdaptiveTextBlock> {
        val w = bitmap.width.toFloat().coerceAtLeast(1f)
        val h = bitmap.height.toFloat().coerceAtLeast(1f)

        val result = runCatching {
            recognizer.process(InputImage.fromBitmap(bitmap, 0)).await()
        }.getOrNull() ?: return emptyList()

        val out = mutableListOf<AdaptiveTextBlock>()
        for (block in result.textBlocks) {
            val box = block.boundingBox ?: continue
            val text = block.text.trim()
            if (text.length < 2 || text.count { it in 'A'..'Z' || it in 'a'..'z' } < 2) continue

            val normY = (box.top / h).coerceIn(0f, 0.98f)
            val isBottom = normY >= 0.70f
            if (!fullScreenAdaptive && !isBottom) continue

            val (bgHex, fgHex) = sampleColorsAroundBox(bitmap, box)
            out.add(
                AdaptiveTextBlock(
                    originalEnglish = text,
                    normX = (box.left / w).coerceIn(0f, 0.95f),
                    normY = normY,
                    normW = (box.width() / w).coerceIn(0.05f, 0.96f),
                    normH = (box.height() / h).coerceIn(0.03f, 0.50f),
                    bgColorHex = bgHex,
                    textColorHex = fgHex,
                    isBottomSubtitle = isBottom
                )
            )
        }
        return out
    }

    private fun sampleColorsAroundBox(bmp: Bitmap, box: Rect): Pair<String, String> {
        val maxX = bmp.width - 1
        val maxY = bmp.height - 1
        if (maxX <= 1 || maxY <= 1) return "#0A0E17" to "#FFFFFF"

        // Sample 8 points just inside/around the edges of the text box to capture the menu/phone background
        val samplePts = listOf(
            (box.left - 3).coerceIn(0, maxX) to box.centerY().coerceIn(0, maxY),
            (box.right + 3).coerceIn(0, maxX) to box.centerY().coerceIn(0, maxY),
            box.centerX().coerceIn(0, maxX) to (box.top - 3).coerceIn(0, maxY),
            box.centerX().coerceIn(0, maxX) to (box.bottom + 3).coerceIn(0, maxY),
            (box.left + 2).coerceIn(0, maxX) to (box.top + 2).coerceIn(0, maxY),
            (box.right - 2).coerceIn(0, maxX) to (box.top + 2).coerceIn(0, maxY)
        )

        var rSum = 0; var gSum = 0; var bSum = 0
        for ((x, y) in samplePts) {
            val px = bmp.getPixel(x, y)
            rSum += Color.red(px)
            gSum += Color.green(px)
            bSum += Color.blue(px)
        }
        val n = samplePts.size
        val r = (rSum / n).coerceIn(0, 255)
        val g = (gSum / n).coerceIn(0, 255)
        val b = (bSum / n).coerceIn(0, 255)

        val bgHex = String.format("#%02X%02X%02X", r, g, b)
        // Relative luminance for automatic crisp contrast (white text on dark menus, dark text on white GTA phone!)
        val luminance = (0.299 * r + 0.587 * g + 0.114 * b)
        val fgHex = if (luminance > 145.0) "#0F172A" else "#FFFFFF"
        return bgHex to fgHex
    }

    fun close() { runCatching { recognizer.close() } }
}
