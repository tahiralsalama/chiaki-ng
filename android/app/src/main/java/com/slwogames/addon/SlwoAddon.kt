package com.slwogames.addon

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.*
import android.widget.*
import kotlinx.coroutines.*
import org.json.JSONObject
import kotlin.math.abs

class SlwoInitProvider : ContentProvider() {
    override fun onCreate(): Boolean {
        val app = context?.applicationContext as? Application ?: return false
        SlwoController.init(app)
        return true
    }
    override fun query(u: Uri, p: Array<out String>?, s: String?, sa: Array<out String>?, so: String?): Cursor? = null
    override fun getType(u: Uri): String? = null
    override fun insert(u: Uri, v: ContentValues?): Uri? = null
    override fun delete(u: Uri, s: String?, sa: Array<out String>?): Int = 0
    override fun update(u: Uri, v: ContentValues?, s: String?, sa: Array<out String>?): Int = 0
}

object SlwoController : Application.ActivityLifecycleCallbacks {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var tvClient: SlwoTvClient
    private val ocr = SlwoAdaptiveOcr()
    private val translator = SlwoTranslator()

    private var tvIp = ""
    private var tvToken = ""
    private var aiProvider = "google"
    private var aiApiKey = ""
    private var fullScreenAdaptive = true
    private var translationEnabled = true

    private var streamJob: Job? = null
    private var lastSentBlocks: List<AdaptiveTextBlock> = emptyList()
    private var lastSentArabic: List<String> = emptyList()
    private var emptyFramesStreak = 0

    fun init(app: Application) {
        val prefs = app.getSharedPreferences("slwo_addon", Context.MODE_PRIVATE)
        tvIp = prefs.getString("tv_ip", "").orEmpty()
        tvToken = prefs.getString("tv_token", "").orEmpty()
        aiProvider = prefs.getString("ai_provider", "google").orEmpty()
        aiApiKey = prefs.getString("ai_key", "").orEmpty()
        fullScreenAdaptive = prefs.getBoolean("full_adaptive", true)

        tvClient = SlwoTvClient(app, scope)
        tvClient.discoverTv()
        if (tvIp.isNotBlank() && tvToken.isNotBlank()) tvClient.connect(tvIp, tvToken)
        scope.launch { translator.warmUp() }
        app.registerActivityLifecycleCallbacks(this)
    }

    override fun onActivityResumed(activity: Activity) {
        attachFloatingSlwoPill(activity)
        if (activity.javaClass.simpleName.contains("Stream", ignoreCase = true)) {
            startCapturingStream(activity)
        } else {
            stopCapturingStream()
        }
    }

    override fun onActivityPaused(activity: Activity) {
        if (activity.javaClass.simpleName.contains("Stream", ignoreCase = true)) {
            stopCapturingStream()
        }
    }

    private fun attachFloatingSlwoPill(activity: Activity) {
        val root = activity.window.decorView as? ViewGroup ?: return
        if (root.findViewWithTag<View>("slwo_pill") != null) return

        val pill = TextView(activity).apply {
            tag = "slwo_pill"
            text = "Slwo games ⚙"
            textSize = 11f
            setTextColor(Color.WHITE)
            setPadding(24, 12, 24, 12)
            background = GradientDrawable().apply {
                cornerRadius = 40f
                setColor(Color.parseColor("#CC00B4D8"))
            }
            setOnClickListener { showSetupDialog(activity) }
        }
        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END
        ).apply { topMargin = 84; marginEnd = 24 }
        root.addView(pill, lp)
    }

    private fun showSetupDialog(activity: Activity) {
        val scroll = ScrollView(activity)
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(48, 32, 48, 16)
        }
        val ipInput = EditText(activity).apply {
            hint = "IP التلفزيون (مثلاً 192.168.0.25)"
            setText(tvIp.ifBlank { tvClient.discoveredIp.value?.first.orEmpty() })
        }
        val tokInput = EditText(activity).apply {
            hint = "رمز الربط (6 أرقام)"
            setText(tvToken.ifBlank { tvClient.discoveredIp.value?.second.orEmpty() })
        }
        val providerLabel = TextView(activity).apply {
            text = "محرك الترجمة:"
            textSize = 13f
            setPadding(0, 16, 0, 4)
        }
        val providerSpinner = Spinner(activity).apply {
            val options = arrayOf("ترجمة Google الفورية (مجاني وتلقائي)", "ذكاء اصطناعي Gemini", "ذكاء اصطناعي DeepSeek", "ذكاء اصطناعي OpenAI")
            adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, options)
            setSelection(when (aiProvider) { "gemini" -> 1; "deepseek" -> 2; "openai" -> 3; else -> 0 })
        }
        val apiKeyInput = EditText(activity).apply {
            hint = "مفتاح الذكاء الاصطناعي (اختياري - للـ Gemini/DeepSeek)"
            setText(aiApiKey)
        }
        val adaptiveCb = CheckBox(activity).apply {
            text = "ترجمة الشاشة كاملة بنفس لون الخلفية (قوائم + هاتف GTA + حوارات)"
            isChecked = fullScreenAdaptive
        }
        val activeCb = CheckBox(activity).apply {
            text = "تفعيل الترجمة الفورية داخل اللعبة"
            isChecked = translationEnabled
        }
        val credit = TextView(activity).apply {
            text = "برمجة وإنشاء طاهر السلامة"
            textSize = 12f
            setTextColor(Color.GRAY)
            setPadding(0, 16, 0, 0)
        }
        layout.addView(ipInput)
        layout.addView(tokInput)
        layout.addView(providerLabel)
        layout.addView(providerSpinner)
        layout.addView(apiKeyInput)
        layout.addView(adaptiveCb)
        layout.addView(activeCb)
        layout.addView(credit)
        scroll.addView(layout)

        AlertDialog.Builder(activity)
            .setTitle("Slwo games — الإعدادات")
            .setView(scroll)
            .setPositiveButton("حفظ واتصال") { _, _ ->
                tvIp = ipInput.text.toString().trim()
                tvToken = tokInput.text.toString().trim()
                aiProvider = when (providerSpinner.selectedItemPosition) {
                    1 -> "gemini"; 2 -> "deepseek"; 3 -> "openai"; else -> "google"
                }
                aiApiKey = apiKeyInput.text.toString().trim()
                fullScreenAdaptive = adaptiveCb.isChecked
                translationEnabled = activeCb.isChecked
                activity.getSharedPreferences("slwo_addon", Context.MODE_PRIVATE).edit()
                    .putString("tv_ip", tvIp)
                    .putString("tv_token", tvToken)
                    .putString("ai_provider", aiProvider)
                    .putString("ai_key", aiApiKey)
                    .putBoolean("full_adaptive", fullScreenAdaptive)
                    .apply()
                if (tvIp.isNotBlank() && tvToken.isNotBlank()) tvClient.connect(tvIp, tvToken)
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun startCapturingStream(activity: Activity) {
        stopCapturingStream()
        val copyThread = HandlerThread("SlwoPixelCopy").apply { start() }
        val copyHandler = Handler(copyThread.looper)

        streamJob = scope.launch {
            try {
                while (isActive) {
                    if (translationEnabled) {
                        val bmp = captureVideoSurface(activity, copyHandler)
                        if (bmp != null) {
                            processBitmap(bmp)
                            bmp.recycle()
                        }
                    } else if (lastSentBlocks.isNotEmpty()) {
                        lastSentBlocks = emptyList()
                        lastSentArabic = emptyList()
                        tvClient.sendAdaptiveBlocks(emptyList())
                    }
                    // 180ms loop = ~5.5 FPS smooth motion tracking for moving UI like GTA phone
                    delay(180L)
                }
            } finally {
                copyThread.quitSafely()
            }
        }
    }

    private suspend fun processBitmap(bmp: Bitmap) = coroutineScope {
        val blocks = ocr.scanFrame(bmp, fullScreenAdaptive)
        if (blocks.isEmpty()) {
            emptyFramesStreak++
            if (emptyFramesStreak >= 3 && lastSentBlocks.isNotEmpty()) {
                lastSentBlocks = emptyList()
                lastSentArabic = emptyList()
                tvClient.sendAdaptiveBlocks(emptyList())
            }
            return@coroutineScope
        }
        emptyFramesStreak = 0

        // Translate all blocks in parallel (cached/locked phrases return in <1ms so motion updates are instant!)
        val arabicList = blocks.map { b ->
            async { translator.translate(b.originalEnglish, aiProvider, aiApiKey) }
        }.awaitAll()

        // Check if either the Arabic text OR any block's position (x, y) moved!
        val needsUpdate = hasLayoutOrTextChanged(blocks, arabicList)
        if (!needsUpdate) return@coroutineScope

        lastSentBlocks = blocks
        lastSentArabic = arabicList

        val jsonBlocks = blocks.indices.map { idx ->
            val b = blocks[idx]
            JSONObject()
                .put("ar", arabicList[idx])
                .put("en", b.originalEnglish)
                .put("x", b.normX.toDouble())
                .put("y", b.normY.toDouble())
                .put("w", b.normW.toDouble())
                .put("h", b.normH.toDouble())
                .put("bg", b.bgColorHex)
                .put("fg", b.textColorHex)
                .put("bottom", b.isBottomSubtitle)
        }
        tvClient.sendAdaptiveBlocks(jsonBlocks)
    }

    private fun hasLayoutOrTextChanged(blocks: List<AdaptiveTextBlock>, arabicList: List<String>): Boolean {
        if (blocks.size != lastSentBlocks.size || arabicList != lastSentArabic) return true
        for (i in blocks.indices) {
            val a = blocks[i]
            val b = lastSentBlocks[i]
            if (abs(a.normX - b.normX) > 0.004f ||
                abs(a.normY - b.normY) > 0.004f ||
                abs(a.normW - b.normW) > 0.015f ||
                abs(a.normH - b.normH) > 0.010f
            ) {
                return true
            }
        }
        return false
    }

    private suspend fun captureVideoSurface(activity: Activity, handler: Handler): Bitmap? =
        suspendCancellableCoroutine { cont ->
            Handler(Looper.getMainLooper()).post {
                val root = activity.window.decorView as? ViewGroup
                val surfaceView = root?.let { findSurfaceView(it) }
                if (surfaceView != null && surfaceView.holder.surface.isValid && surfaceView.width > 100 && surfaceView.height > 100 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    val bmp = Bitmap.createBitmap(640, 360, Bitmap.Config.ARGB_8888)
                    runCatching {
                        PixelCopy.request(surfaceView, bmp, { res ->
                            if (res == PixelCopy.SUCCESS) {
                                if (cont.isActive) cont.resumeWith(Result.success(bmp)) else bmp.recycle()
                            } else {
                                bmp.recycle()
                                if (cont.isActive) cont.resumeWith(Result.success(null))
                            }
                        }, handler)
                    }.onFailure {
                        bmp.recycle()
                        if (cont.isActive) cont.resumeWith(Result.success(null))
                    }
                } else {
                    if (cont.isActive) cont.resumeWith(Result.success(null))
                }
            }
        }

    private fun findSurfaceView(vg: ViewGroup): SurfaceView? {
        for (i in 0 until vg.childCount) {
            val c = vg.getChildAt(i)
            if (c is SurfaceView) return c
            if (c is ViewGroup) findSurfaceView(c)?.let { return it }
        }
        return null
    }

    private fun stopCapturingStream() {
        streamJob?.cancel()
        streamJob = null
        lastSentBlocks = emptyList()
        lastSentArabic = emptyList()
        emptyFramesStreak = 0
        if (::tvClient.isInitialized) {
            tvClient.sendAdaptiveBlocks(emptyList())
        }
    }

    override fun onActivityCreated(a: Activity, b: Bundle?) = Unit
    override fun onActivityStarted(a: Activity) = Unit
    override fun onActivityStopped(a: Activity) = Unit
    override fun onActivitySaveInstanceState(a: Activity, b: Bundle) = Unit
    override fun onActivityDestroyed(a: Activity) = Unit
}
