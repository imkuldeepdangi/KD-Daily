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
    val category: String, val cls: Class<*>,
    /** Hindi/English search aliases, e.g. "kharcha" finds Expense Tracker. */
    val aliases: String = ""
)

class MainActivity : Activity() {
    companion object { var unlockedThisSession = false }

    private lateinit var content: LinearLayout
    private var query = ""
    private var built = false

    private val tools = listOf(
        Tool("notes", "Notes", "Write or speak a note", "Productivity", NotesActivity::class.java,
            "note notes likhna likho diary memo"),
        Tool("todo", "Tasks & Habits", "To-dos, reminders, streaks", "Productivity", TodoActivity::class.java,
            "task tasks todo kaam aadat habit habits reminder streak"),
        Tool("expense", "Expense Tracker", "Income and spending", "Money", ExpenseActivity::class.java,
            "kharcha expense paisa money income kharch hisaab hisab"),
        Tool("calc", "EMI / GST Calculator", "Loans, tax, discounts", "Money", CalcActivity::class.java,
            "emi gst calculator loan tax discount percent hisaab"),
        Tool("bill", "Bill / Birthday", "Never miss a date", "Money", BillActivity::class.java,
            "bill birthday janamdin reminder recharge due date"),
        Tool("vault", "Password Wallet", "Auto-save and auto-fill", "Security", VaultActivity::class.java,
            "password wallet pass autofill login"),
        Tool("secure", "Secure Notes", "Locked private notes", "Security", SecureNotesActivity::class.java,
            "secure private locked note notes password"),
        Tool("timer", "Timer / Stopwatch", "Countdown and laps", "Tools", TimerActivity::class.java,
            "timer stopwatch alarm countdown ghadi"),
        Tool("level", "Level", "Check if it's straight", "Tools", LevelActivity::class.java,
            "level bubble straight surface"),
        Tool("ruler", "Ruler", "Measure on screen", "Tools", RulerActivity::class.java,
            "ruler scale measure naap cm inch"),
        Tool("speed", "Speedometer", "GPS speed in km/h", "Tools", SpeedActivity::class.java,
            "speed speedometer gps km/h raftaar"),
        Tool("recorder", "Voice Recording", "Record and play audio", "Recording", RecorderActivity::class.java,
            "recording record voice awaaz audio mic"),
        Tool("screen", "Screen Recording", "Record your screen", "Recording", ScreenRecordActivity::class.java,
            "recording record screen video")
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

    override fun onResume() {
        super.onResume()
        // Refresh summary / recent / theme after returning from a tool or Settings.
        if (built) buildHome()
        try { WidgetUpdater.updateAll(this) } catch (e: Exception) { }
    }

    /** Open a tool, remember it in Recent, and apply the standard transition. */
    private fun openTool(tool: Tool, quickAdd: String? = null) {
        val prefs = getSharedPreferences("kd", MODE_PRIVATE)
        val recent = (prefs.getString("recent_tools", "") ?: "")
            .split(",").filter { it.isNotBlank() && it != tool.name }
        prefs.edit().putString("recent_tools",
            (listOf(tool.name) + recent).take(8).joinToString(",")).apply()
        val intent = Intent(this, tool.cls)
        if (quickAdd != null) intent.putExtra("quick_add", quickAdd)
        startWithTransition(intent)
    }

    private fun toolByName(name: String): Tool? = tools.firstOrNull { it.name == name }

    private fun buildHome() {
        applySystemBars()
        val prefs = getSharedPreferences("kd", MODE_PRIVATE)
        val showFab = prefs.getBoolean("home_fab", true)

        val frame = FrameLayout(this).apply { setBackgroundColor(Theme.bg(this@MainActivity)) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Theme.bg(this@MainActivity))
        }
        frame.addView(root, FrameLayout.LayoutParams(-1, -1))

        // Top app bar: logo mark, name, settings.
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(8), dp(4))
        }
        bar.addView(FrameLayout(this).apply {
            background = rounded(Theme.primary(this@MainActivity), dp(12).toFloat())
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { rightMargin = dp(12) }
            addView(TextView(this@MainActivity).apply {
                text = "KD"; textSize = 15f; typeface = bold()
                setTextColor(Theme.onPrimary(this@MainActivity))
                gravity = Gravity.CENTER
                layoutParams = FrameLayout.LayoutParams(-1, -1)
            })
        })
        bar.addView(TextView(this).apply {
            text = "KD Daily"; textSize = 20f; typeface = bold()
            setTextColor(Theme.text(this@MainActivity))
        }, LinearLayout.LayoutParams(0, -2, 1f))
        bar.addView(iconButton("settings", "Settings") {
            startWithTransition(Intent(this, SettingsActivity::class.java))
        })
        root.addView(bar)

        val scroll = ScrollView(this).apply { isFillViewport = true }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), if (showFab) dp(104) else dp(32))
        }
        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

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
            text = SimpleDateFormat("EEEE, d MMMM", Locale.ENGLISH).format(Date())
            textSize = 14f; setTextColor(Theme.sub(this@MainActivity))
            setPadding(0, dp(4), 0, dp(16))
        })

        // Search field with leading icon (pill).
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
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
            contentDescription = "Search tools"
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
        body.addView(content)
        if (query.isNotEmpty()) search.setText(query)
        renderTools()
        body.animateIn()

        if (showFab) frame.addView(quickAddFab())
        setContentView(frame)
        built = true
    }

    // ---- Today summary card ----
    private fun todaySummaryCard(): LinearLayout {
        val s = TodaySummary.compute(this)
        val card = tonalCard()
        val onContainer = Theme.onPrimaryContainer(this)
        card.addView(label("Today", 13f, bold = true, color = onContainer))

        fun stat(icon: String, category: String, value: String, caption: String,
                 toolName: String): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(10), dp(8), dp(6))
            minimumHeight = dp(64)
            isClickable = true; isFocusable = true
            contentDescription = "$caption: $value"
            background = rounded(Color.TRANSPARENT, dp(12).toFloat())
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            addView(FrameLayout(this@MainActivity).apply {
                background = rounded(Theme.categoryContainer(this@MainActivity, category),
                    dp(10).toFloat())
                layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
                    .apply { bottomMargin = dp(6) }
                addView(IconView(this@MainActivity, icon,
                    Theme.onCategoryContainer(this@MainActivity, category)).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(19), dp(19), Gravity.CENTER)
                })
            })
            addView(TextView(this@MainActivity).apply {
                text = value; textSize = 16f; typeface = bold(); setTextColor(onContainer)
                maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            })
            addView(TextView(this@MainActivity).apply {
                text = caption; textSize = 12f; setTextColor(onContainer)
                maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
            })
            setOnClickListener { v ->
                v.hapticTap()
                toolByName(toolName)?.let { openTool(it) }
            }
        }

        val taskValue = when {
            s.dueToday > 0 && s.overdue > 0 -> "${s.dueToday} due · ${s.overdue} overdue"
            s.dueToday > 0 -> "${s.dueToday} due today"
            s.overdue > 0 -> "${s.overdue} overdue"
            s.openTasks > 0 -> "${s.openTasks} open"
            else -> "All clear"
        }
        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row1.addView(stat("todo", "Productivity", taskValue, "Tasks", "Tasks & Habits"))
        row1.addView(stat("habit", "Productivity",
            if (s.habitsTotal == 0) "No habits" else "${s.habitsDone}/${s.habitsTotal} done",
            "Habits today", "Tasks & Habits"))
        card.addView(row1)

        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row2.addView(stat("bill", "Money",
            s.nextName ?: "Nothing due",
            if (s.nextName == null) "Next reminder"
            else "Next · ${TodaySummary.whenLabel(s.nextAt)}",
            if (s.nextIsBill) "Bill / Birthday" else "Tasks & Habits"))
        row2.addView(stat("expense", "Money", fmtMoney(s.spentToday),
            "Spent today", "Expense Tracker"))
        card.addView(row2)
        return card
    }

    // ---- Quick-add FAB with labeled menu ----
    private fun quickAddFab(): FrameLayout {
        val overlay = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(-1, -1)
            isClickable = false; isFocusable = false
        }
        val scrim = View(this).apply {
            setBackgroundColor(Color.argb(90, 0, 0, 0))
            visibility = View.GONE
            isClickable = true
            contentDescription = "Close quick add menu"
        }
        val menu = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END)
                .apply { rightMargin = dp(20); bottomMargin = dp(96) }
        }
        val fab = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(Theme.primary(this@MainActivity), dp(28).toFloat())
            elevation = dp(4).toFloat()
            setPadding(dp(20), dp(14), dp(22), dp(14))
            minimumHeight = dp(56)
            isClickable = true; isFocusable = true
            contentDescription = "Quick add"
            layoutParams = FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END)
                .apply { rightMargin = dp(20); bottomMargin = dp(24) }
            addView(IconView(this@MainActivity, "plus", Theme.onPrimary(this@MainActivity)).apply {
                layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
                    .apply { rightMargin = dp(8) }
            })
            addView(TextView(this@MainActivity).apply {
                text = "Add"; textSize = 16f; typeface = bold()
                setTextColor(Theme.onPrimary(this@MainActivity))
            })
        }
        fun closeMenu() { menu.visibility = View.GONE; scrim.visibility = View.GONE }
        fun menuItem(icon: String, text: String, toolName: String, quickAdd: String) {
            menu.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = rounded(Theme.card(this@MainActivity), dp(24).toFloat(),
                    Theme.outline(this@MainActivity), dp(1))
                elevation = dp(3).toFloat()
                setPadding(dp(16), dp(12), dp(18), dp(12))
                minimumHeight = dp(52)
                isClickable = true; isFocusable = true
                contentDescription = text
                layoutParams = LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(10) }
                addView(IconView(this@MainActivity, icon, Theme.primary(this@MainActivity)).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(20), dp(20))
                        .apply { rightMargin = dp(10) }
                })
                addView(TextView(this@MainActivity).apply {
                    this.text = text; textSize = 15f; typeface = medium()
                    setTextColor(Theme.text(this@MainActivity))
                })
                setOnClickListener { v ->
                    v.hapticTap(); closeMenu()
                    toolByName(toolName)?.let { openTool(it, quickAdd) }
                }
            })
        }
        menuItem("notes", "Note", "Notes", "note")
        menuItem("todo", "Task", "Tasks & Habits", "task")
        menuItem("expense", "Expense", "Expense Tracker", "expense")
        menuItem("habit", "Habit", "Tasks & Habits", "habit")

        fab.setOnClickListener { v ->
            v.hapticTap()
            if (menu.visibility == View.VISIBLE) closeMenu()
            else {
                scrim.visibility = View.VISIBLE
                menu.visibility = View.VISIBLE
                menu.animateIn()
            }
        }
        scrim.setOnClickListener { closeMenu() }
        overlay.addView(scrim, FrameLayout.LayoutParams(-1, -1))
        overlay.addView(menu)
        overlay.addView(fab)
        return overlay
    }

    private fun renderTools() {
        if (!::content.isInitialized) return
        content.removeAllViews()
        val prefs = getSharedPreferences("kd", MODE_PRIVATE)
        // Migrate favourites saved under the old merged-tool names.
        val favourites = (prefs.getStringSet("favourites", emptySet()) ?: emptySet()).map {
            when (it) {
                "Voice Notes" -> "Notes"
                "To-do + Reminder", "Habit Tracker" -> "Tasks & Habits"
                else -> it
            }
        }.toSet()
        val visible = tools.filter { tool ->
            query.isEmpty() || query.split(" ").filter { it.isNotBlank() }.all { word ->
                tool.name.lowercase().contains(word) || tool.desc.lowercase().contains(word) ||
                    tool.category.lowercase().contains(word) || tool.aliases.contains(word)
            }
        }
        if (visible.isEmpty()) {
            content.addView(emptyState("search", "No tools found", ""))
            return
        }
        if (query.isEmpty()) {
            if (prefs.getBoolean("home_summary", true)) {
                content.addView(todaySummaryCard())
            }
            val favTools = visible.filter { it.name in favourites }
            if (favTools.isNotEmpty()) {
                content.addView(sectionTitle("Favourites"))
                content.addView(toolGrid(favTools, favourites))
            }
            val recent = (prefs.getString("recent_tools", "") ?: "")
                .split(",").filter { it.isNotBlank() }
                .mapNotNull { toolByName(it) }.take(4)
            if (recent.isNotEmpty()) {
                content.addView(sectionTitle("Recent"))
                content.addView(toolGrid(recent, favourites))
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
                elevation = if (Theme.amoled(this@MainActivity)) 0f else dp(1).toFloat()
                setPadding(dp(16), dp(16), dp(16), dp(14))
                layoutParams = GridLayout.LayoutParams().apply {
                    width = cellW; height = dp(128)
                    setMargins(0, 0, dp(12), dp(12))
                }
                isClickable = true; isFocusable = true
                contentDescription = "${tool.name}. ${tool.desc}"
                setOnClickListener { v -> v.hapticTap(); openTool(tool) }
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
                    hapticConfirm()
                    renderTools()
                    true
                }
            }
            val iconRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            }
            iconRow.addView(FrameLayout(this).apply {
                background = rounded(Theme.categoryContainer(this@MainActivity, tool.category),
                    dp(14).toFloat())
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
                addView(IconView(this@MainActivity, tool.icon,
                    Theme.onCategoryContainer(this@MainActivity, tool.category)).apply {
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
                shortcut("todo", "Tasks", TodoActivity::class.java),
                shortcut("expense", "Expense", ExpenseActivity::class.java),
                shortcut("vault", "Password Wallet", VaultActivity::class.java)
            )
        } catch (e: Exception) { /* shortcuts are optional */ }
    }
}
