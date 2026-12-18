package com.kuldeep.kddaily

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject

/**
 * Timer / Pomodoro / Stopwatch.
 * Timer and Pomodoro deadlines are persisted and alarmed by TimerAlarm, so
 * they ring with the app closed or the screen off. This screen is a view on
 * that state — notification actions (Pause/Resume/+1 min/Stop) show up here.
 */
class TimerActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var body: LinearLayout
    private var mode = "Timer"   // Timer / Pomodoro / Stopwatch

    private var display: TextView? = null
    private var statusLine: TextView? = null
    private var lapsContainer: LinearLayout? = null
    private var lastSignature = ""

    // Stopwatch state (persisted so it survives the app being closed)
    private var swRunning = false
    private var swStartedWall = 0L
    private var swElapsedBefore = 0L
    private var swLaps = mutableListOf<Long>()   // total time at each lap

    private val tick = object : Runnable {
        override fun run() {
            when (mode) {
                "Timer", "Pomodoro" -> {
                    // If exact alarms are not allowed, the inexact alarm can be
                    // late; while this screen is open, fire on time ourselves.
                    if (TimerAlarm.state(this@TimerActivity) == TimerAlarm.RUNNING &&
                        TimerAlarm.remainingMs(this@TimerActivity) <= 0L) {
                        TimerAlarm.fire(this@TimerActivity)
                    }
                    display?.text = when (TimerAlarm.state(this@TimerActivity)) {
                        TimerAlarm.RUNNING, TimerAlarm.PAUSED ->
                            TimerAlarm.formatMs(TimerAlarm.remainingMs(this@TimerActivity))
                        TimerAlarm.FINISHED -> "00:00"
                        else -> if (mode == "Pomodoro")
                            TimerAlarm.formatMs(pomoPhaseMs()) else "00:00"
                    }
                    statusLine?.text = timerStatusText()
                    val signature = signature()
                    if (signature != lastSignature) {
                        lastSignature = signature
                        show()
                        return
                    }
                }
                else -> {
                    display?.text = formatStopwatch(swElapsed())
                }
            }
            handler.postDelayed(this, 200)
        }
    }

    private fun signature(): String =
        mode + TimerAlarm.state(this) + TimerAlarm.kind(this) +
            TimerAlarm.pomoPhase(this) + TimerAlarm.exactScheduled(this)

    private fun pomoPhaseMs(): Long = when (TimerAlarm.pomoPhase(this)) {
        "short" -> TimerAlarm.pomoShortMin(this) * 60_000L
        "long" -> TimerAlarm.pomoLongMin(this) * 60_000L
        else -> TimerAlarm.pomoFocusMin(this) * 60_000L
    }

    private fun timerStatusText(): String {
        val st = TimerAlarm.state(this)
        val name = if (TimerAlarm.kind(this) == "pomodoro")
            "Pomodoro — ${TimerAlarm.phaseName(TimerAlarm.pomoPhase(this))}"
        else TimerAlarm.label(this).ifEmpty { "Timer" }
        return when (st) {
            TimerAlarm.RUNNING -> "$name running" +
                if (!TimerAlarm.exactScheduled(this)) " (alarm may be a little late — see below)" else ""
            TimerAlarm.PAUSED -> "$name paused"
            TimerAlarm.FINISHED -> if (TimerAlarm.kind(this) == "pomodoro")
                "Done. Next: ${TimerAlarm.phaseName(TimerAlarm.pomoPhase(this))}"
            else "Time is up!"
            else -> if (mode == "Pomodoro")
                "${TimerAlarm.phaseName(TimerAlarm.pomoPhase(this))} ready" else ""
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        body = screen("Timer / Stopwatch", "Alarms ring even with the app closed")
        // Open on the tab that matches whatever is already running.
        if (TimerAlarm.kind(this) == "pomodoro" &&
            TimerAlarm.state(this) != TimerAlarm.IDLE) mode = "Pomodoro"
        loadStopwatch()
        show()
    }

    override fun onResume() {
        super.onResume()
        lastSignature = signature()
        show()
        handler.removeCallbacks(tick)
        handler.post(tick)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(tick)
        saveStopwatch()
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        super.onDestroy()
    }

    private fun show() {
        if (mode != "Stopwatch") applyKeepScreenOn(false)
        body.removeAllViews()
        lapsContainer = null
        val modeRow = flowRow()
        listOf("Timer", "Pomodoro", "Stopwatch").forEach { name ->
            modeRow.addView(chip(name, mode == name) {
                mode = name; lastSignature = signature(); show()
            })
        }
        body.addView(modeRow)

        val displayCard = tonalCard()
        display = TextView(this).apply {
            text = "00:00"; textSize = 64f; gravity = Gravity.CENTER; typeface = bold()
            maxLines = 1
            setAutoSizeTextTypeUniformWithConfiguration(24, 64, 2,
                android.util.TypedValue.COMPLEX_UNIT_SP)
            setTextColor(Theme.onPrimaryContainer(this@TimerActivity))
            setPadding(0, dp(20), 0, dp(4))
            fontFeatureSettings = "tnum"
        }
        displayCard.addView(display)
        statusLine = label(timerStatusText(), 14f,
            color = Theme.onPrimaryContainer(this)).apply { gravity = Gravity.CENTER }
        displayCard.addView(statusLine)
        body.addView(displayCard)

        when (mode) {
            "Timer" -> buildTimerTab()
            "Pomodoro" -> buildPomodoroTab()
            else -> buildStopwatchTab()
        }
        // Refresh the big display immediately instead of waiting for the tick.
        handler.removeCallbacks(tick)
        handler.post(tick)
    }

    // ---------------------------------------------------------------- Timer
    private fun buildTimerTab() {
        val st = TimerAlarm.state(this)
        val timerActive = TimerAlarm.kind(this) == "timer" &&
            (st == TimerAlarm.RUNNING || st == TimerAlarm.PAUSED)

        if (!TimerAlarm.exactAllowed(this)) {
            val warn = card()
            warn.addView(label("Exact alarms are off for KD Daily, so the timer alarm " +
                "can ring a little late when the app is closed. Allow exact alarms " +
                "for on-time ringing.", 14f))
            warn.addView(smallBtn("Allow exact alarms (opens Settings)") {
                try {
                    startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                        data = Uri.parse("package:$packageName")
                    })
                } catch (e: Exception) {
                    try { startActivity(Intent(Settings.ACTION_SETTINGS)) }
                    catch (e2: Exception) { toast("Could not open Settings") }
                }
            })
            body.addView(warn)
        }

        val labelIn = input("Label (optional), e.g. Tea").apply {
            if (timerActive) setText(TimerAlarm.label(this@TimerActivity))
        }
        val minutesIn = input("Minutes", number = true)
        val secondsIn = input("Seconds", number = true)
        body.addView(labelIn)
        body.addView(row(
            minutesIn.apply { layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(8) } },
            secondsIn.apply { layoutParams = LinearLayout.LayoutParams(0, -2, 1f) }
        ))

        body.addView(sectionTitle("Quick presets"))
        val presetRow = flowRow()
        listOf(1, 5, 10, 15, 30).forEach { mins ->
            presetRow.addView(chip("$mins min", false) {
                TimerAlarm.startTimer(this, mins * 60_000L, labelIn.text.toString().trim())
                lastSignature = signature(); show()
            })
        }
        body.addView(presetRow)

        val saved = Store.list(this, "timer_presets")
        if (saved.isNotEmpty()) {
            body.addView(sectionTitle("My presets"))
            saved.forEach { preset ->
                val name = preset.optString("name")
                val secs = preset.optLong("seconds")
                val c = card()
                c.addView(row(
                    label("$name — ${TimerAlarm.formatMs(secs * 1000)}", 15f, bold = true).apply {
                        layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                    },
                    smallBtn("Start") {
                        TimerAlarm.startTimer(this, secs * 1000, name)
                        lastSignature = signature(); show()
                    },
                    smallBtn("Delete", Theme.danger) {
                        Store.saveList(this, "timer_presets",
                            Store.list(this, "timer_presets")
                                .filter { it.optLong("id") != preset.optLong("id") })
                        show()
                    }
                ))
                body.addView(c)
            }
        }
        val presetNameIn = input("Preset name, e.g. Tea 3 min")
        body.addView(presetNameIn)
        body.addView(smallBtn("Save minutes above as a preset", Theme.accent2) {
            val secs = inputSeconds(minutesIn, secondsIn)
            val name = presetNameIn.text.toString().trim()
            if (secs <= 0) toast("Enter the minutes first")
            else if (name.isEmpty()) toast("Give the preset a name")
            else {
                val all = Store.list(this, "timer_presets")
                all.add(JSONObject().apply {
                    put("id", System.currentTimeMillis()); put("name", name); put("seconds", secs)
                })
                Store.saveList(this, "timer_presets", all)
                toast("Preset saved"); show()
            }
        })

        body.addView(sectionTitle("Controls"))
        body.addView(actionRow(
            smallBtn("Start") {
                val secs = inputSeconds(minutesIn, secondsIn)
                if (secs <= 0) toast("Enter the minutes")
                else {
                    TimerAlarm.startTimer(this, secs * 1000, labelIn.text.toString().trim())
                    lastSignature = signature(); show()
                }
            },
            smallBtn(if (st == TimerAlarm.PAUSED && TimerAlarm.kind(this) == "timer")
                "Resume" else "Pause", Theme.accent2) {
                when (TimerAlarm.state(this)) {
                    TimerAlarm.PAUSED -> TimerAlarm.resume(this)
                    TimerAlarm.RUNNING -> TimerAlarm.pause(this)
                    else -> { toast("No timer running"); return@smallBtn }
                }
                lastSignature = signature(); show()
            },
            smallBtn("Stop", Theme.danger) {
                if (TimerAlarm.state(this) == TimerAlarm.IDLE) {
                    toast("No timer running"); return@smallBtn
                }
                TimerAlarm.stop(this); lastSignature = signature(); show()
            }
        ))
        body.addView(actionRow(
            smallBtn("+1 min") {
                if (TimerAlarm.state(this) == TimerAlarm.IDLE ||
                    TimerAlarm.state(this) == TimerAlarm.FINISHED) {
                    toast("No timer running"); return@smallBtn
                }
                TimerAlarm.addOneMinute(this); lastSignature = signature(); show()
            },
            smallBtn("-1 min", Theme.accent2) { minusOneMinute() },
            smallBtn("Silence alarm") { silenceAlarm() }
        ))
        buildAlarmSettings()
    }

    private fun inputSeconds(minutesIn: EditText, secondsIn: EditText): Long {
        val mins = minutesIn.text.toString().toDoubleOrNull() ?: 0.0
        val secs = secondsIn.text.toString().toDoubleOrNull() ?: 0.0
        return (mins * 60 + secs).toLong()
    }

    private fun silenceAlarm() {
        if (TimerAlarm.state(this) == TimerAlarm.FINISHED) {
            TimerAlarm.handleAction(this, TimerAlarm.ACTION_SILENCE)
            lastSignature = signature(); show()
        } else {
            toast("No alarm ringing")
        }
    }

    private fun minusOneMinute() {
        when (TimerAlarm.state(this)) {
            TimerAlarm.RUNNING -> {
                if (TimerAlarm.remainingMs(this) <= 60_000L) {
                    toast("Less than a minute left")
                } else {
                    // Re-start with one minute less, keeping label/kind.
                    val left = TimerAlarm.remainingMs(this) - 60_000L
                    if (TimerAlarm.kind(this) == "pomodoro") {
                        TimerAlarm.pause(this)
                        getSharedPreferences("kd", Context.MODE_PRIVATE).edit()
                            .putLong("timer_remaining_ms", left).apply()
                        TimerAlarm.resume(this)
                    } else {
                        TimerAlarm.startTimer(this, left, TimerAlarm.label(this))
                    }
                    lastSignature = signature(); show()
                }
            }
            TimerAlarm.PAUSED -> {
                val left = TimerAlarm.remainingMs(this) - 60_000L
                if (left <= 0) toast("Less than a minute left")
                else {
                    getSharedPreferences("kd", Context.MODE_PRIVATE).edit()
                        .putLong("timer_remaining_ms", left).apply()
                    show()
                }
            }
            else -> toast("No timer running")
        }
    }

    private fun buildAlarmSettings() {
        body.addView(sectionTitle("Alarm"))
        val c = card()
        val prefs = getSharedPreferences("kd", Context.MODE_PRIVATE)
        val vibrate = prefs.getBoolean("vibrate", true)
        c.addView(label("Vibration", 15f, bold = true))
        val vibRow = flowRow()
        vibRow.addView(chip("On", vibrate) {
            prefs.edit().putBoolean("vibrate", true).apply(); show()
        })
        vibRow.addView(chip("Off", !vibrate) {
            prefs.edit().putBoolean("vibrate", false).apply(); show()
        })
        c.addView(vibRow)
        c.addView(label("Alarm sound stops by itself after", 15f, bold = true))
        val stopRow = flowRow()
        listOf(30 to "30 sec", 60 to "1 min", 0 to "Until stopped").forEach { (value, name) ->
            stopRow.addView(chip(name, TimerAlarm.alarmAutoStopSec(this) == value) {
                TimerAlarm.setAlarmAutoStopSec(this, value); show()
            })
        }
        c.addView(stopRow)
        body.addView(c)
    }

    // ------------------------------------------------------------- Pomodoro
    private fun buildPomodoroTab() {
        val (sessions, focusMs) = TimerAlarm.pomoToday(this)
        val stats = card()
        stats.addView(label("Today: $sessions focus session(s) · " +
            "${focusMs / 60_000} minutes of focus", 15f, bold = true))
        val cycle = TimerAlarm.pomoCycleDone(this) % TimerAlarm.pomoCycles(this)
        stats.addView(label("Cycle ${cycle + 1} of ${TimerAlarm.pomoCycles(this)} · " +
            "Phase: ${TimerAlarm.phaseName(TimerAlarm.pomoPhase(this))}",
            14f, color = Theme.sub(this)))
        body.addView(stats)

        val st = TimerAlarm.state(this)
        body.addView(actionRow(
            smallBtn(when {
                st == TimerAlarm.RUNNING && TimerAlarm.kind(this) == "pomodoro" -> "Restart phase"
                st == TimerAlarm.FINISHED -> "Start ${TimerAlarm.phaseName(TimerAlarm.pomoPhase(this))}"
                else -> "Start ${TimerAlarm.phaseName(TimerAlarm.pomoPhase(this))}"
            }) {
                TimerAlarm.startPomodoro(this); lastSignature = signature(); show()
            },
            smallBtn(if (st == TimerAlarm.PAUSED) "Resume" else "Pause", Theme.accent2) {
                when (TimerAlarm.state(this)) {
                    TimerAlarm.PAUSED -> TimerAlarm.resume(this)
                    TimerAlarm.RUNNING -> TimerAlarm.pause(this)
                    else -> { toast("No timer running"); return@smallBtn }
                }
                lastSignature = signature(); show()
            },
            smallBtn("Stop", Theme.danger) {
                if (TimerAlarm.state(this) == TimerAlarm.IDLE) {
                    toast("No timer running"); return@smallBtn
                }
                TimerAlarm.stop(this); lastSignature = signature(); show()
            }
        ))
        body.addView(actionRow(
            smallBtn("Skip phase") {
                if (TimerAlarm.kind(this) == "pomodoro" &&
                    TimerAlarm.state(this) != TimerAlarm.IDLE) {
                    TimerAlarm.skipPhase(this)
                } else {
                    // Skipping before starting just moves to the next phase.
                    TimerAlarm.startPomodoro(this); TimerAlarm.skipPhase(this)
                }
                lastSignature = signature(); show()
            },
            smallBtn("Reset cycles", Theme.accent2) {
                TimerAlarm.resetPomodoro(this); lastSignature = signature(); show()
            },
            smallBtn("Silence alarm") { silenceAlarm() }
        ))

        body.addView(sectionTitle("Pomodoro settings"))
        val focusIn = input("Focus minutes", number = true)
            .apply { setText(TimerAlarm.pomoFocusMin(this@TimerActivity).toString()) }
        val shortIn = input("Short break minutes", number = true)
            .apply { setText(TimerAlarm.pomoShortMin(this@TimerActivity).toString()) }
        val longIn = input("Long break minutes", number = true)
            .apply { setText(TimerAlarm.pomoLongMin(this@TimerActivity).toString()) }
        val cyclesIn = input("Focus sessions before long break", number = true)
            .apply { setText(TimerAlarm.pomoCycles(this@TimerActivity).toString()) }
        body.addView(focusIn); body.addView(shortIn); body.addView(longIn); body.addView(cyclesIn)
        var autoStart = TimerAlarm.pomoAutoStart(this)
        val autoRow = flowRow()
        fun renderAuto() {
            autoRow.removeAllViews()
            autoRow.addView(chip("Auto-start next phase", autoStart) {
                autoStart = !autoStart; renderAuto()
            })
        }
        renderAuto()
        body.addView(autoRow)
        body.addView(btn("Save Pomodoro settings") {
            TimerAlarm.savePomoSettings(this,
                focusIn.text.toString().toIntOrNull() ?: 25,
                shortIn.text.toString().toIntOrNull() ?: 5,
                longIn.text.toString().toIntOrNull() ?: 15,
                cyclesIn.text.toString().toIntOrNull() ?: 4,
                autoStart)
            toast("Pomodoro settings saved"); show()
        })
        buildAlarmSettings()
    }

    // ------------------------------------------------------------ Stopwatch
    private fun swElapsed(): Long =
        swElapsedBefore + if (swRunning) System.currentTimeMillis() - swStartedWall else 0L

    private fun formatStopwatch(ms: Long): String {
        val totalSec = ms / 1000
        val h = totalSec / 3600; val m = (totalSec % 3600) / 60; val s = totalSec % 60
        val base = if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
        return base + ".%02d".format((ms % 1000) / 10)
    }

    private fun loadStopwatch() {
        val p = getSharedPreferences("kd", Context.MODE_PRIVATE)
        swRunning = p.getBoolean("sw_running", false)
        swStartedWall = p.getLong("sw_started_wall", 0L)
        swElapsedBefore = p.getLong("sw_elapsed_before", 0L)
        swLaps = (p.getString("sw_laps", "") ?: "")
            .split(',').mapNotNull { it.toLongOrNull() }.toMutableList()
    }

    private fun saveStopwatch() {
        getSharedPreferences("kd", Context.MODE_PRIVATE).edit()
            .putBoolean("sw_running", swRunning)
            .putLong("sw_started_wall", swStartedWall)
            .putLong("sw_elapsed_before", swElapsedBefore)
            .putString("sw_laps", swLaps.joinToString(","))
            .apply()
    }

    private fun buildStopwatchTab() {
        display?.text = formatStopwatch(swElapsed())
        statusLine?.text = if (swRunning) "Stopwatch running" else ""
        val prefs = getSharedPreferences("kd", Context.MODE_PRIVATE)
        body.addView(actionRow(
            smallBtn(if (swRunning) "Pause" else "Start") {
                if (swRunning) {
                    swElapsedBefore = swElapsed(); swRunning = false
                } else {
                    swStartedWall = System.currentTimeMillis(); swRunning = true
                }
                saveStopwatch(); show()
            },
            smallBtn("Lap", Theme.accent2) {
                if (!swRunning && swElapsed() == 0L) { toast("Start the stopwatch first") }
                else {
                    swLaps.add(swElapsed())
                    saveStopwatch()
                    if (prefs.getBoolean("sw_lap_vibrate", false)) {
                        try {
                            getSystemService(Vibrator::class.java)?.vibrate(
                                VibrationEffect.createOneShot(60, VibrationEffect.DEFAULT_AMPLITUDE))
                        } catch (e: Exception) { /* ignore */ }
                    }
                    show()
                }
            },
            smallBtn("Reset", Theme.danger) {
                swRunning = false; swElapsedBefore = 0L; swLaps.clear()
                saveStopwatch(); show()
            }
        ))
        val optRow = flowRow()
        var keepOn = prefs.getBoolean("sw_keep_screen_on", false)
        fun renderOpts() {
            optRow.removeAllViews()
            optRow.addView(chip("Keep screen on", keepOn) {
                keepOn = !keepOn
                prefs.edit().putBoolean("sw_keep_screen_on", keepOn).apply()
                applyKeepScreenOn(keepOn); renderOpts()
            })
            val lapVib = prefs.getBoolean("sw_lap_vibrate", false)
            optRow.addView(chip("Vibrate on lap", lapVib) {
                prefs.edit().putBoolean("sw_lap_vibrate", !lapVib).apply(); renderOpts()
            })
        }
        renderOpts()
        applyKeepScreenOn(keepOn)
        body.addView(optRow)

        if (swLaps.isNotEmpty()) {
            body.addView(sectionTitle("Laps (${swLaps.size})"))
            val splits = swLaps.mapIndexed { i, total ->
                total - if (i == 0) 0L else swLaps[i - 1]
            }
            val fastest = splits.minOrNull()
            val slowest = splits.maxOrNull()
            // Newest lap first, like most stopwatch apps.
            for (i in swLaps.indices.reversed()) {
                val split = splits[i]
                val tag = when {
                    swLaps.size > 1 && split == fastest -> "  ·  Fastest"
                    swLaps.size > 1 && split == slowest -> "  ·  Slowest"
                    else -> ""
                }
                val color = when {
                    swLaps.size > 1 && split == fastest -> Theme.secondary(this)
                    swLaps.size > 1 && split == slowest -> Theme.error(this)
                    else -> Theme.text(this)
                }
                val c = card()
                c.addView(label("Lap ${i + 1}$tag", 15f, bold = true, color = color))
                c.addView(label("Split ${formatStopwatch(split)}  ·  " +
                    "Total ${formatStopwatch(swLaps[i])}", 14f, color = Theme.sub(this)))
                body.addView(c)
            }
            body.addView(actionRow(
                smallBtn("Copy laps") {
                    val text = lapsText(splits)
                    getSystemService(ClipboardManager::class.java)
                        ?.setPrimaryClip(ClipData.newPlainText("laps", text))
                    toast("Laps copied")
                },
                smallBtn("Share laps", Theme.accent2) {
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, lapsText(splits))
                    }
                    startActivity(Intent.createChooser(intent, "Share laps"))
                }
            ))
        }
    }

    private fun lapsText(splits: List<Long>): String {
        val sb = StringBuilder("KD Daily stopwatch laps\n")
        swLaps.forEachIndexed { i, total ->
            sb.append("Lap ${i + 1}: split ${formatStopwatch(splits[i])}, " +
                "total ${formatStopwatch(total)}\n")
        }
        return sb.toString().trim()
    }

    private fun applyKeepScreenOn(on: Boolean) {
        if (on && mode == "Stopwatch") window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
}
