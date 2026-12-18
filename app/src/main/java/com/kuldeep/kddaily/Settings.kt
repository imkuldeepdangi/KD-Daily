package com.kuldeep.kddaily

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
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
import android.widget.SeekBar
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

    companion object { const val VERSION_NAME = "2.2.3" }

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


    /** Tool-setting block: icon + title/current value, then choice chips. */
    private fun <T> choiceBlock(icon: String, category: String, title: String,
                                value: String, options: List<Pair<T, String>>,
                                selected: T, onPick: (T) -> Unit): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(4))
            val head = LinearLayout(this@SettingsActivity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                addView(iconChip(icon, category))
                addView(rowTexts(title, value))
            }
            addView(head)
            val row = flowRow().apply { setPadding(dp(58), dp(4), 0, 0) }
            options.forEach { (option, text) ->
                row.addView(chip(text, option == selected) { onPick(option); show() })
            }
            addView(row)
        }

    /** Tool-setting slider; updates in place so dragging is not interrupted. */
    private fun sliderBlock(icon: String, category: String, title: String,
                            max: Int, progress: Int, valueText: (Int) -> String,
                            onChange: (Int) -> Unit): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(4))
            val texts = rowTexts(title, valueText(progress))
            val head = LinearLayout(this@SettingsActivity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                addView(iconChip(icon, category))
                addView(texts)
            }
            addView(head)
            addView(SeekBar(this@SettingsActivity).apply {
                this.max = max
                this.progress = progress.coerceIn(0, max)
                contentDescription = title
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                    leftMargin = dp(58); topMargin = dp(2)
                }
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                        if (!fromUser) return
                        onChange(value)
                        // rowTexts is title + value; refresh only the value line.
                        (texts.getChildAt(1) as? TextView)?.text = valueText(value)
                    }
                    override fun onStartTrackingTouch(bar: SeekBar?) {}
                    override fun onStopTrackingTouch(bar: SeekBar?) {}
                })
            })
        }

    private fun openToolSettings(activity: Class<*>, section: String) {
        startWithTransition(Intent(this, activity)
            .putExtra("settings_section", section))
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
        // Name + a small edit icon only — no separate "Your name" row
        // taking space in Settings. The whole line is the tap target.
        val previewName = UserProfile.name(this@SettingsActivity)
        addView(LinearLayout(this@SettingsActivity).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2)
            isClickable = true; isFocusable = true
            contentDescription = "Edit your name"
            addView(label(
                previewName.ifEmpty { "Your name" }, 24f,
                bold = previewName.isNotEmpty(),
                color = if (previewName.isEmpty()) Theme.sub(this@SettingsActivity)
                        else Theme.text(this@SettingsActivity)).apply {
                setPadding(0, 0, 0, 0)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            })
            addView(FrameLayout(this@SettingsActivity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
                addView(IconView(this@SettingsActivity, "edit",
                    Theme.sub(this@SettingsActivity)).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER)
                })
            })
            setOnClickListener { v ->
                v.hapticTap()
                askNameDialog(firstTime = false) { show() }
            }
        })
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

        // ================= Appearance =================
        // No "Your name" row at all — the name is edited from the small
        // pencil icon beside it in the preview below.
        val appearance = Section("Appearance")
        appearance.add(
            "your name profile greeting home edit preview theme colour color appearance",
            appearancePreview())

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

        // ================= Tool settings =================
        // Settings that used to crowd each tool screen now live here, grouped
        // by tool. Daily actions (add, tick, play, record, calculate) stay on
        // the tool screens. Complex management screens open from these rows.

        val notesSettings = Section("Notes")
        val voiceLang = prefs.getString("notes_voice_lang", "auto") ?: "auto"
        notesSettings.add("notes voice language hindi english auto dictation", choiceBlock(
            "mic", "Productivity", "Voice note language",
            when (voiceLang) { "en-IN" -> "English (India)"; "hi-IN" -> "Hindi (India)"; else -> "Auto" },
            listOf("auto" to "Auto", "en-IN" to "English", "hi-IN" to "Hindi"), voiceLang) {
            edit().putString("notes_voice_lang", it).apply()
        })
        val notesSort = prefs.getString("notes_sort", "updated") ?: "updated"
        notesSettings.add("notes sort order updated created title pinned", choiceBlock(
            "notes", "Productivity", "Sort notes",
            when (notesSort) {
                "created" -> "Recently created"; "title" -> "Title A-Z"
                else -> "Recently updated"
            },
            listOf("updated" to "Updated", "created" to "Created",
                "title" to "Title A-Z"), notesSort) {
            edit().putString("notes_sort", it).apply()
        })
        val notesView = prefs.getString("notes_view", "list") ?: "list"
        notesSettings.add("notes view list grid layout", choiceBlock(
            "notes", "Productivity", "Notes view",
            if (notesView == "grid") "Grid" else "List",
            listOf("list" to "List", "grid" to "Grid"), notesView) {
            edit().putString("notes_view", it).apply()
        })
        val notesTrash = prefs.getInt("notes_trash_days", 30)
        notesSettings.add("notes trash delete automatically retention days", choiceBlock(
            "trash", "Productivity", "Empty Notes Trash automatically",
            if (notesTrash <= 0) "Never" else "After $notesTrash days",
            listOf(7 to "7 days", 30 to "30 days", 90 to "90 days", 0 to "Never"),
            notesTrash) { edit().putInt("notes_trash_days", it).apply() })
        renderSection(notesSettings)

        val secureSettings = Section("Secure Notes")
        val secureTrash = if (prefs.contains("secure_trash_days"))
            prefs.getInt("secure_trash_days", 30) else notesTrash
        secureSettings.add("secure notes trash delete automatically retention days", choiceBlock(
            "trash", "Security", "Empty Secure Notes Trash automatically",
            if (secureTrash <= 0) "Never" else "After $secureTrash days",
            listOf(7 to "7 days", 30 to "30 days", 90 to "90 days", 0 to "Never"),
            secureTrash) { edit().putInt("secure_trash_days", it).apply() })
        secureSettings.add("secure notes encrypted export import backup", navRow(
            "secure", "Security", "Encrypted export / import",
            "Unlock Secure Notes to export or import") {
            openToolSettings(SecureNotesActivity::class.java, "backup")
        })
        renderSection(secureSettings)

        val taskSettings = Section("Tasks & Habits")
        val tasksSort = prefs.getString("tasks_sort", "due") ?: "due"
        taskSettings.add("tasks sort order due priority title newest habits", choiceBlock(
            "todo", "Productivity", "Sort tasks",
            when (tasksSort) {
                "priority" -> "Priority"; "title" -> "Title A-Z"
                "created" -> "Newest first"; else -> "Due date"
            },
            listOf("due" to "Due date", "priority" to "Priority",
                "title" to "Title A-Z", "created" to "Newest"), tasksSort) {
            edit().putString("tasks_sort", it).apply()
        })
        renderSection(taskSettings)

        val expenseSettings = Section("Expense Tracker")
        val accountNames = Store.list(this, "expense_accounts")
            .filter { !it.optBoolean("archived") && !it.optBoolean("hidden") }
            .map { it.optString("name") }.filter { it.isNotEmpty() }
            .ifEmpty { listOf("Cash", "Bank", "UPI-Wallet", "Credit Card") }
        val defaultAccount = prefs.getString("exp_default_account", "Cash") ?: "Cash"
        expenseSettings.add("expense default account cash bank upi card", choiceBlock(
            "expense", "Money", "Default account", defaultAccount,
            accountNames.map { it to it }, defaultAccount) {
            edit().putString("exp_default_account", it).apply()
        })
        val monthStart = prefs.getInt("exp_month_start", 1).coerceIn(1, 28)
        expenseSettings.add("expense month starts salary day budget period", choiceBlock(
            "calendar", "Money", "Month starts on day",
            "Day $monthStart · use your salary day if you like",
            listOf(1, 5, 10, 15, 20, 25, 28).map { it to "$it" }, monthStart) {
            edit().putInt("exp_month_start", it).apply()
        })
        expenseSettings.add("expense custom month start day salary", navRow(
            "calendar", "Money", "Custom month-start day",
            "Day $monthStart · choose any day from 1 to 28") {
            val field = input("Month-start day (1-28)", number = true)
                .apply { setText(monthStart.toString()) }
            AlertDialog.Builder(this)
                .setTitle("Month starts on day")
                .setView(LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(20), dp(8), dp(20), 0)
                    addView(field)
                })
                .setPositiveButton("Save") { _, _ ->
                    val day = field.text.toString().toIntOrNull()
                    if (day != null && day in 1..28) {
                        edit().putInt("exp_month_start", day).apply(); show()
                    } else toast("Month-start day must be 1 to 28")
                }
                .setNegativeButton("Cancel", null)
                .show()
        })
        expenseSettings.add("expense budget alerts notification warning", switchRow(
            "bell", "Money", "Budget alerts",
            if (prefs.getBoolean("exp_budget_alerts", true)) "On" else "Off",
            prefs.getBoolean("exp_budget_alerts", true)) { value ->
            edit().putBoolean("exp_budget_alerts", value).apply(); show()
        })
        expenseSettings.add("expense budget monthly total category limits", navRow(
            "expense", "Money", "Budget and category limits",
            "Monthly total and per-category limits") {
            openToolSettings(ExpenseActivity::class.java, "budget")
        })
        expenseSettings.add("expense recurring planned entries repeat", navRow(
            "calendar", "Money", "Recurring / planned entries",
            "Add, pause or delete repeating entries") {
            openToolSettings(ExpenseActivity::class.java, "recurring")
        })
        expenseSettings.add("expense categories colours colors rename delete add", navRow(
            "palette", "Money", "Categories",
            "Add, rename, colour or delete categories") {
            openToolSettings(ExpenseActivity::class.java, "categories")
        })
        expenseSettings.add("expense accounts opening balance hide archive default add", navRow(
            "expense", "Money", "Accounts",
            "Opening balance, hide, archive and add accounts") {
            openToolSettings(ExpenseActivity::class.java, "accounts")
        })
        expenseSettings.add("expense export import csv file", navRow(
            "download", "Money", "Export / Import (CSV)",
            "Move entries in or out as a CSV file") {
            openToolSettings(ExpenseActivity::class.java, "csv")
        })
        renderSection(expenseSettings)

        val billSettings = Section("Bill / Birthday Reminder")
        val feb29 = prefs.getString("birthday_feb29", "feb28") ?: "feb28"
        billSettings.add("birthday 29 feb leap year february march", navRow(
            "calendar", "Money", "29 Feb birthdays in non-leap years",
            if (feb29 == "mar1") "Celebrate on 1 Mar" else "Celebrate on 28 Feb") {
            openToolSettings(BillActivity::class.java, "feb29")
        })
        billSettings.add("bill paid add expense tracker default", switchRow(
            "bill", "Money", "Add paid bills to Expense",
            if (prefs.getBoolean("bill_paid_add_expense", true))
                "On by default when you mark a bill paid" else "Off by default",
            prefs.getBoolean("bill_paid_add_expense", true)) { value ->
            edit().putBoolean("bill_paid_add_expense", value).apply(); show()
        })
        renderSection(billSettings)

        val timerSettings = Section("Timer / Stopwatch")
        val alarmStop = TimerAlarm.alarmAutoStopSec(this)
        timerSettings.add("timer alarm sound stops automatically auto stop", choiceBlock(
            "timer", "Tools", "Alarm sound stops by itself after",
            when (alarmStop) { 30 -> "30 seconds"; 0 -> "Until stopped"; else -> "1 minute" },
            listOf(30 to "30 sec", 60 to "1 min", 0 to "Until stopped"), alarmStop) {
            TimerAlarm.setAlarmAutoStopSec(this, it)
        })
        val pomoBlock = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(4))
            val head = LinearLayout(this@SettingsActivity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                addView(iconChip("timer", "Tools"))
                addView(rowTexts("Pomodoro",
                    "Focus ${TimerAlarm.pomoFocusMin(this@SettingsActivity)} min · " +
                        "break ${TimerAlarm.pomoShortMin(this@SettingsActivity)}/" +
                        "${TimerAlarm.pomoLongMin(this@SettingsActivity)} min · " +
                        "${TimerAlarm.pomoCycles(this@SettingsActivity)} cycles"))
            }
            addView(head)
            val fields = LinearLayout(this@SettingsActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(58), dp(4), 0, 0)
            }
            val focusIn = input("Focus minutes", number = true)
                .apply { setText(TimerAlarm.pomoFocusMin(this@SettingsActivity).toString()) }
            val shortIn = input("Short break minutes", number = true)
                .apply { setText(TimerAlarm.pomoShortMin(this@SettingsActivity).toString()) }
            val longIn = input("Long break minutes", number = true)
                .apply { setText(TimerAlarm.pomoLongMin(this@SettingsActivity).toString()) }
            val cyclesIn = input("Focus sessions before long break", number = true)
                .apply { setText(TimerAlarm.pomoCycles(this@SettingsActivity).toString()) }
            fields.addView(focusIn); fields.addView(shortIn)
            fields.addView(longIn); fields.addView(cyclesIn)
            var autoStart = TimerAlarm.pomoAutoStart(this@SettingsActivity)
            val autoRow = flowRow()
            fun renderAuto() {
                autoRow.removeAllViews()
                autoRow.addView(chip("Auto-start next phase", autoStart) {
                    autoStart = !autoStart; renderAuto()
                })
            }
            renderAuto()
            fields.addView(autoRow)
            fields.addView(btn("Save Pomodoro settings") {
                TimerAlarm.savePomoSettings(this@SettingsActivity,
                    focusIn.text.toString().toIntOrNull() ?: 25,
                    shortIn.text.toString().toIntOrNull() ?: 5,
                    longIn.text.toString().toIntOrNull() ?: 15,
                    cyclesIn.text.toString().toIntOrNull() ?: 4,
                    autoStart)
                toast("Pomodoro settings saved"); show()
            })
            addView(fields)
        }
        timerSettings.add("pomodoro focus break cycles auto start settings", pomoBlock)
        timerSettings.add("stopwatch keep screen on awake", switchRow(
            "timer", "Tools", "Stopwatch: keep screen on",
            if (prefs.getBoolean("sw_keep_screen_on", false)) "On" else "Off",
            prefs.getBoolean("sw_keep_screen_on", false)) { value ->
            edit().putBoolean("sw_keep_screen_on", value).apply(); show()
        })
        timerSettings.add("stopwatch vibrate lap vibration", switchRow(
            "timer", "Tools", "Stopwatch: vibrate on lap",
            if (prefs.getBoolean("sw_lap_vibrate", false)) "On" else "Off",
            prefs.getBoolean("sw_lap_vibrate", false)) { value ->
            edit().putBoolean("sw_lap_vibrate", value).apply(); show()
        })
        timerSettings.add("timer my presets save delete custom", navRow(
            "timer", "Tools", "My presets",
            "Save or delete your own timer presets") {
            openToolSettings(TimerActivity::class.java, "presets")
        })
        renderSection(timerSettings)

        val vaultSettings = Section("Password Wallet")
        val vaultSortRecent = prefs.getBoolean("vault_sort_recent", false)
        vaultSettings.add("password wallet sort recent name order", choiceBlock(
            "vault", "Security", "Sort saved passwords",
            if (vaultSortRecent) "Recently updated" else "Name, favourites first",
            listOf(false to "Name", true to "Recent"), vaultSortRecent) {
            edit().putBoolean("vault_sort_recent", it).apply()
        })
        val autoLock = Security.autoLockMinutes(this)
        vaultSettings.add("password wallet auto lock security timeout", choiceBlock(
            "shield", "Security", "Auto-lock Wallet",
            when (autoLock) {
                0 -> "Immediately"; -1 -> "Never"; 1 -> "After 1 minute"
                else -> "After $autoLock minutes"
            },
            listOf(0 to "Immediately", 1 to "1 min", 5 to "5 min",
                15 to "15 min", 30 to "30 min", -1 to "Never"), autoLock) {
            Security.setAutoLockMinutes(this, it)
        })
        val clipClear = Security.clipClearSeconds(this)
        vaultSettings.add("password clipboard clear copied security", choiceBlock(
            "shield", "Security", "Clear copied passwords",
            if (clipClear <= 0) "Never" else "After $clipClear seconds",
            listOf(15 to "15 sec", 30 to "30 sec", 60 to "60 sec", 0 to "Never"),
            clipClear) { Security.setClipClearSeconds(this, it) })
        vaultSettings.add("password wallet health weak reused old check", navRow(
            "shield", "Security", "Vault health",
            "Unlock Wallet to check weak or reused passwords") {
            openToolSettings(VaultActivity::class.java, "health")
        })
        vaultSettings.add("password wallet encrypted backup export import", navRow(
            "vault", "Security", "Encrypted backup",
            "Unlock Wallet to export or import a backup") {
            openToolSettings(VaultActivity::class.java, "backup")
        })
        vaultSettings.add("password wallet never ask save autofill list", navRow(
            "vault", "Security", "Never ask to save",
            "Websites/apps where auto-fill will not offer to save") {
            openToolSettings(VaultActivity::class.java, "never_save")
        })
        renderSection(vaultSettings)

        val voiceSettings = Section("Voice Recording")
        val voiceBitrate = prefs.getInt("voice_bitrate", 128000)
        voiceSettings.add("voice recording quality bitrate kbps", choiceBlock(
            "recorder", "Recording", "Recording quality",
            when (voiceBitrate) {
                64000 -> "Voice · 64 kbps"; 256000 -> "High · 256 kbps"
                else -> "Balanced · 128 kbps"
            },
            listOf(64000 to "Voice 64 kbps", 128000 to "Balanced 128 kbps",
                256000 to "High 256 kbps"), voiceBitrate) {
            edit().putInt("voice_bitrate", it).apply()
        })
        val voiceChannels = prefs.getInt("voice_channels", 1)
        voiceSettings.add("voice recording mono stereo channels", choiceBlock(
            "recorder", "Recording", "Channels",
            if (voiceChannels == 2) "Stereo" else "Mono",
            listOf(1 to "Mono", 2 to "Stereo"), voiceChannels) {
            edit().putInt("voice_channels", it).apply()
        })
        val voiceSort = prefs.getString("voice_sort", "Date") ?: "Date"
        voiceSettings.add("voice recordings sort date name duration size", choiceBlock(
            "recorder", "Recording", "Sort recordings", "By ${voiceSort.lowercase()}",
            listOf("Date", "Name", "Duration", "Size").map { it to it }, voiceSort) {
            edit().putString("voice_sort", it).apply()
        })
        renderSection(voiceSettings)

        val screenSettings = Section("Screen Recording")
        val scrMode = ScreenRecPrefs.mode(this)
        screenSettings.add("screen recording audio mode internal mic microphone both", choiceBlock(
            "screen", "Recording", "Audio",
            when (scrMode) {
                ScreenAudioMode.BOTH -> "Internal + Mic"
                ScreenAudioMode.INTERNAL -> "Internal only"
                ScreenAudioMode.MIC -> "Microphone only"
                ScreenAudioMode.NONE -> "No audio"
            } + if (Build.VERSION.SDK_INT < 29)
                " · internal audio needs Android 10+" else "",
            listOf(ScreenAudioMode.BOTH to "Internal + Mic",
                ScreenAudioMode.INTERNAL to "Internal only",
                ScreenAudioMode.MIC to "Microphone only",
                ScreenAudioMode.NONE to "No audio"), scrMode) {
            if ((it == ScreenAudioMode.BOTH || it == ScreenAudioMode.INTERNAL) &&
                Build.VERSION.SDK_INT < 29) {
                toast("Internal audio needs Android 10 or newer")
            } else ScreenRecPrefs.setMode(this, it)
        })
        screenSettings.add("screen recording microphone volume mic level", sliderBlock(
            "mic", "Recording", "Microphone volume", 150,
            ScreenRecPrefs.micVol(this), { "$it%" }) {
            ScreenRecPrefs.setMicVol(this, it)
        })
        screenSettings.add("screen recording internal volume phone sound level", sliderBlock(
            "screen", "Recording", "Internal volume", 150,
            ScreenRecPrefs.internalVol(this), { "$it%" }) {
            ScreenRecPrefs.setInternalVol(this, it)
        })
        screenSettings.add("screen recording echo reduction speaker headphones", switchRow(
            "screen", "Recording", "Echo reduction",
            if (ScreenRecPrefs.echoReduction(this)) "On" else "Off",
            ScreenRecPrefs.echoReduction(this)) { value ->
            ScreenRecPrefs.setEchoReduction(this, value); show()
        })
        screenSettings.add("screen recording countdown three second delay", switchRow(
            "timer", "Recording", "3-second countdown",
            if (ScreenRecPrefs.countdown(this)) "On" else "Off",
            ScreenRecPrefs.countdown(this)) { value ->
            ScreenRecPrefs.setCountdown(this, value); show()
        })
        val scrQuality = ScreenRecPrefs.qualityIndex(this)
        screenSettings.add("screen recording quality resolution fps size", choiceBlock(
            "screen", "Recording", "Video quality",
            SCREEN_QUALITIES[scrQuality].let { q ->
                val mb = (q.bitrate + ScreenRecPrefs.audioBitrate(this)) *
                    60.0 / 8.0 / 1_000_000.0
                "${q.name} · ${q.longEdge}p · ${q.fps}fps · ${"%.0f".format(mb)} MB/min"
            },
            SCREEN_QUALITIES.mapIndexed { index, q ->
                index to "${q.name} · ${q.longEdge}p · ${q.fps}fps"
            }, scrQuality) { ScreenRecPrefs.setQualityIndex(this, it) })
        val scrAudioBitrate = ScreenRecPrefs.audioBitrate(this)
        screenSettings.add("screen recording audio quality bitrate kbps", choiceBlock(
            "screen", "Recording", "Audio quality", "${scrAudioBitrate / 1000} kbps",
            listOf(96_000 to "96 kbps", 128_000 to "128 kbps",
                192_000 to "192 kbps"), scrAudioBitrate) {
            ScreenRecPrefs.setAudioBitrate(this, it)
        })
        screenSettings.add("screen recording blocked internal audio echo limits help", navRow(
            "info", "Recording", "Good to know",
            "Some apps block internal audio; calls and alarms are not captured. " +
                "On speaker, sound can echo into the mic — headphones are the reliable fix."))
        renderSection(screenSettings)

        val levelSettings = Section("Level")
        val levelTolerance = prefs.getString("level_tolerance", "1.0")
            ?.toDoubleOrNull() ?: 1.0
        levelSettings.add("level tolerance green vibration angle", choiceBlock(
            "level", "Tools", "Tolerance",
            "Green + vibration within $levelTolerance°",
            listOf(0.5 to "0.5°", 1.0 to "1.0°", 2.0 to "2.0°"), levelTolerance) {
            edit().putString("level_tolerance", it.toString()).apply()
        })
        val levelUnit = prefs.getString("level_unit", "deg") ?: "deg"
        levelSettings.add("level unit degrees percent mm metre", choiceBlock(
            "level", "Tools", "Unit",
            when (levelUnit) {
                "pct" -> "Percent %"; "mmm" -> "mm per metre"; else -> "Degrees °"
            },
            listOf("deg" to "Degrees °", "pct" to "Percent %",
                "mmm" to "mm per metre"), levelUnit) {
            edit().putString("level_unit", it).apply()
        })
        levelSettings.add("level smoothing steady reading slider", sliderBlock(
            "level", "Tools", "Smoothing", 95,
            prefs.getInt("level_smoothing", 70), { "$it%" }) {
            edit().putInt("level_smoothing", it).apply()
        })
        levelSettings.add("level keep screen on awake", switchRow(
            "level", "Tools", "Keep screen on",
            if (prefs.getBoolean("level_keep_on", true)) "On" else "Off",
            prefs.getBoolean("level_keep_on", true)) { value ->
            edit().putBoolean("level_keep_on", value).apply(); show()
        })
        renderSection(levelSettings)

        val rulerSettings = Section("Ruler")
        val rulerUnit = prefs.getString("ruler_unit", "cm") ?: "cm"
        rulerSettings.add("ruler unit mm cm inch fraction", choiceBlock(
            "ruler", "Tools", "Unit",
            when (rulerUnit) {
                "mm" -> "Millimetres"; "in" -> "Inches"
                "frac" -> "Inch fractions"; else -> "Centimetres"
            },
            listOf("mm" to "mm", "cm" to "cm", "in" to "inch",
                "frac" to "inch fraction"), rulerUnit) {
            edit().putString("ruler_unit", it).apply()
        })
        rulerSettings.add("ruler calibration card accurate", navRow(
            "ruler", "Tools", "Calibration",
            if (prefs.getBoolean("ruler_calibrated", false))
                "Calibrated · calibrate again on the Ruler screen with a card"
            else "Not calibrated · use a card on the Ruler screen") {
            openToolSettings(RulerActivity::class.java, "calibration")
        })
        renderSection(rulerSettings)

        val speedSettings = Section("Speedometer")
        val speedUnit = prefs.getString("speed_unit", "kmh") ?: "kmh"
        speedSettings.add("speedometer unit kmh mph speed", choiceBlock(
            "speed", "Tools", "Speed unit",
            if (speedUnit == "mph") "mph" else "km/h",
            listOf("kmh" to "km/h", "mph" to "mph"), speedUnit) {
            edit().putString("speed_unit", it).apply()
        })
        speedSettings.add("speedometer hud mirror windshield reflection", switchRow(
            "speed", "Tools", "HUD mirror",
            if (prefs.getBoolean("speed_hud", false)) "On" else "Off",
            prefs.getBoolean("speed_hud", false)) { value ->
            edit().putBoolean("speed_hud", value).apply(); show()
        })
        val speedLimit = prefs.getInt("speed_limit", 0)
        speedSettings.add("speedometer overspeed alert limit warning", choiceBlock(
            "speed", "Tools", "Overspeed alert limit",
            if (speedLimit <= 0) "Off" else "$speedLimit km/h",
            listOf(0, 40, 60, 80, 100, 120).map {
                it to if (it == 0) "Off" else "$it"
            }, speedLimit) { edit().putInt("speed_limit", it).apply() })
        speedSettings.add("speedometer smoothing gps steady slider", sliderBlock(
            "speed", "Tools", "Smoothing", 90,
            prefs.getInt("speed_smoothing", 40), { "$it%" }) {
            edit().putInt("speed_smoothing", it).apply()
        })
        speedSettings.add("speedometer keep screen on awake", switchRow(
            "speed", "Tools", "Keep screen on",
            if (prefs.getBoolean("speed_keep_on", true)) "On" else "Off",
            prefs.getBoolean("speed_keep_on", true)) { value ->
            edit().putBoolean("speed_keep_on", value).apply(); show()
        })
        renderSection(speedSettings)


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
