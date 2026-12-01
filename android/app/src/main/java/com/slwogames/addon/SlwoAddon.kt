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
import kotlin.math.max
import kotlin.math.min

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
    private var fullScreenAdaptive = true
    private var translationEnabled = true

    private var streamJob: Job? = null
    private var lastNormSignature = ""
    private var emptyFramesStreak = 0

    fun init(app: Application) {
        val prefs = app.getSharedPreferences("slwo_addon", Context.MODE_PRIVATE)
        tvIp = prefs.getString("tv_ip", "").orEmpty()
        tvToken = prefs.getString("tv_token", "").orEmpty()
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
        val adaptiveCb = CheckBox(activity).apply {
            text = "ترجمة الشاشة كاملة بنفس لون الخلفية (قوائم + هاتف GTA + حوارات)"
            isChecked = fullScreenAdaptive
        }
        val activeCb = CheckBox(activity).apply {
            text = "تفعيل الترجمة الفورية الآن"
            isChecked = translationEnabled
        }
        val credit = TextView(activity).apply {
            text = "برمجة وإنشاء طاهر السلامة"
            textSize = 12f
            setTextColor(Color.GRAY)
            setPadding(0, 16, 0, 0)
        }
        layout.addView(ipInput); layout.addView(tokInput); layout.addView(adaptiveCb); layout.addView(activeCb); layout.addView(credit)

        AlertDialog.Builder(activity)
            .setTitle("Slwo games — ربط التلفزيون")
            .setView(layout)
            .setPositiveButton("حفظ واتصال") { _, _ ->
                tvIp = ipInput.text.toString().trim()
                tvToken = tokInput.text.toString().trim()
                fullScreenAdaptive = adaptiveCb.isChecked
                translationEnabled = activeCb.isChecked
                activity.getSharedPreferences("slwo_addon", Context.MODE_PRIVATE).edit()
                    .putString("tv_ip", tvIp)
                    .putString("tv_token", tvToken)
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
                    } else if (lastNormSignature.isNotEmpty()) {
                        lastNormSignature = ""
                        tvClient.sendAdaptiveBlocks(emptyList())
                    }
                    delay(650L)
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
            if (emptyFramesStreak >= 3 && lastNormSignature.isNotEmpty()) {
                lastNormSignature = ""
                tvClient.sendAdaptiveBlocks(emptyList())
            }
            return@coroutineScope
        }
        emptyFramesStreak = 0

        val normSig = blocks.joinToString("|") {
            it.originalEnglish.lowercase().replace(Regex("[^a-z0-9]"), "")
        }
        if (lastNormSignature.isNotEmpty() && similarity(normSig, lastNormSignature) >= 0.88) {
            return@coroutineScope
        }
        lastNormSignature = normSig

        // Translate all blocks in parallel (~80ms total instead of sequential 600ms+)
        val jsonBlocks = blocks.map { b ->
            async {
                val ar = translator.translate(b.originalEnglish)
                JSONObject()
                    .put("ar", ar)
                    .put("en", b.originalEnglish)
                    .put("x", b.normX.toDouble())
                    .put("y", b.normY.toDouble())
                    .put("w", b.normW.toDouble())
                    .put("h", b.normH.toDouble())
                    .put("bg", b.bgColorHex)
                    .put("fg", b.textColorHex)
                    .put("bottom", b.isBottomSubtitle)
            }
        }.awaitAll()

        tvClient.sendAdaptiveBlocks(jsonBlocks)
    }

    private fun similarity(a: String, b: String): Double {
        if (a == b) return 1.0
        val maxLen = max(a.length, b.length)
        if (maxLen == 0) return 1.0
        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = min(min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
            }
            val tmp = prev; prev = curr; curr = tmp
        }
        return 1.0 - (prev[b.length].toDouble() / maxLen.toDouble())
    }

    private suspend fun captureVideoSurface(activity: Activity, handler: Handler): Bitmap? =
        suspendCancellableCoroutine { cont ->
            Handler(Looper.getMainLooper()).post {
                val root = activity.window.decorView as? ViewGroup
                val surfaceView = root?.let { findSurfaceView(it) }
                if (surfaceView != null && surfaceView.holder.surface.isValid && surfaceView.width > 100 && surfaceView.height > 100 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    val bmp = Bitmap.createBitmap(720, 405, Bitmap.Config.ARGB_8888)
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
        lastNormSignature = ""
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
