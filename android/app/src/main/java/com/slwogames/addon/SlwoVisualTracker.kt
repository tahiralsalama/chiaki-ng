package com.slwogames.addon

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

enum class StabilizationLevel(val processNoise: Float, val emaAlpha: Float, val maxGraceFrames: Int) {
    FAST(0.06f, 0.72f, 3),
    BALANCED(0.025f, 0.52f, 5),
    HIGH(0.010f, 0.34f, 7)
}

enum class TrackState { DETECTED, TRACKING, LOCKED, OCCLUDED }

data class TrackedOverlayElement(
    val id: Int,
    var originalEnglish: String,
    var lockedArabic: String,
    var normX: Float,
    var normY: Float,
    var normW: Float,
    var normH: Float,
    var bgColorHex: String,
    var textColorHex: String,
    var bgAlpha: Int,
    var isBottomSubtitle: Boolean,
    var ocrConfidence: Float,
    var trackingConfidence: Float,
    var state: TrackState,
    var missedOcrFrames: Int = 0,
    var missedFlowFrames: Int = 0,
    val kalman: BoxKalmanFilter = BoxKalmanFilter(normX, normY, normW, normH)
)

/**
 * 2D Constant-Velocity Kalman Filter for smooth bounding-box prediction during
 * camera pans, hand sway (e.g. GTA phone), or temporary 1-2 frame OCR drops.
 */
class BoxKalmanFilter(initX: Float, initY: Float, initW: Float, initH: Float) {
    var x = initX; var y = initY; var w = initW; var h = initH
    var vx = 0f; var vy = 0f
    private var pPos = 0.02f
    private var pVel = 0.01f

    fun predict(processNoise: Float) {
        x = (x + vx).coerceIn(0f, 0.96f)
        y = (y + vy).coerceIn(0f, 0.96f)
        pPos += pVel + processNoise
        pVel += processNoise * 0.5f
    }

    fun update(measX: Float, measY: Float, measW: Float, measH: Float, measNoise: Float = 0.015f, emaAlpha: Float = 0.5f) {
        val k = pPos / (pPos + measNoise)
        val dx = measX - x
        val dy = measY - y
        x = (x + k * dx).coerceIn(0f, 0.96f)
        y = (y + k * dy).coerceIn(0f, 0.96f)
        vx = (vx * 0.65f + dx * 0.35f).coerceIn(-0.08f, 0.08f)
        vy = (vy * 0.65f + dy * 0.35f).coerceIn(-0.08f, 0.08f)
        w = (w * (1f - emaAlpha) + measW * emaAlpha).coerceIn(0.04f, 0.96f)
        h = (h * (1f - emaAlpha) + measH * emaAlpha).coerceIn(0.025f, 0.50f)
        pPos *= (1f - k)
        pVel *= 0.9f
    }
}

/**
 * Hybrid Visual Tracking Engine combining:
 * - Fast Luma Grid Optical Flow / SAD Block-Matching
 * - 2D Kalman Filter Prediction
 * - Temporal EMA Smoothing
 * - Persistent ID & Translation Lock Preservation
 * - Scene-Cut Detection
 */
class SlwoVisualTracker {
    private val lumaW = 160
    private val lumaH = 90
    private var prevLuma: IntArray? = null
    private var nextId = 1
    private val elements = mutableListOf<TrackedOverlayElement>()

    @Synchronized
    fun reset() {
        elements.clear()
        prevLuma = null
    }

    @Synchronized
    fun getSnapshot(): List<TrackedOverlayElement> = elements.map { it.copy() }

    /**
     * Runs fast Optical Flow + Kalman prediction on the current frame (< 5ms).
     * Returns true if any tracked element moved significantly or state changed.
     */
    @Synchronized
    fun trackMotion(bitmap: Bitmap, trackingEnabled: Boolean, level: StabilizationLevel): Boolean {
        val currLuma = extractLumaGrid(bitmap)
        val prev = prevLuma
        prevLuma = currLuma

        if (elements.isEmpty() || prev == null || !trackingEnabled) return false

        // Scene cut check: if global luma jumped drastically, mark occluded so OCR refreshes fast
        val globalDiff = computeGlobalLumaDiff(prev, currLuma)
        if (globalDiff > 48f) {
            for (el in elements) {
                el.state = TrackState.OCCLUDED
                el.trackingConfidence = 0.2f
            }
            return false
        }

        var moved = false
        for (el in elements) {
            el.kalman.predict(level.processNoise)
            val (dxNorm, dyNorm, flowConf) = estimatePatchFlow(prev, currLuma, el.normX, el.normY, el.normW, el.normH)
            if (flowConf >= 0.58f) {
                val measuredX = (el.normX + dxNorm).coerceIn(0f, 0.95f)
                val measuredY = (el.normY + dyNorm).coerceIn(0f, 0.95f)
                el.kalman.update(measuredX, measuredY, el.normW, el.normH, measNoise = 0.012f, emaAlpha = level.emaAlpha)
                el.trackingConfidence = (el.trackingConfidence * 0.4f + flowConf * 0.6f).coerceIn(0f, 1f)
                el.missedFlowFrames = 0
                if (el.state == TrackState.DETECTED || el.state == TrackState.OCCLUDED) {
                    el.state = TrackState.TRACKING
                }
            } else {
                el.missedFlowFrames++
                el.trackingConfidence = (el.trackingConfidence * 0.75f).coerceIn(0f, 1f)
            }

            if (abs(el.kalman.x - el.normX) > 0.003f || abs(el.kalman.y - el.normY) > 0.003f) {
                el.normX = el.kalman.x
                el.normY = el.kalman.y
                moved = true
            }
        }
        return moved
    }

    /**
     * Fuses fresh OCR detections with existing tracked IDs, assigning new IDs only to truly new text.
     * Returns list of elements that still need translation (empty arabic).
     */
    @Synchronized
    fun mergeOcrResults(
        detections: List<AdaptiveTextBlock>,
        level: StabilizationLevel,
        lookupLockedArabic: (String) -> String?
    ): List<TrackedOverlayElement> {
        val matchedDet = BooleanArray(detections.size)
        val matchedEl = BooleanArray(elements.size)

        // 1. Associate detections with existing tracked IDs by IoU + text similarity
        for (ei in elements.indices) {
            val el = elements[ei]
            var bestIdx = -1
            var bestScore = 0.0

            for (di in detections.indices) {
                if (matchedDet[di]) continue
                val d = detections[di]
                val iou = computeIoU(el.normX, el.normY, el.normW, el.normH, d.normX, d.normY, d.normW, d.normH)
                val textSim = stringSimilarity(el.originalEnglish, d.originalEnglish)
                val centerDist = abs(el.normX - d.normX) + abs(el.normY - d.normY)
                val score = iou * 0.45 + textSim * 0.45 + (1.0 - centerDist.coerceIn(0f, 1f)) * 0.10

                if ((textSim >= 0.72 && centerDist < 0.22f) || (iou >= 0.40 && textSim >= 0.45)) {
                    if (score > bestScore) {
                        bestScore = score
                        bestIdx = di
                    }
                }
            }

            if (bestIdx >= 0) {
                matchedEl[ei] = true
                matchedDet[bestIdx] = true
                val d = detections[bestIdx]
                val textSim = stringSimilarity(el.originalEnglish, d.originalEnglish)
                // Only unlock & re-translate if the underlying English text genuinely changed!
                if (textSim < 0.80) {
                    el.originalEnglish = d.originalEnglish
                    el.lockedArabic = lookupLockedArabic(d.originalEnglish).orEmpty()
                }
                el.kalman.update(d.normX, d.normY, d.normW, d.normH, measNoise = 0.01f, emaAlpha = level.emaAlpha)
                el.normX = el.kalman.x
                el.normY = el.kalman.y
                el.normW = el.kalman.w
                el.normH = el.kalman.h
                el.bgColorHex = d.bgColorHex
                el.textColorHex = d.textColorHex
                el.bgAlpha = d.bgAlpha
                el.isBottomSubtitle = d.isBottomSubtitle
                el.ocrConfidence = d.ocrConfidence
                el.trackingConfidence = max(el.trackingConfidence, 0.85f)
                el.missedOcrFrames = 0
                el.state = if (el.lockedArabic.isNotEmpty()) TrackState.LOCKED else TrackState.DETECTED
            }
        }

        // 2. Age unmatched elements (preserve during brief flicker/motion blur)
        val iter = elements.iterator()
        var idx = 0
        while (iter.hasNext()) {
            val el = iter.next()
            if (!matchedEl[idx]) {
                el.missedOcrFrames++
                if (el.missedOcrFrames > level.maxGraceFrames || (el.missedOcrFrames >= 2 && el.trackingConfidence < 0.35f)) {
                    iter.remove()
                } else {
                    el.state = TrackState.OCCLUDED
                }
            }
            idx++
        }

        // 3. Add genuinely new detections with fresh persistent IDs
        val needTranslation = mutableListOf<TrackedOverlayElement>()
        for (di in detections.indices) {
            if (matchedDet[di]) continue
            val d = detections[di]
            val locked = lookupLockedArabic(d.originalEnglish).orEmpty()
            val el = TrackedOverlayElement(
                id = nextId++,
                originalEnglish = d.originalEnglish,
                lockedArabic = locked,
                normX = d.normX,
                normY = d.normY,
                normW = d.normW,
                normH = d.normH,
                bgColorHex = d.bgColorHex,
                textColorHex = d.textColorHex,
                bgAlpha = d.bgAlpha,
                isBottomSubtitle = d.isBottomSubtitle,
                ocrConfidence = d.ocrConfidence,
                trackingConfidence = d.ocrConfidence,
                state = if (locked.isNotEmpty()) TrackState.LOCKED else TrackState.DETECTED
            )
            elements.add(el)
            if (locked.isEmpty()) needTranslation.add(el)
        }

        for (el in elements) {
            if (el.lockedArabic.isEmpty() && el !in needTranslation) needTranslation.add(el)
        }
        return needTranslation
    }

    @Synchronized
    fun applyTranslation(id: Int, arabic: String) {
        elements.firstOrNull { it.id == id }?.let {
            if (arabic.isNotBlank()) {
                it.lockedArabic = arabic
                if (it.state == TrackState.DETECTED) it.state = TrackState.LOCKED
            }
        }
    }

    private fun extractLumaGrid(bmp: Bitmap): IntArray {
        val scaled = Bitmap.createScaledBitmap(bmp, lumaW, lumaH, false)
        val pixels = IntArray(lumaW * lumaH)
        scaled.getPixels(pixels, 0, lumaW, 0, 0, lumaW, lumaH)
        if (scaled !== bmp) scaled.recycle()
        val luma = IntArray(pixels.size)
        for (i in pixels.indices) {
            val c = pixels[i]
            luma[i] = ((Color.red(c) * 30 + Color.green(c) * 59 + Color.blue(c) * 11) / 100)
        }
        return luma
    }

    private fun computeGlobalLumaDiff(a: IntArray, b: IntArray): Float {
        var sum = 0L
        val step = 4
        var count = 0
        var i = 0
        while (i < a.size) {
            sum += abs(a[i] - b[i])
            count++
            i += step
        }
        return if (count == 0) 0f else sum.toFloat() / count
    }

    /**
     * Block-matching Optical Flow around the bounding box in the 160x90 luma grid.
     * Returns (dxNorm, dyNorm, confidence).
     */
    private fun estimatePatchFlow(
        prev: IntArray,
        curr: IntArray,
        nx: Float,
        ny: Float,
        nw: Float,
        nh: Float
    ): Triple<Float, Float, Float> {
        val x0 = (nx * lumaW).toInt().coerceIn(2, lumaW - 6)
        val y0 = (ny * lumaH).toInt().coerceIn(2, lumaH - 6)
        val pw = (nw * lumaW).toInt().coerceIn(6, 36)
        val ph = (nh * lumaH).toInt().coerceIn(4, 20)
        val x1 = (x0 + pw).coerceAtMost(lumaW - 2)
        val y1 = (y0 + ph).coerceAtMost(lumaH - 2)
        if (x1 <= x0 + 2 || y1 <= y0 + 2) return Triple(0f, 0f, 0f)

        val searchR = 7
        var bestDx = 0
        var bestDy = 0
        var bestSad = Int.MAX_VALUE
        var samples = 0

        for (dy in -searchR..searchR) {
            for (dx in -searchR..searchR) {
                if (x0 + dx < 0 || x1 + dx >= lumaW || y0 + dy < 0 || y1 + dy >= lumaH) continue
                var sad = 0
                var cnt = 0
                var py = y0
                while (py < y1) {
                    val rowP = py * lumaW
                    val rowC = (py + dy) * lumaW
                    var px = x0
                    while (px < x1) {
                        sad += abs(prev[rowP + px] - curr[rowC + px + dx])
                        cnt++
                        px += 2
                    }
                    py += 2
                }
                if (cnt > 0 && sad < bestSad) {
                    bestSad = sad
                    bestDx = dx
                    bestDy = dy
                    samples = cnt
                }
            }
        }

        if (samples == 0) return Triple(0f, 0f, 0f)
        val meanAbsErr = bestSad.toFloat() / samples
        val conf = (1f - (meanAbsErr / 48f)).coerceIn(0f, 1f)
        return Triple(bestDx.toFloat() / lumaW, bestDy.toFloat() / lumaH, conf)
    }

    private fun computeIoU(ax: Float, ay: Float, aw: Float, ah: Float, bx: Float, by: Float, bw: Float, bh: Float): Double {
        val ix0 = max(ax, bx); val iy0 = max(ay, by)
        val ix1 = min(ax + aw, bx + bw); val iy1 = min(ay + ah, by + bh)
        val iw = max(0f, ix1 - ix0); val ih = max(0f, iy1 - iy0)
        val inter = iw * ih
        val union = aw * ah + bw * bh - inter
        return if (union <= 0f) 0.0 else (inter / union).toDouble()
    }

    private fun stringSimilarity(a: String, b: String): Double {
        val na = a.lowercase().replace(Regex("[^a-z0-9]"), "")
        val nb = b.lowercase().replace(Regex("[^a-z0-9]"), "")
        if (na == nb) return 1.0
        val maxLen = max(na.length, nb.length)
        if (maxLen == 0) return 1.0
        var prev = IntArray(nb.length + 1) { it }
        var curr = IntArray(nb.length + 1)
        for (i in 1..na.length) {
            curr[0] = i
            for (j in 1..nb.length) {
                val cost = if (na[i - 1] == nb[j - 1]) 0 else 1
                curr[j] = min(min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
            }
            val tmp = prev; prev = curr; curr = tmp
        }
        return 1.0 - (prev[nb.length].toDouble() / maxLen.toDouble())
    }
}
