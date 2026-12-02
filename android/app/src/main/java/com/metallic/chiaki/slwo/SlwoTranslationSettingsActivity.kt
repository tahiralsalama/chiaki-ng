package com.metallic.chiaki.slwo

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.switchmaterial.SwitchMaterial

class SlwoTranslationSettingsActivity : AppCompatActivity() {
    private val prefs by lazy { getSharedPreferences("slwo_translation", MODE_PRIVATE) }
    private val cyan = Color.rgb(8, 189, 245)
    private val white = Color.WHITE
    private val muted = Color.rgb(173, 194, 216)
    private lateinit var provider: Spinner
    private lateinit var sourceLanguage: Spinner
    private lateinit var targetLanguage: Spinner
    private lateinit var scanMode: Spinner
    private lateinit var subtitlePosition: Spinner
    private lateinit var subtitleColor: Spinner
    private lateinit var geminiApiKey: EditText
    private lateinit var yandexApiKey: EditText
    private lateinit var folderId: EditText
    private lateinit var tvIp: EditText
    private lateinit var tvToken: EditText
    private lateinit var fontScaleLabel: TextView
    private lateinit var alphaLabel: TextView

    private val providers = listOf("Google ML Kit (على الجهاز)", "Gemini 3.8 Flash", "Yandex Translate")
    private val providerIds = listOf("google", "gemini", "yandex")
    private val languages = listOf(
        "English" to "en", "Japanese" to "ja", "Korean" to "ko",
        "Chinese" to "zh", "French" to "fr", "German" to "de",
        "Spanish" to "es", "Russian" to "ru", "Turkish" to "tr",
        "Arabic" to "ar"
    )
    private val sourceLanguages = languages.filter { it.second != "ar" }
    private val scanModes = listOf("الحوار أسفل الشاشة", "نصوص وسط الشاشة / شاشة الهاتف", "كل النصوص الظاهرة")
    private val scanModeIds = listOf("lower", "center", "all")
    private val positions = listOf("تتبّع موقع النص تلقائياً", "أسفل الشاشة", "وسط الشاشة", "أعلى الشاشة")
    private val positionIds = listOf("track", "bottom", "center", "top")
    private val colors = listOf(
        "أبيض" to "#FFFFFF", "أصفر" to "#FFE66D", "سماوي" to "#00DDF4",
        "أخضر" to "#7CFF9B", "برتقالي" to "#FFB86B"
    )

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun text(value: String, size: Float = 14f, color: Int = white, bold: Boolean = false) =
        TextView(this).apply {
            text = value
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER_VERTICAL
        }

    private fun card(title: String, description: String? = null): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(Color.rgb(13, 27, 46))
                setStroke(dp(1), Color.rgb(31, 75, 112))
            }
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) }
        }
        box.addView(text(title, 18f, cyan, true))
        if (!description.isNullOrBlank()) {
            box.addView(text(description, 12f, muted).apply {
                setPadding(0, dp(4), 0, dp(8))
            })
        }
        return box
    }

    private fun addGap(parent: LinearLayout, amount: Int = 9) {
        parent.addView(View(this), LinearLayout.LayoutParams(1, dp(amount)))
    }

    private fun addSpinner(parent: LinearLayout, caption: String, values: List<String>, selected: Int, onChanged: (Int) -> Unit): Spinner {
        parent.addView(text(caption, 13f, muted, true))
        val spinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@SlwoTranslationSettingsActivity, android.R.layout.simple_spinner_dropdown_item, values)
            setSelection(selected.coerceIn(values.indices))
            setPadding(dp(8), dp(4), dp(8), dp(4))
            backgroundTintList = ColorStateList.valueOf(cyan)
            onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parentView: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                    onChanged(position)
                }
                override fun onNothingSelected(parentView: android.widget.AdapterView<*>?) = Unit
            }
        }
        parent.addView(spinner, LinearLayout.LayoutParams(-1, dp(48)))
        return spinner
    }

    private fun input(hintText: String, value: String, password: Boolean = false): EditText =
        EditText(this).apply {
            hint = hintText
            setText(value)
            setTextColor(white)
            setHintTextColor(Color.rgb(112, 139, 166))
            textSize = 14f
            setSingleLine(false)
            minLines = if (password) 1 else 1
            maxLines = 3
            inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                else InputType.TYPE_CLASS_TEXT
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.rgb(6, 17, 31))
                setStroke(dp(1), Color.rgb(41, 81, 116))
            }
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }

    private fun addSeek(parent: LinearLayout, title: String, max: Int, initial: Int, suffix: String, onChange: (Int) -> Unit): Pair<SeekBar, TextView> {
        parent.addView(text(title, 13f, muted, true))
        val value = text(initial.toString() + suffix, 13f, cyan, true)
        parent.addView(value)
        val seek = SeekBar(this).apply {
            this.max = max
            progress = initial
            progressTintList = ColorStateList.valueOf(cyan)
            thumbTintList = ColorStateList.valueOf(Color.rgb(0, 224, 242))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    value.text = progress.toString() + suffix
                    if (fromUser) onChange(progress)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }
        parent.addView(seek)
        return seek to value
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(3, 9, 20)
        window.navigationBarColor = Color.rgb(3, 9, 20)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setBackgroundColor(Color.rgb(3, 9, 20))
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(14))
            setBackgroundColor(Color.rgb(7, 20, 38))
        }
        header.addView(text("SLWO GAMES 2.0", 21f, cyan, true))
        header.addView(text("إعدادات الترجمة والتتبّع البصري", 13f, muted))
        root.addView(header)

        val scroll = ScrollView(this)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(16), dp(16), dp(16), dp(24))
        }
        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        val general = card("اللغات", "اختَر لغة النص الأصلية واللغة التي تريد الترجمة إليها")
        sourceLanguage = addSpinner(general, "لغة اللعبة", languages.map { it.first }, languages.indexOfFirst { it.second == prefs.getString("source_lang", "en") }.coerceAtLeast(0)) {
            prefs.edit().putString("source_lang", languages[it].second).apply()
        }
        addGap(general)
        targetLanguage = addSpinner(general, "لغة الترجمة", languages.map { it.first }, languages.indexOfFirst { it.second == prefs.getString("target_lang", "ar") }.coerceAtLeast(0)) {
            prefs.edit().putString("target_lang", languages[it].second).apply()
        }
        body.addView(general)

        val engine = card("محرك الترجمة", "Google يعمل محلياً بعد تنزيل نموذج اللغة. Gemini وYandex يحتاجان مفتاح API خاصاً بك.")
        provider = addSpinner(engine, "المزوّد", providers, providerIds.indexOf(prefs.getString("provider", "google")).coerceAtLeast(0)) {
            prefs.edit().putString("provider", providerIds[it]).apply()
            updateProviderFields()
        }
        addGap(engine)
        geminiApiKey = input("مفتاح Gemini API", prefs.getString("gemini_api_key", prefs.getString("api_key", "") ?: "") ?: "", true)
        engine.addView(geminiApiKey, LinearLayout.LayoutParams(-1, dp(52)))
        yandexApiKey = input("مفتاح Yandex API", prefs.getString("yandex_api_key", "") ?: "", true)
        engine.addView(yandexApiKey, LinearLayout.LayoutParams(-1, dp(52)))
        addGap(engine)
        folderId = input("Yandex Folder ID (مطلوب لخدمة الحساب)", prefs.getString("yandex_folder_id", "") ?: "")
        engine.addView(folderId, LinearLayout.LayoutParams(-1, dp(52)))
        addGap(engine)
        addTextHint(engine, "مفاتيح API تُحفظ داخل مساحة التطبيق الخاصة على هذا الهاتف.")
        body.addView(engine)

        val pairing = card("ربط التلفزيون", "أدخل عنوان IP ورمز الربط الظاهرين في تطبيق SLWO GAMES TV")
        tvIp = input("IP التلفزيون — مثال 192.168.1.20", getSharedPreferences("slwo_tv", MODE_PRIVATE).getString("tv_ip", "") ?: "")
        pairing.addView(tvIp, LinearLayout.LayoutParams(-1, dp(52)))
        addGap(pairing)
        tvToken = input("رمز الربط المكوّن من 6 أرقام", getSharedPreferences("slwo_tv", MODE_PRIVATE).getString("tv_token", "") ?: "")
        pairing.addView(tvToken, LinearLayout.LayoutParams(-1, dp(52)))
        body.addView(pairing)

        val tracking = card("التقاط النص والتتبّع", "اختَر منطقة القراءة حتى لا تختلط الحوارات مع الخريطة وعناصر HUD")
        scanMode = addSpinner(tracking, "منطقة الالتقاط", scanModes, scanModeIds.indexOf(prefs.getString("scan_mode", "lower")).coerceAtLeast(0)) {
            prefs.edit().putString("scan_mode", scanModeIds[it]).apply()
        }
        addGap(tracking)
        subtitlePosition = addSpinner(tracking, "مكان عرض الترجمة", positions, positionIds.indexOf(prefs.getString("subtitle_position", "track")).coerceAtLeast(0)) {
            prefs.edit().putString("subtitle_position", positionIds[it]).apply()
        }
        addGap(tracking)
        val follow = SwitchMaterial(this).apply {
            text = "تتبّع موضع الحوار من إطار اللعبة"
            setTextColor(white)
            isChecked = prefs.getBoolean("follow_text", true)
            setOnCheckedChangeListener { _, enabled -> prefs.edit().putBoolean("follow_text", enabled).apply() }
        }
        tracking.addView(follow)
        val phone = SwitchMaterial(this).apply {
            text = "وضع شاشة الهاتف داخل اللعبة"
            setTextColor(white)
            isChecked = prefs.getBoolean("phone_screen_mode", false)
            setOnCheckedChangeListener { _, enabled -> prefs.edit().putBoolean("phone_screen_mode", enabled).apply() }
        }
        tracking.addView(phone)
        body.addView(tracking)

        val appearance = card("شكل الترجمة", "خصّص النص والخلفية حسب وضوح شاشة اللعب")
        subtitleColor = addSpinner(appearance, "لون النص", colors.map { it.first }, colors.indexOfFirst { it.second == prefs.getString("text_color", "#FFFFFF") }.coerceAtLeast(0)) {
            prefs.edit().putString("text_color", colors[it].second).apply()
        }
        addGap(appearance)
        val font = addSeek(appearance, "حجم الخط", 18, prefs.getInt("font_percent", 100).coerceIn(70, 160) - 70, "%") {
            prefs.edit().putInt("font_percent", it + 70).apply()
        }
        fontScaleLabel = font.second
        addGap(appearance)
        val alpha = addSeek(appearance, "شفافية خلفية الترجمة", 100, prefs.getInt("background_alpha", 88), "%") {
            prefs.edit().putInt("background_alpha", it).apply()
        }
        alphaLabel = alpha.second
        addGap(appearance)
        val border = SwitchMaterial(this).apply {
            text = "إطار سماوي حول الترجمة"
            setTextColor(white)
            isChecked = prefs.getBoolean("subtitle_border", true)
            setOnCheckedChangeListener { _, enabled -> prefs.edit().putBoolean("subtitle_border", enabled).apply() }
        }
        appearance.addView(border)
        body.addView(appearance)

        val preview = card("معاينة مباشرة", "هذا مثال على مظهر الترجمة بالإعدادات الحالية")
        preview.addView(TextView(this).apply {
            text = "يجب أن نجد طريقاً للوصول إلى القمة قبل الغروب."
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor(prefs.getString("text_color", "#FFFFFF") ?: "#FFFFFF"))
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.argb((prefs.getInt("background_alpha", 88) * 255 / 100), 7, 20, 38))
                setStroke(dp(1), cyan)
            }
        }, LinearLayout.LayoutParams(-1, -2))
        body.addView(preview)

        val save = MaterialButton(this).apply {
            text = "حفظ الإعدادات"
            setTextColor(white)
            backgroundTintList = ColorStateList.valueOf(Color.rgb(0, 126, 234))
            cornerRadius = dp(14)
            setOnClickListener {
                prefs.edit()
                    .putString("gemini_api_key", geminiApiKey.text.toString().trim())
                    .putString("yandex_api_key", yandexApiKey.text.toString().trim())
                    .putString("yandex_folder_id", folderId.text.toString().trim())
                    .apply()
                getSharedPreferences("slwo_tv", MODE_PRIVATE).edit()
                    .putString("tv_ip", tvIp.text.toString().trim())
                    .putString("tv_token", tvToken.text.toString().trim())
                    .apply()
                Toast.makeText(this@SlwoTranslationSettingsActivity, "تم حفظ الإعدادات", Toast.LENGTH_SHORT).show()
                finish()
            }
        }
        body.addView(save, LinearLayout.LayoutParams(-1, dp(54)).apply { topMargin = dp(4) })
        setContentView(root)
        updateProviderFields()
    }

    private fun addTextHint(parent: LinearLayout, message: String) {
        parent.addView(text(message, 11f, muted))
    }

    private fun updateProviderFields() {
        val selected = providerIds.getOrNull(provider.selectedItemPosition) ?: "google"
        val remote = selected != "google"
        geminiApiKey.visibility = if (selected == "gemini") View.VISIBLE else View.GONE
        yandexApiKey.visibility = if (selected == "yandex") View.VISIBLE else View.GONE
        folderId.visibility = if (selected == "yandex") View.VISIBLE else View.GONE
    }
}
