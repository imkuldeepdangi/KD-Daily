package com.kuldeep.kddaily

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Background-reliable timer + Pomodoro engine.
 *
 * The persisted deadline (wall clock) is the single source of truth — the
 * on-screen countdown is only a view of it. An AlarmManager alarm fires the
 * finish notification + sound/vibration even when the app is closed or the
 * screen is off. Exact alarm is used when Android allows it; otherwise an
 * inexact alarm is the fallback and the UI says so (never silently late).
 *
 * Notification actions and the alarm itself are delivered to the existing
 * AlarmReceiver (see Receivers.kt), so no new manifest receiver is needed.
 */
object TimerAlarm {
    const val ACTION_FIRE = "com.kuldeep.kddaily.TIMER_FIRE"
    const val ACTION_PAUSE = "com.kuldeep.kddaily.TIMER_PAUSE"
    const val ACTION_RESUME = "com.kuldeep.kddaily.TIMER_RESUME"
    const val ACTION_ADD1 = "com.kuldeep.kddaily.TIMER_ADD1"
    const val ACTION_STOP = "com.kuldeep.kddaily.TIMER_STOP"
    const val ACTION_SILENCE = "com.kuldeep.kddaily.TIMER_SILENCE"
    const val ACTION_START_NEXT = "com.kuldeep.kddaily.TIMER_START_NEXT"

    private const val CHANNEL_ONGOING = "kd_timer"
    private const val CHANNEL_ALARM = "kd_timer_alarm"
    private const val NOTIF_ONGOING = 7100
    private const val NOTIF_ALARM = 7102
    private const val REQ_ALARM = 7101

    // State values for pref "timer_state"
    const val IDLE = "idle"
    const val RUNNING = "running"
    const val PAUSED = "paused"
    const val FINISHED = "finished"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("kd", Context.MODE_PRIVATE)

    // ---- Persisted state ---------------------------------------------------
    fun state(ctx: Context): String = prefs(ctx).getString("timer_state", IDLE) ?: IDLE
    fun kind(ctx: Context): String = prefs(ctx).getString("timer_kind", "timer") ?: "timer"
    fun label(ctx: Context): String = prefs(ctx).getString("timer_label", "") ?: ""
    fun deadline(ctx: Context): Long = prefs(ctx).getLong("timer_deadline_wall", 0L)
    fun remainingMs(ctx: Context): Long = when (state(ctx)) {
        RUNNING -> (deadline(ctx) - System.currentTimeMillis()).coerceAtLeast(0L)
        PAUSED -> prefs(ctx).getLong("timer_remaining_ms", 0L)
        else -> 0L
    }
    fun totalMs(ctx: Context): Long = prefs(ctx).getLong("timer_total_ms", 0L)
    fun exactScheduled(ctx: Context): Boolean = prefs(ctx).getBoolean("timer_exact", true)

    fun exactAllowed(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true
        val am = ctx.getSystemService(AlarmManager::class.java)
        return am?.canScheduleExactAlarms() == true
    }

    // Pomodoro settings / progress
    fun pomoFocusMin(ctx: Context) = prefs(ctx).getInt("pomo_focus_min", 25)
    fun pomoShortMin(ctx: Context) = prefs(ctx).getInt("pomo_short_min", 5)
    fun pomoLongMin(ctx: Context) = prefs(ctx).getInt("pomo_long_min", 15)
    fun pomoCycles(ctx: Context) = prefs(ctx).getInt("pomo_cycles", 4)
    fun pomoAutoStart(ctx: Context) = prefs(ctx).getBoolean("pomo_auto_start", false)
    fun pomoPhase(ctx: Context): String = prefs(ctx).getString("pomo_phase", "focus") ?: "focus"
    fun pomoCycleDone(ctx: Context) = prefs(ctx).getInt("pomo_cycle_done", 0)

    fun savePomoSettings(ctx: Context, focus: Int, short: Int, long: Int,
                         cycles: Int, autoStart: Boolean) {
        prefs(ctx).edit()
            .putInt("pomo_focus_min", focus.coerceIn(1, 240))
            .putInt("pomo_short_min", short.coerceIn(1, 120))
            .putInt("pomo_long_min", long.coerceIn(1, 180))
            .putInt("pomo_cycles", cycles.coerceIn(1, 12))
            .putBoolean("pomo_auto_start", autoStart)
            .apply()
    }

    private fun todayKey(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.ENGLISH).format(Date())

    /** (sessions today, focus milliseconds today); resets itself on a new day. */
    fun pomoToday(ctx: Context): Pair<Int, Long> {
        val p = prefs(ctx)
        if (p.getString("pomo_stats_day", "") != todayKey()) return 0 to 0L
        return p.getInt("pomo_sessions_today", 0) to p.getLong("pomo_focus_ms_today", 0L)
    }

    private fun recordFocusSession(ctx: Context, focusMs: Long) {
        val p = prefs(ctx)
        val (sessions, total) = pomoToday(ctx)
        p.edit()
            .putString("pomo_stats_day", todayKey())
            .putInt("pomo_sessions_today", sessions + 1)
            .putLong("pomo_focus_ms_today", total + focusMs)
            .apply()
    }

    // ---- Starting / controlling ---------------------------------------------
    fun startTimer(ctx: Context, durationMs: Long, label: String) {
        stopAlarmSound(ctx)
        prefs(ctx).edit()
            .putString("timer_kind", "timer")
            .putString("timer_label", label)
            .putLong("timer_total_ms", durationMs)
            .apply()
        beginCountdown(ctx, durationMs)
    }

    fun startPomodoro(ctx: Context) {
        stopAlarmSound(ctx)
        prefs(ctx).edit().putString("timer_kind", "pomodoro").apply()
        beginCountdown(ctx, phaseDurationMs(ctx, pomoPhase(ctx)))
    }

    private fun phaseDurationMs(ctx: Context, phase: String): Long = when (phase) {
        "short" -> pomoShortMin(ctx) * 60_000L
        "long" -> pomoLongMin(ctx) * 60_000L
        else -> pomoFocusMin(ctx) * 60_000L
    }

    fun phaseName(phase: String): String = when (phase) {
        "short" -> "Short break"
        "long" -> "Long break"
        else -> "Focus"
    }

    private fun beginCountdown(ctx: Context, durationMs: Long) {
        val deadline = System.currentTimeMillis() + durationMs
        prefs(ctx).edit()
            .putString("timer_state", RUNNING)
            .putLong("timer_deadline_wall", deadline)
            .putLong("timer_remaining_ms", durationMs)
            .putLong("timer_total_ms", durationMs)
            .apply()
        scheduleAlarm(ctx, deadline)
        showOngoing(ctx)
    }

    fun pause(ctx: Context) {
        if (state(ctx) != RUNNING) return
        prefs(ctx).edit()
            .putString("timer_state", PAUSED)
            .putLong("timer_remaining_ms", remainingMs(ctx))
            .apply()
        cancelAlarm(ctx)
        showOngoing(ctx)
    }

    fun resume(ctx: Context) {
        if (state(ctx) != PAUSED) return
        val remaining = prefs(ctx).getLong("timer_remaining_ms", 0L)
        if (remaining <= 0) { fire(ctx); return }
        val deadline = System.currentTimeMillis() + remaining
        prefs(ctx).edit()
            .putString("timer_state", RUNNING)
            .putLong("timer_deadline_wall", deadline)
            .apply()
        scheduleAlarm(ctx, deadline)
        showOngoing(ctx)
    }

    fun addOneMinute(ctx: Context) {
        stopAlarmSound(ctx)
        when (state(ctx)) {
            RUNNING -> {
                val deadline = deadline(ctx) + 60_000L
                prefs(ctx).edit()
                    .putLong("timer_deadline_wall", deadline)
                    .putLong("timer_total_ms", totalMs(ctx) + 60_000L)
                    .apply()
                scheduleAlarm(ctx, deadline)
                showOngoing(ctx)
            }
            PAUSED -> {
                prefs(ctx).edit()
                    .putLong("timer_remaining_ms",
                        prefs(ctx).getLong("timer_remaining_ms", 0L) + 60_000L)
                    .putLong("timer_total_ms", totalMs(ctx) + 60_000L)
                    .apply()
                showOngoing(ctx)
            }
            FINISHED, IDLE -> {
                // "+1 min" on the finished alarm starts a fresh 1-minute timer
                // (or the next Pomodoro phase if that is what finished).
                if (kind(ctx) == "pomodoro" && state(ctx) == FINISHED) {
                    startPomodoro(ctx)
                } else {
                    startTimer(ctx, 60_000L, label(ctx))
                }
            }
        }
        cancelAlarmNotification(ctx)
    }

    fun stop(ctx: Context) {
        stopAlarmSound(ctx)
        cancelAlarm(ctx)
        prefs(ctx).edit()
            .putString("timer_state", IDLE)
            .putLong("timer_deadline_wall", 0L)
            .putLong("timer_remaining_ms", 0L)
            .apply()
        cancelOngoing(ctx)
        cancelAlarmNotification(ctx)
    }

    /** Skip the current Pomodoro phase without counting it as a session. */
    fun skipPhase(ctx: Context) {
        if (kind(ctx) != "pomodoro") return
        stopAlarmSound(ctx)
        cancelAlarm(ctx)
        advancePhase(ctx, completedNaturally = false)
        prefs(ctx).edit().putString("timer_state", IDLE).apply()
        cancelOngoing(ctx)
        cancelAlarmNotification(ctx)
    }

    fun resetPomodoro(ctx: Context) {
        stop(ctx)
        prefs(ctx).edit()
            .putString("pomo_phase", "focus")
            .putInt("pomo_cycle_done", 0)
            .apply()
    }

    private fun advancePhase(ctx: Context, completedNaturally: Boolean) {
        val p = prefs(ctx)
        when (pomoPhase(ctx)) {
            "focus" -> {
                if (completedNaturally) recordFocusSession(ctx, phaseDurationMs(ctx, "focus"))
                val done = pomoCycleDone(ctx) + 1
                val next = if (done % pomoCycles(ctx) == 0) "long" else "short"
                p.edit().putInt("pomo_cycle_done", done)
                    .putString("pomo_phase", next).apply()
            }
            else -> p.edit().putString("pomo_phase", "focus").apply()
        }
    }

    // ---- Firing ---------------------------------------------------------------
    /**
     * Deadline reached. Idempotent: only acts while RUNNING and due, so the
     * AlarmManager alarm, the foreground UI tick and the boot check can all
     * call it safely.
     */
    fun fire(ctx: Context) {
        if (state(ctx) != RUNNING) return
        if (System.currentTimeMillis() < deadline(ctx) - 500L) {
            // Alarm arrived early (clock change): re-arm for the real deadline.
            scheduleAlarm(ctx, deadline(ctx))
            return
        }
        cancelAlarm(ctx)
        cancelOngoing(ctx)
        if (kind(ctx) == "pomodoro") {
            val finishedPhase = pomoPhase(ctx)
            advancePhase(ctx, completedNaturally = true)
            val nextPhase = pomoPhase(ctx)
            if (pomoAutoStart(ctx)) {
                showAlarmNotification(ctx,
                    "${phaseName(finishedPhase)} done",
                    "${phaseName(nextPhase)} started automatically")
                beginCountdown(ctx, phaseDurationMs(ctx, nextPhase))
            } else {
                prefs(ctx).edit().putString("timer_state", FINISHED).apply()
                showAlarmNotification(ctx,
                    "${phaseName(finishedPhase)} done",
                    "Next: ${phaseName(nextPhase)}. Tap Start when ready.")
            }
        } else {
            prefs(ctx).edit().putString("timer_state", FINISHED).apply()
            val name = label(ctx)
            showAlarmNotification(ctx, "Time is up!",
                if (name.isNotEmpty()) name else "Your timer finished")
        }
        playAlarmSound(ctx)
    }

    /** Boot / app update / clock change: restore whatever was in flight. */
    fun onBoot(ctx: Context) {
        when (state(ctx)) {
            RUNNING -> {
                if (deadline(ctx) > System.currentTimeMillis()) {
                    scheduleAlarm(ctx, deadline(ctx))
                    showOngoing(ctx)
                } else {
                    fire(ctx) // finished while the phone was off — still tell the user
                }
            }
            PAUSED -> showOngoing(ctx)
        }
    }

    fun handleAction(ctx: Context, action: String?) {
        when (action) {
            ACTION_FIRE -> fire(ctx)
            ACTION_PAUSE -> pause(ctx)
            ACTION_RESUME -> resume(ctx)
            ACTION_ADD1 -> addOneMinute(ctx)
            ACTION_STOP -> stop(ctx)
            ACTION_SILENCE -> { stopAlarmSound(ctx); cancelAlarmNotification(ctx) }
            ACTION_START_NEXT -> {
                stopAlarmSound(ctx)
                cancelAlarmNotification(ctx)
                if (kind(ctx) == "pomodoro") startPomodoro(ctx)
            }
        }
    }

    // ---- AlarmManager ---------------------------------------------------------
    private fun alarmPendingIntent(ctx: Context): PendingIntent {
        val intent = Intent(ctx, AlarmReceiver::class.java).apply { action = ACTION_FIRE }
        return PendingIntent.getBroadcast(ctx, REQ_ALARM, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun scheduleAlarm(ctx: Context, atMillis: Long) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        val pi = alarmPendingIntent(ctx)
        var exact = false
        try {
            if (exactAllowed(ctx)) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pi)
                exact = true
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pi)
            }
        } catch (e: SecurityException) {
            try { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pi) }
            catch (e2: Exception) { /* UI still shows the deadline */ }
        }
        prefs(ctx).edit().putBoolean("timer_exact", exact).apply()
    }

    private fun cancelAlarm(ctx: Context) {
        try {
            ctx.getSystemService(AlarmManager::class.java)?.cancel(alarmPendingIntent(ctx))
        } catch (e: Exception) { /* ignore */ }
    }

    // ---- Notifications ----------------------------------------------------------
    private fun ensureChannels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ONGOING) == null) {
            nm.createNotificationChannel(NotificationChannel(
                CHANNEL_ONGOING, "Timer", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Running timer and Pomodoro"
                setShowBadge(false)
            })
        }
        if (nm.getNotificationChannel(CHANNEL_ALARM) == null) {
            nm.createNotificationChannel(NotificationChannel(
                CHANNEL_ALARM, "Timer alarm", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Rings when a timer or Pomodoro phase finishes"
                setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM),
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build())
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 400, 200, 400, 200, 800)
            })
        }
    }

    private fun actionIntent(ctx: Context, action: String, requestCode: Int): PendingIntent {
        val intent = Intent(ctx, AlarmReceiver::class.java).apply { this.action = action }
        return PendingIntent.getBroadcast(ctx, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun openTimerIntent(ctx: Context): PendingIntent =
        PendingIntent.getActivity(ctx, 7109, Intent(ctx, TimerActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    private fun title(ctx: Context): String =
        if (kind(ctx) == "pomodoro") "Pomodoro — ${phaseName(pomoPhase(ctx))}"
        else label(ctx).ifEmpty { "Timer" }

    fun showOngoing(ctx: Context) {
        val st = state(ctx)
        if (st != RUNNING && st != PAUSED) return
        ensureChannels(ctx)
        val builder = Notification.Builder(ctx, CHANNEL_ONGOING)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title(ctx))
            .setContentIntent(openTimerIntent(ctx))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (st == RUNNING) {
            builder.setContentText("Running")
                .setWhen(deadline(ctx))
                .setUsesChronometer(true)
                .setChronometerCountDown(true)
                .addAction(Notification.Action.Builder(null, "Pause",
                    actionIntent(ctx, ACTION_PAUSE, 7110)).build())
        } else {
            builder.setContentText("Paused — ${formatMs(remainingMs(ctx))} left")
                .addAction(Notification.Action.Builder(null, "Resume",
                    actionIntent(ctx, ACTION_RESUME, 7111)).build())
        }
        builder.addAction(Notification.Action.Builder(null, "+1 min",
            actionIntent(ctx, ACTION_ADD1, 7112)).build())
        builder.addAction(Notification.Action.Builder(null, "Stop",
            actionIntent(ctx, ACTION_STOP, 7113)).build())
        try {
            ctx.getSystemService(NotificationManager::class.java)
                ?.notify(NOTIF_ONGOING, builder.build())
        } catch (e: SecurityException) { /* notifications off; alarm still fires */ }
    }

    private fun showAlarmNotification(ctx: Context, title: String, text: String) {
        ensureChannels(ctx)
        val builder = Notification.Builder(ctx, CHANNEL_ALARM)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(openTimerIntent(ctx))
            .setCategory(Notification.CATEGORY_ALARM)
            .setAutoCancel(false)
            .setOngoing(true)
        if (kind(ctx) == "pomodoro" && state(ctx) == FINISHED) {
            builder.addAction(Notification.Action.Builder(null,
                "Start ${phaseName(pomoPhase(ctx))}",
                actionIntent(ctx, ACTION_START_NEXT, 7114)).build())
        } else if (kind(ctx) != "pomodoro") {
            builder.addAction(Notification.Action.Builder(null, "+1 min",
                actionIntent(ctx, ACTION_ADD1, 7112)).build())
        }
        builder.addAction(Notification.Action.Builder(null, "Silence",
            actionIntent(ctx, ACTION_SILENCE, 7115)).build())
        builder.addAction(Notification.Action.Builder(null, "Stop",
            actionIntent(ctx, ACTION_STOP, 7113)).build())
        try {
            ctx.getSystemService(NotificationManager::class.java)
                ?.notify(NOTIF_ALARM, builder.build())
        } catch (e: SecurityException) { /* notifications off */ }
    }

    private fun cancelOngoing(ctx: Context) {
        try { ctx.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ONGOING) }
        catch (e: Exception) { /* ignore */ }
    }

    private fun cancelAlarmNotification(ctx: Context) {
        try { ctx.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ALARM) }
        catch (e: Exception) { /* ignore */ }
    }

    // ---- Sound + vibration -------------------------------------------------------
    private var ringtone: Ringtone? = null
    private val soundHandler = Handler(Looper.getMainLooper())
    private var autoStopTask: Runnable? = null

    /** Seconds before the alarm sound stops itself; 0 = until stopped (capped 5 min). */
    fun alarmAutoStopSec(ctx: Context): Int = prefs(ctx).getInt("timer_alarm_autostop_sec", 60)
    fun setAlarmAutoStopSec(ctx: Context, sec: Int) {
        prefs(ctx).edit().putInt("timer_alarm_autostop_sec", sec).apply()
    }

    private fun playAlarmSound(ctx: Context) {
        stopAlarmSound(ctx)
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            ringtone = RingtoneManager.getRingtone(ctx, uri)?.apply {
                if (Build.VERSION.SDK_INT >= 28) {
                    audioAttributes = AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                    isLooping = true
                }
                play()
            }
        } catch (e: Exception) { /* notification sound is the fallback */ }
        if (prefs(ctx).getBoolean("vibrate", true)) {
            try {
                ctx.getSystemService(Vibrator::class.java)?.vibrate(
                    VibrationEffect.createWaveform(longArrayOf(0, 400, 200, 400, 200, 800), 0))
            } catch (e: Exception) { /* ignore */ }
        }
        val sec = alarmAutoStopSec(ctx)
        val stopAfterMs = if (sec > 0) sec * 1000L else 5 * 60_000L
        val task = Runnable { stopAlarmSound(ctx) }
        autoStopTask = task
        soundHandler.postDelayed(task, stopAfterMs)
    }

    fun stopAlarmSound(ctx: Context) {
        autoStopTask?.let { soundHandler.removeCallbacks(it) }
        autoStopTask = null
        try { ringtone?.stop() } catch (e: Exception) { /* ignore */ }
        ringtone = null
        try { ctx.getSystemService(Vibrator::class.java)?.cancel() }
        catch (e: Exception) { /* ignore */ }
    }

    fun formatMs(ms: Long): String {
        val totalSec = (ms.coerceAtLeast(0L) + 999) / 1000
        val h = totalSec / 3600; val m = (totalSec % 3600) / 60; val s = totalSec % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }
}
