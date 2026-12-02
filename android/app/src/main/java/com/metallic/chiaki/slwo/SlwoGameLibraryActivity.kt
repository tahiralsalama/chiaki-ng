package com.metallic.chiaki.slwo

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton

class SlwoGameLibraryActivity : AppCompatActivity() {
    private val games = listOf(
        Game("gta6", "Grand Theft Auto VI", "GTA VI", "🎮", "Action / Open World"),
        Game("gta5", "Grand Theft Auto V", "GTA V", "🚘", "Action / Open World"),
        Game("rdr2", "Red Dead Redemption 2", "RDR2", "🤠", "Action / Adventure"),
        Game("codbo7", "Call of Duty: Black Ops 7", "BLACK OPS 7", "🎯", "Shooter"),
        Game("codbo6", "Call of Duty: Black Ops 6", "BLACK OPS 6", "🎯", "Shooter"),
        Game("codmw3", "Call of Duty: Modern Warfare III", "MW III", "🎯", "Shooter"),
        Game("warzone", "Call of Duty: Warzone", "WARZONE", "🪖", "Battle Royale"),
        Game("cyberpunk", "Cyberpunk 2077", "NIGHT CITY", "🌆", "RPG / Open World"),
        Game("tlou2", "The Last of Us Part II", "THE LAST OF US", "🍄", "Action / Story"),
        Game("spiderman2", "Marvel's Spider-Man 2", "SPIDER-MAN 2", "🕷️", "Action / Adventure"),
        Game("acshadows", "Assassin's Creed Shadows", "SHADOWS", "🥷", "Action / Adventure"),
        Game("eldenring", "Elden Ring", "ELDEN RING", "⚔️", "Action RPG"),
        Game("hogwarts", "Hogwarts Legacy", "HOGWARTS", "🪄", "RPG / Adventure"),
        Game("fc26", "EA SPORTS FC 26", "FC 26", "⚽", "Sports"),
        Game("gowr", "God of War Ragnarök", "RAGNARÖK", "🪓", "Action / Story")
    )

    private data class Game(val id: String, val name: String, val shortName: String, val icon: String, val genre: String)

    private val cyan = Color.rgb(8, 189, 245)
    private val selectedId by lazy { getSharedPreferences("slwo_translation", MODE_PRIVATE).getString("selected_game", "gta6") ?: "gta6" }
    private lateinit var listContainer: LinearLayout
    private lateinit var search: EditText

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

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
            setPadding(dp(20), dp(18), dp(20), dp(16))
            setBackgroundColor(Color.rgb(7, 20, 38))
        }
        header.addView(TextView(this).apply {
            text = "اختر لعبتك"
            textSize = 24f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
        })
        header.addView(TextView(this).apply {
            text = "ابحث عن لعبتك أو اخترها من المكتبة"
            textSize = 13f
            setTextColor(Color.rgb(173, 194, 216))
        })
        root.addView(header)

        val gamePreferences = getSharedPreferences("slwo_translation", MODE_PRIVATE)
        if (!gamePreferences.contains("selected_game_name")) {
            gamePreferences.edit()
                .putString("selected_game", "gta6")
                .putString("selected_game_name", "Grand Theft Auto VI")
                .apply()
        }

        search = EditText(this).apply {
            hint = "ابحث باسم اللعبة..."
            setTextColor(Color.WHITE)
            setHintTextColor(Color.rgb(120, 145, 170))
            textSize = 15f
            setSingleLine(true)
            setPadding(dp(14), 0, dp(14), 0)
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(Color.rgb(13, 27, 46))
                setStroke(dp(1), Color.rgb(31, 75, 112))
            }
        }
        root.addView(search, LinearLayout.LayoutParams(-1, dp(52)).apply {
            setMargins(dp(16), dp(14), dp(16), dp(10))
        })

        val scroll = ScrollView(this)
        listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(20))
        }
        scroll.addView(listContainer)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = renderGames(s?.toString().orEmpty())
            override fun afterTextChanged(s: Editable?) = Unit
        })
        renderGames("")
        setContentView(root)
    }

    private fun renderGames(query: String) {
        listContainer.removeAllViews()
        val selected = getSharedPreferences("slwo_translation", MODE_PRIVATE).getString("selected_game", "gta6")
        val filtered = games.filter { it.name.contains(query, true) || it.shortName.contains(query, true) || it.genre.contains(query, true) }
        if (filtered.isEmpty()) {
            listContainer.addView(TextView(this).apply {
                text = "ما لقينا لعبة بهذا الاسم"
                textSize = 14f
                setTextColor(Color.LTGRAY)
                gravity = Gravity.CENTER
                setPadding(0, dp(30), 0, dp(30))
            })
        }
        filtered.forEach { game ->
            val active = game.id == selected
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutDirection = View.LAYOUT_DIRECTION_RTL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = GradientDrawable().apply {
                    cornerRadius = dp(16).toFloat()
                    setColor(if (active) Color.rgb(12, 43, 65) else Color.rgb(13, 27, 46))
                    setStroke(dp(if (active) 2 else 1), if (active) cyan else Color.rgb(31, 60, 88))
                }
                layoutParams = LinearLayout.LayoutParams(-1, dp(78)).apply { bottomMargin = dp(9) }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    getSharedPreferences("slwo_translation", MODE_PRIVATE).edit()
                        .putString("selected_game", game.id)
                        .putString("selected_game_name", game.name)
                        .apply()
                    renderGames(search.text.toString())
                }
            }
            card.addView(TextView(this).apply {
                text = game.icon
                textSize = 25f
                gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(dp(48), -1))
            val info = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
            }
            info.addView(TextView(this).apply {
                text = game.name
                textSize = 15f
                setTextColor(Color.WHITE)
                setTypeface(typeface, Typeface.BOLD)
                maxLines = 1
            })
            info.addView(TextView(this).apply {
                text = game.genre
                textSize = 11f
                setTextColor(Color.rgb(150, 177, 203))
            })
            card.addView(info, LinearLayout.LayoutParams(0, -1, 1f))
            card.addView(TextView(this).apply {
                text = if (active) "✓ محددة" else "اختيار"
                textSize = 12f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(if (active) Color.rgb(68, 222, 141) else cyan)
            })
            listContainer.addView(card)
        }
    }
}
