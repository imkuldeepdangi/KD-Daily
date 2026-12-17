package com.kuldeep.kddaily

import android.app.Notification
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.util.Calendar

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        Remind.ensureChannel(ctx)
        val id = intent.getIntExtra("id", 1)
        val title = intent.getStringExtra("title") ?: "KD Daily"
        val text = intent.getStringExtra("text") ?: ""
        val open = PendingIntent.getActivity(
            ctx, id, Intent(ctx, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val vibrate = ctx.getSharedPreferences("kd", Context.MODE_PRIVATE)
            .getBoolean("vibrate", true)
        val n = Notification.Builder(ctx, Remind.CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .apply {
                if (vibrate) setVibrate(longArrayOf(0, 300, 150, 300))
            }
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        try {
            ctx.getSystemService(android.app.NotificationManager::class.java).notify(id, n)
        } catch (e: SecurityException) { /* notifications off */ }
        // Reschedule recurring bill/birthday + habit reminders
        Scheduler.rescheduleAll(ctx)
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        Scheduler.rescheduleAll(ctx)
    }
}

object Scheduler {
    fun rescheduleAll(ctx: Context) {
        val now = System.currentTimeMillis()
        // To-do reminders
        Store.list(ctx, "todos").forEach { t ->
            val at = t.optLong("remindAt", 0)
            if (at > now && !t.optBoolean("done")) {
                Remind.schedule(ctx, 100000 + (t.optLong("id") % 800000).toInt(), at,
                    "To-do Reminder", t.optString("title"))
            }
        }
        // Bill / birthday (monthly or yearly recurring)
        Store.list(ctx, "bills").forEach { b ->
            val next = nextOccurrence(b.optLong("date"), b.optString("repeat", "none"))
            if (next > now) {
                Remind.schedule(ctx, 200000 + (b.optLong("id") % 800000).toInt(), next,
                    b.optString("type", "Reminder"), b.optString("name"))
            }
        }
        // Habit daily reminders
        Store.list(ctx, "habits").forEach { h ->
            val time = h.optString("remindTime", "")
            if (time.contains(":")) {
                val parts = time.split(":")
                val cal = Calendar.getInstance().apply {
                    set(Calendar.HOUR_OF_DAY, parts[0].toIntOrNull() ?: 9)
                    set(Calendar.MINUTE, parts[1].toIntOrNull() ?: 0)
                    set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
                    if (timeInMillis <= now) add(Calendar.DAY_OF_YEAR, 1)
                }
                Remind.schedule(ctx, 300000 + (h.optLong("id") % 800000).toInt(), cal.timeInMillis,
                    "Habit Reminder", h.optString("name"))
            }
        }
    }

    fun nextOccurrence(date: Long, repeat: String): Long {
        val now = System.currentTimeMillis()
        if (date > now) return date
        if (repeat == "none") return date
        val cal = Calendar.getInstance().apply { timeInMillis = date }
        while (cal.timeInMillis <= now) {
            when (repeat) {
                "monthly" -> cal.add(Calendar.MONTH, 1)
                "yearly" -> cal.add(Calendar.YEAR, 1)
                else -> return date
            }
        }
        return cal.timeInMillis
    }
}
