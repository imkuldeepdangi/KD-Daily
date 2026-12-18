package com.kuldeep.kddaily

import android.app.Activity
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar

/**
 * Tasks & Habits + Bill/Birthday (v2.0.0 batch C). Data/alarm logic lives in
 * NotesTasks.kt; this file is UI only. Quick-add extras: "quick_add" =
 * "task" | "habit" (TodoActivity), "bill" | "birthday" (BillActivity),
 * optional "quick_add_text" prefill.
 */

// ------------------------------------------------------------- UI helpers ----

internal fun Activity.dialogScroll(content: LinearLayout): ScrollView =
    ScrollView(this).apply {
        content.setPadding(dp(20), dp(8), dp(20), dp(8))
        addView(content)
    }

internal fun Activity.pickDateTime(initial: Long, onPick: (Long) -> Unit) {
    val start = Calendar.getInstance().apply {
        timeInMillis = if (initial > 0) initial else System.currentTimeMillis()
    }
    DatePickerDialog(this, { _, y, m, d ->
        TimePickerDialog(this, { _, h, min ->
            onPick(Calendar.getInstance().apply {
                set(y, m, d, h, min, 0); set(Calendar.MILLISECOND, 0)
            }.timeInMillis)
        }, start.get(Calendar.HOUR_OF_DAY), start.get(Calendar.MINUTE), false).show()
    }, start.get(Calendar.YEAR), start.get(Calendar.MONTH),
        start.get(Calendar.DAY_OF_MONTH)).show()
}

internal fun Activity.pickTime(initial: String, onPick: (String) -> Unit) {
    val parts = initial.split(":")
    TimePickerDialog(this, { _, h, min ->
        onPick("%02d:%02d".format(h, min))
    }, parts.getOrNull(0)?.toIntOrNull() ?: 9,
        parts.getOrNull(1)?.toIntOrNull() ?: 0, false).show()
}

// ================================================================= tasks ====

class TodoActivity : Activity() {
    private lateinit var body: LinearLayout
    private var tab = "tasks" // tasks | habits
    private var displayedTab = "tasks"
    private val tabScroll = mutableMapOf("tasks" to 0, "habits" to 0)
    private var view = "today" // today | overdue | upcoming | done | all
    private var categoryFilter: String? = null
    private var newTaskTitle = ""
    private var tasksContainer: LinearLayout? = null
    private var habitsContainer: LinearLayout? = null
    private var chipsContainer: LinearLayout? = null
    private val prefs get() = getSharedPreferences("kd", Context.MODE_PRIVATE)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        body = screen("Tasks & Habits")
        TaskBillScheduler.rescheduleAll(this)
        show()
        consumeQuickAdd(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumeQuickAdd(intent)
    }

    private fun consumeQuickAdd(intent: Intent?) {
        when (intent?.getStringExtra("quick_add")) {
            "task" -> {
                if (tab != "tasks") { tab = "tasks"; show() }
                taskEditor(null, intent.getStringExtra("quick_add_text"))
            }
            "habit" -> {
                if (tab != "habits") { tab = "habits"; show() }
                habitEditor(null)
            }
        }
    }

    /** Segmented Tasks | Habits tab bar (Clean Light pill style). */
    private fun tabBar(openTasks: Int, habitsToday: Int): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(Theme.card(this@TodoActivity), dp(999).toFloat(),
                Theme.outline(this@TodoActivity), dp(1))
            setPadding(dp(6), dp(6), dp(6), dp(6))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(4); bottomMargin = dp(8)
            }
        }
        fun tabItem(id: String, text: String) {
            val active = tab == id
            bar.addView(TextView(this).apply {
                this.text = text
                textSize = 15f
                gravity = Gravity.CENTER
                typeface = if (active) bold() else medium()
                setTextColor(if (active) Theme.onPrimary(this@TodoActivity)
                    else Theme.sub(this@TodoActivity))
                background = if (active)
                    rounded(Theme.primary(this@TodoActivity), dp(999).toFloat())
                else rounded(Color.TRANSPARENT, dp(999).toFloat())
                minimumHeight = dp(48)
                setPadding(dp(12), dp(12), dp(12), dp(12))
                isClickable = true; isFocusable = true
                isSelected = active
                contentDescription = text + if (active) ", selected" else ""
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                setOnClickListener {
                    if (tab != id) { tab = id; show() }
                }
            })
        }
        tabItem("tasks", "Tasks ($openTasks)")
        tabItem("habits", "Habits ($habitsToday)")
        return bar
    }

    private fun knownCategories(): List<String> {
        val defaults = listOf("Personal", "Work", "Home", "Study")
        val custom = Store.list(this, "task_categories").map { it.optString("name") }
        val used = loadTasks(this).map { it.optString("category") }
        return (defaults + custom + used).filter { it.isNotEmpty() }.distinct()
    }

    private fun show() {
        // Keep each tab's scroll position; typed task text lives in
        // newTaskTitle, so switching tabs never loses it.
        val scroll = body.parent as? ScrollView
        if (scroll != null) tabScroll[displayedTab] = scroll.scrollY
        body.removeAllViews()

        val tasks = loadTasks(this)
        val todayStart = Dates.startOfDay(System.currentTimeMillis())
        val tomorrowStart = todayStart + 86400000L
        val open = tasks.filter { !it.optBoolean("done") }
        val dueToday = open.count { it.optLong("dueAt", 0) in todayStart until tomorrowStart }
        val overdue = open.count {
            val d = it.optLong("dueAt", 0); d > 0 && d < todayStart
        }
        val habits = loadHabits(this)
        val scheduledToday = habits.filter {
            habitScheduledOn(it, Calendar.getInstance())
        }
        val habitsDone = scheduledToday.count { habitDoneOn(it, Dates.todayKey()) }
        val summary = tonalCard()
        summary.addView(label(
            "$dueToday due today · $overdue overdue · ${open.size} open",
            16f, bold = true, color = Theme.onPrimaryContainer(this)))
        summary.addView(label(
            "Habits today: $habitsDone/${scheduledToday.size} done",
            14f, color = Theme.onPrimaryContainer(this)))
        body.addView(summary)
        body.addView(tabBar(open.size, scheduledToday.size))

        if (tab == "habits") {
            habitsContainer = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
            body.addView(habitsContainer)
            renderHabits()
            displayedTab = tab
            scroll?.post { scroll.scrollTo(0, tabScroll[tab] ?: 0) }
            return
        }

        body.addView(sectionTitle("New task").apply { setPadding(0, dp(8), 0, dp(8)) })
        val titleIn = input("What needs doing? e.g. Pay electricity bill").apply {
            setText(newTaskTitle)
            addTextChangedListener(object : android.text.TextWatcher {
                override fun afterTextChanged(s: android.text.Editable?) {
                    newTaskTitle = s?.toString().orEmpty()
                }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        }
        body.addView(titleIn)
        body.addView(actionRow(
            btn("Add task") {
                val t = titleIn.text.toString().trim()
                if (t.isEmpty()) { toast("Write the task first"); return@btn }
                val items = loadTasks(this)
                items.add(0, JSONObject().apply {
                    put("id", System.currentTimeMillis()); put("title", t)
                    put("done", false); put("dueAt", 0L); put("remindAt", 0L)
                    putIntList("offsets", listOf(0)); put("priority", 0)
                    put("category", ""); put("repeat", "none"); put("repeatN", 2)
                    put("subtasks", JSONArray()); put("note", "")
                    put("createdAt", System.currentTimeMillis())
                })
                saveTasks(this, items)
                newTaskTitle = ""
                toast("Task added"); show()
            },
            btn("Add with details", Theme.accent2) {
                taskEditor(null, titleIn.text.toString().trim().ifEmpty { null })
            }
        ))

        chipsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(chipsContainer)
        tasksContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(tasksContainer)
        renderTaskChips()
        renderTasks()

        displayedTab = tab
        scroll?.post { scroll.scrollTo(0, tabScroll[tab] ?: 0) }
    }

    private fun renderTaskChips() {
        val holder = chipsContainer ?: return
        holder.removeAllViews()
        val row = flowRow()
        listOf("today" to "Today", "overdue" to "Overdue", "upcoming" to "Upcoming",
            "done" to "Done", "all" to "All").forEach { (value, text) ->
            row.addView(chip(text, view == value) {
                view = value; renderTaskChips(); renderTasks()
            })
        }
        holder.addView(row)

        val cats = knownCategories()
        val catRow = flowRow()
        catRow.addView(chip("All categories", categoryFilter == null) {
            categoryFilter = null; renderTaskChips(); renderTasks()
        })
        cats.forEach { c ->
            catRow.addView(chip(c, categoryFilter == c) {
                categoryFilter = if (categoryFilter == c) null else c
                renderTaskChips(); renderTasks()
            })
        }
        holder.addView(catRow)
    }

    private fun taskSortDialog() {
        val options = listOf("due" to "Due date", "priority" to "Priority",
            "title" to "Title A-Z", "created" to "Newest first")
        AlertDialog.Builder(this)
            .setTitle("Sort tasks")
            .setItems(options.map { it.second }.toTypedArray()) { _, which ->
                prefs.edit().putString("tasks_sort", options[which].first).apply()
                renderTaskChips(); renderTasks()
            }
            .show()
    }

    private fun visibleTasks(): List<JSONObject> {
        val todayStart = Dates.startOfDay(System.currentTimeMillis())
        val tomorrowStart = todayStart + 86400000L
        val filtered = loadTasks(this).filter { t ->
            val due = t.optLong("dueAt", 0)
            val done = t.optBoolean("done")
            val inView = when (view) {
                "overdue" -> !done && due > 0 && due < todayStart
                "today" -> !done && (due == 0L || due in todayStart until tomorrowStart)
                "upcoming" -> !done && due >= tomorrowStart
                "done" -> done
                else -> true
            }
            inView && (categoryFilter == null || t.optString("category") == categoryFilter)
        }
        return when (prefs.getString("tasks_sort", "due")) {
            "priority" -> filtered.sortedWith(
                compareBy<JSONObject> { it.optBoolean("done") }
                    .thenByDescending { it.optInt("priority", 0) }
                    .thenBy { if (it.optLong("dueAt", 0) == 0L) Long.MAX_VALUE
                        else it.optLong("dueAt") })
            "title" -> filtered.sortedWith(
                compareBy<JSONObject> { it.optBoolean("done") }
                    .thenBy { it.optString("title").lowercase() })
            "created" -> filtered.sortedWith(
                compareBy<JSONObject> { it.optBoolean("done") }
                    .thenByDescending { it.optLong("createdAt", it.optLong("id")) })
            else -> filtered.sortedWith(
                compareBy<JSONObject> { it.optBoolean("done") }
                    .thenBy { if (it.optLong("dueAt", 0) == 0L) Long.MAX_VALUE
                        else it.optLong("dueAt") }
                    .thenByDescending { it.optInt("priority", 0) })
        }
    }

    private fun priorityLabel(p: Int): String = when (p) {
        3 -> "High priority"; 2 -> "Medium priority"; 1 -> "Low priority"; else -> ""
    }

    private fun repeatLabel(t: JSONObject): String = when (t.optString("repeat", "none")) {
        "daily" -> "Repeats daily"
        "weekdays" -> "Repeats on weekdays"
        "weekly" -> "Repeats weekly"
        "monthly" -> "Repeats monthly"
        "yearly" -> "Repeats yearly"
        "everyN" -> "Repeats every ${t.optInt("repeatN", 2)} days"
        else -> ""
    }

    private fun offsetLabel(minutes: Int): String = when (minutes) {
        0 -> "at due time"; 10 -> "10 min before"; 60 -> "1 hour before"
        1440 -> "1 day before"; else -> "$minutes min before"
    }

    private fun renderTasks() {
        val holder = tasksContainer ?: return
        holder.removeAllViews()
        val tasks = visibleTasks()
        holder.addView(sectionTitle(when (view) {
            "overdue" -> "Overdue (${tasks.size})"
            "upcoming" -> "Upcoming (${tasks.size})"
            "done" -> "Done (${tasks.size})"
            "all" -> "All tasks (${tasks.size})"
            else -> "Today (${tasks.size})"
        }))
        if (tasks.isEmpty()) {
            holder.addView(emptyState("todo",
                if (view == "done") "Nothing done yet" else "All clear", ""))
            return
        }
        val todayStart = Dates.startOfDay(System.currentTimeMillis())
        tasks.forEach { t ->
            val c = card()
            val check = CheckBox(this).apply {
                text = t.optString("title"); textSize = 16f
                setTextColor(Theme.text(this@TodoActivity))
                buttonTintList = android.content.res.ColorStateList.valueOf(
                    Theme.primary(this@TodoActivity))
                isChecked = t.optBoolean("done")
                if (isChecked) paintFlags = paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
                setOnCheckedChangeListener { _, checked ->
                    val next = setTaskDone(this@TodoActivity, t.optLong("id"), checked)
                    if (next > 0) toast("Done. Next: ${fmtDate(next)}")
                    show()
                }
            }
            c.addView(check)

            val due = t.optLong("dueAt", 0)
            val meta = mutableListOf<String>()
            if (due > 0) {
                val days = Dates.daysBetween(System.currentTimeMillis(), due)
                meta.add(when {
                    t.optBoolean("done") -> "Due ${fmtDate(due)}"
                    days < 0 -> "Overdue ${-days} ${if (days == -1) "day" else "days"} · ${fmtDate(due)}"
                    days == 0 -> "Due today · ${fmtDate(due)}"
                    days == 1 -> "Due tomorrow · ${fmtDate(due)}"
                    else -> "Due in $days days · ${fmtDate(due)}"
                })
            }
            if (t.optInt("priority", 0) > 0) meta.add(priorityLabel(t.optInt("priority")))
            if (t.optString("category").isNotEmpty()) meta.add(t.optString("category"))
            if (repeatLabel(t).isNotEmpty()) meta.add(repeatLabel(t))
            if (due > 0 && !t.optBoolean("done")) {
                val offsets = t.intList("offsets")
                if (offsets.isNotEmpty()) meta.add(
                    "Reminder " + offsets.joinToString(", ") { offsetLabel(it) })
            }
            if (meta.isNotEmpty()) {
                c.addView(label(meta.joinToString(" · "), 13f,
                    color = if (due > 0 && due < todayStart && !t.optBoolean("done"))
                        Theme.error(this) else Theme.sub(this)))
            }
            if (t.optString("note").isNotEmpty()) {
                c.addView(label(t.optString("note"), 14f, color = Theme.sub(this)))
            }

            val subs = t.optJSONArray("subtasks") ?: JSONArray()
            if (subs.length() > 0) {
                var doneCount = 0
                for (i in 0 until subs.length()) {
                    if (subs.optJSONObject(i)?.optBoolean("done") == true) doneCount++
                }
                c.addView(label("Subtasks: $doneCount/${subs.length()} done", 13f,
                    bold = true, color = Theme.secondary(this)))
                for (i in 0 until subs.length()) {
                    val sub = subs.optJSONObject(i) ?: continue
                    val subCheck = CheckBox(this).apply {
                        text = sub.optString("title"); textSize = 15f
                        setTextColor(Theme.text(this@TodoActivity))
                        buttonTintList = android.content.res.ColorStateList.valueOf(
                            Theme.secondary(this@TodoActivity))
                        isChecked = sub.optBoolean("done")
                        if (isChecked)
                            paintFlags = paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
                        setPadding(dp(24), 0, 0, 0)
                        setOnCheckedChangeListener { _, checked ->
                            val items = loadTasks(this@TodoActivity)
                            items.firstOrNull { it.optLong("id") == t.optLong("id") }
                                ?.optJSONArray("subtasks")?.optJSONObject(i)
                                ?.put("done", checked)
                            saveTasks(this@TodoActivity, items)
                            renderTasks()
                        }
                    }
                    c.addView(subCheck)
                }
            }

            c.addView(actionRow(
                smallBtn("Edit") { taskEditor(t, null) },
                smallBtn("Delete", Theme.danger) {
                    TaskBillScheduler.cancelTask(this, t.optLong("id"))
                    saveTasks(this, loadTasks(this)
                        .filter { it.optLong("id") != t.optLong("id") })
                    show()
                }
            ))
            holder.addView(c)
        }
    }

    /** Full task editor: due, priority, category, repeat, reminders, subtasks. */
    private fun taskEditor(existing: JSONObject?, prefillTitle: String?) {
        val isNew = existing == null
        var dueAt = existing?.optLong("dueAt", 0) ?: 0L
        var priority = existing?.optInt("priority", 0) ?: 0
        var category = existing?.optString("category", "") ?: ""
        var repeat = existing?.optString("repeat", "none") ?: "none"
        val offsets = (existing?.intList("offsets") ?: mutableListOf(0)).toMutableSet()
        val subtasks = mutableListOf<Pair<String, Boolean>>()
        val existingSubs = existing?.optJSONArray("subtasks") ?: JSONArray()
        for (i in 0 until existingSubs.length()) {
            val s = existingSubs.optJSONObject(i) ?: continue
            subtasks.add(s.optString("title") to s.optBoolean("done"))
        }

        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val titleIn = input("Task title").apply {
            setText(existing?.optString("title") ?: prefillTitle ?: "")
        }
        val noteIn = input("Note (optional)", multi = true).apply {
            minLines = 2
            setText(existing?.optString("note", "") ?: "")
        }
        layout.addView(titleIn); layout.addView(noteIn)

        val dueLabel = label("", 14f, color = Theme.sub(this))
        fun renderDue() {
            dueLabel.text = if (dueAt > 0) "Due: ${fmtDate(dueAt)}" else "Due: not set"
        }
        renderDue()
        layout.addView(dueLabel)
        layout.addView(actionRow(
            smallBtn("Set due date & time", Theme.accent2) {
                pickDateTime(dueAt) { picked -> dueAt = picked; renderDue() }
            },
            smallBtn("Clear", Theme.danger) { dueAt = 0; renderDue() }
        ))

        layout.addView(sectionTitle("Priority"))
        val priorityRow = flowRow()
        fun renderPriority() {
            priorityRow.removeAllViews()
            listOf(0 to "None", 1 to "Low", 2 to "Medium", 3 to "High")
                .forEach { (value, text) ->
                    priorityRow.addView(chip(text, priority == value) {
                        priority = value; renderPriority()
                    })
                }
        }
        renderPriority()
        layout.addView(priorityRow)

        layout.addView(sectionTitle("Category"))
        val categoryRow = flowRow()
        fun renderCategories() {
            categoryRow.removeAllViews()
            categoryRow.addView(chip("None", category.isEmpty()) {
                category = ""; renderCategories()
            })
            knownCategories().forEach { c ->
                categoryRow.addView(chip(c, category == c) {
                    category = c; renderCategories()
                })
            }
        }
        renderCategories()
        layout.addView(categoryRow)
        val customCatRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val customCatIn = input("Custom category").apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                .apply { rightMargin = dp(8); topMargin = dp(6); bottomMargin = dp(6) }
        }
        customCatRow.addView(customCatIn)
        customCatRow.addView(smallBtn("Add") {
            val name = customCatIn.text.toString().trim()
            if (name.isEmpty()) return@smallBtn
            val cats = Store.list(this, "task_categories")
            if (cats.none { it.optString("name") == name }) {
                cats.add(JSONObject().apply { put("name", name) })
                Store.saveList(this, "task_categories", cats)
            }
            category = name
            customCatIn.setText("")
            renderCategories()
        })
        layout.addView(customCatRow)

        layout.addView(sectionTitle("Repeat"))
        val repeatRow = flowRow()
        val repeatNIn = input("Every how many days?", number = true).apply {
            setText((existing?.optInt("repeatN", 2) ?: 2).toString())
            visibility = if (repeat == "everyN") View.VISIBLE else View.GONE
        }
        fun renderRepeat() {
            repeatRow.removeAllViews()
            listOf("none" to "Never", "daily" to "Daily", "weekdays" to "Weekdays",
                "weekly" to "Weekly", "monthly" to "Monthly", "yearly" to "Yearly",
                "everyN" to "Every N days").forEach { (value, text) ->
                repeatRow.addView(chip(text, repeat == value) {
                    repeat = value
                    repeatNIn.visibility =
                        if (repeat == "everyN") View.VISIBLE else View.GONE
                    renderRepeat()
                })
            }
        }
        renderRepeat()
        layout.addView(repeatRow)
        layout.addView(repeatNIn)

        layout.addView(sectionTitle("Reminders (max 2)"))
        val offsetRow = flowRow()
        fun renderOffsets() {
            offsetRow.removeAllViews()
            listOf(0 to "At due time", 10 to "10 min before",
                60 to "1 hour before", 1440 to "1 day before")
                .forEach { (value, text) ->
                    offsetRow.addView(chip(text, value in offsets) {
                        if (value in offsets) offsets.remove(value)
                        else if (offsets.size >= 2) {
                            toast("Maximum 2 reminders")
                            return@chip
                        } else offsets.add(value)
                        renderOffsets()
                    })
                }
        }
        renderOffsets()
        layout.addView(offsetRow)

        layout.addView(sectionTitle("Subtasks"))
        val subContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun renderSubtasks() {
            subContainer.removeAllViews()
            subtasks.forEachIndexed { index, (title, done) ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                row.addView(label(
                    (if (done) "☑ " else "☐ ") + title, 15f).apply {
                    layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                })
                row.addView(smallBtn("✕", Theme.danger) {
                    subtasks.removeAt(index); renderSubtasks()
                })
                subContainer.addView(row)
            }
        }
        renderSubtasks()
        layout.addView(subContainer)
        val subAddRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val subIn = input("Add subtask").apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                .apply { rightMargin = dp(8); topMargin = dp(6); bottomMargin = dp(6) }
        }
        subAddRow.addView(subIn)
        subAddRow.addView(smallBtn("Add") {
            val text = subIn.text.toString().trim()
            if (text.isEmpty()) return@smallBtn
            subtasks.add(text to false)
            subIn.setText("")
            renderSubtasks()
        })
        layout.addView(subAddRow)

        val dialog = AlertDialog.Builder(this)
            .setTitle(if (isNew) "New task" else "Edit task")
            .setView(dialogScroll(layout))
            .setNegativeButton("Cancel", null)
            .create()
        layout.addView(btn("Save task") {
            val title = titleIn.text.toString().trim()
            if (title.isEmpty()) { toast("Write the task first"); return@btn }
            if (repeat != "none" && dueAt == 0L) {
                toast("Set a due date for a repeating task"); return@btn
            }
            val items = loadTasks(this)
            val target = if (isNew) {
                JSONObject().apply {
                    put("id", System.currentTimeMillis())
                    put("done", false)
                    put("createdAt", System.currentTimeMillis())
                }.also { items.add(0, it) }
            } else {
                items.firstOrNull { it.optLong("id") == existing!!.optLong("id") }
                    ?: return@btn
            }
            target.put("title", title)
            target.put("note", noteIn.text.toString().trim())
            target.put("dueAt", dueAt)
            // Keep the original anchor day when the due date was not touched
            // (31 Jan monthly task sitting on 28 Feb must return to 31 Mar).
            if (dueAt > 0 && (isNew || dueAt != existing!!.optLong("dueAt", 0))) {
                val c = Calendar.getInstance().apply { timeInMillis = dueAt }
                target.put("anchorDay", c.get(Calendar.DAY_OF_MONTH))
                target.put("anchorMonth", c.get(Calendar.MONTH) + 1)
            }
            target.put("priority", priority)
            target.put("category", category)
            target.put("repeat", repeat)
            target.put("repeatN",
                repeatNIn.text.toString().toIntOrNull()?.coerceIn(1, 365) ?: 2)
            target.putIntList("offsets",
                if (offsets.isEmpty()) listOf(0) else offsets.sorted())
            target.put("subtasks", JSONArray(subtasks.map { (title2, done2) ->
                JSONObject().apply { put("title", title2); put("done", done2) }
            }))
            saveTasks(this, items)
            TaskBillScheduler.rescheduleAll(this)
            newTaskTitle = ""
            dialog.dismiss()
            toast("Task saved")
            show()
        })
        dialog.show()
    }

    // --------------------------------------------------------------- habits ----

    private fun scheduleLabel(h: JSONObject): String = when (h.optString("scheduleType", "daily")) {
        "weekdays" -> {
            val names = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
            h.intList("weekdays").filter { it in 1..7 }.sorted().joinToString(", ") { names[it - 1] }
        }
        "xweek" -> "${h.optInt("perWeek", 3)} times a week"
        else -> "Every day"
    }

    private fun renderHabits() {
        val holder = habitsContainer ?: return
        holder.removeAllViews()
        val habits = loadHabits(this)
        val todayKey = Dates.todayKey()
        holder.addView(btn("Add habit", Theme.accent2) { habitEditor(null) })
        if (habits.isEmpty()) {
            holder.addView(emptyState("habit", "No habits yet", ""))
            return
        }
        habits.forEach { h ->
            val c = card()
            val target = h.optDouble("target", 0.0)
            val unit = h.optString("unit")
            val done = habitDoneOn(h, todayKey)
            val skipped = todayKey in habitSkips(h)
            val scheduled = habitScheduledOn(h, Calendar.getInstance())

            c.addView(label(h.optString("name"), 16f, bold = true))
            val meta = mutableListOf(scheduleLabel(h))
            if (h.optString("remindTime").isNotEmpty())
                meta.add("Reminder ${h.optString("remindTime")}")
            if (!scheduled) meta.add("Not scheduled today")
            if (skipped) meta.add("Skipped today")
            c.addView(label(meta.joinToString(" · "), 13f, color = Theme.sub(this)))

            if (target > 0) {
                val value = habitValueOn(h, todayKey)
                c.addView(label(
                    "Today: ${trimNum(value)} / ${trimNum(target)} $unit" +
                        if (done) " · Done" else "",
                    15f, bold = true,
                    color = if (done) Theme.secondary(this) else Theme.text(this)))
                val step = when {
                    target >= 100 -> 10.0
                    target >= 20 -> 5.0
                    else -> 1.0
                }
                c.addView(actionRow(
                    smallBtn("-${trimNum(step)}") {
                        setHabitToday(this, h.optLong("id"),
                            maxOf(0.0, habitValueOn(h, todayKey) - step))
                        show()
                    },
                    smallBtn("+${trimNum(step)}") {
                        setHabitToday(this, h.optLong("id"),
                            habitValueOn(h, todayKey) + step)
                        show()
                    },
                    smallBtn("Set value") { habitValueDialog(h) }
                ))
            } else {
                c.addView(actionRow(
                    smallBtn(if (done) "Done today ✓" else "Tick today",
                        if (done) Theme.accent2 else Theme.accent) {
                        setHabitToday(this, h.optLong("id"), if (done) 0.0 else 1.0)
                        show()
                    },
                    smallBtn(if (skipped) "Undo skip" else "Skip today") {
                        setHabitSkipToday(this, h.optLong("id"), !skipped)
                        show()
                    }
                ))
            }
            if (target > 0) {
                c.addView(actionRow(
                    smallBtn(if (skipped) "Undo skip" else "Skip today") {
                        setHabitSkipToday(this, h.optLong("id"), !skipped)
                        show()
                    }
                ))
            }

            val stats = habitStats(h)
            val streakUnit = if (stats.streakIsWeeks) "weeks" else "days"
            c.addView(label(
                "Streak: ${stats.current} $streakUnit · Best: ${stats.best} · " +
                    "Last 30 days: ${stats.percent30}%" +
                    if (h.optInt("freezePerWeek", 0) > 0)
                        " · Freeze: ${h.optInt("freezePerWeek")}/week" else "",
                13f, color = Theme.sub(this)))
            c.addView(HabitHeatmapView(this, h).apply {
                contentDescription = "Last 15 weeks: ${stats.percent30}% completed " +
                    "in the last 30 days"
                layoutParams = LinearLayout.LayoutParams(-1, dp(104))
                    .apply { topMargin = dp(8) }
            })

            c.addView(actionRow(
                smallBtn("Edit") { habitEditor(h) },
                smallBtn("Delete", Theme.danger) {
                    TaskBillScheduler.cancelHabit(this, h.optLong("id"))
                    saveHabits(this, loadHabits(this)
                        .filter { it.optLong("id") != h.optLong("id") })
                    show()
                }
            ))
            holder.addView(c)
        }
    }

    private fun trimNum(v: Double): String =
        if (v == v.toLong().toDouble()) v.toLong().toString() else "%.1f".format(v)

    private fun habitValueDialog(h: JSONObject) {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val valueIn = input("Today's amount (${h.optString("unit")})", number = true)
            .apply { setText(trimNum(habitValueOn(h, Dates.todayKey()))) }
        layout.addView(valueIn)
        AlertDialog.Builder(this)
            .setTitle(h.optString("name"))
            .setView(layout)
            .setPositiveButton("Save") { _, _ ->
                val value = valueIn.text.toString().toDoubleOrNull() ?: 0.0
                setHabitToday(this, h.optLong("id"), maxOf(0.0, value))
                show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun habitEditor(existing: JSONObject?) {
        val isNew = existing == null
        var scheduleType = existing?.optString("scheduleType", "daily") ?: "daily"
        val weekdays = (existing?.intList("weekdays")
            ?: mutableListOf(1, 2, 3, 4, 5, 6, 7)).toMutableSet()
        var perWeek = existing?.optInt("perWeek", 3) ?: 3
        var measurable = (existing?.optDouble("target", 0.0) ?: 0.0) > 0
        var remindTime = existing?.optString("remindTime", "") ?: ""
        var freeze = existing?.optInt("freezePerWeek", 0) ?: 0

        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val nameIn = input("Habit, e.g. 30 minutes of exercise").apply {
            setText(existing?.optString("name", "") ?: "")
        }
        layout.addView(nameIn)

        layout.addView(sectionTitle("Schedule"))
        val scheduleRow = flowRow()
        val weekdayRow = flowRow()
        val perWeekRow = flowRow()
        fun renderSchedule() {
            scheduleRow.removeAllViews()
            listOf("daily" to "Every day", "weekdays" to "Specific days",
                "xweek" to "X times a week").forEach { (value, text) ->
                scheduleRow.addView(chip(text, scheduleType == value) {
                    scheduleType = value; renderSchedule()
                })
            }
            weekdayRow.removeAllViews()
            if (scheduleType == "weekdays") {
                listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
                    .forEachIndexed { index, name ->
                        val day = index + 1
                        weekdayRow.addView(chip(name, day in weekdays) {
                            if (day in weekdays) weekdays.remove(day) else weekdays.add(day)
                            renderSchedule()
                        })
                    }
            }
            perWeekRow.removeAllViews()
            if (scheduleType == "xweek") {
                (1..7).forEach { n ->
                    perWeekRow.addView(chip("$n×", perWeek == n) {
                        perWeek = n; renderSchedule()
                    })
                }
            }
        }
        renderSchedule()
        layout.addView(scheduleRow)
        layout.addView(weekdayRow)
        layout.addView(perWeekRow)

        layout.addView(sectionTitle("Measurable target"))
        val measurableRow = flowRow()
        val targetIn = input("Target amount, e.g. 8", number = true).apply {
            val t = existing?.optDouble("target", 0.0) ?: 0.0
            if (t > 0) setText(trimNum(t))
            visibility = if (measurable) View.VISIBLE else View.GONE
        }
        val unitIn = input("Unit, e.g. glasses, minutes, pages").apply {
            setText(existing?.optString("unit", "") ?: "")
            visibility = if (measurable) View.VISIBLE else View.GONE
        }
        fun renderMeasurable() {
            measurableRow.removeAllViews()
            measurableRow.addView(chip("Just tick it", !measurable) {
                measurable = false
                targetIn.visibility = View.GONE; unitIn.visibility = View.GONE
                renderMeasurable()
            })
            measurableRow.addView(chip("Count an amount", measurable) {
                measurable = true
                targetIn.visibility = View.VISIBLE; unitIn.visibility = View.VISIBLE
                renderMeasurable()
            })
        }
        renderMeasurable()
        layout.addView(measurableRow)
        layout.addView(targetIn)
        layout.addView(unitIn)

        layout.addView(sectionTitle("Streak freeze"))
        layout.addView(label(
            "Missed days forgiven each week without breaking the streak.",
            13f, color = Theme.sub(this)))
        val freezeRow = flowRow()
        fun renderFreeze() {
            freezeRow.removeAllViews()
            listOf(0 to "None", 1 to "1 per week", 2 to "2 per week")
                .forEach { (value, text) ->
                    freezeRow.addView(chip(text, freeze == value) {
                        freeze = value; renderFreeze()
                    })
                }
        }
        renderFreeze()
        layout.addView(freezeRow)

        val remindLabel = label("", 14f, color = Theme.sub(this))
        fun renderRemind() {
            remindLabel.text = if (remindTime.isNotEmpty())
                "Daily reminder: $remindTime (only if not done)"
            else "Daily reminder: not set"
        }
        renderRemind()
        layout.addView(remindLabel)
        layout.addView(actionRow(
            smallBtn("Set reminder time", Theme.accent2) {
                pickTime(remindTime) { picked -> remindTime = picked; renderRemind() }
            },
            smallBtn("Clear", Theme.danger) { remindTime = ""; renderRemind() }
        ))

        val dialog = AlertDialog.Builder(this)
            .setTitle(if (isNew) "New habit" else "Edit habit")
            .setView(dialogScroll(layout))
            .setNegativeButton("Cancel", null)
            .create()
        layout.addView(btn("Save habit") {
            val name = nameIn.text.toString().trim()
            if (name.isEmpty()) { toast("Write the habit first"); return@btn }
            if (scheduleType == "weekdays" && weekdays.isEmpty()) {
                toast("Pick at least one day"); return@btn
            }
            val target = if (measurable)
                targetIn.text.toString().toDoubleOrNull() ?: 0.0 else 0.0
            if (measurable && target <= 0) {
                toast("Enter a target amount"); return@btn
            }
            val items = loadHabits(this)
            val target2 = if (isNew) {
                JSONObject().apply {
                    put("id", System.currentTimeMillis())
                    put("days", JSONArray())
                    put("values", JSONObject())
                    put("skips", JSONArray())
                    put("createdAt", System.currentTimeMillis())
                }.also { items.add(it) }
            } else {
                items.firstOrNull { it.optLong("id") == existing!!.optLong("id") }
                    ?: return@btn
            }
            target2.put("name", name)
            target2.put("scheduleType", scheduleType)
            target2.putIntList("weekdays", weekdays.sorted())
            target2.put("perWeek", perWeek)
            target2.put("target", target)
            target2.put("unit", unitIn.text.toString().trim())
            target2.put("freezePerWeek", freeze)
            target2.put("remindTime", remindTime)
            saveHabits(this, items)
            TaskBillScheduler.rescheduleAll(this)
            dialog.dismiss()
            toast("Habit saved")
            show()
        })
        dialog.show()
    }
}

/**
 * Small Canvas heatmap: last 15 weeks (columns) x 7 days (rows, Mon-Sun).
 * Full = done, lighter = partial (measurable), outline = skipped,
 * faint = missed / not scheduled, blank = future.
 */
class HabitHeatmapView(ctx: Context, private val habit: JSONObject) : View(ctx) {
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val weeks = 15
        val gap = context.dp(3).toFloat()
        val cell = minOf((width - gap * (weeks - 1)) / weeks,
            (height - gap * 6) / 7f)
        if (cell <= 0) return
        val monday = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            add(Calendar.DAY_OF_YEAR, -(Dates.isoDay(this) - 1))
            add(Calendar.DAY_OF_YEAR, -7 * (weeks - 1))
        }
        val todayKey = Dates.todayKey()
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = context.dp(1).toFloat()
            color = Theme.secondary(context)
        }
        val target = habit.optDouble("target", 0.0)
        for (col in 0 until weeks) {
            for (row in 0 until 7) {
                val cal = (monday.clone() as Calendar).apply {
                    add(Calendar.DAY_OF_YEAR, col * 7 + row)
                }
                val key = Dates.dayKey(cal)
                if (key > todayKey) continue
                val left = col * (cell + gap)
                val top = row * (cell + gap)
                val rect = RectF(left, top, left + cell, top + cell)
                val radius = cell * 0.28f
                when {
                    key in habitSkips(habit) ->
                        canvas.drawRoundRect(rect, radius, radius, stroke)
                    habitDoneOn(habit, key) -> {
                        fill.color = Theme.secondary(context)
                        canvas.drawRoundRect(rect, radius, radius, fill)
                    }
                    target > 0 && habitValueOn(habit, key) > 0 -> {
                        val ratio = (habitValueOn(habit, key) / target)
                            .coerceIn(0.15, 0.95)
                        fill.color = Color.argb(
                            (70 + 140 * ratio).toInt(),
                            Color.red(Theme.secondary(context)),
                            Color.green(Theme.secondary(context)),
                            Color.blue(Theme.secondary(context)))
                        canvas.drawRoundRect(rect, radius, radius, fill)
                    }
                    else -> {
                        fill.color = Theme.surfaceVariant(context)
                        canvas.drawRoundRect(rect, radius, radius, fill)
                    }
                }
            }
        }
    }
}

// ============================================================ bill/birthday =

class BillActivity : Activity() {
    private lateinit var body: LinearLayout
    private var tab = "bills" // bills | birthdays
    private var filter = "all" // all | overdue | today | upcoming | paid
    private var settingsSection: String? = null
    private val prefs get() = getSharedPreferences("kd", Context.MODE_PRIVATE)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        body = screen("Bill / Birthday Reminder")
        settingsSection = intent?.getStringExtra("settings_section")
        TaskBillScheduler.rescheduleAll(this)
        show()
        consumeQuickAdd(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        settingsSection = intent?.getStringExtra("settings_section")
        if (settingsSection == "feb29") show() else consumeQuickAdd(intent)
    }

    private fun consumeQuickAdd(intent: Intent?) {
        when (intent?.getStringExtra("quick_add")) {
            "bill" -> { tab = "bills"; show(); billEditor(null, false) }
            "birthday" -> { tab = "birthdays"; show(); billEditor(null, true) }
        }
    }

    private fun show() {
        body.removeAllViews()
        if (settingsSection == "feb29") {
            body.addView(sectionTitle("29 Feb birthdays"))
            body.addView(label(
                "In non-leap years, celebrate 29 Feb birthdays on:",
                14f, color = Theme.sub(this)))
            val febRow = flowRow()
            febRow.addView(chip("28 Feb", feb29Pref(this) == "feb28") {
                setFeb29Pref("feb28"); show()
            })
            febRow.addView(chip("1 Mar", feb29Pref(this) == "mar1") {
                setFeb29Pref("mar1"); show()
            })
            body.addView(febRow)
            return
        }
        val items = loadBills(this)
        val bills = items.filter { !isBirthday(it) }
        val birthdays = items.filter { isBirthday(it) }

        val tabRow = flowRow()
        tabRow.addView(chip("Bills (${bills.count { !it.optBoolean("finished") }})",
            tab == "bills") { tab = "bills"; filter = "all"; show() })
        tabRow.addView(chip("Birthdays (${birthdays.size})", tab == "birthdays") {
            tab = "birthdays"; filter = "all"; show()
        })
        body.addView(tabRow)

        if (tab == "bills") {
            val now = Calendar.getInstance()
            val monthStart = Calendar.getInstance().apply {
                set(Calendar.DAY_OF_MONTH, 1)
                set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            }.timeInMillis
            val nextMonthStart = Dates.addMonthsAnchored(monthStart, 1, 1)
            val upcomingTotal = bills.filter {
                !it.optBoolean("finished") &&
                    it.optLong("date", 0) in monthStart until nextMonthStart
            }.sumOf { it.optDouble("amount", 0.0) }
            var paidTotal = 0.0
            bills.forEach { b ->
                val history = b.optJSONArray("history") ?: JSONArray()
                for (i in 0 until history.length()) {
                    val entry = history.optJSONObject(i) ?: continue
                    if (entry.optLong("at") in monthStart until nextMonthStart) {
                        paidTotal += entry.optDouble("amount", 0.0)
                    }
                }
            }
            val overdueTotal = bills.filter {
                !it.optBoolean("finished") && it.optLong("date", 0) < monthStart &&
                    it.optLong("date", 0) > 0
            }.sumOf { it.optDouble("amount", 0.0) }
            val summary = tonalCard()
            summary.addView(label("This month", 13f, bold = true,
                color = Theme.onPrimaryContainer(this)))
            summary.addView(label(
                "Upcoming ${money(upcomingTotal)} · Paid ${money(paidTotal)}" +
                    if (overdueTotal > 0) " · Overdue ${money(overdueTotal)}" else "",
                16f, bold = true, color = Theme.onPrimaryContainer(this)))
            body.addView(summary)
        }

        val filterRow = flowRow()
        val filters = if (tab == "bills")
            listOf("all" to "All", "overdue" to "Overdue", "today" to "Due today",
                "upcoming" to "Upcoming", "paid" to "Paid / finished")
        else
            listOf("all" to "All", "overdue" to "Overdue", "today" to "Today",
                "upcoming" to "Upcoming")
        filters.forEach { (value, text) ->
            filterRow.addView(chip(text, filter == value) { filter = value; show() })
        }
        body.addView(filterRow)

        body.addView(btn(if (tab == "bills") "Add bill" else "Add birthday") {
            billEditor(null, tab == "birthdays")
        })

        val visible = visibleItems(items)
        body.addView(sectionTitle(
            if (tab == "bills") "Bills (${visible.size})"
            else "Birthdays (${visible.size})"))
        if (visible.isEmpty()) {
            body.addView(emptyState("bill",
                if (tab == "bills") "No bills here" else "No birthdays here", ""))
            return
        }
        visible.forEach { body.addView(itemCard(it)) }
    }

    private fun setFeb29Pref(value: String) {
        prefs.edit().putString("birthday_feb29", value).apply()
        // Recompute stored due dates for 29 Feb birthdays in non-leap years.
        val items = loadBills(this)
        items.filter {
            isBirthday(it) && it.optInt("anchorMonth") == 2 && it.optInt("anchorDay") == 29
        }.forEach { b ->
            val due = b.optLong("date", 0)
            if (due > 0) {
                val year = Calendar.getInstance().apply { timeInMillis = due }
                    .get(Calendar.YEAR)
                if (!Dates.isLeap(year)) {
                    b.put("date", Dates.addYearsAnchored(due, 0, 2, 29, value))
                }
            }
        }
        saveBills(this, items)
        TaskBillScheduler.rescheduleAll(this)
        show()
    }

    private fun visibleItems(items: List<JSONObject>): List<JSONObject> {
        val todayStart = Dates.startOfDay(System.currentTimeMillis())
        val tomorrowStart = todayStart + 86400000L
        return items.filter { b ->
            if (tab == "bills" && isBirthday(b)) return@filter false
            if (tab == "birthdays" && !isBirthday(b)) return@filter false
            val due = b.optLong("date", 0)
            val finished = b.optBoolean("finished")
            when (filter) {
                "overdue" -> !finished && due > 0 && due < todayStart
                "today" -> !finished && due in todayStart until tomorrowStart
                "upcoming" -> !finished && due >= tomorrowStart
                "paid" -> finished || (b.optJSONArray("history")?.length() ?: 0) > 0 &&
                    due >= todayStart
                else -> true
            }
        }.sortedWith(compareBy<JSONObject> { it.optBoolean("finished") }
            .thenBy { it.optLong("date", Long.MAX_VALUE) })
    }

    private fun advanceSummary(b: JSONObject): String {
        val advance = b.optJSONArray("advance") ?: JSONArray()
        if (advance.length() == 0) return ""
        val parts = (0 until advance.length()).map { i ->
            val a = advance.optJSONObject(i)
            val days = a?.optInt("days", 0) ?: 0
            val time = a?.optString("time", "09:00") ?: "09:00"
            when (days) {
                0 -> "same day $time"
                1 -> "1 day before $time"
                else -> "$days days before $time"
            }
        }
        return "Reminders: " + parts.joinToString(", ")
    }

    private fun itemCard(b: JSONObject): LinearLayout {
        val c = card()
        val birthday = isBirthday(b)
        val due = b.optLong("date", 0)
        val finished = b.optBoolean("finished")
        val todayStart = Dates.startOfDay(System.currentTimeMillis())

        c.addView(label(b.optString("name"), 16f, bold = true))
        if (finished) {
            c.addView(label(
                if (b.optInt("totalInstallments", 0) > 0)
                    "Finished · ${b.optInt("paidCount")}/${b.optInt("totalInstallments")} paid"
                else "Finished",
                14f, bold = true, color = Theme.secondary(this)))
        } else if (due > 0) {
            c.addView(label(
                (if (birthday) daysLeftText(due).replace("Due", "Birthday")
                    .replace("Overdue", "Was")
                else daysLeftText(due)) + " · ${fmtDay(due)}",
                14f, bold = true,
                color = if (due < todayStart) Theme.error(this)
                    else Theme.secondary(this)))
        }

        val meta = mutableListOf<String>()
        if (birthday) {
            val birthYear = b.optInt("birthYear", 0)
            if (birthYear > 0 && due > 0) {
                val dueYear = Calendar.getInstance().apply { timeInMillis = due }
                    .get(Calendar.YEAR)
                meta.add("Turning ${dueYear - birthYear}")
            }
            if (b.optString("relation").isNotEmpty()) meta.add(b.optString("relation"))
            meta.add("Every year")
        } else {
            if (b.optDouble("amount", 0.0) > 0) meta.add(money(b.optDouble("amount")))
            if (b.optString("category").isNotEmpty()) meta.add(b.optString("category"))
            meta.add(when (b.optString("repeat", "monthly")) {
                "monthly" -> "Every month"
                "everyN" -> "Every ${b.optInt("repeatN", 2)} months"
                "yearly" -> "Every year"
                else -> "Once"
            })
            val total = b.optInt("totalInstallments", 0)
            if (total > 0) meta.add("${b.optInt("paidCount", 0)}/$total paid")
        }
        if (meta.isNotEmpty()) c.addView(label(meta.joinToString(" · "), 14f))
        if (b.optString("note").isNotEmpty())
            c.addView(label(b.optString("note"), 14f, color = Theme.sub(this)))
        if (birthday && b.optString("headsUp").isNotEmpty())
            c.addView(label("Heads-up: ${b.optString("headsUp")}", 14f,
                color = Theme.sub(this)))
        if (!finished && advanceSummary(b).isNotEmpty())
            c.addView(label(advanceSummary(b), 13f, color = Theme.sub(this)))

        val history = b.optJSONArray("history") ?: JSONArray()
        if (history.length() > 0) {
            val last = history.optJSONObject(history.length() - 1)
            c.addView(label(
                "Last paid ${fmtDay(last?.optLong("at") ?: 0)}" +
                    if ((last?.optDouble("amount", 0.0) ?: 0.0) > 0)
                        " · ${money(last!!.optDouble("amount"))}" else "",
                13f, color = Theme.sub(this)))
        }

        val actions = mutableListOf<View>()
        if (!finished) {
            if (birthday) {
                actions.add(smallBtn("Done") {
                    toast(skipBillOccurrence(this, b.optLong("id")))
                    show()
                })
            } else {
                actions.add(smallBtn("Mark Paid") { markPaidDialog(b) })
            }
            actions.add(smallBtn("Skip") {
                toast(skipBillOccurrence(this, b.optLong("id")))
                show()
            })
        }
        actions.add(smallBtn("Edit") { billEditor(b, birthday) })
        if (history.length() > 0) {
            actions.add(smallBtn("History") { historyDialog(b) })
        }
        actions.add(smallBtn("Delete", Theme.danger) {
            TaskBillScheduler.cancelBill(this, b.optLong("id"))
            saveBills(this, loadBills(this).filter { it.optLong("id") != b.optLong("id") })
            show()
        })
        // Two rows max so buttons never squeeze.
        actions.chunked(3).forEach { chunk ->
            c.addView(actionRow(*chunk.toTypedArray()))
        }
        return c
    }

    private fun markPaidDialog(b: JSONObject) {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val amountIn = input("Paid amount (₹)", number = true).apply {
            if (b.optDouble("amount", 0.0) > 0)
                setText(trimAmount(b.optDouble("amount")))
        }
        layout.addView(amountIn)
        val expenseCheck = CheckBox(this).apply {
            text = "Add to Expense Tracker"
            textSize = 15f
            setTextColor(Theme.text(this@BillActivity))
            buttonTintList = android.content.res.ColorStateList.valueOf(
                Theme.primary(this@BillActivity))
            isChecked = prefs.getBoolean("bill_paid_add_expense", true)
        }
        layout.addView(expenseCheck)
        val total = b.optInt("totalInstallments", 0)
        if (total > 0) {
            layout.addView(label(
                "Installment ${b.optInt("paidCount", 0) + 1} of $total",
                14f, color = Theme.sub(this)))
        }
        AlertDialog.Builder(this)
            .setTitle("Mark paid: ${b.optString("name")}")
            .setView(layout)
            .setPositiveButton("Mark Paid") { _, _ ->
                val amount = amountIn.text.toString().toDoubleOrNull() ?: 0.0
                prefs.edit().putBoolean("bill_paid_add_expense",
                    expenseCheck.isChecked).apply()
                toast(markBillPaid(this, b.optLong("id"), amount, expenseCheck.isChecked))
                show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun trimAmount(v: Double): String =
        if (v == v.toLong().toDouble()) v.toLong().toString() else v.toString()

    private fun historyDialog(b: JSONObject) {
        val history = b.optJSONArray("history") ?: JSONArray()
        val lines = (0 until history.length()).reversed().map { i ->
            val entry = history.optJSONObject(i)
            fmtDay(entry?.optLong("at") ?: 0) + " · " +
                money(entry?.optDouble("amount", 0.0) ?: 0.0) +
                if ((entry?.optLong("dueFor", 0) ?: 0) > 0)
                    " (for ${fmtDay(entry!!.optLong("dueFor"))})" else ""
        }
        val totalPaid = (0 until history.length()).sumOf {
            history.optJSONObject(it)?.optDouble("amount", 0.0) ?: 0.0
        }
        AlertDialog.Builder(this)
            .setTitle("${b.optString("name")} · paid ${money(totalPaid)} total")
            .setMessage(if (lines.isEmpty()) "No payments yet." else lines.joinToString("\n"))
            .setPositiveButton("Close", null)
            .show()
    }

    /** Bill / EMI / birthday editor with advance-reminder slots. */
    private fun billEditor(existing: JSONObject?, birthday: Boolean) {
        val isNew = existing == null
        var type = existing?.optString("type")
            ?: if (birthday) "Birthday" else "Bill"
        var dueAt = existing?.optLong("date", 0) ?: 0L
        var repeat = existing?.optString("repeat", if (birthday) "yearly" else "monthly")
            ?: if (birthday) "yearly" else "monthly"
        var category = existing?.optString("category", "") ?: ""

        // Advance reminder slots: (enabled, daysBefore, time)
        val slots = mutableListOf<Triple<Boolean, Int, String>>()
        val existingAdvance = existing?.optJSONArray("advance")
        for (i in 0 until 3) {
            val a = existingAdvance?.optJSONObject(i)
            slots.add(if (a != null)
                Triple(true, a.optInt("days", 0), a.optString("time", "09:00"))
            else Triple(i == 0 && isNew, when (i) { 0 -> 1; 1 -> 3; else -> 7 }, "09:00"))
        }

        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val nameIn = input(
            if (birthday) "Name, e.g. Rahul" else "Name, e.g. Electricity bill").apply {
            setText(existing?.optString("name", "") ?: "")
        }
        layout.addView(nameIn)

        val typeRow = flowRow()
        val installmentsIn = input("Total installments, e.g. 12", number = true).apply {
            val total = existing?.optInt("totalInstallments", 0) ?: 0
            if (total > 0) setText(total.toString())
            visibility = if (type.contains("EMI")) View.VISIBLE else View.GONE
        }
        if (!birthday) {
            fun renderType() {
                typeRow.removeAllViews()
                listOf("Bill", "EMI / Recharge").forEach { t ->
                    typeRow.addView(chip(t, type == t) {
                        type = t
                        installmentsIn.visibility =
                            if (type.contains("EMI")) View.VISIBLE else View.GONE
                        if (type.contains("EMI") && category.isEmpty()) category = "EMI"
                        renderType()
                    })
                }
            }
            renderType()
            layout.addView(typeRow)
        }

        val amountIn = input("Amount (₹, optional)", number = true).apply {
            val amount = existing?.optDouble("amount", 0.0) ?: 0.0
            if (amount > 0) setText(trimAmount(amount))
            if (birthday) visibility = View.GONE
        }
        layout.addView(amountIn)
        layout.addView(installmentsIn)

        if (!birthday) {
            layout.addView(sectionTitle("Category"))
            val categoryRow = flowRow()
            fun renderCategories() {
                categoryRow.removeAllViews()
                categoryRow.addView(chip("None", category.isEmpty()) {
                    category = ""; renderCategories()
                })
                listOf("Rent", "Electricity", "Mobile", "EMI", "Subscription",
                    "Insurance").forEach { c ->
                    categoryRow.addView(chip(c, category == c) {
                        category = c; renderCategories()
                    })
                }
                if (category.isNotEmpty() && category !in listOf(
                        "Rent", "Electricity", "Mobile", "EMI", "Subscription",
                        "Insurance")) {
                    categoryRow.addView(chip(category, true) { renderCategories() })
                }
            }
            renderCategories()
            layout.addView(categoryRow)
            val customRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val customIn = input("Custom category").apply {
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                    .apply { rightMargin = dp(8); topMargin = dp(6); bottomMargin = dp(6) }
            }
            customRow.addView(customIn)
            customRow.addView(smallBtn("Use") {
                val name = customIn.text.toString().trim()
                if (name.isNotEmpty()) {
                    category = name
                    customIn.setText("")
                    renderCategories()
                }
            })
            layout.addView(customRow)
        }

        val noteIn = input(
            if (birthday) "Gift / note (optional)" else "Note (optional)",
            multi = true).apply {
            minLines = 2
            setText(existing?.optString("note", "") ?: "")
        }
        layout.addView(noteIn)

        val relationIn = input("Relation, e.g. Brother, Friend (optional)").apply {
            setText(existing?.optString("relation", "") ?: "")
            if (!birthday) visibility = View.GONE
        }
        val birthYearIn = input("Birth year, e.g. 1998 (optional)", number = true).apply {
            val year = existing?.optInt("birthYear", 0) ?: 0
            if (year > 0) setText(year.toString())
            if (!birthday) visibility = View.GONE
        }
        val headsUpIn = input("Heads-up note, e.g. Order gift (optional)").apply {
            setText(existing?.optString("headsUp", "") ?: "")
            if (!birthday) visibility = View.GONE
        }
        layout.addView(relationIn)
        layout.addView(birthYearIn)
        layout.addView(headsUpIn)

        val dueLabel = label("", 14f, color = Theme.sub(this))
        fun renderDue() {
            dueLabel.text = when {
                dueAt == 0L -> if (birthday) "Birthday date: not chosen"
                    else "Due date: not chosen"
                birthday -> "Birthday: ${fmtDay(dueAt)}"
                else -> "Next due: ${fmtDate(dueAt)}"
            }
        }
        renderDue()
        layout.addView(dueLabel)
        layout.addView(btn(
            if (birthday) "Choose birthday date" else "Choose due date and time",
            Theme.accent2) {
            pickDateTime(dueAt) { picked -> dueAt = picked; renderDue() }
        })

        val repeatNIn = input("Every how many months?", number = true).apply {
            setText((existing?.optInt("repeatN", 2) ?: 2).toString())
            visibility = if (repeat == "everyN") View.VISIBLE else View.GONE
        }
        if (!birthday) {
            layout.addView(sectionTitle("Repeat"))
            val repeatRow = flowRow()
            fun renderRepeat() {
                repeatRow.removeAllViews()
                listOf("monthly" to "Every month", "everyN" to "Every N months",
                    "yearly" to "Every year", "none" to "Once")
                    .forEach { (value, text) ->
                        repeatRow.addView(chip(text, repeat == value) {
                            repeat = value
                            repeatNIn.visibility =
                                if (repeat == "everyN") View.VISIBLE else View.GONE
                            renderRepeat()
                        })
                    }
            }
            renderRepeat()
            layout.addView(repeatRow)
            layout.addView(repeatNIn)
        }

        layout.addView(sectionTitle("Advance reminders (max 3)"))
        val slotContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun renderSlots() {
            slotContainer.removeAllViews()
            slots.forEachIndexed { index, (enabled, days, time) ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val check = CheckBox(this).apply {
                    isChecked = enabled
                    buttonTintList = android.content.res.ColorStateList.valueOf(
                        Theme.primary(this@BillActivity))
                    setOnCheckedChangeListener { _, checked ->
                        slots[index] = Triple(checked, slots[index].second,
                            slots[index].third)
                    }
                }
                row.addView(check)
                val daysIn = input("Days before", number = true).apply {
                    setText(days.toString())
                    layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                        .apply { rightMargin = dp(8); topMargin = dp(6); bottomMargin = dp(6) }
                    addTextChangedListener(object : android.text.TextWatcher {
                        override fun afterTextChanged(s: android.text.Editable?) {
                            val parsed = s?.toString()?.toIntOrNull()
                                ?.coerceIn(0, 365) ?: 0
                            slots[index] = Triple(slots[index].first, parsed,
                                slots[index].third)
                        }
                        override fun beforeTextChanged(
                            s: CharSequence?, a: Int, b: Int, c: Int) {}
                        override fun onTextChanged(
                            s: CharSequence?, a: Int, b: Int, c: Int) {}
                    })
                }
                row.addView(daysIn)
                row.addView(smallBtn(time, Theme.accent2) {
                    pickTime(slots[index].third) { picked ->
                        slots[index] = Triple(slots[index].first,
                            slots[index].second, picked)
                        renderSlots()
                    }
                })
                slotContainer.addView(row)
            }
            slotContainer.addView(label(
                "0 days = on the day itself. Time is when the reminder fires.",
                13f, color = Theme.sub(this)))
        }
        renderSlots()
        layout.addView(slotContainer)

        val dialog = AlertDialog.Builder(this)
            .setTitle(when {
                birthday && isNew -> "New birthday"
                birthday -> "Edit birthday"
                isNew -> "New bill"
                else -> "Edit bill"
            })
            .setView(dialogScroll(layout))
            .setNegativeButton("Cancel", null)
            .create()
        layout.addView(btn("Save") {
            val name = nameIn.text.toString().trim()
            if (name.isEmpty()) { toast("Enter a name first"); return@btn }
            if (dueAt == 0L) {
                toast(if (birthday) "Choose the birthday date" else "Choose a due date")
                return@btn
            }
            val items = loadBills(this)
            val target = if (isNew) {
                JSONObject().apply {
                    put("id", System.currentTimeMillis())
                    put("history", JSONArray())
                    put("paidCount", 0)
                    put("finished", false)
                    put("createdAt", System.currentTimeMillis())
                    put("v2", true)
                }.also { items.add(it) }
            } else {
                items.firstOrNull { it.optLong("id") == existing!!.optLong("id") }
                    ?: return@btn
            }
            val picked = Calendar.getInstance().apply { timeInMillis = dueAt }
            var birthYear = birthYearIn.text.toString().toIntOrNull() ?: 0
            var finalDue = dueAt
            // Unchanged due date keeps the stored anchor (31st / 29 Feb).
            val dueUnchanged = !isNew && dueAt == existing!!.optLong("date", 0)
            val anchorMonth = if (dueUnchanged) target.optInt("anchorMonth",
                picked.get(Calendar.MONTH) + 1) else picked.get(Calendar.MONTH) + 1
            val anchorDay = if (dueUnchanged) target.optInt("anchorDay",
                picked.get(Calendar.DAY_OF_MONTH))
                else picked.get(Calendar.DAY_OF_MONTH)
            if (birthday) {
                // Picking the actual date of birth fills the birth year.
                if (birthYear == 0 &&
                    picked.get(Calendar.YEAR) < Calendar.getInstance()
                        .get(Calendar.YEAR)) {
                    birthYear = picked.get(Calendar.YEAR)
                }
                target.put("anchorMonth", anchorMonth)
                target.put("anchorDay", anchorDay)
                // Roll to the next occurrence (today counts).
                val todayStart = Dates.startOfDay(System.currentTimeMillis())
                var guard = 0
                while (Dates.startOfDay(finalDue) < todayStart && guard++ < 200) {
                    finalDue = Dates.addYearsAnchored(finalDue, 1,
                        anchorMonth, anchorDay, feb29Pref(this))
                }
                // Normalise 29 Feb to this year's observed date.
                val dueYear = Calendar.getInstance().apply { timeInMillis = finalDue }
                    .get(Calendar.YEAR)
                if (anchorMonth == 2 && anchorDay == 29 &&
                    !Dates.isLeap(dueYear)) {
                    finalDue = Dates.addYearsAnchored(finalDue, 0, 2, 29, feb29Pref(this))
                }
            } else {
                target.put("anchorMonth", anchorMonth)
                target.put("anchorDay", anchorDay)
            }
            target.put("name", name)
            target.put("type", if (birthday) "Birthday" else type)
            target.put("date", finalDue)
            target.put("repeat", if (birthday) "yearly" else repeat)
            target.put("repeatN",
                repeatNIn.text.toString().toIntOrNull()?.coerceIn(1, 24) ?: 2)
            target.put("amount",
                if (birthday) 0.0 else amountIn.text.toString().toDoubleOrNull() ?: 0.0)
            target.put("category", if (birthday) "" else category)
            target.put("note", noteIn.text.toString().trim())
            target.put("relation", relationIn.text.toString().trim())
            target.put("birthYear", birthYear)
            target.put("headsUp", headsUpIn.text.toString().trim())
            val totalInstallments = if (!birthday && type.contains("EMI"))
                installmentsIn.text.toString().toIntOrNull()?.coerceIn(0, 600) ?: 0
            else 0
            target.put("totalInstallments", totalInstallments)
            if (target.optBoolean("finished") &&
                (totalInstallments == 0 ||
                    target.optInt("paidCount", 0) < totalInstallments)) {
                target.put("finished", false)
            }
            val advance = JSONArray()
            slots.filter { it.first }.take(3).forEach { (_, days, time) ->
                advance.put(JSONObject().apply {
                    put("days", days); put("time", time)
                })
            }
            target.put("advance", advance)
            target.put("v2", true)
            saveBills(this, items)
            TaskBillScheduler.rescheduleAll(this)
            dialog.dismiss()
            toast("Saved")
            show()
        })
        dialog.show()
    }
}
