package com.kuldeep.kddaily

import android.app.AlarmManager
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar

/**
 * Shared data / date / alarm logic for Notes, Tasks & Habits and Bill/Birthday
 * (KD Daily v2.0.0 batch C). Used by Notes.kt and Reminders.kt, and by
 * Receivers.kt through [TaskBillScheduler] + [ReminderActions] (see report).
 *
 * Storage (all in the existing "kd" SharedPreferences via [Store]):
 *  - "todos"  : legacy {id,title,done,remindAt} + new optional fields
 *               {dueAt,offsets[],priority,category,repeat,repeatN,anchorDay,
 *                anchorMonth,subtasks[{title,done}],note,createdAt,completedAt}
 *               remindAt is kept as a mirror of dueAt for the old scheduler.
 *  - "habits" : legacy {id,name,days[],remindTime} + {scheduleType,weekdays[],
 *               perWeek,target,unit,values{day:amount},skips[],freezePerWeek,createdAt}
 *  - "bills"  : legacy {id,name,type,date,repeat} + {v2,anchorDay,anchorMonth,
 *               amount,category,note,advance[{days,time}],history[{at,amount,dueFor}],
 *               paidCount,totalInstallments,finished,repeatN,birthYear,relation,headsUp}
 *               After migration "date" is the actual next due date (overdue stays
 *               overdue until paid/skipped); legacy rolling-forward happens once.
 * All new fields are optional with defaults, so old data loads without loss.
 */

// ---------------------------------------------------------------- dates ----

object Dates {
    fun dayKey(cal: Calendar): String = "%04d-%02d-%02d".format(
        cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH))

    fun dayKey(millis: Long): String =
        dayKey(Calendar.getInstance().apply { timeInMillis = millis })

    fun todayKey(): String = dayKey(Calendar.getInstance())

    fun calOfDayKey(key: String): Calendar {
        val p = key.split("-")
        return Calendar.getInstance().apply {
            set(Calendar.YEAR, p.getOrNull(0)?.toIntOrNull() ?: 1970)
            set(Calendar.MONTH, (p.getOrNull(1)?.toIntOrNull() ?: 1) - 1)
            set(Calendar.DAY_OF_MONTH, p.getOrNull(2)?.toIntOrNull() ?: 1)
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
    }

    fun startOfDay(millis: Long): Long = Calendar.getInstance().apply {
        timeInMillis = millis
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    /** Whole calendar days from [fromMillis]'s date to [toMillis]'s date. */
    fun daysBetween(fromMillis: Long, toMillis: Long): Int =
        Math.round((startOfDay(toMillis) - startOfDay(fromMillis)) / 86400000.0).toInt()

    /** ISO weekday: 1 = Monday .. 7 = Sunday. */
    fun isoDay(cal: Calendar): Int {
        val d = cal.get(Calendar.DAY_OF_WEEK) // 1=Sun .. 7=Sat
        return if (d == Calendar.SUNDAY) 7 else d - 1
    }

    fun isoWeekKey(cal: Calendar): String {
        val c = cal.clone() as Calendar
        c.firstDayOfWeek = Calendar.MONDAY
        c.minimalDaysInFirstWeek = 4
        return "${c.get(Calendar.YEAR)}-W${c.get(Calendar.WEEK_OF_YEAR)}"
    }

    fun isLeap(year: Int): Boolean = (year % 4 == 0 && year % 100 != 0) || year % 400 == 0

    /** Add [months] keeping [anchorDay] (31 Jan -> 28 Feb -> 31 Mar). Time kept. */
    fun addMonthsAnchored(millis: Long, months: Int, anchorDay: Int): Long {
        val cal = Calendar.getInstance().apply { timeInMillis = millis }
        cal.set(Calendar.DAY_OF_MONTH, 1)
        cal.add(Calendar.MONTH, months)
        val maxDay = cal.getActualMaximum(Calendar.DAY_OF_MONTH)
        cal.set(Calendar.DAY_OF_MONTH, minOf(maxOf(anchorDay, 1), maxDay))
        return cal.timeInMillis
    }

    /**
     * Same month/day [years] later. 29 Feb in a non-leap year follows
     * [feb29] ("feb28" default, or "mar1"); leap years get 29 Feb back.
     */
    fun addYearsAnchored(millis: Long, years: Int, anchorMonth: Int, anchorDay: Int,
                         feb29: String): Long {
        val cal = Calendar.getInstance().apply { timeInMillis = millis }
        val year = cal.get(Calendar.YEAR) + years
        cal.set(Calendar.YEAR, year)
        if (anchorMonth == 2 && anchorDay == 29 && !isLeap(year)) {
            if (feb29 == "mar1") {
                cal.set(Calendar.MONTH, Calendar.MARCH); cal.set(Calendar.DAY_OF_MONTH, 1)
            } else {
                cal.set(Calendar.MONTH, Calendar.FEBRUARY); cal.set(Calendar.DAY_OF_MONTH, 28)
            }
        } else {
            cal.set(Calendar.MONTH, anchorMonth - 1)
            val maxDay = cal.getActualMaximum(Calendar.DAY_OF_MONTH)
            cal.set(Calendar.DAY_OF_MONTH, minOf(maxOf(anchorDay, 1), maxDay))
        }
        return cal.timeInMillis
    }
}

fun wordCount(text: String): Int =
    if (text.isBlank()) 0 else text.trim().split(Regex("\\s+")).size

// ------------------------------------------------------------- JSON util ----

fun JSONObject.strList(key: String): MutableList<String> {
    val arr = optJSONArray(key) ?: return mutableListOf()
    return (0 until arr.length()).map { arr.optString(it) }
        .filter { it.isNotEmpty() }.toMutableList()
}

fun JSONObject.intList(key: String): MutableList<Int> {
    val arr = optJSONArray(key) ?: return mutableListOf()
    return (0 until arr.length()).map { arr.optInt(it) }.toMutableList()
}

fun JSONObject.putStrList(key: String, values: List<String>) {
    put(key, JSONArray(values))
}

fun JSONObject.putIntList(key: String, values: List<Int>) {
    put(key, JSONArray(values))
}

// ----------------------------------------------------------------- tasks ----

fun loadTasks(ctx: Context): MutableList<JSONObject> {
    val items = Store.list(ctx, "todos")
    var changed = false
    items.forEach { t ->
        if (!t.has("dueAt")) { t.put("dueAt", t.optLong("remindAt", 0)); changed = true }
        if (!t.has("offsets")) { t.putIntList("offsets", listOf(0)); changed = true }
        if (!t.has("priority")) { t.put("priority", 0); changed = true }
        if (!t.has("category")) { t.put("category", ""); changed = true }
        if (!t.has("repeat")) { t.put("repeat", "none"); changed = true }
        if (!t.has("repeatN")) { t.put("repeatN", 2); changed = true }
        if (!t.has("subtasks")) { t.put("subtasks", JSONArray()); changed = true }
        if (!t.has("note")) { t.put("note", ""); changed = true }
        if (!t.has("createdAt")) { t.put("createdAt", t.optLong("id")); changed = true }
        val due = t.optLong("dueAt", 0)
        if (due > 0 && !t.has("anchorDay")) {
            val c = Calendar.getInstance().apply { timeInMillis = due }
            t.put("anchorDay", c.get(Calendar.DAY_OF_MONTH))
            t.put("anchorMonth", c.get(Calendar.MONTH) + 1)
            changed = true
        }
        // Legacy mirror: old Scheduler reads remindAt as the reminder time.
        if (t.optLong("remindAt", 0) != due) { t.put("remindAt", due); changed = true }
    }
    if (changed) Store.saveList(ctx, "todos", items)
    return items
}

fun saveTasks(ctx: Context, items: List<JSONObject>) {
    items.forEach { it.put("remindAt", it.optLong("dueAt", 0)) }
    Store.saveList(ctx, "todos", items)
}

/**
 * Next due date for a repeating task: advance from [due] until strictly after
 * [now] (missed occurrences are skipped, time of day and anchor day kept).
 */
fun nextTaskDue(due: Long, repeat: String, repeatN: Int, anchorDay: Int,
                anchorMonth: Int, now: Long): Long {
    if (due <= 0 || repeat == "none") return due
    var next = due
    var guard = 0
    while (next <= now && guard++ < 5000) {
        next = when (repeat) {
            "daily" -> next + 86400000L
            "weekdays" -> {
                var c = Calendar.getInstance().apply { timeInMillis = next }
                do { c.add(Calendar.DAY_OF_YEAR, 1) }
                while (c.get(Calendar.DAY_OF_WEEK) == Calendar.SATURDAY ||
                    c.get(Calendar.DAY_OF_WEEK) == Calendar.SUNDAY)
                c.timeInMillis
            }
            "weekly" -> next + 7 * 86400000L
            "monthly" -> Dates.addMonthsAnchored(next, 1, anchorDay)
            "yearly" -> Dates.addYearsAnchored(next, 1, anchorMonth, anchorDay, "feb28")
            "everyN" -> next + maxOf(repeatN, 1) * 86400000L
            else -> return due
        }
    }
    return next
}

/**
 * Tick / untick a task. Completing a repeating task advances it to the next
 * occurrence (subtasks reset) and returns that date; otherwise returns 0.
 */
fun setTaskDone(ctx: Context, id: Long, checked: Boolean): Long {
    val items = loadTasks(ctx)
    val t = items.firstOrNull { it.optLong("id") == id } ?: return 0
    var nextDue = 0L
    if (checked && t.optString("repeat", "none") != "none" && t.optLong("dueAt", 0) > 0) {
        nextDue = nextTaskDue(
            t.optLong("dueAt"), t.optString("repeat"), t.optInt("repeatN", 2),
            t.optInt("anchorDay", 1), t.optInt("anchorMonth", 1),
            System.currentTimeMillis())
        t.put("dueAt", nextDue)
        t.put("done", false)
        t.put("completedAt", System.currentTimeMillis())
        val subs = t.optJSONArray("subtasks") ?: JSONArray()
        for (i in 0 until subs.length()) subs.optJSONObject(i)?.put("done", false)
    } else {
        t.put("done", checked)
        t.put("completedAt", if (checked) System.currentTimeMillis() else 0)
    }
    saveTasks(ctx, items)
    TaskBillScheduler.rescheduleAll(ctx)
    return nextDue
}

// ---------------------------------------------------------------- habits ----

fun loadHabits(ctx: Context): MutableList<JSONObject> {
    val items = Store.list(ctx, "habits")
    var changed = false
    items.forEach { h ->
        if (!h.has("days")) { h.put("days", JSONArray()); changed = true }
        if (!h.has("scheduleType")) { h.put("scheduleType", "daily"); changed = true }
        if (!h.has("weekdays")) { h.putIntList("weekdays", (1..7).toList()); changed = true }
        if (!h.has("perWeek")) { h.put("perWeek", 3); changed = true }
        if (!h.has("target")) { h.put("target", 0.0); changed = true }
        if (!h.has("unit")) { h.put("unit", ""); changed = true }
        if (!h.has("values")) { h.put("values", JSONObject()); changed = true }
        if (!h.has("skips")) { h.put("skips", JSONArray()); changed = true }
        if (!h.has("freezePerWeek")) { h.put("freezePerWeek", 0); changed = true }
        if (!h.has("createdAt")) { h.put("createdAt", h.optLong("id")); changed = true }
    }
    if (changed) Store.saveList(ctx, "habits", items)
    return items
}

fun saveHabits(ctx: Context, items: List<JSONObject>) = Store.saveList(ctx, "habits", items)

fun habitDays(h: JSONObject): MutableSet<String> = h.strList("days").toMutableSet()
fun habitSkips(h: JSONObject): MutableSet<String> = h.strList("skips").toMutableSet()

fun habitValueOn(h: JSONObject, dayKey: String): Double =
    h.optJSONObject("values")?.optDouble(dayKey, 0.0) ?: 0.0

fun habitDoneOn(h: JSONObject, dayKey: String): Boolean {
    val target = h.optDouble("target", 0.0)
    return if (target > 0) habitValueOn(h, dayKey) >= target
    else dayKey in habitDays(h)
}

/** Is the habit expected on this date? (x-per-week: any day may count.) */
fun habitScheduledOn(h: JSONObject, cal: Calendar): Boolean = when (h.optString("scheduleType", "daily")) {
    "weekdays" -> Dates.isoDay(cal) in h.intList("weekdays").toSet()
    else -> true
}

data class HabitStats(val current: Int, val best: Int, val percent30: Int,
                      val streakIsWeeks: Boolean)

fun habitStats(h: JSONObject): HabitStats {
    val today = Calendar.getInstance()
    val todayKey = Dates.dayKey(today)
    val created = h.optLong("createdAt", h.optLong("id"))
    val startCal = Calendar.getInstance().apply {
        timeInMillis = if (created > 0) created else today.timeInMillis
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }
    if (startCal.after(today)) startCal.timeInMillis = Dates.startOfDay(today.timeInMillis)
    val freeze = h.optInt("freezePerWeek", 0)

    // Last-30-days completion %.
    val percent30: Int
    if (h.optString("scheduleType") == "xweek") {
        var done = 0
        val c = Calendar.getInstance()
        repeat(30) {
            if (habitDoneOn(h, Dates.dayKey(c))) done++
            c.add(Calendar.DAY_OF_YEAR, -1)
        }
        val expected = maxOf(h.optInt("perWeek", 3), 1) * 30.0 / 7.0
        percent30 = minOf(100, Math.round(done * 100.0 / expected).toInt())
    } else {
        var scheduled = 0; var done = 0
        val c = Calendar.getInstance()
        repeat(30) {
            val key = Dates.dayKey(c)
            val pendingToday = key == todayKey && !habitDoneOn(h, key) &&
                key !in habitSkips(h)
            if (!pendingToday && habitScheduledOn(h, c) && key !in habitSkips(h) &&
                c.timeInMillis >= startCal.timeInMillis - 86400000L) {
                scheduled++
                if (habitDoneOn(h, key)) done++
            }
            c.add(Calendar.DAY_OF_YEAR, -1)
        }
        percent30 = if (scheduled == 0) 0 else Math.round(done * 100.0 / scheduled).toInt()
    }

    if (h.optString("scheduleType") == "xweek") {
        // Streak = consecutive ISO weeks meeting the per-week target.
        val perWeek = maxOf(h.optInt("perWeek", 3), 1)
        val weekStart = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            add(Calendar.DAY_OF_YEAR, -(Dates.isoDay(this) - 1))
        }
        var current = 0; var best = 0; var run = 0
        val cursor = startCal.clone() as Calendar
        cursor.add(Calendar.DAY_OF_YEAR, -(Dates.isoDay(cursor) - 1))
        var guard = 0
        while (!cursor.after(weekStart) && guard++ < 600) {
            var doneInWeek = 0; var skipInWeek = 0
            val d = cursor.clone() as Calendar
            repeat(7) {
                val key = Dates.dayKey(d)
                if (habitDoneOn(h, key)) doneInWeek++
                if (key in habitSkips(h)) skipInWeek++
                d.add(Calendar.DAY_OF_YEAR, 1)
            }
            val isCurrentWeek = cursor.timeInMillis == weekStart.timeInMillis
            val met = doneInWeek >= perWeek ||
                doneInWeek + skipInWeek >= perWeek ||
                doneInWeek >= perWeek - freeze
            when {
                met -> { run++; best = maxOf(best, run) }
                isCurrentWeek -> { /* week not over yet: run survives */ }
                else -> run = 0
            }
            if (isCurrentWeek) current = run
            cursor.add(Calendar.DAY_OF_YEAR, 7)
        }
        return HabitStats(current, best, percent30, true)
    }

    // Daily / specific-weekdays streak with skip + weekly freeze allowance.
    var run = 0; var best = 0
    val freezeUsed = mutableMapOf<String, Int>()
    val cursor = startCal.clone() as Calendar
    var guard = 0
    while (cursor.timeInMillis <= Dates.startOfDay(today.timeInMillis) && guard++ < 4000) {
        val key = Dates.dayKey(cursor)
        if (habitScheduledOn(h, cursor)) {
            when {
                habitDoneOn(h, key) -> { run++; best = maxOf(best, run) }
                key in habitSkips(h) -> { /* neutral */ }
                key == todayKey -> { /* still pending: streak survives */ }
                else -> {
                    val wk = Dates.isoWeekKey(cursor)
                    val used = freezeUsed[wk] ?: 0
                    if (used < freeze) freezeUsed[wk] = used + 1 else run = 0
                }
            }
        }
        cursor.add(Calendar.DAY_OF_YEAR, 1)
    }
    return HabitStats(run, best, percent30, false)
}

/** Set today's progress. Boolean habits use 1/0; measurable use the amount. */
fun setHabitToday(ctx: Context, id: Long, amount: Double) {
    val items = loadHabits(ctx)
    val h = items.firstOrNull { it.optLong("id") == id } ?: return
    val key = Dates.todayKey()
    val target = h.optDouble("target", 0.0)
    if (target > 0) {
        val values = h.optJSONObject("values") ?: JSONObject()
        if (amount <= 0) values.remove(key) else values.put(key, amount)
        h.put("values", values)
        val days = habitDays(h)
        if (amount >= target) days.add(key) else days.remove(key)
        h.putStrList("days", days.sorted())
    } else {
        val days = habitDays(h)
        if (amount > 0) days.add(key) else days.remove(key)
        h.putStrList("days", days.sorted())
    }
    if (habitDoneOn(h, key)) {
        val skips = habitSkips(h); skips.remove(key); h.putStrList("skips", skips.sorted())
    }
    saveHabits(ctx, items)
    TaskBillScheduler.rescheduleAll(ctx)
}

fun setHabitSkipToday(ctx: Context, id: Long, skip: Boolean) {
    val items = loadHabits(ctx)
    val h = items.firstOrNull { it.optLong("id") == id } ?: return
    val skips = habitSkips(h)
    if (skip) skips.add(Dates.todayKey()) else skips.remove(Dates.todayKey())
    h.putStrList("skips", skips.sorted())
    saveHabits(ctx, items)
    TaskBillScheduler.rescheduleAll(ctx)
}

// ----------------------------------------------------------------- bills ----

fun isBirthday(b: JSONObject): Boolean = b.optString("type") == "Birthday"

fun feb29Pref(ctx: Context): String =
    ctx.getSharedPreferences("kd", Context.MODE_PRIVATE)
        .getString("birthday_feb29", "feb28") ?: "feb28"

/** One cycle after [fromDue]; null for one-time / finished items. */
fun advanceBillDate(ctx: Context, b: JSONObject, fromDue: Long): Long? {
    val anchorDay = b.optInt("anchorDay", 1)
    val anchorMonth = b.optInt("anchorMonth", 1)
    return when {
        isBirthday(b) -> Dates.addYearsAnchored(fromDue, 1, anchorMonth, anchorDay, feb29Pref(ctx))
        b.optString("repeat", "monthly") == "monthly" ->
            Dates.addMonthsAnchored(fromDue, 1, anchorDay)
        b.optString("repeat") == "everyN" ->
            Dates.addMonthsAnchored(fromDue, maxOf(b.optInt("repeatN", 2), 1), anchorDay)
        b.optString("repeat") == "yearly" ->
            Dates.addYearsAnchored(fromDue, 1, anchorMonth, anchorDay, feb29Pref(ctx))
        else -> null
    }
}

fun loadBills(ctx: Context): MutableList<JSONObject> {
    val items = Store.list(ctx, "bills")
    var changed = false
    val now = System.currentTimeMillis()
    items.forEach { b ->
        val date = b.optLong("date", 0)
        if (!b.has("anchorDay") && date > 0) {
            val c = Calendar.getInstance().apply { timeInMillis = date }
            b.put("anchorDay", c.get(Calendar.DAY_OF_MONTH))
            b.put("anchorMonth", c.get(Calendar.MONTH) + 1)
            changed = true
        }
        if (!b.has("amount")) { b.put("amount", 0.0); changed = true }
        if (!b.has("category")) {
            b.put("category", if (b.optString("type").contains("EMI")) "EMI" else "")
            changed = true
        }
        if (!b.has("note")) { b.put("note", ""); changed = true }
        if (!b.has("advance")) {
            val c = Calendar.getInstance().apply { timeInMillis = date }
            val time = "%02d:%02d".format(
                c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE))
            b.put("advance", JSONArray().put(JSONObject().apply {
                put("days", 0); put("time", time)
            }))
            changed = true
        }
        if (!b.has("history")) { b.put("history", JSONArray()); changed = true }
        if (!b.has("paidCount")) { b.put("paidCount", 0); changed = true }
        if (!b.has("totalInstallments")) { b.put("totalInstallments", 0); changed = true }
        if (!b.has("finished")) { b.put("finished", false); changed = true }
        if (!b.has("repeatN")) { b.put("repeatN", 2); changed = true }
        if (!b.has("birthYear")) { b.put("birthYear", 0); changed = true }
        if (!b.has("relation")) { b.put("relation", ""); changed = true }
        if (!b.has("headsUp")) { b.put("headsUp", ""); changed = true }
        if (!b.has("createdAt")) { b.put("createdAt", b.optLong("id")); changed = true }
        if (!b.optBoolean("v2")) {
            // Legacy semantics: "date" was the first occurrence and the old
            // scheduler rolled it forward. Do that roll once, then "date"
            // becomes the real next due date (overdue stays overdue).
            var due = date
            var guard = 0
            while (due in 1..now && guard++ < 600) {
                due = advanceBillDate(ctx, b, due) ?: break
            }
            if (due != date) b.put("date", due)
            b.put("v2", true)
            changed = true
        }
    }
    if (changed) Store.saveList(ctx, "bills", items)
    return items
}

fun saveBills(ctx: Context, items: List<JSONObject>) = Store.saveList(ctx, "bills", items)

fun daysLeftText(due: Long): String {
    val d = Dates.daysBetween(System.currentTimeMillis(), due)
    return when {
        d < -1 -> "Overdue ${-d} days"
        d == -1 -> "Overdue 1 day"
        d == 0 -> "Due today"
        d == 1 -> "Due tomorrow"
        else -> "Due in $d days"
    }
}

/**
 * Mark the current occurrence paid: history entry, EMI count, optional
 * Expense entry, next due date (or finished). Returns a short message.
 */
fun markBillPaid(ctx: Context, id: Long, paidAmount: Double, addToExpense: Boolean): String {
    val items = loadBills(ctx)
    val b = items.firstOrNull { it.optLong("id") == id } ?: return ""
    val dueFor = b.optLong("date", 0)
    val history = b.optJSONArray("history") ?: JSONArray()
    history.put(JSONObject().apply {
        put("at", System.currentTimeMillis())
        put("amount", paidAmount)
        put("dueFor", dueFor)
    })
    b.put("history", history)
    val paidCount = b.optInt("paidCount", 0) + 1
    b.put("paidCount", paidCount)

    if (addToExpense && paidAmount > 0 && !isBirthday(b)) {
        val expenses = Store.list(ctx, "expenses")
        val expenseCats = listOf("Food", "Travel", "Shopping", "Bills", "Health", "Salary", "Other")
        expenses.add(0, JSONObject().apply {
            put("id", System.currentTimeMillis())
            put("amount", paidAmount)
            put("income", false)
            put("type", "expense")
            put("account", "Cash")
            put("category", if (b.optString("category") in expenseCats)
                b.optString("category") else "Bills")
            put("note", b.optString("name"))
            put("at", System.currentTimeMillis())
        })
        Store.saveList(ctx, "expenses", expenses)
    }

    val total = b.optInt("totalInstallments", 0)
    val next = advanceBillDate(ctx, b, dueFor)
    val message: String
    if ((total > 0 && paidCount >= total) || next == null) {
        b.put("finished", true)
        message = if (total > 0) "All $total installments paid" else "Marked paid"
    } else {
        b.put("date", next)
        message = "Paid. Next due ${fmtDay(next)}"
    }
    saveBills(ctx, items)
    TaskBillScheduler.rescheduleAll(ctx)
    return message
}

/** Skip this occurrence (bill cycle or birthday year) without deleting. */
fun skipBillOccurrence(ctx: Context, id: Long): String {
    val items = loadBills(ctx)
    val b = items.firstOrNull { it.optLong("id") == id } ?: return ""
    val next = advanceBillDate(ctx, b, b.optLong("date", 0))
    val message: String
    if (next == null) {
        b.put("finished", true)
        message = "Skipped"
    } else {
        b.put("date", next)
        b.put("skipCount", b.optInt("skipCount", 0) + 1)
        message = "Skipped. Next ${fmtDay(next)}"
    }
    saveBills(ctx, items)
    TaskBillScheduler.rescheduleAll(ctx)
    return message
}

// -------------------------------------------------------------- scheduler ----

/**
 * Alarm scheduling for tasks / habits / bills with notification-action extras.
 * Alarm-id ranges keep the legacy slot-0 ids so old alarms get cancelled:
 * task 100000+h (+2000000+h), bill 200000+h (+2800000+h, +3600000+h),
 * habit 300000+h, snoozes 4400000+h / 5200000+h / 6000000+h (h = id % 800000).
 */
object TaskBillScheduler {
    private fun h(id: Long): Int = (id % 800000).toInt()
    fun taskAlarmId(id: Long, slot: Int) = if (slot == 0) 100000 + h(id) else 2000000 + h(id)
    fun billAlarmId(id: Long, slot: Int) = when (slot) {
        0 -> 200000 + h(id); 1 -> 2800000 + h(id); else -> 3600000 + h(id)
    }
    fun habitAlarmId(id: Long) = 300000 + h(id)
    fun snoozeAlarmId(kind: String, id: Long) = when (kind) {
        "task" -> 4400000 + h(id)
        "habit" -> 5200000 + h(id)
        else -> 6000000 + h(id)
    }

    /** Like Remind.schedule, plus kind/entityId extras for notification actions. */
    fun scheduleAlarm(ctx: Context, alarmId: Int, atMillis: Long, title: String,
                      text: String, kind: String, entityId: Long) {
        if (atMillis <= System.currentTimeMillis()) return
        Remind.ensureChannel(ctx)
        val intent = Intent(ctx, AlarmReceiver::class.java).apply {
            putExtra("id", alarmId); putExtra("title", title); putExtra("text", text)
            putExtra("kind", kind); putExtra("entityId", entityId)
        }
        val pi = PendingIntent.getBroadcast(
            ctx, alarmId, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val am = ctx.getSystemService(AlarmManager::class.java)
        try {
            if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pi)
            }
        } catch (e: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pi)
        }
    }

    fun cancelTask(ctx: Context, id: Long) {
        Remind.cancel(ctx, taskAlarmId(id, 0)); Remind.cancel(ctx, taskAlarmId(id, 1))
        Remind.cancel(ctx, snoozeAlarmId("task", id))
    }

    fun cancelHabit(ctx: Context, id: Long) {
        Remind.cancel(ctx, habitAlarmId(id)); Remind.cancel(ctx, snoozeAlarmId("habit", id))
    }

    fun cancelBill(ctx: Context, id: Long) {
        for (slot in 0..2) Remind.cancel(ctx, billAlarmId(id, slot))
        Remind.cancel(ctx, snoozeAlarmId("bill", id))
    }

    fun rescheduleAll(ctx: Context) {
        val now = System.currentTimeMillis()

        loadTasks(ctx).forEach { t ->
            val id = t.optLong("id")
            Remind.cancel(ctx, taskAlarmId(id, 0)); Remind.cancel(ctx, taskAlarmId(id, 1))
            val due = t.optLong("dueAt", 0)
            if (!t.optBoolean("done") && due > 0) {
                t.intList("offsets").distinct().take(2).forEachIndexed { slot, offsetMin ->
                    val at = due - offsetMin * 60000L
                    if (at > now) scheduleAlarm(
                        ctx, taskAlarmId(id, slot), at, "Task reminder",
                        t.optString("title"), "task", id)
                }
            }
        }

        loadHabits(ctx).forEach { habit ->
            val id = habit.optLong("id")
            Remind.cancel(ctx, habitAlarmId(id))
            val time = habit.optString("remindTime", "")
            if (!time.contains(":")) return@forEach
            val hour = time.split(":")[0].toIntOrNull() ?: 9
            val minute = time.split(":")[1].toIntOrNull() ?: 0
            // Next day (within 2 weeks) the habit is scheduled, not done and
            // not skipped, with the reminder time still ahead.
            for (add in 0..14) {
                val cal = Calendar.getInstance().apply {
                    add(Calendar.DAY_OF_YEAR, add)
                    set(Calendar.HOUR_OF_DAY, hour); set(Calendar.MINUTE, minute)
                    set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
                }
                val key = Dates.dayKey(cal)
                val eligible = habitScheduledOn(habit, cal) &&
                    !habitDoneOn(habit, key) && key !in habitSkips(habit) &&
                    (habit.optString("scheduleType") != "xweek" || run {
                        // x-per-week: only remind while this week's target is unmet.
                        val monday = (cal.clone() as Calendar).apply {
                            add(Calendar.DAY_OF_YEAR, -(Dates.isoDay(this) - 1))
                        }
                        var doneInWeek = 0
                        val d = monday.clone() as Calendar
                        repeat(7) {
                            if (habitDoneOn(habit, Dates.dayKey(d))) doneInWeek++
                            d.add(Calendar.DAY_OF_YEAR, 1)
                        }
                        doneInWeek < maxOf(habit.optInt("perWeek", 3), 1)
                    })
                if (eligible && cal.timeInMillis > now) {
                    scheduleAlarm(ctx, habitAlarmId(id), cal.timeInMillis,
                        "Habit reminder", habit.optString("name"), "habit", id)
                    break
                }
            }
        }

        loadBills(ctx).forEach { b ->
            val id = b.optLong("id")
            for (slot in 0..2) Remind.cancel(ctx, billAlarmId(id, slot))
            if (b.optBoolean("finished")) return@forEach
            val due = b.optLong("date", 0)
            if (due <= 0) return@forEach
            val kind = if (isBirthday(b)) "birthday" else "bill"
            val advance = b.optJSONArray("advance") ?: JSONArray()
            for (slot in 0 until minOf(advance.length(), 3)) {
                val a = advance.optJSONObject(slot) ?: continue
                val daysBefore = a.optInt("days", 0)
                val timeParts = a.optString("time", "09:00").split(":")
                val cal = Calendar.getInstance().apply {
                    timeInMillis = due
                    add(Calendar.DAY_OF_YEAR, -daysBefore)
                    set(Calendar.HOUR_OF_DAY, timeParts.getOrNull(0)?.toIntOrNull() ?: 9)
                    set(Calendar.MINUTE, timeParts.getOrNull(1)?.toIntOrNull() ?: 0)
                    set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
                }
                if (cal.timeInMillis <= now) continue
                val text = buildString {
                    append(b.optString("name"))
                    if (isBirthday(b)) {
                        val birthYear = b.optInt("birthYear", 0)
                        if (birthYear > 0) {
                            val dueYear = Calendar.getInstance().apply { timeInMillis = due }
                                .get(Calendar.YEAR)
                            append(" · turning ${dueYear - birthYear}")
                        }
                        append(" · ").append(daysLeftText(due).lowercase())
                        if (b.optString("headsUp").isNotEmpty())
                            append(" · ").append(b.optString("headsUp"))
                    } else {
                        if (b.optDouble("amount", 0.0) > 0)
                            append(" · ").append(money(b.optDouble("amount")))
                        append(" · ").append(daysLeftText(due).lowercase())
                    }
                }
                scheduleAlarm(ctx, billAlarmId(id, slot), cal.timeInMillis,
                    if (isBirthday(b)) "Birthday reminder" else "Bill reminder",
                    text, kind, id)
            }
        }
    }
}

// ------------------------------------------------------- notification acts ----

/**
 * Notification actions. AlarmReceiver only needs two hooks:
 *  1. at the top of onReceive: if (ReminderActions.handle(ctx, intent)) return
 *  2. when building the notification:
 *     ReminderActions.addActions(ctx, builder, kind, entityId, id)
 *     and use ReminderActions.openIntent(ctx, kind) for the tap intent.
 * Action intents carry action=[ACTION], kind, entityId, op, notifId.
 */
object ReminderActions {
    const val ACTION = "com.kuldeep.kddaily.action.REMINDER"

    fun openIntent(ctx: Context, kind: String?): Intent = when (kind) {
        "task", "habit" -> Intent(ctx, TodoActivity::class.java)
        "bill", "birthday" -> Intent(ctx, BillActivity::class.java)
        else -> Intent(ctx, MainActivity::class.java)
    }.apply { flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP }

    private fun opsFor(kind: String): List<Pair<String, String>> = when (kind) {
        "task" -> listOf("done" to "Done", "snooze1h" to "Snooze 1 hour",
            "tomorrow" to "Tomorrow")
        "habit" -> listOf("done" to "Done", "snooze1h" to "Snooze 1 hour")
        "bill" -> listOf("paid" to "Paid", "snoozeTomorrow" to "Snooze tomorrow")
        "birthday" -> listOf("done" to "Done", "snoozeTomorrow" to "Snooze tomorrow")
        else -> emptyList()
    }

    fun addActions(ctx: Context, builder: Notification.Builder, kind: String?,
                   entityId: Long, notifId: Int) {
        if (kind == null || entityId == 0L) return
        val kindBase = when (kind) {
            "task" -> 10000000; "habit" -> 20000000
            "bill" -> 30000000; else -> 40000000
        }
        opsFor(kind).forEachIndexed { index, (op, label) ->
            val intent = Intent(ctx, AlarmReceiver::class.java).apply {
                action = ACTION
                data = Uri.parse("kd://reminder/$kind/$entityId/$op")
                putExtra("kind", kind); putExtra("entityId", entityId)
                putExtra("op", op); putExtra("notifId", notifId)
            }
            val pi = PendingIntent.getBroadcast(
                ctx, kindBase + (entityId % 800000).toInt() * 10 + index, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            @Suppress("DEPRECATION")
            builder.addAction(0, label, pi)
        }
    }

    /** Returns true when the intent was a notification action (handled here). */
    fun handle(ctx: Context, intent: Intent): Boolean {
        if (intent.action != ACTION) return false
        val kind = intent.getStringExtra("kind") ?: return true
        val entityId = intent.getLongExtra("entityId", 0)
        val op = intent.getStringExtra("op") ?: return true
        val notifId = intent.getIntExtra("notifId", 0)
        if (notifId != 0) {
            ctx.getSystemService(android.app.NotificationManager::class.java).cancel(notifId)
        }
        when (op) {
            "done" -> when (kind) {
                "task" -> setTaskDone(ctx, entityId, true)
                "habit" -> {
                    val habit = loadHabits(ctx).firstOrNull { it.optLong("id") == entityId }
                    val target = habit?.optDouble("target", 0.0) ?: 0.0
                    setHabitToday(ctx, entityId, if (target > 0) target else 1.0)
                }
                "birthday" -> skipBillOccurrence(ctx, entityId)
            }
            "paid" -> {
                val bill = loadBills(ctx).firstOrNull { it.optLong("id") == entityId }
                val addExpense = ctx.getSharedPreferences("kd", Context.MODE_PRIVATE)
                    .getBoolean("bill_paid_add_expense", false)
                if (bill != null) markBillPaid(
                    ctx, entityId, bill.optDouble("amount", 0.0), addExpense)
            }
            "snooze1h", "tomorrow", "snoozeTomorrow" -> {
                val at = if (op == "snooze1h") {
                    System.currentTimeMillis() + 3600000L
                } else {
                    Calendar.getInstance().apply {
                        add(Calendar.DAY_OF_YEAR, 1)
                        set(Calendar.HOUR_OF_DAY, 9); set(Calendar.MINUTE, 0)
                        set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
                    }.timeInMillis
                }
                val (title, text) = entityTitleText(ctx, kind, entityId)
                TaskBillScheduler.scheduleAlarm(
                    ctx, TaskBillScheduler.snoozeAlarmId(kind, entityId),
                    at, title, text, kind, entityId)
            }
        }
        TaskBillScheduler.rescheduleAll(ctx)
        return true
    }

    private fun entityTitleText(ctx: Context, kind: String, entityId: Long): Pair<String, String> =
        when (kind) {
            "task" -> "Task reminder" to
                (loadTasks(ctx).firstOrNull { it.optLong("id") == entityId }
                    ?.optString("title") ?: "")
            "habit" -> "Habit reminder" to
                (loadHabits(ctx).firstOrNull { it.optLong("id") == entityId }
                    ?.optString("name") ?: "")
            "birthday" -> "Birthday reminder" to
                (loadBills(ctx).firstOrNull { it.optLong("id") == entityId }
                    ?.optString("name") ?: "")
            else -> "Bill reminder" to
                (loadBills(ctx).firstOrNull { it.optLong("id") == entityId }
                    ?.optString("name") ?: "")
        }
}
