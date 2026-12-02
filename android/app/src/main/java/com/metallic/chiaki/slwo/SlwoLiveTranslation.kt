package com.metallic.chiaki.slwo

import android.app.Activity
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.SurfaceView
import android.view.PixelCopy
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * SLWO live subtitle bridge.
 * Captures the rendered Chiaki SurfaceView, recognizes English text, translates it
 * to Arabic and forwards the subtitle to a paired SLWO TV receiver.
 */
class SlwoLiveTranslation(
    private val activity: Activity,
    private val surface: SurfaceView,
    private val root: FrameLayout
) {
    private val handler = Handler(Looper.getMainLooper())
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val translator: Translator = Translation.getClient(
        TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.ARABIC)
            .build()
    )
    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private val running = AtomicBoolean(false)
    private var socket: WebSocket? = null
    private var authenticated = false
    private var subtitleView: TextView? = null
    private var lastSource = ""
    private var lastTranslated = ""
    private var modelReady = false
    private var capturePending = false

    private val captureRunnable = object : Runnable {
        override fun run() {
            if (running.get() && socket == null) connectTv()
            if (!running.get() || capturePending || !surface.isAttachedToWindow ||
                surface.width <= 0 || surface.height <= 0) {
                if (running.get()) handler.postDelayed(this, 1800L)
                return
            }
            capturePending = true
            val width = (surface.width / 2).coerceAtLeast(1)
            val height = (surface.height / 2).coerceAtLeast(1)
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                PixelCopy.request(surface, bitmap, { result ->
                    capturePending = false
                    if (result == PixelCopy.SUCCESS && running.get()) recognize(bitmap)
                    else bitmap.recycle()
                    if (running.get()) handler.postDelayed(this, 1800L)
                }, handler)
            } catch (_: Throwable) {
                capturePending = false
                bitmap.recycle()
                if (running.get()) handler.postDelayed(this, 1800L)
            }
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        ensureSubtitleView()
        connectTv()
        translator.downloadModelIfNeeded()
            .addOnSuccessListener { modelReady = true }
            .addOnFailureListener { modelReady = false }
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

    fun close() {
        stop()
        recognizer.close()
        translator.close()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    private fun ensureSubtitleView() {
        if (subtitleView != null) return
        val view = TextView(activity).apply {
            text = ""
            visibility = TextView.GONE
            gravity = Gravity.CENTER
            textDirection = TextView.TEXT_DIRECTION_RTL
            setTextColor(android.graphics.Color.WHITE)
            textSize = 21f
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            setPadding(24, 12, 24, 12)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.argb(224, 7, 20, 38))
                cornerRadius = 18f
                setStroke(2, android.graphics.Color.rgb(8, 189, 245))
            }
            elevation = 12f
        }
        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply {
            setMargins(28, 0, 28, 72)
        }
        root.addView(view, lp)
        subtitleView = view
    }

    private fun recognize(bitmap: Bitmap) {
        recognizer.process(InputImage.fromBitmap(bitmap, 0))
            .addOnSuccessListener { result ->
                bitmap.recycle()
                val source = result.text.trim()
                if (source.isBlank() || source == lastSource || !running.get()) return@addOnSuccessListener
                lastSource = source
                if (modelReady) translate(source)
                else translator.downloadModelIfNeeded()
                    .addOnSuccessListener { modelReady = true; translate(source) }
            }
            .addOnFailureListener { bitmap.recycle() }
    }

    private fun translate(source: String) {
        translator.translate(source)
            .addOnSuccessListener { translated ->
                if (!running.get() || translated.isBlank() || translated == lastTranslated) return@addOnSuccessListener
                lastTranslated = translated
                activity.runOnUiThread {
                    subtitleView?.apply {
                        text = translated
                        visibility = TextView.VISIBLE
                    }
                }
                sendToTv(translated)
            }
    }

    private fun connectTv() {
        if (socket != null || !running.get()) return
        val prefs = activity.getSharedPreferences("slwo_tv", Activity.MODE_PRIVATE)
        val host = (prefs.getString("tv_ip", "") ?: "").trim()
        val token = (prefs.getString("tv_token", "") ?: "").trim()
        if (host.isBlank() || token.isBlank()) return
        val cleanHost = host.removePrefix("http://").removePrefix("https://").trimEnd('/')
        val request = runCatching {
            Request.Builder().url("ws://$cleanHost:8765/slwogames").build()
        }.getOrNull() ?: return
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(JSONObject()
                    .put("type", "auth")
                    .put("token", token)
                    .put("deviceName", "SLWO GAMES / Chiaki")
                    .toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val msg = runCatching { JSONObject(text) }.getOrNull() ?: return
                if (msg.optString("type") == "auth_result") {
                    authenticated = msg.optBoolean("accepted")
                }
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

    private fun sendToTv(text: String) {
        if (!authenticated || text.isBlank()) return
        val block = JSONObject()
            .put("id", 7002)
            .put("ar", text)
            .put("x", 0.12).put("y", 0.78).put("w", 0.76).put("h", 0.12)
            .put("bg", "#071426").put("fg", "#FFFFFF").put("alpha", 238)
            .put("bottom", true).put("state", "LOCKED")
            .put("fontScale", 1.0).put("replaceBg", true)
        socket?.send(JSONObject()
            .put("type", "adaptive_frame")
            .put("blocks", JSONArray().put(block))
            .toString())
    }
}
