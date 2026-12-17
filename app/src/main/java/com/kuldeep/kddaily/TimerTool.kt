package com.kuldeep.kddaily

import android.app.Activity
import android.media.RingtoneManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView

class TimerActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var display: TextView
    private lateinit var minutesInput: android.widget.EditText
    private var mode = "Timer"
    private var running = false
    private var endAt = 0L          // timer
    private var startedAt = 0L      // stopwatch
    private var elapsedBefore = 0L  // stopwatch pause

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            if (mode == "Timer") {
                val left = endAt - SystemClock.elapsedRealtime()
                if (left <= 0) {
                    running = false
                    display.text = "00:00"
                    toast("Time is up!")
                    try {
                        RingtoneManager.getRingtone(
                            this@TimerActivity,
                            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                        )?.play()
                    } catch (e: Exception) { }
                    return
                }
                display.text = format(left)
            } else {
                display.text = format(elapsedBefore + SystemClock.elapsedRealtime() - startedAt, true)
            }
            handler.postDelayed(this, 100)
        }
    }

    private fun format(ms: Long, centis: Boolean = false): String {
        val totalSec = ms / 1000
        val h = totalSec / 3600; val m = (totalSec % 3600) / 60; val s = totalSec % 60
        val base = if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
        return if (centis) base + ".%02d".format((ms % 1000) / 10) else base
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val body = screen("Timer / Stopwatch", "Countdowns and stopwatch")
        val modeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        body.addView(modeRow)
        fun renderModes() {
            modeRow.removeAllViews()
            modeRow.addView(chip("Timer", mode == "Timer") {
                mode = "Timer"; stopAll(); display.text = "00:00"; renderModes()
            })
            modeRow.addView(chip("Stopwatch", mode == "Stopwatch") {
                mode = "Stopwatch"; stopAll(); display.text = "00:00.00"; renderModes()
            })
        }

        val displayCard = tonalCard()
        display = TextView(this).apply {
            text = "00:00"; textSize = 64f; gravity = Gravity.CENTER; typeface = bold()
            setTextColor(Theme.onPrimaryContainer(this@TimerActivity))
            setPadding(0, dp(20), 0, dp(20))
            fontFeatureSettings = "tnum"
        }
        displayCard.addView(display)
        body.addView(displayCard)

        minutesInput = input("Timer minutes, e.g. 5", number = true)
        body.addView(minutesInput)

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
        }
        controls.addView(smallBtn("Start") {
            if (running) return@smallBtn
            if (mode == "Timer") {
                val mins = minutesInput.text.toString().toDoubleOrNull()
                if (mins == null || mins <= 0) { toast("Enter the minutes"); return@smallBtn }
                endAt = SystemClock.elapsedRealtime() + (mins * 60_000).toLong()
            } else {
                startedAt = SystemClock.elapsedRealtime()
            }
            running = true; handler.post(tick)
        })
        controls.addView(smallBtn("Pause", Theme.accent2) {
            if (!running) return@smallBtn
            running = false
            if (mode == "Stopwatch") {
                elapsedBefore += SystemClock.elapsedRealtime() - startedAt
            } else {
                val left = endAt - SystemClock.elapsedRealtime()
                minutesInput.setText("%.2f".format(left / 60000.0))
            }
        })
        controls.addView(smallBtn("Reset", Theme.danger) {
            stopAll()
            display.text = if (mode == "Timer") "00:00" else "00:00.00"
        })
        body.addView(controls)
        renderModes()

        body.addView(label("Keep the app open while the timer runs, otherwise the alarm will not ring.",
            13f, color = Theme.sub(this)).apply {
            gravity = Gravity.CENTER; setPadding(dp(16), dp(20), dp(16), 0)
        })
    }

    private fun stopAll() {
        running = false; elapsedBefore = 0; handler.removeCallbacks(tick)
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(tick)
    }
}
