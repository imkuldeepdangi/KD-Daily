package com.kuldeep.kddaily

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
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
    private var namePromptShown = false
    /** Bottom-nav tab: "home" (summary + tools) or "tools" (all tools only). */
    private var tab = "home"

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
        Theme.migrateDesign(this)
        tab = intent?.getStringExtra("tab") ?: "home"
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
        maybeAskName()
    }

    /**
     * One-time first-open question: ask the user's own name for the Home
     * greeting (skippable; changeable later in Settings). Waits for the
     * app-lock unlock so the dialog never appears over the lock screen.
     */
    private fun maybeAskName() {
        if (namePromptShown || !UserProfile.shouldAskName(this)) return
        val prefs = getSharedPreferences("kd", MODE_PRIVATE)
        if (prefs.getBoolean("app_lock", false) && !unlockedThisSession) return
        namePromptShown = true
        askNameDialog(firstTime = true) { buildHome() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        tab = intent.getStringExtra("tab") ?: "home"
        query = ""
        if (built) buildHome()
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

        val scroll = ScrollView(this).apply { isFillViewport = true }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(18), dp(16), if (showFab) dp(104) else dp(28))
        }
        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(bottomNavPill(tab))

        // Header (Clean Light): small greeting, big name, date; settings circle.
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val greeting = when (hour) {
            in 5..11 -> "Good morning"
            in 12..16 -> "Good afternoon"
            in 17..21 -> "Good evening"
            else -> "Hello"
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        // The user's own name (asked once on first open, editable in
        // Settings). No name set: the greeting stands alone, big.
        val userName = UserProfile.name(this)
        if (userName.isNotEmpty()) {
            titles.addView(TextView(this).apply {
                text = greeting; textSize = 15f
                setTextColor(Theme.sub(this@MainActivity))
                includeFontPadding = false
            })
        }
        titles.addView(TextView(this).apply {
            text = userName.ifEmpty { greeting }
            textSize = 32f; typeface = bold()
            setTextColor(Theme.text(this@MainActivity))
            includeFontPadding = false
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            if (userName.isNotEmpty()) setPadding(0, dp(2), 0, 0)
        })
        titles.addView(TextView(this).apply {
            text = SimpleDateFormat("EEEE, d MMMM", Locale.ENGLISH).format(Date())
            textSize = 13.5f; setTextColor(Theme.sub(this@MainActivity))
            setPadding(0, dp(4), 0, 0)
        })
        header.addView(titles, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(iconButton("settings", "Settings") {
            startWithTransition(Intent(this, SettingsActivity::class.java))
        }, LinearLayout.LayoutParams(dp(46), dp(46)))
        body.addView(header)

        // Search field: white pill with hairline border (Clean Light).
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val searchWrap = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(18); bottomMargin = dp(16)
            }
        }
        val search = EditText(this).apply {
            hint = "Search tools..."
            textSize = 16f
            setTextColor(Theme.text(this@MainActivity))
            setHintTextColor(Theme.sub(this@MainActivity))
            background = rounded(Theme.card(this@MainActivity), dp(999).toFloat(),
                Theme.outline(this@MainActivity), dp(1))
            setPadding(dp(52), dp(15), dp(20), dp(15))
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
                leftMargin = dp(20)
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

    // ---- Today summary card: solid blue, white text (Clean Light) ----
    private fun todaySummaryCard(): LinearLayout {
        val s = TodaySummary.compute(this)
        val blue = if (Theme.night(this)) Color.parseColor("#1D4ED8")
            else Color.parseColor("#2563EB")
        val blueDeep = if (Theme.night(this)) Color.parseColor("#1E40AF")
            else Color.parseColor("#1D4ED8")
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR, intArrayOf(blue, blueDeep)
            ).apply { cornerRadius = dp(24).toFloat() }
            setPadding(dp(20), dp(18), dp(20), dp(18))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }
        }
        card.addView(TextView(this).apply {
            text = "TODAY"; textSize = 12f; typeface = bold()
            letterSpacing = 0.12f
            setTextColor(Color.argb(200, 255, 255, 255))
        })
        val taskHeadline = when {
            s.dueToday > 0 -> "${s.dueToday} ${if (s.dueToday == 1) "task" else "tasks"}"
            s.overdue > 0 -> "${s.overdue} overdue"
            s.openTasks > 0 -> "${s.openTasks} open tasks"
            else -> "All clear"
        }
        card.addView(TextView(this).apply {
            text = "$taskHeadline  •  ${fmtMoney(s.spentToday)} spent"
            textSize = 21f; typeface = bold(); setTextColor(Color.WHITE)
            setPadding(0, dp(6), 0, 0)
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        })
        val habitLine = if (s.habitsTotal == 0) "No habits yet"
            else "${s.habitsDone} of ${s.habitsTotal} habits done"
        val nextLine = if (s.nextName == null) "nothing due next"
            else "next: ${s.nextName} · ${TodaySummary.whenLabel(s.nextAt)}"
        card.addView(TextView(this).apply {
            text = "$habitLine  •  $nextLine"
            textSize = 13.5f; setTextColor(Color.argb(220, 255, 255, 255))
            setPadding(0, dp(4), 0, dp(14))
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        })

        fun stat(icon: String, value: String, caption: String,
                 toolName: String): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            minimumHeight = dp(52)
            isClickable = true; isFocusable = true
            contentDescription = "$caption: $value"
            background = rounded(Color.argb(38, 255, 255, 255), dp(16).toFloat())
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            addView(IconView(this@MainActivity, icon, Color.WHITE).apply {
                layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply { rightMargin = dp(8) }
            })
            val texts = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
            }
            texts.addView(TextView(this@MainActivity).apply {
                text = value; textSize = 14.5f; typeface = bold(); setTextColor(Color.WHITE)
                maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                includeFontPadding = false
            })
            texts.addView(TextView(this@MainActivity).apply {
                text = caption; textSize = 11.5f
                setTextColor(Color.argb(210, 255, 255, 255))
                maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                includeFontPadding = false
            })
            addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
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
        row1.addView(stat("todo", taskValue, "Tasks", "Tasks & Habits").apply {
            (layoutParams as LinearLayout.LayoutParams).rightMargin = dp(10)
        })
        row1.addView(stat("habit",
            if (s.habitsTotal == 0) "No habits" else "${s.habitsDone}/${s.habitsTotal} done",
            "Habits today", "Tasks & Habits"))
        card.addView(row1)

        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        row2.addView(stat("bill",
            s.nextName ?: "Nothing due",
            if (s.nextName == null) "Next reminder"
            else "Next · ${TodaySummary.whenLabel(s.nextAt)}",
            if (s.nextIsBill) "Bill / Birthday" else "Tasks & Habits").apply {
            (layoutParams as LinearLayout.LayoutParams).rightMargin = dp(10)
        })
        row2.addView(stat("expense", fmtMoney(s.spentToday),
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
                .apply { rightMargin = dp(20); bottomMargin = dp(168) }
        }
        val fab = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(Theme.primary(this@MainActivity), dp(999).toFloat())
            elevation = dp(4).toFloat()
            setPadding(dp(20), dp(14), dp(22), dp(14))
            minimumHeight = dp(56)
            isClickable = true; isFocusable = true
            contentDescription = "Quick add"
            layoutParams = FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END)
                .apply { rightMargin = dp(20); bottomMargin = dp(96) }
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
        if (query.isEmpty() && tab == "tools") {
            content.addView(sectionTitle("All tools").apply { setPadding(dp(2), dp(2), 0, dp(10)) })
            listOf("Productivity", "Money", "Security", "Tools", "Recording").forEach { cat ->
                val inCat = visible.filter { it.category == cat }
                if (inCat.isNotEmpty()) {
                    content.addView(sectionTitle(cat))
                    content.addView(toolGrid(inCat, favourites))
                }
            }
        } else if (query.isEmpty()) {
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
                .mapNotNull { toolByName(it) }.take(6)
            if (recent.isNotEmpty()) {
                content.addView(sectionTitle("Recent"))
                content.addView(toolGrid(recent, favourites))
            }
            content.addView(sectionTitle("All tools"))
            listOf("Productivity", "Money", "Security", "Tools", "Recording").forEach { cat ->
                val inCat = visible.filter { it.category == cat }
                if (inCat.isNotEmpty()) {
                    content.addView(sectionTitle(cat).apply {
                        textSize = 14f; setTextColor(Theme.sub(this@MainActivity))
                        setPadding(dp(2), dp(14), 0, dp(8))
                    })
                    content.addView(toolGrid(inCat, favourites))
                }
            }
        } else {
            content.addView(sectionTitle("Results").apply { setPadding(dp(2), dp(2), 0, dp(10)) })
            content.addView(toolGrid(visible, favourites))
        }
    }

    /** Pastel seed colour per tool icon (Clean Light tile circles). */
    private fun toolSeed(icon: String): Int = Color.parseColor(when (icon) {
        "notes" -> "#2563EB"
        "todo" -> "#16A34A"
        "expense" -> "#D97706"
        "calc" -> "#0891B2"
        "bill" -> "#DB2777"
        "vault" -> "#7C3AED"
        "secure" -> "#4F46E5"
        "timer" -> "#DC2626"
        "level" -> "#0D9488"
        "ruler" -> "#EA580C"
        "speed" -> "#0284C7"
        "recorder" -> "#E11D48"
        "screen" -> "#9333EA"
        else -> "#2563EB"
    })

    private fun toolGrid(items: List<Tool>, favourites: Set<String>): GridLayout {
        val grid = GridLayout(this).apply { columnCount = 3 }
        val screenW = resources.displayMetrics.widthPixels
        val cellW = (screenW - dp(32) - dp(20)) / 3
        items.forEachIndexed { index, tool ->
            val isFav = tool.name in favourites
            val seed = toolSeed(tool.icon)
            val cell = FrameLayout(this).apply {
                background = rounded(Theme.card(this@MainActivity), dp(20).toFloat(),
                    Theme.outline(this@MainActivity), dp(1))
                minimumHeight = dp(122)
                layoutParams = GridLayout.LayoutParams().apply {
                    width = cellW; height = GridLayout.LayoutParams.WRAP_CONTENT
                    setMargins(0, 0, if (index % 3 == 2) 0 else dp(10), dp(10))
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
            val inner = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(8), dp(15), dp(8), dp(10))
                layoutParams = FrameLayout.LayoutParams(-1, -1)
            }
            inner.addView(FrameLayout(this).apply {
                background = rounded(
                    if (Theme.categoryColours(this@MainActivity))
                        Theme.tone(seed, if (Theme.night(this@MainActivity)) 0.24f else 0.93f, 0.85f)
                    else Theme.primaryContainer(this@MainActivity),
                    dp(999).toFloat())
                layoutParams = LinearLayout.LayoutParams(dp(52), dp(52))
                addView(IconView(this@MainActivity, tool.icon,
                    if (Theme.categoryColours(this@MainActivity))
                        Theme.tone(seed, if (Theme.night(this@MainActivity)) 0.82f else 0.42f, 0.9f)
                    else Theme.primary(this@MainActivity)).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER)
                })
            })
            inner.addView(TextView(this).apply {
                text = tool.name; textSize = 13.5f; typeface = bold()
                setTextColor(Theme.text(this@MainActivity))
                gravity = Gravity.CENTER
                maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, dp(10), 0, 0)
                setLineSpacing(0f, 1.15f)
            })
            cell.addView(inner)
            if (isFav) {
                cell.addView(IconView(this, "star", Theme.amber).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(16), dp(16),
                        Gravity.TOP or Gravity.END).apply {
                        topMargin = dp(8); rightMargin = dp(8)
                    }
                })
            }
            grid.addView(cell)
        }
        return grid
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 66) {
            if (resultCode == RESULT_OK) {
                unlockedThisSession = true
                maybeAskName()
            } else finish()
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
