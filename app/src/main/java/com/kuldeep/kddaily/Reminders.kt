package com.kuldeep.kddaily

import android.app.Activity
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.graphics.Paint
import android.os.Bundle
import android.widget.CheckBox
import android.widget.LinearLayout
import org.json.JSONObject
import java.util.Calendar

class TodoActivity : Activity() {
    private lateinit var body: LinearLayout
    private var remindAt: Long = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        body = screen("To-do + Reminder", "Plan tasks, get reminded on time")
        show()
    }

    private fun show() {
        body.removeAllViews()
        remindAt = 0
        body.addView(sectionTitle("New task").apply { setPadding(0, 0, 0, dp(8)) })
        val titleIn = input("What needs doing? e.g. Pay electricity bill")
        val remindLabel = label("Reminder: not set", 14f, color = Theme.sub(this))
        body.addView(titleIn)
        body.addView(remindLabel)
        body.addView(btn("Set reminder time", Theme.accent2) {
            val now = Calendar.getInstance()
            DatePickerDialog(this, { _, y, m, d ->
                TimePickerDialog(this, { _, h, min ->
                    val cal = Calendar.getInstance().apply {
                        set(y, m, d, h, min, 0); set(Calendar.MILLISECOND, 0)
                    }
                    remindAt = cal.timeInMillis
                    remindLabel.text = "Reminder: ${fmtDate(remindAt)}"
                }, now.get(Calendar.HOUR_OF_DAY), now.get(Calendar.MINUTE), false).show()
            }, now.get(Calendar.YEAR), now.get(Calendar.MONTH), now.get(Calendar.DAY_OF_MONTH)).show()
        })
        body.addView(btn("Add task") {
            val t = titleIn.text.toString().trim()
            if (t.isEmpty()) { toast("Write the task first"); return@btn }
            val items = Store.list(this, "todos")
            val id = System.currentTimeMillis()
            items.add(0, JSONObject().apply {
                put("id", id); put("title", t); put("done", false); put("remindAt", remindAt)
            })
            Store.saveList(this, "todos", items)
            if (remindAt > System.currentTimeMillis()) {
                Remind.schedule(this, 100000 + (id % 800000).toInt(), remindAt, "To-do Reminder", t)
            }
            toast("Task added"); show()
        })

        val items = Store.list(this, "todos")
            .sortedWith(compareBy({ it.optBoolean("done") }, { -it.optLong("id") }))
        body.addView(sectionTitle("Your tasks (${items.count { !it.optBoolean("done") }} open)"))
        if (items.isEmpty()) body.addView(emptyState("todo", "All clear",
            "No tasks right now. Add one above when something comes up."))
        items.forEach { t ->
            val c = card()
            val check = CheckBox(this).apply {
                text = t.optString("title"); textSize = 16f
                setTextColor(Theme.text(this@TodoActivity))
                buttonTintList = android.content.res.ColorStateList.valueOf(
                    Theme.primary(this@TodoActivity))
                isChecked = t.optBoolean("done")
                if (isChecked) paintFlags = paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
                setOnCheckedChangeListener { _, checked ->
                    val all = Store.list(this@TodoActivity, "todos")
                    all.firstOrNull { it.optLong("id") == t.optLong("id") }?.put("done", checked)
                    Store.saveList(this@TodoActivity, "todos", all)
                    if (checked) Remind.cancel(this@TodoActivity, 100000 + (t.optLong("id") % 800000).toInt())
                    show()
                }
            }
            c.addView(check)
            val at = t.optLong("remindAt", 0)
            if (at > 0) c.addView(label("Reminder: ${fmtDate(at)}", 13f, color = Theme.sub(this)))
            c.addView(row(smallBtn("Delete", Theme.danger) {
                Remind.cancel(this, 100000 + (t.optLong("id") % 800000).toInt())
                Store.saveList(this, "todos",
                    Store.list(this, "todos").filter { it.optLong("id") != t.optLong("id") })
                show()
            }))
            body.addView(c)
        }
    }
}

class BillActivity : Activity() {
    private lateinit var body: LinearLayout
    private var date: Long = 0
    private var type = "Bill"
    private var repeat = "monthly"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        body = screen("Bill / Birthday Reminder", "Important dates, remembered for you")
        show()
    }

    private fun repeatLabel(r: String) = when (r) {
        "monthly" -> "Every month"; "yearly" -> "Every year"; else -> "Once"
    }

    private fun show() {
        body.removeAllViews()
        date = 0; type = "Bill"; repeat = "monthly"
        body.addView(sectionTitle("New reminder").apply { setPadding(0, 0, 0, dp(8)) })
        val nameIn = input("Name, e.g. Electricity bill or Rahul's birthday")
        body.addView(nameIn)

        val typeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val repeatRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val info = label("", 14f, color = Theme.sub(this))
        fun renderSelectors() {
            typeRow.removeAllViews()
            listOf("Bill", "Birthday", "EMI / Recharge").forEach { t ->
                typeRow.addView(chip(t, type == t) {
                    type = t
                    if (t == "Birthday") repeat = "yearly"
                    renderSelectors()
                })
            }
            repeatRow.removeAllViews()
            listOf("monthly" to "Every month", "yearly" to "Every year", "none" to "Once")
                .forEach { (value, text) ->
                    repeatRow.addView(chip(text, repeat == value) { repeat = value; renderSelectors() })
                }
            info.text = "$type \u00B7 ${repeatLabel(repeat)} \u00B7 " +
                if (date > 0) fmtDate(date) else "date not chosen"
        }
        body.addView(typeRow)
        body.addView(repeatRow)
        body.addView(info)
        renderSelectors()

        body.addView(btn("Choose date and time", Theme.accent2) {
            val now = Calendar.getInstance()
            DatePickerDialog(this, { _, y, m, d ->
                TimePickerDialog(this, { _, h, min ->
                    date = Calendar.getInstance().apply {
                        set(y, m, d, h, min, 0); set(Calendar.MILLISECOND, 0)
                    }.timeInMillis
                    renderSelectors()
                }, 9, 0, false).show()
            }, now.get(Calendar.YEAR), now.get(Calendar.MONTH), now.get(Calendar.DAY_OF_MONTH)).show()
        })
        body.addView(btn("Add reminder") {
            val name = nameIn.text.toString().trim()
            if (name.isEmpty()) { toast("Enter a name first"); return@btn }
            if (date == 0L) { toast("Choose a date"); return@btn }
            val id = System.currentTimeMillis()
            val items = Store.list(this, "bills")
            items.add(JSONObject().apply {
                put("id", id); put("name", name); put("type", type)
                put("date", date); put("repeat", repeat)
            })
            Store.saveList(this, "bills", items)
            Scheduler.rescheduleAll(this)
            toast("Reminder added"); show()
        })

        val items = Store.list(this, "bills")
            .sortedBy { Scheduler.nextOccurrence(it.optLong("date"), it.optString("repeat", "none")) }
        body.addView(sectionTitle("Upcoming (${items.size})"))
        if (items.isEmpty()) body.addView(emptyState("bill", "No reminders yet",
            "Add a bill, birthday or recharge date and we will remind you."))
        items.forEach { b ->
            val c = card()
            c.addView(label(b.optString("name"), 16f, bold = true))
            val next = Scheduler.nextOccurrence(b.optLong("date"), b.optString("repeat", "none"))
            c.addView(label(
                "${b.optString("type")} \u00B7 Next: ${fmtDate(next)} \u00B7 " +
                    repeatLabel(b.optString("repeat")).lowercase(),
                13f, color = Theme.sub(this)
            ))
            c.addView(row(smallBtn("Delete", Theme.danger) {
                Remind.cancel(this, 200000 + (b.optLong("id") % 800000).toInt())
                Store.saveList(this, "bills",
                    Store.list(this, "bills").filter { it.optLong("id") != b.optLong("id") })
                show()
            }))
            body.addView(c)
        }
    }
}

class HabitActivity : Activity() {
    private lateinit var body: LinearLayout
    private var remindTime = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        body = screen("Habit Tracker", "Tick daily, build your streak")
        show()
    }

    private fun today(): String {
        val c = Calendar.getInstance()
        return "%04d-%02d-%02d".format(c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH))
    }

    private fun streak(days: Set<String>): Int {
        var count = 0
        val cal = Calendar.getInstance()
        fun key(c: Calendar) = "%04d-%02d-%02d".format(
            c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH))
        if (key(cal) !in days) cal.add(Calendar.DAY_OF_YEAR, -1)
        while (key(cal) in days) { count++; cal.add(Calendar.DAY_OF_YEAR, -1) }
        return count
    }

    private fun show() {
        body.removeAllViews()
        remindTime = ""
        body.addView(sectionTitle("New habit").apply { setPadding(0, 0, 0, dp(8)) })
        val nameIn = input("Habit, e.g. 30 minutes of exercise")
        val info = label("Daily reminder: not set", 14f, color = Theme.sub(this))
        body.addView(nameIn); body.addView(info)
        body.addView(btn("Set daily reminder (optional)", Theme.accent2) {
            TimePickerDialog(this, { _, h, min ->
                remindTime = "%02d:%02d".format(h, min)
                info.text = "Daily reminder: $remindTime"
            }, 9, 0, false).show()
        })
        body.addView(btn("Add habit") {
            val name = nameIn.text.toString().trim()
            if (name.isEmpty()) { toast("Write the habit first"); return@btn }
            val items = Store.list(this, "habits")
            items.add(JSONObject().apply {
                put("id", System.currentTimeMillis()); put("name", name)
                put("days", org.json.JSONArray()); put("remindTime", remindTime)
            })
            Store.saveList(this, "habits", items)
            Scheduler.rescheduleAll(this)
            toast("Habit added"); show()
        })

        val items = Store.list(this, "habits")
        body.addView(sectionTitle("Your habits (${items.size})"))
        if (items.isEmpty()) body.addView(emptyState("habit", "No habits yet",
            "Add a habit above and tick it off every day."))
        items.forEach { h ->
            val daysArr = h.optJSONArray("days") ?: org.json.JSONArray()
            val days = (0 until daysArr.length()).map { daysArr.optString(it) }.toSet()
            val doneToday = today() in days
            val c = card()
            c.addView(label(h.optString("name"), 16f, bold = true))
            c.addView(label(
                "Streak: ${streak(days)} days \u00B7 Total: ${days.size} days" +
                    if (h.optString("remindTime").isNotEmpty()) " \u00B7 Reminder ${h.optString("remindTime")}" else "",
                13f, color = Theme.sub(this)
            ))
            c.addView(row(
                smallBtn(if (doneToday) "Done today" else "Tick today",
                    if (doneToday) Theme.accent2 else Theme.accent) {
                    val all = Store.list(this, "habits")
                    val item = all.firstOrNull { it.optLong("id") == h.optLong("id") }
                    if (item != null) {
                        val arr = item.optJSONArray("days") ?: org.json.JSONArray()
                        val set = (0 until arr.length()).map { arr.optString(it) }.toMutableSet()
                        if (today() in set) set.remove(today()) else set.add(today())
                        item.put("days", org.json.JSONArray(set.toList()))
                        Store.saveList(this, "habits", all)
                    }
                    show()
                },
                smallBtn("Delete", Theme.danger) {
                    Remind.cancel(this, 300000 + (h.optLong("id") % 800000).toInt())
                    Store.saveList(this, "habits",
                        Store.list(this, "habits").filter { it.optLong("id") != h.optLong("id") })
                    show()
                }
            ))
            body.addView(c)
        }
    }
}
