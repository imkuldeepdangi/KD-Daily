package com.kuldeep.kddaily

import android.app.Notification
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        // Timer alarm + notification actions (Pause/Resume/+1 min/Stop/Silence)
        // and the clipboard auto-clear backstop share this receiver so no new
        // manifest entry is needed.
        if (ReminderActions.handle(ctx, intent)) return
        when (intent.action) {
            TimerAlarm.ACTION_FIRE, TimerAlarm.ACTION_PAUSE, TimerAlarm.ACTION_RESUME,
            TimerAlarm.ACTION_ADD1, TimerAlarm.ACTION_STOP, TimerAlarm.ACTION_SILENCE,
            TimerAlarm.ACTION_START_NEXT -> {
                TimerAlarm.handleAction(ctx, intent.action)
                return
            }
            Security.ACTION_CLIP_CLEAR -> {
                Security.clearClipboardIfOurs(ctx, null, intent.getLongExtra("clearAt", 0L))
                return
            }
        }
        Remind.ensureChannel(ctx)
        val id = intent.getIntExtra("id", 1)
        val title = intent.getStringExtra("title") ?: "KD Daily"
        val text = intent.getStringExtra("text") ?: ""
        val kind = intent.getStringExtra("kind")
        val entityId = intent.getLongExtra("entityId", 0)
        val open = PendingIntent.getActivity(
            ctx, id, ReminderActions.openIntent(ctx, kind),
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
            .apply { ReminderActions.addActions(ctx, this, kind, entityId, id) }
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
        // Restore a running/paused timer or Pomodoro after reboot, app update
        // or a clock change (extra intent-filters listed in the batch report).
        TimerAlarm.onBoot(ctx)
    }
}

object Scheduler {
    fun rescheduleAll(ctx: Context) {
        TaskBillScheduler.rescheduleAll(ctx)
        // Planned/recurring expense reminders (id range 400000+).
        val now = System.currentTimeMillis()
        Store.list(ctx, "expense_recurring").forEach { r ->
            val next = r.optLong("nextAt")
            val rid = 400000 + (r.optLong("id") % 80000).toInt()
            if (next > now && r.optBoolean("active", true)) {
                val label = r.optString("note").ifEmpty { r.optString("category", "Planned entry") }
                Remind.schedule(ctx, rid, next, "Planned entry due", label)
            } else Remind.cancel(ctx, rid)
        }
        try { WidgetUpdater.updateAll(ctx) } catch (e: Exception) { }
    }
}
