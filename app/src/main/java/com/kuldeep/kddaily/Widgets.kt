package com.kuldeep.kddaily

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.widget.RemoteViews

/**
 * Home-screen widgets (AppWidgetProvider + RemoteViews, zero dependencies).
 *
 * Data comes from the existing Store (todos / habits / bills / expenses) via
 * [TodaySummary]. Password Wallet and Secure Notes data is NEVER shown here.
 *
 * Timer widget reads the Timer tool's persisted state:
 *  - "timer_state"          "idle" | "running" | "paused" | "finished"
 *  - "timer_deadline_wall"  Long, epoch ms when a running timer ends
 *  - "timer_remaining_ms"   Long, ms left when paused
 *  - "timer_label"          String, optional timer name
 * (Legacy keys "timer_deadline" / "timer_paused_remaining" are read as fallback.)
 * After changing any of these, call [WidgetUpdater.updateAll].
 *
 * Manifest entries needed are listed in the batch report (receivers +
 * android.appwidget.provider meta-data for each provider below).
 */
object WidgetUpdater {
    /** Refresh every KD Daily widget. Safe to call from anywhere, any time. */
    fun updateAll(ctx: Context) {
        try {
            val manager = AppWidgetManager.getInstance(ctx) ?: return
            listOf(
                TodayWidgetProvider::class.java,
                QuickNoteWidgetProvider::class.java,
                ExpenseWidgetProvider::class.java,
                TimerWidgetProvider::class.java
            ).forEach { cls ->
                val ids = manager.getAppWidgetIds(ComponentName(ctx, cls))
                if (ids.isNotEmpty()) {
                    val intent = Intent(ctx, cls).apply {
                        action = AppWidgetManager.ACTION_APPWIDGET_UPDATE
                        putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids)
                    }
                    ctx.sendBroadcast(intent)
                }
            }
        } catch (e: Exception) { /* widgets are optional */ }
    }
}

private fun widgetBackground(ctx: Context): Int =
    if (Theme.night(ctx)) R.drawable.widget_bg_dark else R.drawable.widget_bg_light

private fun openAppIntent(ctx: Context, cls: Class<*>, quickAdd: String? = null,
                          requestCode: Int): PendingIntent {
    val intent = Intent(ctx, cls).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        if (quickAdd != null) putExtra("quick_add", quickAdd)
        // Distinct data URI so extras are not merged across PendingIntents.
        data = Uri.parse("kddaily://open/${cls.simpleName}/${quickAdd ?: "main"}")
    }
    return PendingIntent.getActivity(
        ctx, requestCode, intent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )
}

private fun styleWidget(ctx: Context, views: RemoteViews, rootId: Int,
                        titleIds: List<Int>, subIds: List<Int>) {
    views.setInt(rootId, "setBackgroundResource", widgetBackground(ctx))
    titleIds.forEach { views.setTextColor(it, Theme.text(ctx)) }
    subIds.forEach { views.setTextColor(it, Theme.sub(ctx)) }
}

// ---------------------------------------------------------------------------
// Today widget: task/habit summary + tick today's habits right from Home.
// ---------------------------------------------------------------------------
class TodayWidgetProvider : AppWidgetProvider() {
    companion object {
        const val ACTION_TICK_HABIT = "com.kuldeep.kddaily.WIDGET_TICK_HABIT"
        const val EXTRA_HABIT_ID = "habit_id"
    }

    override fun onUpdate(ctx: Context, manager: AppWidgetManager, ids: IntArray) {
        ids.forEach { id -> manager.updateAppWidget(id, buildViews(ctx)) }
    }

    override fun onReceive(ctx: Context, intent: Intent) {
        super.onReceive(ctx, intent)
        if (intent.action == ACTION_TICK_HABIT) {
            val habitId = intent.getLongExtra(EXTRA_HABIT_ID, -1)
            if (habitId > 0) tickHabit(ctx, habitId)
            WidgetUpdater.updateAll(ctx)
        }
    }

    private fun tickHabit(ctx: Context, habitId: Long) {
        val today = TodaySummary.todayKey()
        val all = Store.list(ctx, "habits")
        val item = all.firstOrNull { it.optLong("id") == habitId } ?: return
        val arr = item.optJSONArray("days") ?: org.json.JSONArray()
        val days = (0 until arr.length()).map { arr.optString(it) }.toMutableSet()
        if (today in days) days.remove(today) else days.add(today)
        item.put("days", org.json.JSONArray(days.toList()))
        Store.saveList(ctx, "habits", all)
    }

    private fun buildViews(ctx: Context): RemoteViews {
        val views = RemoteViews(ctx.packageName, R.layout.widget_today)
        val s = TodaySummary.compute(ctx)
        styleWidget(ctx, views, R.id.widget_today_root,
            listOf(R.id.widget_today_title, R.id.widget_today_summary),
            listOf(R.id.widget_today_next))

        val taskPart = when {
            s.dueToday > 0 && s.overdue > 0 -> "${s.dueToday} due · ${s.overdue} overdue"
            s.dueToday > 0 -> "${s.dueToday} task${if (s.dueToday == 1) "" else "s"} due today"
            s.overdue > 0 -> "${s.overdue} overdue"
            s.openTasks > 0 -> "${s.openTasks} open tasks"
            else -> "All tasks clear"
        }
        val habitPart = if (s.habitsTotal == 0) "No habits"
            else "Habits ${s.habitsDone}/${s.habitsTotal}"
        views.setTextViewText(R.id.widget_today_summary, "$taskPart · $habitPart")
        views.setTextViewText(R.id.widget_today_next,
            if (s.nextName == null) "Nothing coming up"
            else "Next: ${s.nextName} · ${TodaySummary.whenLabel(s.nextAt)}")

        // Up to 3 habit rows with a tick button (broadcast back to this provider).
        val today = TodaySummary.todayKey()
        val habits = Store.list(ctx, "habits").take(3)
        val rowIds = listOf(
            Triple(R.id.widget_habit_row1, R.id.widget_habit_name1, R.id.widget_habit_tick1),
            Triple(R.id.widget_habit_row2, R.id.widget_habit_name2, R.id.widget_habit_tick2),
            Triple(R.id.widget_habit_row3, R.id.widget_habit_name3, R.id.widget_habit_tick3)
        )
        rowIds.forEachIndexed { index, (rowId, nameId, tickId) ->
            val habit = habits.getOrNull(index)
            if (habit == null) {
                views.setViewVisibility(rowId, View.GONE)
            } else {
                views.setViewVisibility(rowId, View.VISIBLE)
                val days = habit.optJSONArray("days")
                val done = days != null &&
                    (0 until days.length()).any { days.optString(it) == today }
                views.setTextViewText(nameId, habit.optString("name"))
                views.setTextColor(nameId, if (done) Theme.sub(ctx) else Theme.text(ctx))
                views.setTextViewText(tickId, if (done) "✓" else "○")
                views.setTextColor(tickId,
                    if (done) Theme.secondary(ctx) else Theme.primary(ctx))
                val tickIntent = Intent(ctx, TodayWidgetProvider::class.java).apply {
                    action = ACTION_TICK_HABIT
                    putExtra(EXTRA_HABIT_ID, habit.optLong("id"))
                    data = Uri.parse("kddaily://tick/${habit.optLong("id")}")
                }
                views.setOnClickPendingIntent(tickId, PendingIntent.getBroadcast(
                    ctx, 9100 + index, tickIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                ))
            }
        }

        views.setOnClickPendingIntent(R.id.widget_today_root,
            openAppIntent(ctx, MainActivity::class.java, requestCode = 9001))
        views.setOnClickPendingIntent(R.id.widget_today_summary,
            openAppIntent(ctx, TodoActivity::class.java, requestCode = 9002))
        return views
    }
}

// ---------------------------------------------------------------------------
// Quick Note widget: one tap opens Notes ready to write.
// ---------------------------------------------------------------------------
class QuickNoteWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(ctx: Context, manager: AppWidgetManager, ids: IntArray) {
        ids.forEach { id ->
            val views = RemoteViews(ctx.packageName, R.layout.widget_quick_note)
            styleWidget(ctx, views, R.id.widget_note_root,
                listOf(R.id.widget_note_title), listOf(R.id.widget_note_sub))
            views.setTextColor(R.id.widget_note_plus, Theme.primary(ctx))
            views.setOnClickPendingIntent(R.id.widget_note_root,
                openAppIntent(ctx, NotesActivity::class.java, "note", requestCode = 9011))
            manager.updateAppWidget(id, views)
        }
    }
}

// ---------------------------------------------------------------------------
// Expense widget: today's spending, tap to add an entry.
// ---------------------------------------------------------------------------
class ExpenseWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(ctx: Context, manager: AppWidgetManager, ids: IntArray) {
        val s = TodaySummary.compute(ctx)
        ids.forEach { id ->
            val views = RemoteViews(ctx.packageName, R.layout.widget_expense)
            styleWidget(ctx, views, R.id.widget_expense_root,
                listOf(R.id.widget_expense_amount), listOf(R.id.widget_expense_sub))
            views.setTextColor(R.id.widget_expense_title,
                Theme.categoryColor(ctx, "Money"))
            views.setTextViewText(R.id.widget_expense_amount, fmtMoney(s.spentToday))
            views.setTextViewText(R.id.widget_expense_sub,
                if (s.incomeToday > 0) "Spent today · +${fmtMoney(s.incomeToday)} in"
                else "Spent today · tap to add")
            views.setOnClickPendingIntent(R.id.widget_expense_root,
                openAppIntent(ctx, ExpenseActivity::class.java, "expense", requestCode = 9021))
            manager.updateAppWidget(id, views)
        }
    }
}

// ---------------------------------------------------------------------------
// Timer widget: remaining time / state from the saved timer deadline.
// ---------------------------------------------------------------------------
class TimerWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(ctx: Context, manager: AppWidgetManager, ids: IntArray) {
        val prefs = Theme.prefs(ctx)
        val state = prefs.getString("timer_state", "") ?: ""
        val deadline = prefs.getLong("timer_deadline_wall", 0)
            .let { if (it > 0) it else prefs.getLong("timer_deadline", 0) }
        val pausedRemaining = when {
            state == "paused" -> prefs.getLong("timer_remaining_ms", 0)
            state.isEmpty() -> prefs.getLong("timer_paused_remaining", 0)
            else -> 0L
        }
        val label = prefs.getString("timer_label", "") ?: ""
        val now = System.currentTimeMillis()

        ids.forEach { id ->
            val views = RemoteViews(ctx.packageName, R.layout.widget_timer)
            styleWidget(ctx, views, R.id.widget_timer_root,
                listOf(R.id.widget_timer_time), listOf(R.id.widget_timer_sub))
            views.setTextColor(R.id.widget_timer_title, Theme.categoryColor(ctx, "Tools"))
            views.setTextViewText(R.id.widget_timer_title,
                if (label.isNotBlank()) label else "Timer")

            when {
                state == "running" && deadline > now || state.isEmpty() && deadline > now -> {
                    // Chronometer counts down by itself; no periodic updates needed.
                    views.setViewVisibility(R.id.widget_timer_chrono, View.VISIBLE)
                    views.setViewVisibility(R.id.widget_timer_time, View.GONE)
                    views.setTextColor(R.id.widget_timer_chrono, Theme.text(ctx))
                    views.setChronometer(R.id.widget_timer_chrono,
                        SystemClock.elapsedRealtime() + (deadline - now), null, true)
                    views.setChronometerCountDown(R.id.widget_timer_chrono, true)
                    views.setTextViewText(R.id.widget_timer_sub, "Running · tap to open")
                }
                state == "finished" || state.isEmpty() && deadline in 1..now -> {
                    views.setViewVisibility(R.id.widget_timer_chrono, View.GONE)
                    views.setViewVisibility(R.id.widget_timer_time, View.VISIBLE)
                    views.setTextViewText(R.id.widget_timer_time, "00:00")
                    views.setTextViewText(R.id.widget_timer_sub, "Time is up · tap to open")
                }
                pausedRemaining > 0 -> {
                    views.setViewVisibility(R.id.widget_timer_chrono, View.GONE)
                    views.setViewVisibility(R.id.widget_timer_time, View.VISIBLE)
                    views.setTextViewText(R.id.widget_timer_time, formatRemaining(pausedRemaining))
                    views.setTextViewText(R.id.widget_timer_sub, "Paused · tap to resume")
                }
                else -> {
                    views.setViewVisibility(R.id.widget_timer_chrono, View.GONE)
                    views.setViewVisibility(R.id.widget_timer_time, View.VISIBLE)
                    views.setTextViewText(R.id.widget_timer_time, "00:00")
                    views.setTextViewText(R.id.widget_timer_sub, "Tap to start a timer")
                }
            }
            views.setOnClickPendingIntent(R.id.widget_timer_root,
                openAppIntent(ctx, TimerActivity::class.java, requestCode = 9031))
            manager.updateAppWidget(id, views)
        }
    }

    private fun formatRemaining(ms: Long): String {
        val totalSec = (ms + 999) / 1000
        val h = totalSec / 3600; val m = (totalSec % 3600) / 60; val s = totalSec % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }
}
