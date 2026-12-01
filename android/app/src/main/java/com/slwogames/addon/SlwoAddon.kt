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
    private val tracker = SlwoVisualTracker()

    private var tvIp = ""
    private var tvToken = ""
    private var aiProvider = "google"
    private var aiApiKey = ""
    private var fontScale = 1.0f
    private var stabLevel = StabilizationLevel.BALANCED
    private var loopIntervalMs = 160L
    private var visualTrackingEnabled = true
    private var visualReplaceEnabled = true
    private var fullScreenAdaptive = true
    private var translationEnabled = true
    private var debugHudEnabled = false

    private var streamJob: Job? = null
    private var ocrJob: Job? = null
    @Volatile private var inGameSession = false

    // Debug metrics
    private var frameCounter = 0L
    private var lastOcrMs = 0L
    private var lastFlowMs = 0L
    private var lastTransMs = 0L
    private var lastFrameHash = 0L
    private var lastSentSignature = ""

    fun init(app: Application) {
        loadPrefs(app)
        tvClient = SlwoTvClient(app, scope)
        tvClient.discoverTv()
        if (tvIp.isNotBlank() && tvToken.isNotBlank()) tvClient.connect(tvIp, tvToken)
        scope.launch { translator.warmUp() }
        app.registerActivityLifecycleCallbacks(this)
    }

    private fun loadPrefs(ctx: Context) {
        val p = ctx.getSharedPreferences("slwo_addon", Context.MODE_PRIVATE)
        tvIp = p.getString("tv_ip", "").orEmpty()
        tvToken = p.getString("tv_token", "").orEmpty()
        aiProvider = p.getString("ai_provider", "google").orEmpty()
        aiApiKey = p.getString("ai_key", "").orEmpty()
        fontScale = p.getFloat("font_scale", 1.0f)
        stabLevel = runCatching { StabilizationLevel.valueOf(p.getString("stab_level", "BALANCED")!!) }.getOrDefault(StabilizationLevel.BALANCED)
        loopIntervalMs = p.getLong("loop_ms", 160L)
        visualTrackingEnabled = p.getBoolean("vis_track", true)
        visualReplaceEnabled = p.getBoolean("vis_replace", true)
        fullScreenAdaptive = p.getBoolean("full_adaptive", true)
        translationEnabled = p.getBoolean("trans_enabled", true)
        debugHudEnabled = p.getBoolean("debug_hud", false)
    }

    private fun isGameStreamActivity(activity: Activity): Boolean {
        val name = activity.javaClass.simpleName
        return name.contains("Stream", ignoreCase = true)
    }

    override fun onActivityResumed(activity: Activity) {
        attachFloatingSlwoPill(activity)
        if (isGameStreamActivity(activity)) {
            inGameSession = true
            startCapturingStream(activity)
        } else {
            inGameSession = false
            stopCapturingStream(activity)
        }
    }

    override fun onActivityPaused(activity: Activity) {
        if (isGameStreamActivity(activity)) {
            inGameSession = false
            stopCapturingStream(activity)
        }
    }

    override fun onActivityStopped(activity: Activity) {
        if (isGameStreamActivity(activity)) {
            inGameSession = false
            stopCapturingStream(activity)
        }
    }

    private fun attachFloatingSlwoPill(activity: Activity) {
        val root = activity.window.decorView as? ViewGroup ?: return
        if (root.findViewWithTag<View>("slwo_pill") == null) {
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
        updateDebugHudView(activity, emptyList())
    }

    private fun updateDebugHudView(activity: Activity, elements: List<TrackedOverlayElement>) {
        val root = activity.window.decorView as? ViewGroup ?: return
        Handler(Looper.getMainLooper()).post {
            val existing = root.findViewWithTag<TextView>("slwo_debug_hud")
            if (!debugHudEnabled) {
                existing?.visibility = View.GONE
                return@post
            }
            val tv = existing ?: TextView(activity).apply {
                tag = "slwo_debug_hud"
                textSize = 10f
                setTextColor(Color.parseColor("#E2E8F0"))
                setPadding(16, 12, 16, 12)
                background = GradientDrawable().apply {
                    cornerRadius = 14f
                    setColor(Color.parseColor("#CC0F172A"))
                }
                val lp = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.START
                ).apply { topMargin = 84; marginStart = 20 }
                root.addView(this, lp)
            }
            tv.visibility = View.VISIBLE
            val summary = buildString {
                append("SLWO DEBUG | Session=${if (inGameSession) "ACTIVE" else "IDLE"} | TV=${if (tvClient.connected.value) "OK" else "WAIT"}\n")
                append("Frames=$frameCounter | Flow=${lastFlowMs}ms | OCR=${lastOcrMs}ms | Tr=${lastTransMs}ms | Active=${elements.size}\n")
                for (el in elements.take(4)) {
                    append("#${el.id}[${el.state}] tc=${"%.2f".format(el.trackingConfidence)} oc=${"%.2f".format(el.ocrConfidence)} (${"%.2f".format(el.normX)},${"%.2f".format(el.normY)}) ${el.originalEnglish.take(18)}\n")
                }
            }.trimEnd()
            tv.text = summary
        }
    }

    private fun showSetupDialog(activity: Activity) {
        val scroll = ScrollView(activity)
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(48, 28, 48, 16)
        }

        val activeCb = CheckBox(activity).apply { text = "تفعيل الترجمة داخل اللعبة"; isChecked = translationEnabled }
        val ipInput = EditText(activity).apply {
            hint = "IP التلفزيون (مثلاً 192.168.0.25)"
            setText(tvIp.ifBlank { tvClient.discoveredIp.value?.first.orEmpty() })
        }
        val tokInput = EditText(activity).apply {
            hint = "رمز الربط (6 أرقام)"
            setText(tvToken.ifBlank { tvClient.discoveredIp.value?.second.orEmpty() })
        }

        val providerLabel = TextView(activity).apply { text = "محرك الترجمة:"; setPadding(0, 14, 0, 2) }
        val providerSpinner = Spinner(activity).apply {
            adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, arrayOf("Google السريع (مجاني)", "Gemini AI", "DeepSeek AI", "OpenAI"))
            setSelection(when (aiProvider) { "gemini" -> 1; "deepseek" -> 2; "openai" -> 3; else -> 0 })
        }
        val apiKeyInput = EditText(activity).apply { hint = "مفتاح API (اختياري)"; setText(aiApiKey) }

        val fontLabel = TextView(activity).apply { text = "حجم الخط:"; setPadding(0, 12, 0, 2) }
        val fontSpinner = Spinner(activity).apply {
            adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, arrayOf("صغير", "متوسط (افتراضي)", "كبير"))
            setSelection(when { fontScale < 0.9f -> 0; fontScale > 1.1f -> 2; else -> 1 })
        }

        val stabLabel = TextView(activity).apply { text = "مستوى التثبيت البصري:"; setPadding(0, 12, 0, 2) }
        val stabSpinner = Spinner(activity).apply {
            adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, arrayOf("سريع", "متوازن (افتراضي)", "تثبيت عالي"))
            setSelection(when (stabLevel) { StabilizationLevel.FAST -> 0; StabilizationLevel.HIGH -> 2; else -> 1 })
        }

        val speedLabel = TextView(activity).apply { text = "سرعة التحديث:"; setPadding(0, 12, 0, 2) }
        val speedSpinner = Spinner(activity).apply {
            adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, arrayOf("فائق 120ms", "سريع 160ms (افتراضي)", "متوازن 260ms"))
            setSelection(when { loopIntervalMs <= 130L -> 0; loopIntervalMs >= 240L -> 2; else -> 1 })
        }

        val trackCb = CheckBox(activity).apply { text = "التتبع البصري (Optical Flow + Kalman)"; isChecked = visualTrackingEnabled }
        val replaceCb = CheckBox(activity).apply { text = "استبدال النص الأصلي بنفس لون الخلفية"; isChecked = visualReplaceEnabled }
        val fullCb = CheckBox(activity).apply { text = "ترجمة الشاشة كاملة (قوائم + هاتف + حوارات)"; isChecked = fullScreenAdaptive }
        val debugCb = CheckBox(activity).apply { text = "إظهار لوحة التشخيص (Debug HUD)"; isChecked = debugHudEnabled }

        val btnRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, 14, 0, 8) }
        val clearMemBtn = Button(activity).apply {
            text = "مسح ذاكرة اللعبة"
            setOnClickListener {
                translator.clearSessionMemory()
                tracker.reset()
                Toast.makeText(activity, "تم مسح ذاكرة السياق", Toast.LENGTH_SHORT).show()
            }
        }
        val resetBtn = Button(activity).apply {
            text = "إعادة ضبط"
            setOnClickListener {
                activity.getSharedPreferences("slwo_addon", Context.MODE_PRIVATE).edit().clear().apply()
                loadPrefs(activity)
                Toast.makeText(activity, "تمت إعادة الضبط", Toast.LENGTH_SHORT).show()
            }
        }
        btnRow.addView(clearMemBtn); btnRow.addView(resetBtn)

        val credit = TextView(activity).apply {
            text = "SLWO GAMES — برمجة وإنشاء طاهر السلامة"
            textSize = 12f
            setTextColor(Color.GRAY)
            setPadding(0, 10, 0, 0)
        }

        listOf(activeCb, ipInput, tokInput, providerLabel, providerSpinner, apiKeyInput, fontLabel, fontSpinner, stabLabel, stabSpinner, speedLabel, speedSpinner, trackCb, replaceCb, fullCb, debugCb, btnRow, credit).forEach {
            layout.addView(it)
        }
        scroll.addView(layout)

        AlertDialog.Builder(activity)
            .setTitle("Slwo games — الإعدادات")
            .setView(scroll)
            .setPositiveButton("حفظ واتصال") { _, _ ->
                translationEnabled = activeCb.isChecked
                tvIp = ipInput.text.toString().trim()
                tvToken = tokInput.text.toString().trim()
                aiProvider = when (providerSpinner.selectedItemPosition) { 1 -> "gemini"; 2 -> "deepseek"; 3 -> "openai"; else -> "google" }
                aiApiKey = apiKeyInput.text.toString().trim()
                fontScale = when (fontSpinner.selectedItemPosition) { 0 -> 0.85f; 2 -> 1.25f; else -> 1.0f }
                stabLevel = when (stabSpinner.selectedItemPosition) { 0 -> StabilizationLevel.FAST; 2 -> StabilizationLevel.HIGH; else -> StabilizationLevel.BALANCED }
                loopIntervalMs = when (speedSpinner.selectedItemPosition) { 0 -> 120L; 2 -> 260L; else -> 160L }
                visualTrackingEnabled = trackCb.isChecked
                visualReplaceEnabled = replaceCb.isChecked
                fullScreenAdaptive = fullCb.isChecked
                debugHudEnabled = debugCb.isChecked

                activity.getSharedPreferences("slwo_addon", Context.MODE_PRIVATE).edit()
                    .putBoolean("trans_enabled", translationEnabled)
                    .putString("tv_ip", tvIp)
                    .putString("tv_token", tvToken)
                    .putString("ai_provider", aiProvider)
                    .putString("ai_key", aiApiKey)
                    .putFloat("font_scale", fontScale)
                    .putString("stab_level", stabLevel.name)
                    .putLong("loop_ms", loopIntervalMs)
                    .putBoolean("vis_track", visualTrackingEnabled)
                    .putBoolean("vis_replace", visualReplaceEnabled)
                    .putBoolean("full_adaptive", fullScreenAdaptive)
                    .putBoolean("debug_hud", debugHudEnabled)
                    .apply()

                if (tvIp.isNotBlank() && tvToken.isNotBlank()) tvClient.connect(tvIp, tvToken)
                updateDebugHudView(activity, tracker.getSnapshot())
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun startCapturingStream(activity: Activity) {
        stopCapturingStream(activity)
        val copyThread = HandlerThread("SlwoPixelCopy").apply { start() }
        val copyHandler = Handler(copyThread.looper)

        streamJob = scope.launch {
            var tick = 0
            try {
                while (isActive && inGameSession) {
                    if (!translationEnabled) {
                        if (lastSentSignature.isNotEmpty()) {
                            lastSentSignature = ""
                            tracker.reset()
                            tvClient.clearOverlay()
                        }
                        delay(loopIntervalMs)
                        continue
                    }

                    val bmp = captureVideoSurface(activity, copyHandler)
                    if (bmp != null) {
                        frameCounter++
                        val tFlowStart = System.currentTimeMillis()
                        val moved = tracker.trackMotion(bmp, visualTrackingEnabled, stabLevel)
                        lastFlowMs = System.currentTimeMillis() - tFlowStart

                        if (moved) {
                            pushSnapshotToTv(activity)
                        }

                        // Run OCR asynchronously every 2nd tick (or on first frame) so it never blocks motion tracking
                        val shouldRunOcr = (tick % 2 == 0) || (ocrJob == null)
                        if (shouldRunOcr && ocrJob?.isActive != true) {
                            val ocrBmp = bmp.copy(Bitmap.Config.ARGB_8888, false)
                            ocrJob = scope.launch {
                                try {
                                    processOcrFrame(activity, ocrBmp)
                                } finally {
                                    ocrBmp.recycle()
                                }
                            }
                        }
                        bmp.recycle()
                        tick++
                    }
                    delay(loopIntervalMs)
                }
            } finally {
                copyThread.quitSafely()
            }
        }
    }

    private suspend fun processOcrFrame(activity: Activity, bmp: Bitmap) = coroutineScope {
        if (!inGameSession || !translationEnabled) return@coroutineScope

        // Smart frame-skipping if identical static frame and we already have locked overlays
        val hash = quickBitmapHash(bmp)
        val existing = tracker.getSnapshot()
        if (hash == lastFrameHash && existing.isNotEmpty() && existing.none { it.lockedArabic.isEmpty() }) {
            return@coroutineScope
        }
        lastFrameHash = hash

        val tOcr0 = System.currentTimeMillis()
        val blocks = ocr.scanFrame(bmp, fullScreenAdaptive)
        lastOcrMs = System.currentTimeMillis() - tOcr0

        val needTrans = tracker.mergeOcrResults(blocks, stabLevel) { en ->
            translator.getLockedTranslation(en)
        }

        if (needTrans.isNotEmpty()) {
            val tTr0 = System.currentTimeMillis()
            needTrans.map { el ->
                async {
                    val fastAr = translator.translateFast(el.originalEnglish)
                    tracker.applyTranslation(el.id, fastAr)
                    // Stage 2: non-blocking AI refinement in background if key is configured
                    if (aiApiKey.isNotBlank() && aiProvider != "google") {
                        launch {
                            val refined = translator.refineWithAiIfConfigured(el.originalEnglish, aiProvider, aiApiKey)
                            if (!refined.isNullOrBlank() && refined != fastAr && inGameSession) {
                                tracker.applyTranslation(el.id, refined)
                                pushSnapshotToTv(activity)
                            }
                        }
                    }
                }
            }.awaitAll()
            lastTransMs = System.currentTimeMillis() - tTr0
        }

        if (inGameSession) pushSnapshotToTv(activity)
    }

    private fun pushSnapshotToTv(activity: Activity) {
        val snapshot = tracker.getSnapshot().filter { it.lockedArabic.isNotBlank() }
        val sig = snapshot.joinToString("|") {
            "${it.id}:${it.lockedArabic}:${"%.3f".format(it.normX)}:${"%.3f".format(it.normY)}:${it.state}"
        }
        if (sig != lastSentSignature) {
            lastSentSignature = sig
            if (snapshot.isEmpty()) tvClient.clearOverlay()
            else tvClient.sendTrackedElements(snapshot, fontScale, visualReplaceEnabled)
        }
        if (debugHudEnabled) updateDebugHudView(activity, snapshot)
    }

    private fun quickBitmapHash(bmp: Bitmap): Long {
        var h = 1125899906842597L
        val stepX = (bmp.width / 16).coerceAtLeast(1)
        val stepY = (bmp.height / 9).coerceAtLeast(1)
        var y = stepY / 2
        while (y < bmp.height) {
            var x = stepX / 2
            while (x < bmp.width) {
                h = 31L * h + bmp.getPixel(x, y)
                x += stepX
            }
            y += stepY
        }
        return h
    }

    private suspend fun captureVideoSurface(activity: Activity, handler: Handler): Bitmap? =
        suspendCancellableCoroutine { cont ->
            Handler(Looper.getMainLooper()).post {
                val root = activity.window.decorView as? ViewGroup
                val surfaceView = root?.let { findSurfaceView(it) }
                if (inGameSession && surfaceView != null && surfaceView.isShown && surfaceView.holder.surface.isValid && surfaceView.width > 100 && surfaceView.height > 100 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    val bmp = Bitmap.createBitmap(640, 360, Bitmap.Config.ARGB_8888)
                    runCatching {
                        PixelCopy.request(surfaceView, bmp, { res ->
                            if (res == PixelCopy.SUCCESS && inGameSession) {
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

    private fun stopCapturingStream(activity: Activity? = null) {
        streamJob?.cancel(); streamJob = null
        ocrJob?.cancel(); ocrJob = null
        tracker.reset()
        lastSentSignature = ""
        lastFrameHash = 0L
        if (::tvClient.isInitialized) tvClient.clearOverlay()
        activity?.let { updateDebugHudView(it, emptyList()) }
    }

    override fun onActivityCreated(a: Activity, b: Bundle?) = Unit
    override fun onActivityStarted(a: Activity) = Unit
    override fun onActivitySaveInstanceState(a: Activity, b: Bundle) = Unit
    override fun onActivityDestroyed(a: Activity) {
        if (isGameStreamActivity(a)) {
            inGameSession = false
            stopCapturingStream(a)
        }
    }
}
