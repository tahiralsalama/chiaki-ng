package com.metallic.chiaki.slwo

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.PixelCopy
import android.view.SurfaceView
import android.widget.FrameLayout
import android.widget.TextView
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * SLWO game subtitle pipeline.
 * OCR selects one likely dialogue block (rather than concatenating every HUD label),
 * translates it through the user's selected provider, then follows that block's
 * screen coordinates locally and on the paired TV.
 */
class SlwoLiveTranslation(
    private val activity: Activity,
    private val surface: SurfaceView,
    private val root: FrameLayout
) {
    private val handler = Handler(Looper.getMainLooper())
    private var recognizer: TextRecognizer = createRecognizer()
    private var recognizerLanguage: String = sourceCode()
    private var missingTextFrames = 0
    private var settingsFingerprint = ""
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .build()
    private val running = AtomicBoolean(false)

    private var translator: Translator? = null
    private var translatorKey = ""
    private var modelReady = false
    private var socket: WebSocket? = null
    private var authenticated = false
    private var subtitleView: TextView? = null
    private var lastSource = ""
    private var lastTranslated = ""
    private var lastBounds: Rect? = null
    private var capturePending = false
    private var latestBitmapWidth = 1
    private var latestBitmapHeight = 1
    private var lastApiCallAt = 0L

    private val captureRunnable = object : Runnable {
        override fun run() {
            if (!running.get()) return
            if (socket == null) connectTv()
            if (capturePending || !surface.isAttachedToWindow || surface.width <= 0 || surface.height <= 0) {
                handler.postDelayed(this, 1100L)
                return
            }
            capturePending = true
            val width = (surface.width / 2).coerceAtLeast(1)
            val height = (surface.height / 2).coerceAtLeast(1)
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                PixelCopy.request(surface, bitmap, { result ->
                    capturePending = false
                    if (result == PixelCopy.SUCCESS && running.get()) {
                        latestBitmapWidth = bitmap.width
                        latestBitmapHeight = bitmap.height
                        recognize(bitmap)
                    } else {
                        bitmap.recycle()
                    }
                    if (running.get()) handler.postDelayed(this, 1100L)
                }, handler)
            } catch (_: Throwable) {
                capturePending = false
                bitmap.recycle()
                handler.postDelayed(this, 1100L)
            }
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        ensureSubtitleView()
        refreshSettings()
        connectTv()
        handler.post(captureRunnable)
    }

    fun stop() {
        running.set(false)
        handler.removeCallbacks(captureRunnable)
        if (authenticated) socket?.send(JSONObject().put("type", "clear_overlay").toString())
        socket?.close(1000, "stream stopped")
        socket = null
        authenticated = false
        activity.runOnUiThread { subtitleView?.visibility = TextView.GONE }
    }

    fun currentTranslation(): String = lastTranslated

    fun overrideTranslation(value: String) {
        val corrected = value.trim()
        if (corrected.isBlank()) return
        if (lastSource.isNotBlank()) {
            prefs().edit().putString("correction_" + lastSource.hashCode(), corrected).apply()
        }
        lastTranslated = corrected
        if (lastBounds != null) acceptTranslation(corrected)
    }

    fun close() {
        stop()
        recognizer.close()
        translator?.close()
        translator = null
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
    }

    private fun prefs() = activity.getSharedPreferences("slwo_translation", Activity.MODE_PRIVATE)

    private fun sourceCode(): String = prefs().getString("source_lang", "en") ?: "en"

    private fun createRecognizer(): TextRecognizer = when (sourceCode()) {
        "zh" -> TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
        "ja" -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
        "ko" -> TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
        else -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }
    private fun targetCode(): String = prefs().getString("target_lang", "ar") ?: "ar"

    private fun provider(): String = prefs().getString("provider", "google") ?: "google"

    private fun mlKitLanguage(code: String): String = when (code) {
        "en" -> TranslateLanguage.ENGLISH
        "ar" -> TranslateLanguage.ARABIC
        "ja" -> TranslateLanguage.JAPANESE
        "ko" -> TranslateLanguage.KOREAN
        "zh" -> TranslateLanguage.CHINESE
        "fr" -> TranslateLanguage.FRENCH
        "de" -> TranslateLanguage.GERMAN
        "es" -> TranslateLanguage.SPANISH
        "ru" -> TranslateLanguage.RUSSIAN
        "tr" -> TranslateLanguage.TURKISH
        else -> TranslateLanguage.ENGLISH
    }

    private fun refreshSettings() {
        val fingerprint = sourceCode() + "|" + targetCode() + "|" + provider() +
            "|" + (prefs().getString("scan_mode", "lower") ?: "lower") +
            "|" + (prefs().getString("subtitle_position", "track") ?: "track")
        if (settingsFingerprint.isNotEmpty() && settingsFingerprint != fingerprint) {
            lastSource = ""
            lastTranslated = ""
            lastBounds = null
            hideSubtitle()
        }
        settingsFingerprint = fingerprint
        refreshRecognizer()
        prepareGoogleModel()
    }

    private fun refreshRecognizer() {
        val selected = sourceCode()
        if (selected == recognizerLanguage) return
        recognizer.close()
        recognizer = createRecognizer()
        recognizerLanguage = selected
    }

    private fun prepareGoogleModel() {
        if (provider() != "google") return
        val key = sourceCode() + ">" + targetCode()
        if (translatorKey == key && translator != null) return
        translator?.close()
        translatorKey = key
        translator = Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(mlKitLanguage(sourceCode()))
                .setTargetLanguage(mlKitLanguage(targetCode()))
                .build()
        )
        modelReady = false
        translator?.downloadModelIfNeeded()
            ?.addOnSuccessListener { modelReady = true }
            ?.addOnFailureListener { modelReady = false }
    }

    private fun ensureSubtitleView() {
        if (subtitleView != null) return
        val view = TextView(activity).apply {
            text = ""
            visibility = TextView.GONE
            gravity = Gravity.CENTER
            textDirection = TextView.TEXT_DIRECTION_RTL
            textAlignment = TextView.TEXT_ALIGNMENT_CENTER
            setTextColor(Color.WHITE)
            textSize = 21f
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            setPadding(18, 10, 18, 10)
            elevation = 14f
        }
        root.addView(view, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ))
        subtitleView = view
        applySubtitleStyle()
    }

    private fun applySubtitleStyle() {
        val view = subtitleView ?: return
        val color = runCatching {
            Color.parseColor(prefs().getString("text_color", "#FFFFFF") ?: "#FFFFFF")
        }.getOrDefault(Color.WHITE)
        val alpha = prefs().getInt("background_alpha", 88).coerceIn(0, 100)
        val bgAlpha = (alpha * 255 / 100)
        val shape = GradientDrawable().apply {
            cornerRadius = 14f
            setColor(Color.argb(bgAlpha, 7, 20, 38))
            if (prefs().getBoolean("subtitle_border", true)) {
                setStroke(2, Color.rgb(8, 189, 245))
            }
        }
        view.setTextColor(color)
        view.textSize = (prefs().getInt("font_percent", 100).coerceIn(70, 160) * 0.21f)
        view.background = shape
    }

    private fun recognize(bitmap: Bitmap) {
        recognizer.process(InputImage.fromBitmap(bitmap, 0))
            .addOnSuccessListener { result ->
                val chosen = chooseDialogueBlock(result, bitmap.width, bitmap.height)
                bitmap.recycle()
                if (chosen == null || !running.get()) {
                    missingTextFrames += 1
                    if (missingTextFrames >= 2) {
                        lastSource = ""
                        lastTranslated = ""
                        lastBounds = null
                        hideSubtitle()
                        if (authenticated) socket?.send(JSONObject().put("type", "clear_overlay").toString())
                    }
                    return@addOnSuccessListener
                }
                missingTextFrames = 0
                val source = chosen.text.trim()
                val bounds = chosen.boundingBox ?: return@addOnSuccessListener
                lastBounds = Rect(bounds)
                if (source == lastSource && lastTranslated.isNotBlank()) {
                    placeSubtitle(lastTranslated, bounds)
                    sendToTv(lastTranslated, bounds)
                    return@addOnSuccessListener
                }
                if (source.length < 3 || source == lastSource) return@addOnSuccessListener
                lastSource = source
                lastTranslated = ""
                translate(source)
            }
            .addOnFailureListener { bitmap.recycle() }
    }

    private fun chooseDialogueBlock(result: Text, width: Int, height: Int): Text.TextBlock? {
        val mode = prefs().getString("scan_mode", "lower") ?: "lower"
        val phoneMode = prefs().getBoolean("phone_screen_mode", false)
        val filtered = result.textBlocks.filter { block ->
            val box = block.boundingBox ?: return@filter false
            val value = block.text.trim()
            if (value.length < 3 || value.none { it.isLetter() }) return@filter false
            val cx = (box.left + box.right) / 2f / width
            val cy = (box.top + box.bottom) / 2f / height
            when {
                phoneMode || mode == "center" -> cx in 0.08f..0.92f && cy in 0.12f..0.92f
                mode == "all" -> true
                else -> cx in 0.08f..0.92f && cy >= 0.54f && cy <= 0.98f
            }
        }
        return filtered.maxByOrNull { block ->
            val box = block.boundingBox ?: Rect()
            val area = box.width().toLong() * box.height().toLong()
            val sentenceBonus = min(block.text.length, 120).toLong() * 20L
            area + sentenceBonus
        }
    }

    private fun translate(source: String) {
        val correction = prefs().getString("correction_" + source.hashCode(), null)
        if (!correction.isNullOrBlank()) {
            acceptTranslation(correction)
            return
        }
        when (provider()) {
            "gemini" -> translateGemini(source)
            "yandex" -> translateYandex(source)
            else -> translateGoogle(source)
        }
    }

    private fun translateGoogle(source: String) {
        prepareGoogleModel()
        val engine = translator ?: return
        if (!modelReady) {
            engine.downloadModelIfNeeded()
                .addOnSuccessListener { modelReady = true; translateGoogle(source) }
                .addOnFailureListener { showEngineError("تعذّر تنزيل نموذج Google للغة المحددة") }
            return
        }
        engine.translate(source)
            .addOnSuccessListener { acceptTranslation(it) }
            .addOnFailureListener { showEngineError("فشل Google ML Kit: " + (it.message ?: "خطأ غير معروف")) }
    }

    private fun translateYandex(source: String) {
        val key = prefs().getString("yandex_api_key", "")?.trim().orEmpty()
        val folder = prefs().getString("yandex_folder_id", "")?.trim().orEmpty()
        if (key.isBlank() || folder.isBlank()) {
            showEngineError("أدخل مفتاح Yandex وFolder ID من إعدادات الترجمة")
            return
        }
        val body = JSONObject()
            .put("sourceLanguageCode", sourceCode())
            .put("targetLanguageCode", targetCode())
            .put("folderId", folder)
            .put("texts", JSONArray().put(source))
        val request = Request.Builder()
            .url("https://translate.api.cloud.yandex.net/translate/v2/translate")
            .addHeader("Authorization", "Api-Key " + key)
            .addHeader("Content-Type", "application/json")
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        enqueue(request) { response ->
            val translations = response.optJSONArray("translations")
            translations?.optJSONObject(0)?.optString("text").orEmpty()
        }
    }

    private fun translateGemini(source: String) {
        val key = prefs().getString("api_key", "")?.trim().orEmpty()
        if (key.isBlank()) {
            showEngineError("أدخل مفتاح Gemini API من إعدادات الترجمة")
            return
        }
        val targetName = when (targetCode()) {
            "ar" -> "Arabic"
            "en" -> "English"
            "ja" -> "Japanese"
            "ko" -> "Korean"
            "zh" -> "Chinese"
            "fr" -> "French"
            "de" -> "German"
            "es" -> "Spanish"
            "ru" -> "Russian"
            "tr" -> "Turkish"
            else -> "Arabic"
        }
        val prompt = "Translate the following game dialogue into " + targetName +
            ". Keep the original meaning, names and game terminology. Return only the translation, no explanation. Text: " + source
        val body = JSONObject()
            .put("model", "gemini-3.8-flash")
            .put("input", prompt)
            .put("store", false)
        val request = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/interactions")
            .addHeader("x-goog-api-key", key)
            .addHeader("Content-Type", "application/json")
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        enqueue(request) { response ->
            val direct = response.optString("output_text")
            if (direct.isNotBlank()) direct.trim() else extractGeminiOutput(response)
        }
    }

    private fun extractGeminiOutput(response: JSONObject): String {
        val output = response.optJSONArray("output") ?: return ""
        val parts = mutableListOf<String>()
        for (i in 0 until output.length()) {
            val item = output.optJSONObject(i) ?: continue
            val content = item.optJSONArray("content") ?: continue
            for (j in 0 until content.length()) {
                val text = content.optJSONObject(j)?.optString("text").orEmpty()
                if (text.isNotBlank()) parts.add(text)
            }
        }
        return parts.joinToString("\n").trim()
    }

    private fun enqueue(request: Request, parse: (JSONObject) -> String) {
        val now = System.currentTimeMillis()
        if (now - lastApiCallAt < 300L) return
        lastApiCallAt = now
        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                showEngineError("تعذّر الاتصال بخدمة الترجمة: " + (e.message ?: ""))
            }
            override fun onResponse(call: Call, response: Response) {
                response.use {
                    val raw = it.body?.string().orEmpty()
                    if (!it.isSuccessful) {
                        showEngineError("خدمة الترجمة أعادت الخطأ " + it.code)
                        return
                    }
                    val json = runCatching { JSONObject(raw) }.getOrNull()
                    val translated = if (json != null) runCatching { parse(json) }.getOrDefault("") else ""
                    if (translated.isBlank()) showEngineError("لم ترجع خدمة الترجمة نصاً")
                    else acceptTranslation(translated)
                }
            }
        })
    }

    private fun acceptTranslation(text: String) {
        val translated = text.trim()
            .removePrefix("\"").removeSuffix("\"")
        if (!running.get() || translated.isBlank()) return
        lastTranslated = translated
        val bounds = lastBounds
        activity.runOnUiThread {
            applySubtitleStyle()
            if (bounds != null) placeSubtitle(translated, bounds)
            else {
                subtitleView?.apply {
                    this.text = translated
                    visibility = TextView.VISIBLE
                }
            }
        }
        if (bounds != null) sendToTv(translated, bounds)
    }

    private fun placeSubtitle(text: String, bounds: Rect) {
        activity.runOnUiThread {
            val view = subtitleView ?: return@runOnUiThread
            applySubtitleStyle()
            view.text = text
            val fixedPosition = prefs().getString("subtitle_position", "track") ?: "track"
            val track = prefs().getBoolean("follow_text", true) && fixedPosition == "track"
            val width = surface.width.coerceAtLeast(1)
            val height = surface.height.coerceAtLeast(1)
            val boxWidth = if (track) {
                (bounds.width() * 2.0f).roundToInt().coerceIn((width * 0.28f).roundToInt(), (width * 0.94f).roundToInt())
            } else (width * 0.76f).roundToInt()
            val x = if (track) (bounds.left * 2).coerceIn(0, max(0, width - boxWidth)) else (width - boxWidth) / 2
            val y = when (fixedPosition) {
                "top" -> (height * 0.12f).roundToInt()
                "center" -> (height * 0.46f).roundToInt()
                "bottom" -> (height * 0.82f).roundToInt()
                else -> if (track) (bounds.top * 2).coerceIn(0, (height * 0.92f).roundToInt()) else (height * 0.82f).roundToInt()
            }
            val lp = (view.layoutParams as? FrameLayout.LayoutParams) ?: FrameLayout.LayoutParams(boxWidth, -2)
            lp.width = boxWidth
            lp.height = -2
            lp.gravity = Gravity.TOP or Gravity.LEFT
            lp.leftMargin = x
            lp.topMargin = y
            lp.rightMargin = 0
            lp.bottomMargin = 0
            view.layoutParams = lp
            view.visibility = TextView.VISIBLE
        }
    }

    private fun sendToTv(text: String, bounds: Rect) {
        if (!authenticated || text.isBlank()) return
        val mode = prefs().getString("subtitle_position", "track") ?: "track"
        val follow = prefs().getBoolean("follow_text", true) && mode == "track"
        val x = if (follow) (bounds.left.toDouble() / latestBitmapWidth).coerceIn(0.0, 0.9) else 0.12
        val y = when (mode) {
            "top" -> 0.12
            "center" -> 0.46
            "bottom" -> 0.82
            else -> if (follow) (bounds.top.toDouble() / latestBitmapHeight).coerceIn(0.0, 0.9) else 0.78
        }
        val w = if (follow) (bounds.width().toDouble() / latestBitmapWidth).coerceIn(0.25, 0.92) else 0.76
        val h = if (follow) (bounds.height().toDouble() / latestBitmapHeight).coerceIn(0.08, 0.28) else 0.12
        val fg = prefs().getString("text_color", "#FFFFFF") ?: "#FFFFFF"
        val alpha = (prefs().getInt("background_alpha", 88).coerceIn(0, 100) * 255 / 100)
        val block = JSONObject()
            .put("id", 7002)
            .put("ar", text)
            .put("x", x).put("y", y).put("w", w).put("h", h)
            .put("bg", "#071426").put("fg", fg).put("alpha", alpha)
            .put("bottom", mode == "bottom" || mode == "lower")
            .put("state", if (follow) "TRACKING" else "LOCKED")
            .put("fontScale", prefs().getInt("font_percent", 100).coerceIn(70, 160) / 100.0)
            .put("replaceBg", true)
        socket?.send(JSONObject()
            .put("type", "adaptive_frame")
            .put("blocks", JSONArray().put(block))
            .toString())
    }

    private fun hideSubtitle() {
        activity.runOnUiThread { subtitleView?.visibility = TextView.GONE }
    }

    private fun showEngineError(message: String) {
        if (!running.get()) return
        activity.runOnUiThread {
            subtitleView?.apply {
                text = message
                setTextColor(Color.rgb(255, 190, 100))
                visibility = TextView.VISIBLE
            }
        }
    }

    private fun connectTv() {
        if (socket != null || !running.get()) return
        val saved = activity.getSharedPreferences("slwo_tv", Activity.MODE_PRIVATE)
        val host = saved.getString("tv_ip", "")?.trim().orEmpty()
        val token = saved.getString("tv_token", "")?.trim().orEmpty()
        if (host.isBlank() || token.isBlank()) return
        val cleanHost = host.removePrefix("http://").removePrefix("https://").trimEnd('/')
        val request = runCatching {
            Request.Builder().url("ws://" + cleanHost + ":8765/slwogames").build()
        }.getOrNull() ?: return
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(JSONObject()
                    .put("type", "auth")
                    .put("token", token)
                    .put("deviceName", "SLWO GAMES / Chiaki")
                    .put("gameName", activity.getSharedPreferences("slwo_translation", Activity.MODE_PRIVATE).getString("selected_game_name", "Grand Theft Auto VI"))
                    .toString())
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val message = runCatching { JSONObject(text) }.getOrNull() ?: return
                if (message.optString("type") == "auth_result") authenticated = message.optBoolean("accepted")
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                authenticated = false
                if (socket === webSocket) socket = null
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                authenticated = false
                if (socket === webSocket) socket = null
            }
        })
    }
}
