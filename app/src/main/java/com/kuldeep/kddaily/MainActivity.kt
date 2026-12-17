package com.kuldeep.kddaily

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

data class Tool(
    val icon: String, val name: String, val desc: String,
    val category: String, val cls: Class<*>
)

class MainActivity : Activity() {
    companion object { var unlockedThisSession = false }

    private lateinit var content: LinearLayout
    private var query = ""

    private val tools = listOf(
        Tool("notes", "Notes", "Write and save notes", "Productivity", NotesActivity::class.java),
        Tool("todo", "To-do + Reminder", "Tasks with reminders", "Productivity", TodoActivity::class.java),
        Tool("habit", "Habit Tracker", "Daily streaks", "Productivity", HabitActivity::class.java),
        Tool("voice", "Voice Notes", "Speak, it types", "Productivity", VoiceNoteActivity::class.java),
        Tool("expense", "Expense Tracker", "Income and spending", "Money", ExpenseActivity::class.java),
        Tool("calc", "EMI / GST Calculator", "Loans, tax, discounts", "Money", CalcActivity::class.java),
        Tool("bill", "Bill / Birthday", "Never miss a date", "Money", BillActivity::class.java),
        Tool("vault", "Password Wallet", "Auto-save and auto-fill", "Security", VaultActivity::class.java),
        Tool("secure", "Secure Notes", "Locked private notes", "Security", SecureNotesActivity::class.java),
        Tool("timer", "Timer / Stopwatch", "Countdown and laps", "Tools", TimerActivity::class.java),
        Tool("level", "Level", "Check if it's straight", "Tools", LevelActivity::class.java),
        Tool("ruler", "Ruler", "Measure on screen", "Tools", RulerActivity::class.java),
        Tool("speed", "Speedometer", "GPS speed in km/h", "Tools", SpeedActivity::class.java),
        Tool("recorder", "Voice Recording", "Record and play audio", "Recording", RecorderActivity::class.java),
        Tool("screen", "Screen Recording", "Record your screen", "Recording", ScreenRecordActivity::class.java)
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("kd", MODE_PRIVATE)
        if (prefs.getBoolean("app_lock", false) && !unlockedThisSession) {
            val km = getSystemService(android.app.KeyguardManager::class.java)
            if (km.isDeviceSecure) {
                @Suppress("DEPRECATION")
                startActivityForResult(
                    km.createConfirmDeviceCredentialIntent("KD Daily", "Unlock to open the app"), 66
                )
            } else unlockedThisSession = true
        }
        setupShortcuts()
        Remind.ensureChannel(this)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        Scheduler.rescheduleAll(this)
        buildHome()
    }

    private fun buildHome() {
        applySystemBars()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Theme.bg(this@MainActivity))
        }

        // Top app bar: logo mark, name, settings.
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(8), dp(4))
        }
        bar.addView(FrameLayout(this).apply {
            background = rounded(Theme.accent, dp(12).toFloat())
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { rightMargin = dp(12) }
            addView(TextView(this@MainActivity).apply {
                text = "KD"; textSize = 15f; typeface = bold(); setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                layoutParams = FrameLayout.LayoutParams(-1, -1)
            })
        })
        bar.addView(TextView(this).apply {
            text = "KD Daily"; textSize = 20f; typeface = bold()
            setTextColor(Theme.text(this@MainActivity))
        }, LinearLayout.LayoutParams(0, -2, 1f))
        bar.addView(iconButton("settings", "Settings") {
            startActivity(Intent(this, SettingsActivity::class.java))
        })
        root.addView(bar)

        val scroll = ScrollView(this).apply { isFillViewport = true }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(32))
        }
        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)

        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val greeting = when (hour) {
            in 5..11 -> "Good morning"
            in 12..16 -> "Good afternoon"
            in 17..21 -> "Good evening"
            else -> "Hello"
        }
        body.addView(TextView(this).apply {
            text = greeting; textSize = 28f; typeface = bold()
            setTextColor(Theme.text(this@MainActivity))
            setPadding(0, dp(8), 0, 0)
        })
        body.addView(TextView(this).apply {
            text = SimpleDateFormat("EEEE, d MMMM", Locale.ENGLISH).format(Date()) +
                "  ·  15 everyday tools, all offline"
            textSize = 14f; setTextColor(Theme.sub(this@MainActivity))
            setPadding(0, dp(4), 0, dp(16))
        })

        // Search field with leading icon.
        val searchWrap = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }
        }
        val search = EditText(this).apply {
            hint = "Search tools"
            textSize = 16f
            setTextColor(Theme.text(this@MainActivity))
            setHintTextColor(Theme.sub(this@MainActivity))
            background = rounded(Theme.surfaceVariant(this@MainActivity), dp(28).toFloat())
            setPadding(dp(52), dp(14), dp(20), dp(14))
            minHeight = dp(56)
            isSingleLine = true
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) {
                    query = s?.toString()?.trim()?.lowercase().orEmpty()
                    renderTools()
                }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        }
        searchWrap.addView(search, FrameLayout.LayoutParams(-1, -2))
        searchWrap.addView(IconView(this, "search", Theme.sub(this)).apply {
            layoutParams = FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER_VERTICAL).apply {
                leftMargin = dp(18)
            }
        })
        body.addView(searchWrap)

        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(content)
        renderTools()

        body.addView(TextView(this).apply {
            text = "Your data stays on this phone. No account, no ads.\n" +
                "Tip: long-press a tool to pin it to Favourites."
            textSize = 13f; setTextColor(Theme.sub(this@MainActivity))
            gravity = Gravity.CENTER; setLineSpacing(0f, 1.3f)
            setPadding(dp(16), dp(24), dp(16), 0)
        })
    }

    private fun renderTools() {
        if (!::content.isInitialized) return
        content.removeAllViews()
        val prefs = getSharedPreferences("kd", MODE_PRIVATE)
        val favourites = prefs.getStringSet("favourites", emptySet()) ?: emptySet()
        val visible = tools.filter {
            query.isEmpty() || it.name.lowercase().contains(query) ||
                it.desc.lowercase().contains(query) || it.category.lowercase().contains(query)
        }
        if (visible.isEmpty()) {
            content.addView(emptyState("search", "No tools found",
                "Try a different search, like \"notes\" or \"timer\"."))
            return
        }
        if (query.isEmpty()) {
            val favTools = visible.filter { it.name in favourites }
            if (favTools.isNotEmpty()) {
                content.addView(sectionTitle("Favourites"))
                content.addView(toolGrid(favTools, favourites))
            }
            listOf("Productivity", "Money", "Security", "Tools", "Recording").forEach { cat ->
                val inCat = visible.filter { it.category == cat }
                if (inCat.isNotEmpty()) {
                    content.addView(sectionTitle(cat))
                    content.addView(toolGrid(inCat, favourites))
                }
            }
        } else {
            content.addView(sectionTitle("Results"))
            content.addView(toolGrid(visible, favourites))
        }
    }

    private fun toolGrid(items: List<Tool>, favourites: Set<String>): GridLayout {
        val grid = GridLayout(this).apply { columnCount = 2 }
        val screenW = resources.displayMetrics.widthPixels
        val cellW = (screenW - dp(32) - dp(12)) / 2
        items.forEach { tool ->
            val isFav = tool.name in favourites
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(Theme.card(this@MainActivity), dp(16).toFloat(),
                    Theme.outline(this@MainActivity), dp(1))
                elevation = dp(1).toFloat()
                setPadding(dp(16), dp(16), dp(16), dp(14))
                layoutParams = GridLayout.LayoutParams().apply {
                    width = cellW; height = dp(128)
                    setMargins(0, 0, dp(12), dp(12))
                }
                isClickable = true; isFocusable = true
                setOnClickListener { startActivity(Intent(this@MainActivity, tool.cls)) }
                setOnLongClickListener {
                    val favs = (getSharedPreferences("kd", MODE_PRIVATE)
                        .getStringSet("favourites", emptySet()) ?: emptySet()).toMutableSet()
                    if (tool.name in favs) {
                        favs.remove(tool.name); toast("${tool.name} removed from Favourites")
                    } else {
                        favs.add(tool.name); toast("${tool.name} pinned to Favourites")
                    }
                    getSharedPreferences("kd", MODE_PRIVATE).edit()
                        .putStringSet("favourites", favs).apply()
                    renderTools()
                    true
                }
            }
            val iconRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            }
            iconRow.addView(FrameLayout(this).apply {
                background = rounded(Theme.primaryContainer(this@MainActivity), dp(14).toFloat())
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
                addView(IconView(this@MainActivity, tool.icon,
                    Theme.onPrimaryContainer(this@MainActivity)).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER)
                })
            })
            if (isFav) {
                iconRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
                iconRow.addView(IconView(this, "star", Theme.amber).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
                })
            }
            cell.addView(iconRow)
            cell.addView(TextView(this).apply {
                text = tool.name; textSize = 15f; typeface = bold()
                setTextColor(Theme.text(this@MainActivity))
                maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, dp(12), 0, 0)
            })
            cell.addView(TextView(this).apply {
                text = tool.desc; textSize = 12.5f
                setTextColor(Theme.sub(this@MainActivity))
                maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, dp(2), 0, 0)
            })
            grid.addView(cell)
        }
        return grid
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 66) {
            if (resultCode == RESULT_OK) unlockedThisSession = true else finish()
        }
    }

    private fun setupShortcuts() {
        try {
            val sm = getSystemService(android.content.pm.ShortcutManager::class.java) ?: return
            fun shortcut(id: String, label: String, cls: Class<*>) =
                android.content.pm.ShortcutInfo.Builder(this, id)
                    .setShortLabel(label)
                    .setLongLabel(label)
                    .setIntent(Intent(this, cls).apply { action = Intent.ACTION_VIEW })
                    .build()
            sm.dynamicShortcuts = listOf(
                shortcut("notes", "Notes", NotesActivity::class.java),
                shortcut("todo", "To-do", TodoActivity::class.java),
                shortcut("expense", "Expense", ExpenseActivity::class.java),
                shortcut("vault", "Password Wallet", VaultActivity::class.java)
            )
        } catch (e: Exception) { /* shortcuts are optional */ }
    }
}
