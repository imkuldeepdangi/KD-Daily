package com.kuldeep.kddaily

import android.Manifest
import android.app.Activity
import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.autofill.AutofillManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Settings: sections with search, icon + title + current value on every row,
 * live appearance preview, and a dismissible setup checklist.
 * Everything applies instantly — there is no Save button.
 */
class SettingsActivity : Activity() {
    private lateinit var content: LinearLayout
    private var query = ""

    // Update-check state survives rebuilds (onResume / search typing).
    private var updateStatusText: String? = null
    private var updateDownloadUrl: String? = null
    private var updateTag: String? = null

    companion object { const val VERSION_NAME = "2.2.0" }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val body = screen("Settings")
        // Search stays put while the content below rebuilds.
        val searchWrap = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) }
        }
        val search = EditText(this).apply {
            hint = "Search settings"
            textSize = 16f
            setTextColor(Theme.text(this@SettingsActivity))
            setHintTextColor(Theme.sub(this@SettingsActivity))
            background = rounded(Theme.card(this@SettingsActivity), dp(999).toFloat(),
                Theme.outline(this@SettingsActivity), dp(1))
            setPadding(dp(52), dp(14), dp(20), dp(14))
            minHeight = dp(56)
            isSingleLine = true
            contentDescription = "Search settings"
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) {
                    query = s?.toString()?.trim()?.lowercase().orEmpty()
                    show()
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
        show()
    }

    override fun onResume() { super.onResume(); if (::content.isInitialized) show() }

    // ---- Row builders -------------------------------------------------------

    private fun iconChip(icon: String, category: String): FrameLayout = FrameLayout(this).apply {
        background = rounded(Theme.categoryContainer(this@SettingsActivity, category), dp(999).toFloat())
        layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply { rightMargin = dp(14) }
        addView(IconView(this@SettingsActivity, icon,
            Theme.onCategoryContainer(this@SettingsActivity, category)).apply {
            layoutParams = FrameLayout.LayoutParams(dp(21), dp(21), Gravity.CENTER)
        })
    }

    private fun rowTexts(title: String, value: String): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            addView(label(title, 15f, bold = true).apply { setPadding(0, 0, 0, 0) })
            if (value.isNotEmpty()) addView(label(value, 13f, color = Theme.sub(this@SettingsActivity))
                .apply { setPadding(0, dp(1), 0, 0) })
        }

    /** Tappable row: icon, title, current value, chevron. */
    private fun navRow(icon: String, category: String, title: String, value: String,
                       action: (() -> Unit)? = null): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
            minimumHeight = dp(56)
            contentDescription = if (value.isEmpty()) title else "$title. $value"
            addView(iconChip(icon, category))
            addView(rowTexts(title, value))
            if (action != null) {
                isClickable = true; isFocusable = true
                addView(IconView(this@SettingsActivity, "chevron", Theme.sub(this@SettingsActivity)).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(20), dp(20))
                })
                setOnClickListener { v -> v.hapticTap(); action() }
            }
        }

    /** Row with a switch on the right. */
    private fun switchRow(icon: String, category: String, title: String, value: String,
                          checked: Boolean, onChange: (Boolean) -> Unit): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
            minimumHeight = dp(56)
            addView(iconChip(icon, category))
            addView(rowTexts(title, value))
            val switch = Switch(this@SettingsActivity).apply {
                isChecked = checked
                contentDescription = title
                minimumHeight = dp(48); minWidth = dp(52)
                thumbTintList = android.content.res.ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(Theme.onPrimary(this@SettingsActivity), Theme.sub(this@SettingsActivity)))
                trackTintList = android.content.res.ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(Theme.primary(this@SettingsActivity), Theme.outline(this@SettingsActivity)))
                setOnCheckedChangeListener { v, newValue -> v.hapticTap(); onChange(newValue) }
            }
            addView(switch)
            // Whole row is tappable, not just the switch itself.
            isClickable = true; isFocusable = true
            contentDescription = title
            setOnClickListener { v -> v.hapticTap(); switch.isChecked = !switch.isChecked }
        }

    private fun divider(): View = View(this).apply {
        setBackgroundColor(Theme.outline(this@SettingsActivity))
        layoutParams = LinearLayout.LayoutParams(-1, dp(1)).apply {
            leftMargin = dp(54); topMargin = dp(2); bottomMargin = dp(2)
        }
    }

    /** A section: title + card of items, filtered by the settings search. */
    private inner class Section(val title: String) {
        val items = mutableListOf<Pair<String, View>>() // search text -> view
        fun add(searchText: String, view: View) { items.add(searchText.lowercase() to view) }
    }

    private fun renderSection(section: Section) {
        val matching = section.items.filter { (searchText, _) ->
            query.isEmpty() || section.title.lowercase().contains(query) ||
                query.split(" ").filter { it.isNotBlank() }.all { searchText.contains(it) }
        }
        if (matching.isEmpty()) return
        content.addView(sectionTitle(section.title))
        val card = card()
        matching.forEachIndexed { i, (_, view) ->
            if (i > 0) card.addView(divider())
            card.addView(view)
        }
        content.addView(card)
    }

    // ---- Setup checklist ----------------------------------------------------

    private fun autofillSet(): Boolean {
        val am = getSystemService(AutofillManager::class.java)
        return am != null && am.hasEnabledAutofillServices()
    }

    private fun notificationsOn(): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED

    private fun setupChecklist(prefs: android.content.SharedPreferences) {
        if (prefs.getBoolean("setup_checklist_dismissed", false)) return
        data class Item(val title: String, val done: Boolean, val action: () -> Unit)
        val items = listOf(
            Item("Add your name", UserProfile.name(this).isNotEmpty()) {
                askNameDialog(firstTime = false) { show() }
            },
            Item("Turn on notifications", notificationsOn()) {
                if (Build.VERSION.SDK_INT >= 33) {
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
                }
            },
            Item("Set Password Wallet autofill", autofillSet()) { openAutofillSettings() },
            Item("Turn on app lock", prefs.getBoolean("app_lock", false)) {
                prefs.edit().putBoolean("app_lock", true).apply()
                MainActivity.unlockedThisSession = true
                toast("App lock on"); show()
            },
            Item("Take your first backup", prefs.getLong("last_backup_at", 0) > 0) {
                exportBackup()
            },
            Item("Pin favourite tools on Home",
                (prefs.getStringSet("favourites", emptySet()) ?: emptySet()).isNotEmpty()) {
                startWithTransition(Intent(this, MainActivity::class.java)
                    .putExtra("tab", "home")
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP))
            }
        )
        val doneCount = items.count { it.done }
        if (doneCount == items.size) return
        if (query.isNotEmpty() && !"setup checklist".contains(query)) return

        val card = tonalCard()
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(progressRing(doneCount.toFloat() / items.size,
            "$doneCount/${items.size}", sizeDp = 52,
            color = Theme.onPrimaryContainer(this)))
        val headerTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(14) }
            addView(label("Finish setting up", 16f, bold = true,
                color = Theme.onPrimaryContainer(this@SettingsActivity)))
            addView(label("$doneCount of ${items.size} done", 13f,
                color = Theme.onPrimaryContainer(this@SettingsActivity)))
        }
        header.addView(headerTexts)
        header.addView(iconButton("close", "Dismiss setup checklist") {
            prefs.edit().putBoolean("setup_checklist_dismissed", true).apply()
            show()
        })
        card.addView(header)
        items.forEach { item ->
            val rowLayout = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(6), 0, dp(6))
                minimumHeight = dp(48)
                isClickable = !item.done; isFocusable = !item.done
                contentDescription = item.title + if (item.done) ". Done" else ""
                addView(FrameLayout(this@SettingsActivity).apply {
                    background = rounded(
                        if (item.done) Theme.primary(this@SettingsActivity)
                        else Theme.card(this@SettingsActivity), dp(14).toFloat(),
                        Theme.outline(this@SettingsActivity), dp(1))
                    layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
                        .apply { rightMargin = dp(12) }
                    if (item.done) addView(IconView(this@SettingsActivity, "check",
                        Theme.onPrimary(this@SettingsActivity)).apply {
                        layoutParams = FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER)
                    })
                })
                addView(label(item.title, 15f,
                    color = if (item.done) Theme.sub(this@SettingsActivity)
                            else Theme.onPrimaryContainer(this@SettingsActivity)).apply {
                    layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                    if (item.done) paintFlags =
                        paintFlags or android.graphics.Paint.STRIKE_THRU_TEXT_FLAG
                })
                if (!item.done) {
                    addView(IconView(this@SettingsActivity, "chevron",
                        Theme.onPrimaryContainer(this@SettingsActivity)).apply {
                        layoutParams = LinearLayout.LayoutParams(dp(20), dp(20))
                    })
                    setOnClickListener { v -> v.hapticTap(); item.action() }
                }
            }
            card.addView(rowLayout)
        }
        content.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, 0)
            addView(card)
        })
    }

    private fun openAutofillSettings() {
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_SET_AUTOFILL_SERVICE).apply {
                data = Uri.parse("package:$packageName")
            })
        } catch (e: Exception) { startActivity(Intent(Settings.ACTION_SETTINGS)) }
    }

    private fun exportBackup() {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/json"
            putExtra(Intent.EXTRA_TITLE, "kd-daily-backup.json")
        }
        @Suppress("DEPRECATION") startActivityForResult(intent, 201)
    }

    private fun relativeTime(ts: Long): String {
        if (ts <= 0) return "Never"
        val diff = System.currentTimeMillis() - ts
        val mins = diff / 60000
        return when {
            mins < 1 -> "Just now"
            mins < 60 -> "$mins min ago"
            mins < 60 * 24 -> "${mins / 60} hours ago"
            mins < 60 * 24 * 30 -> "${mins / (60 * 24)} days ago"
            else -> fmtDay(ts)
        }
    }

    // ---- Live appearance preview ---------------------------------------------
    private fun appearancePreview(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(Theme.bg(this@SettingsActivity), dp(20).toFloat(),
            Theme.outline(this@SettingsActivity), dp(1))
        setPadding(dp(16), dp(14), dp(16), dp(16))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(8); bottomMargin = dp(8)
        }
        contentDescription = "Theme preview"
        addView(label("Preview", 12f, bold = true, color = Theme.sub(this@SettingsActivity)))
        addView(label("Good morning", 13f, color = Theme.sub(this@SettingsActivity))
            .apply { setPadding(0, dp(6), 0, 0) })
        addView(label(UserProfile.name(this@SettingsActivity).ifEmpty { "Your name" },
            24f, bold = true).apply { setPadding(0, 0, 0, dp(2)) })
        val previewCard = LinearLayout(this@SettingsActivity).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = rounded(Theme.card(this@SettingsActivity), dp(16).toFloat(),
                Theme.outline(this@SettingsActivity), dp(1))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(8); bottomMargin = dp(10)
            }
            addView(FrameLayout(this@SettingsActivity).apply {
                background = rounded(Theme.categoryContainer(this@SettingsActivity, "Money"),
                    dp(999).toFloat())
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply { rightMargin = dp(12) }
                addView(IconView(this@SettingsActivity, "expense",
                    Theme.onCategoryContainer(this@SettingsActivity, "Money")).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(21), dp(21), Gravity.CENTER)
                })
            })
            addView(LinearLayout(this@SettingsActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(label("Expense Tracker", 15f, bold = true))
                addView(label("Income and spending", 13f, color = Theme.sub(this@SettingsActivity)))
            })
        }
        addView(previewCard)
        addView(TextView(this@SettingsActivity).apply {
            text = "Add entry"; textSize = 15f; typeface = medium(); gravity = Gravity.CENTER
            setTextColor(Theme.onPrimary(this@SettingsActivity))
            background = rounded(Theme.primary(this@SettingsActivity), dp(999).toFloat())
            setPadding(dp(20), dp(12), dp(20), dp(12))
            layoutParams = LinearLayout.LayoutParams(-2, -2)
            isClickable = true; isFocusable = true
            contentDescription = "Add entry in Expense Tracker"
            setOnClickListener { v ->
                v.hapticTap()
                startWithTransition(Intent(this@SettingsActivity, ExpenseActivity::class.java))
            }
        })
    }

    private fun show() {
        content.removeAllViews()
        val prefs = getSharedPreferences("kd", Context.MODE_PRIVATE)
        fun edit() = prefs.edit()

        setupChecklist(prefs)

        // ================= Profile =================
        val profile = Section("Profile")
        val userName = UserProfile.name(this)
        profile.add("your name profile greeting home", navRow(
            "person", "Productivity", "Your name",
            if (userName.isEmpty()) "Not set · shown in the greeting on Home"
            else "$userName · shown in the greeting on Home") {
            askNameDialog(firstTime = false) { show() }
        })
        renderSection(profile)

        // ================= Appearance =================
        val appearance = Section("Appearance")
        appearance.add("preview theme colour color appearance", appearancePreview())

        val themeMode = Theme.themeMode(this)
        val themeBlock = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        themeBlock.addView(rowTexts("Theme", when (themeMode) {
            "light" -> "Light"; "dark" -> "Dark"; else -> "System"
        }).apply { setPadding(dp(54), dp(8), 0, 0); layoutParams = LinearLayout.LayoutParams(-1, -2) })
        val themeRow = flowRow().apply { setPadding(dp(54), dp(4), 0, 0) }
        listOf("system" to "System", "light" to "Light", "dark" to "Dark").forEach { (value, text) ->
            themeRow.addView(chip(text, themeMode == value) {
                Theme.setThemeMode(this, value); recreate()
            })
        }
        themeBlock.addView(themeRow)
        appearance.add("theme dark light system mode", themeBlock)

        appearance.add("amoled black dark theme", switchRow(
            "screen", "Tools", "AMOLED black",
            if (prefs.getBoolean("amoled", false)) "On · pure black in dark theme" else "Off",
            prefs.getBoolean("amoled", false)) { value ->
            edit().putBoolean("amoled", value).apply(); recreate()
        })

        val colourSource = Theme.colourSource(this)
        val sourceBlock = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        sourceBlock.addView(rowTexts("Colour source", when {
            colourSource == "wallpaper" && Build.VERSION.SDK_INT >= 31 -> "Wallpaper (Material You)"
            colourSource == "wallpaper" -> "Wallpaper needs Android 12+"
            else -> "Preset · ${Theme.presetName(this)}"
        }).apply { setPadding(dp(54), dp(8), 0, 0); layoutParams = LinearLayout.LayoutParams(-1, -2) })
        val sourceRow = flowRow().apply { setPadding(dp(54), dp(4), 0, 0) }
        sourceRow.addView(chip("Wallpaper", colourSource == "wallpaper") {
            if (Build.VERSION.SDK_INT >= 31) {
                edit().putString("colour_source", "wallpaper").apply(); recreate()
            } else toast("Wallpaper colours need Android 12 or newer")
        })
        sourceRow.addView(chip("Preset", colourSource != "wallpaper") {
            edit().putString("colour_source", "preset").apply(); recreate()
        })
        sourceBlock.addView(sourceRow)
        appearance.add("colour color source wallpaper material you dynamic preset", sourceBlock)

        val accentBlock = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        accentBlock.addView(rowTexts("Accent colour", Theme.presetName(this))
            .apply { setPadding(dp(54), dp(8), 0, 0); layoutParams = LinearLayout.LayoutParams(-1, -2) })
        val swatches = flowRow().apply { setPadding(dp(54), dp(6), 0, dp(4)) }
        Theme.presets.forEach { (id, name, seed) ->
            val selected = Theme.accentId(this) == id && colourSource != "wallpaper"
            swatches.addView(FrameLayout(this).apply {
                background = rounded(seed, dp(24).toFloat(),
                    if (selected) Theme.text(this@SettingsActivity) else Theme.outline(this@SettingsActivity),
                    if (selected) dp(3) else dp(1))
                layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply {
                    rightMargin = dp(10); bottomMargin = dp(8)
                }
                isClickable = true; isFocusable = true
                contentDescription = "$name accent" + if (selected) ", selected" else ""
                if (selected) addView(IconView(this@SettingsActivity, "check", Color.WHITE).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER)
                })
                setOnClickListener { v ->
                    v.hapticTap()
                    edit().putString("accent", id).putString("colour_source", "preset").apply()
                    recreate()
                }
            })
        }
        accentBlock.addView(swatches)
        appearance.add("accent colour color indigo teal blue green orange rose purple red", accentBlock)

        appearance.add("category colours colors icon chips", switchRow(
            "palette", "Productivity", "Category colours",
            if (Theme.categoryColours(this)) "On · each category has its own colour" else "Off",
            Theme.categoryColours(this)) { value ->
            edit().putBoolean("category_colours", value).apply(); show()
        })
        appearance.add("animations motion transitions reduced", switchRow(
            "play", "Recording", "Animations",
            if (prefs.getBoolean("animations", true)) "On" else "Reduced",
            prefs.getBoolean("animations", true)) { value ->
            edit().putBoolean("animations", value).apply(); show()
        })
        renderSection(appearance)

        // ================= Home & Navigation =================
        val home = Section("Home & Navigation")
        home.add("today summary home card tasks habits expense", switchRow(
            "home", "Productivity", "Today summary",
            if (prefs.getBoolean("home_summary", true)) "On · shown at the top of Home" else "Off",
            prefs.getBoolean("home_summary", true)) { value ->
            edit().putBoolean("home_summary", value).apply(); show()
        })
        home.add("quick add fab button home plus", switchRow(
            "plus", "Productivity", "Quick-add button",
            if (prefs.getBoolean("home_fab", true)) "On · Note, Task, Expense, Habit" else "Off",
            prefs.getBoolean("home_fab", true)) { value ->
            edit().putBoolean("home_fab", value).apply(); show()
        })
        val favCount = (prefs.getStringSet("favourites", emptySet()) ?: emptySet()).size
        home.add("favourites favorites pinned home tools", navRow(
            "star", "Tools", "Favourites",
            if (favCount == 0) "None yet · long-press a tool on Home to pin it"
            else "$favCount pinned · long-press a tool on Home to change"))
        val recent = (prefs.getString("recent_tools", "") ?: "")
            .split(",").filter { it.isNotBlank() }
        home.add("recent tools home history clear", navRow(
            "clock", "Tools", "Recent tools",
            if (recent.isEmpty()) "None yet" else recent.take(4).joinToString(", "),
            if (recent.isEmpty()) null else ({
                edit().remove("recent_tools").apply(); toast("Recent tools cleared"); show()
            })))
        renderSection(home)

        // ================= Notifications & Vibration =================
        val notif = Section("Notifications & Vibration")
        notif.add("notifications permission reminders", navRow(
            "bell", "Money", "Notifications",
            if (notificationsOn()) "On" else "Off · tap to turn on",
            if (notificationsOn()) null else ({
                if (Build.VERSION.SDK_INT >= 33) {
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
                }
            })))
        if (Build.VERSION.SDK_INT >= 31) {
            val alarm = getSystemService(AlarmManager::class.java)
            val exact = alarm.canScheduleExactAlarms()
            notif.add("exact alarms reminders permission time", navRow(
                "timer", "Tools", "Exact alarms",
                if (exact) "Allowed · reminders ring on time" else "Not allowed · tap to allow",
                if (exact) null else ({
                    try {
                        startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                            Uri.parse("package:$packageName")))
                    } catch (e: Exception) { startActivity(Intent(Settings.ACTION_SETTINGS)) }
                })))
        }
        notif.add("reminder vibration vibrate notifications", switchRow(
            "bell", "Money", "Reminder vibration",
            if (prefs.getBoolean("vibrate", true)) "On" else "Off",
            prefs.getBoolean("vibrate", true)) { value ->
            edit().putBoolean("vibrate", value).apply(); show()
        })
        val haptics = prefs.getString("haptics", "light") ?: "light"
        val hapticsBlock = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        hapticsBlock.addView(rowTexts("Touch haptics", when (haptics) {
            "off" -> "Off"; "normal" -> "Normal"; else -> "Light"
        }).apply { setPadding(dp(54), dp(8), 0, 0); layoutParams = LinearLayout.LayoutParams(-1, -2) })
        val hapticsRow = flowRow().apply { setPadding(dp(54), dp(4), 0, 0) }
        listOf("off" to "Off", "light" to "Light", "normal" to "Normal").forEach { (value, text) ->
            hapticsRow.addView(chip(text, haptics == value) {
                edit().putString("haptics", value).apply()
                if (value != "off") hapticConfirm()
                show()
            })
        }
        hapticsBlock.addView(hapticsRow)
        notif.add("haptics touch vibration feedback", hapticsBlock)
        renderSection(notif)

        // ================= Privacy & Lock =================
        val privacy = Section("Privacy & Lock")
        privacy.add("app lock fingerprint pin security", switchRow(
            "shield", "Security", "App lock",
            if (prefs.getBoolean("app_lock", false))
                "On · fingerprint or PIN when the app opens" else "Off",
            prefs.getBoolean("app_lock", false)) { value ->
            edit().putBoolean("app_lock", value).apply()
            if (value) MainActivity.unlockedThisSession = true
            toast(if (value) "App lock on" else "App lock off")
            show()
        })
        privacy.add("password autofill auto-fill wallet permission", navRow(
            "vault", "Security", "Password auto-fill",
            if (autofillSet()) "On · choose 'KD Daily Password Wallet' in system settings"
            else "Off · tap to set up") { openAutofillSettings() })
        privacy.add("microphone permission voice recording", navRow(
            "mic", "Recording", "Microphone",
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED) "Granted"
            else "Not granted · for voice input and recording",
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED) null
            else ({ requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2) })))
        privacy.add("location gps permission speedometer", navRow(
            "speed", "Tools", "Location (GPS)",
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED) "Granted"
            else "Not granted · for the Speedometer",
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED) null
            else ({ requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), 3) })))
        privacy.add("screen recording permission", navRow(
            "screen", "Recording", "Screen recording",
            "Your phone asks each time you start recording. That is an Android rule."))
        renderSection(privacy)

        // ================= Backup & Data =================
        val backup = Section("Backup & Data")
        backup.add("backup last export data file", navRow(
            "download", "Money", "Last backup",
            relativeTime(prefs.getLong("last_backup_at", 0))))
        backup.add("export backup save file data", navRow(
            "upload", "Money", "Export backup",
            "Notes, tasks, expenses, habits, bills. Passwords stay encrypted.") {
            exportBackup()
        })
        backup.add("import backup restore file data", navRow(
            "download", "Money", "Import backup", "Restore from a backup file") {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/json"
            }
            @Suppress("DEPRECATION") startActivityForResult(intent, 202)
        })
        fun dirSize(name: String): Long {
            val dir = java.io.File(getExternalFilesDir(null), name)
            return dir.listFiles()?.sumOf { it.length() } ?: 0L
        }
        val recMb = dirSize("recordings") / 1024 / 1024
        val screenMb = dirSize("screen-recordings") / 1024 / 1024
        backup.add("storage recordings size space delete", navRow(
            "recorder", "Recording", "Recording storage",
            "Voice $recMb MB · Screen $screenMb MB",
            if (recMb + screenMb == 0L) null else ({ confirmDeleteRecordings() })))
        renderSection(backup)

        // Danger zone: two-step confirm.
        val danger = Section("Danger zone")
        danger.add("delete all data reset erase danger", LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(label("Deleting all data cannot be undone. Take a backup first.",
                13f, color = Theme.sub(this@SettingsActivity)))
            addView(btn("Delete all data", Theme.danger) { confirmDeleteAllData() })
        })
        renderSection(danger)

        // ================= About & Updates =================
        val about = Section("About & Updates")
        about.add("about version app kd daily", navRow(
            "info", "Productivity", "KD Daily",
            "Version $VERSION_NAME · com.kuldeep.kddaily\n" +
                "Offline-first. The internet is used only to check for updates."))
        about.add("update check last checked version", navRow(
            "clock", "Productivity", "Last update check",
            relativeTime(prefs.getLong("last_update_check_at", 0))))
        val updateBlock = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        updateStatusText?.let {
            updateBlock.addView(label(it, 14f, color = Theme.sub(this@SettingsActivity)))
        }
        if (updateDownloadUrl != null && updateTag != null) {
            updateBlock.addView(btn("Download version $updateTag", Theme.accent2) {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(updateDownloadUrl)))
            })
        }
        updateBlock.addView(btn("Check for updates") { checkForUpdates() })
        about.add("check updates download new version github", updateBlock)
        renderSection(about)

        if (content.childCount == 0) {
            content.addView(emptyState("search", "No settings found", ""))
        }
    }

    private fun confirmDeleteRecordings() {
        android.app.AlertDialog.Builder(this)
            .setTitle("Delete all recordings?")
            .setMessage("All voice and screen recordings will be deleted. This cannot be undone.")
            .setPositiveButton("Delete") { _, _ ->
                listOf("recordings", "screen-recordings").forEach { name ->
                    java.io.File(getExternalFilesDir(null), name)
                        .listFiles()?.forEach { it.delete() }
                }
                hapticConfirm()
                toast("Recordings deleted"); show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Two-step confirm: warning first, final delete second. */
    private fun confirmDeleteAllData() {
        android.app.AlertDialog.Builder(this)
            .setTitle("Delete all data?")
            .setMessage("Notes, tasks, expenses, habits, bills and Password Wallet " +
                "will all be deleted. Take a backup first!")
            .setPositiveButton("Continue") { _, _ ->
                android.app.AlertDialog.Builder(this)
                    .setTitle("Are you completely sure?")
                    .setMessage("This is the last step. Everything in KD Daily will be " +
                        "permanently deleted and cannot be recovered.")
                    .setPositiveButton("Delete everything") { _, _ ->
                        getSharedPreferences("kd", Context.MODE_PRIVATE).edit().clear().apply()
                        listOf("recordings", "screen-recordings").forEach { name ->
                            java.io.File(getExternalFilesDir(null), name)
                                .listFiles()?.forEach { it.delete() }
                        }
                        hapticConfirm()
                        toast("All data deleted")
                        show()
                    }
                    .setNegativeButton("Keep my data", null)
                    .show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun checkForUpdates() {
        updateStatusText = "Checking..."
        updateDownloadUrl = null; updateTag = null
        show()
        Thread {
            try {
                val conn = URL("https://api.github.com/repos/imkuldeepdangi/KD-Daily/releases/latest")
                    .openConnection() as HttpURLConnection
                conn.setRequestProperty("Accept", "application/vnd.github+json")
                conn.connectTimeout = 10000; conn.readTimeout = 10000
                getSharedPreferences("kd", Context.MODE_PRIVATE).edit()
                    .putLong("last_update_check_at", System.currentTimeMillis()).apply()
                if (conn.responseCode == 404) {
                    runOnUiThread {
                        updateStatusText =
                            "No release published yet. You are on version $VERSION_NAME."
                        show()
                    }
                    return@Thread
                }
                val json = JSONObject(conn.inputStream.bufferedReader().readText())
                val tag = json.optString("tag_name").removePrefix("v")
                val assets = json.optJSONArray("assets")
                var apkUrl = json.optString("html_url")
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val a = assets.optJSONObject(i)
                        if (a != null && a.optString("name").endsWith(".apk")) {
                            apkUrl = a.optString("browser_download_url"); break
                        }
                    }
                }
                runOnUiThread {
                    if (isNewer(tag, VERSION_NAME)) {
                        updateStatusText = "Version $tag is available."
                        updateDownloadUrl = apkUrl; updateTag = tag
                    } else {
                        updateStatusText = "You are on the latest version ($VERSION_NAME)."
                    }
                    show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    updateStatusText =
                        "Could not check for updates. Check your internet connection and try again."
                    show()
                }
            }
        }.start()
    }

    private fun isNewer(latest: String, current: String): Boolean {
        val a = latest.split(".").map { it.toIntOrNull() ?: 0 }
        val b = current.split(".").map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data ?: return
        if (resultCode != RESULT_OK) return
        try {
            when (requestCode) {
                201 -> {
                    val backup = JSONObject().apply {
                        put("app", "KD Daily"); put("version", 1)
                        for (key in listOf("notes", "todos", "expenses", "habits", "bills",
                            "secure_notes", "vault")) {
                            put(key, Store.load(this@SettingsActivity, key))
                        }
                    }
                    contentResolver.openOutputStream(uri)?.use {
                        it.write(backup.toString(2).toByteArray())
                    }
                    getSharedPreferences("kd", Context.MODE_PRIVATE).edit()
                        .putLong("last_backup_at", System.currentTimeMillis()).apply()
                    toast("Backup saved")
                    show()
                }
                202 -> {
                    val text = contentResolver.openInputStream(uri)
                        ?.bufferedReader()?.readText() ?: throw Exception("empty")
                    val backup = JSONObject(text)
                    for (key in listOf("notes", "todos", "expenses", "habits", "bills",
                        "secure_notes", "vault")) {
                        backup.optJSONArray(key)?.let { Store.save(this, key, it) }
                    }
                    Scheduler.rescheduleAll(this)
                    WidgetUpdater.updateAll(this)
                    toast("Backup restored")
                    show()
                }
            }
        } catch (e: Exception) {
            toast("Backup failed. Please check the file.")
        }
    }
}
