package com.kuldeep.kddaily

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

private fun Context.vibrateOnce(ms: Long = 120) {
    try {
        val v = getSystemService(Vibrator::class.java) ?: return
        v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
    } catch (e: Exception) { /* vibrator unavailable */ }
}

/**
 * Level (deep): zero calibration (flat X/Y + edge), flat/edge modes
 * (auto-switch), X/Y readout, tolerance with green + vibration, units
 * degree / % / mm-per-m, smoothing, hold, keep-screen-on.
 * Calibration persists in prefs (level_cal_x/y/edge).
 */
class LevelActivity : Activity(), SensorEventListener {
    private lateinit var bubble: BubbleView
    private lateinit var readout: TextView
    private lateinit var modeLabel: TextView
    private lateinit var sm: SensorManager
    private var rawX = 0f; private var rawY = 0f; private var rawZ = 9.81f
    private var smoothX = 0f; private var smoothY = 0f; private var smoothZ = 9.81f
    private var haveReading = false
    private var hold = false
    private var wasWithinTolerance = false
    private var mode = "Auto" // Auto | Flat | Edge

    private fun prefs() = getSharedPreferences("kd", Context.MODE_PRIVATE)
    private fun tolerance(): Double =
        prefs().getString("level_tolerance", "1.0")?.toDoubleOrNull() ?: 1.0
    private fun unit(): String = prefs().getString("level_unit", "deg") ?: "deg"
    private fun smoothing(): Int = prefs().getInt("level_smoothing", 70)

    class BubbleView(ctx: Context) : View(ctx) {
        var dx = 0f; var dy = 0f
        var edgeMode = false
        var withinTolerance = false
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 6f; color = Theme.primary(ctx)
        }
        private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
        private val cross = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 3f; color = Theme.outline(ctx)
        }
        private val ctxRef = ctx
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            dot.color = if (withinTolerance) Theme.secondary(ctxRef)
                else Theme.amber
            val cx = width / 2f; val cy = height / 2f
            if (edgeMode) {
                // 1D tube along the phone's long axis
                val halfW = width / 2f - 30f
                val tubeH = 90f
                canvas.drawRoundRect(RectF(cx - halfW, cy - tubeH / 2, cx + halfW,
                    cy + tubeH / 2), tubeH / 2, tubeH / 2, ring)
                canvas.drawLine(cx, cy - tubeH / 2, cx, cy + tubeH / 2, cross)
                val bx = cx + dx.coerceIn(-1f, 1f) * (halfW - 45f)
                canvas.drawCircle(bx, cy, 36f, dot)
            } else {
                val r = min(width, height) / 2f - 30f
                canvas.drawCircle(cx, cy, r, ring)
                canvas.drawCircle(cx, cy, r * 0.35f, cross)
                canvas.drawLine(cx - r, cy, cx + r, cy, cross)
                canvas.drawLine(cx, cy - r, cx, cy + r, cross)
                val bx = cx + dx.coerceIn(-1f, 1f) * (r - 40f)
                val by = cy + dy.coerceIn(-1f, 1f) * (r - 40f)
                canvas.drawCircle(bx, by, 36f, dot)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val body = screen("Level")
        mode = prefs().getString("level_mode", "Auto") ?: "Auto"
        bubble = BubbleView(this)
        body.addView(bubble, LinearLayout.LayoutParams(-1, dp(330)))
        readout = label("0.0\u00B0", 22f, bold = true).apply { gravity = Gravity.CENTER }
        body.addView(readout)
        modeLabel = label("", 14f, color = Theme.sub(this)).apply {
            gravity = Gravity.CENTER
        }
        body.addView(modeLabel)

        val controls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(controls)
        fun renderControls() {
            controls.removeAllViews()
            val modeRow = flowRow()
            listOf("Auto", "Flat", "Edge").forEach { m ->
                modeRow.addView(chip(m, mode == m) {
                    mode = m; prefs().edit().putString("level_mode", m).apply()
                    renderControls(); updateDisplay()
                })
            }
            controls.addView(modeRow)
            controls.addView(actionRow(
                smallBtn("Calibrate zero") { calibrate() },
                smallBtn("Reset calibration") {
                    prefs().edit().remove("level_cal_x").remove("level_cal_y")
                        .remove("level_cal_edge").apply()
                    toast("Calibration reset"); updateDisplay()
                },
                smallBtn(if (hold) "Release hold" else "Hold") {
                    hold = !hold; renderControls()
                }
            ))
            controls.addView(label("Tolerance (green + vibration inside)",
                13f, bold = true, color = Theme.sub(this)))
            val tolRow = flowRow()
            listOf(0.5, 1.0, 2.0).forEach { t ->
                tolRow.addView(chip("$t\u00B0", tolerance() == t) {
                    prefs().edit().putString("level_tolerance", t.toString()).apply()
                    renderControls(); updateDisplay()
                })
            }
            controls.addView(tolRow)
            controls.addView(label("Unit", 13f, bold = true, color = Theme.sub(this)))
            val unitRow = flowRow()
            listOf("deg" to "Degrees \u00B0", "pct" to "Percent %",
                "mmm" to "mm per metre").forEach { (value, name) ->
                unitRow.addView(chip(name, unit() == value) {
                    prefs().edit().putString("level_unit", value).apply()
                    renderControls(); updateDisplay()
                })
            }
            controls.addView(unitRow)
            controls.addView(label("Smoothing", 13f, bold = true,
                color = Theme.sub(this)))
            controls.addView(SeekBar(this).apply {
                max = 95; progress = smoothing()
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                        if (fromUser) prefs().edit().putInt("level_smoothing", p).apply()
                    }
                    override fun onStartTrackingTouch(sb: SeekBar?) {}
                    override fun onStopTrackingTouch(sb: SeekBar?) {}
                })
            })
            val keepOn = prefs().getBoolean("level_keep_on", true)
            val keepRow = flowRow()
            keepRow.addView(chip("Keep screen on: ${if (keepOn) "On" else "Off"}", keepOn) {
                prefs().edit().putBoolean("level_keep_on", !keepOn).apply()
                applyKeepOn(); renderControls()
            })
            controls.addView(keepRow)
            val calibrated = prefs().contains("level_cal_x") ||
                prefs().contains("level_cal_edge")
            controls.addView(label(
                if (calibrated) "Calibrated \u00B7 case/camera bump affects reading; " +
                    "calibrate with the case you use."
                else "Not calibrated. Put the phone on a known-flat surface and tap " +
                    "Calibrate zero. Not a certified tool.",
                13f, color = Theme.sub(this)))
        }
        renderControls()
        sm = getSystemService(SensorManager::class.java)
        applyKeepOn()
    }

    private fun applyKeepOn() {
        if (prefs().getBoolean("level_keep_on", true))
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun calibrate() {
        if (!haveReading) { toast("Wait for a sensor reading"); return }
        val (tiltX, tiltY, edge) = angles()
        if (isEdgeMode()) {
            prefs().edit().putString("level_cal_edge", edge.toString()).apply()
            toast("Edge zero calibrated")
        } else {
            prefs().edit()
                .putString("level_cal_x", tiltX.toString())
                .putString("level_cal_y", tiltY.toString()).apply()
            toast("Zero calibrated")
        }
        updateDisplay()
    }

    /** Raw (uncalibrated) tiltX, tiltY, edge angle in degrees. */
    private fun angles(): Triple<Double, Double, Double> {
        val tiltX = Math.toDegrees(atan2(smoothX.toDouble(), smoothZ.toDouble()))
        val tiltY = Math.toDegrees(atan2(smoothY.toDouble(), smoothZ.toDouble()))
        // Edge: tilt of the phone's long axis from vertical/horizontal plane.
        var edge = Math.toDegrees(atan2(smoothX.toDouble(), smoothY.toDouble()))
        if (edge > 90) edge -= 180
        if (edge < -90) edge += 180
        return Triple(tiltX, tiltY, edge)
    }

    private fun isEdgeMode(): Boolean = when (mode) {
        "Edge" -> true
        "Flat" -> false
        else -> abs(smoothZ) < 4.5f // phone not lying flat
    }

    private fun fmtAngle(deg: Double): String = when (unit()) {
        "pct" -> "%.2f%%".format(tan(Math.toRadians(deg)) * 100)
        "mmm" -> "%.1f mm/m".format(tan(Math.toRadians(deg)) * 1000)
        else -> "%.1f\u00B0".format(deg)
    }

    private fun updateDisplay() {
        if (!haveReading) return
        val (rawTiltX, rawTiltY, rawEdge) = angles()
        val calX = prefs().getString("level_cal_x", "0")?.toDoubleOrNull() ?: 0.0
        val calY = prefs().getString("level_cal_y", "0")?.toDoubleOrNull() ?: 0.0
        val calEdge = prefs().getString("level_cal_edge", "0")?.toDoubleOrNull() ?: 0.0
        val tiltX = rawTiltX - calX
        val tiltY = rawTiltY - calY
        val edge = rawEdge - calEdge
        val edgeMode = isEdgeMode()
        bubble.edgeMode = edgeMode
        val within: Boolean
        if (edgeMode) {
            bubble.dx = (sin(Math.toRadians(edge)) * 2).toFloat().coerceIn(-1f, 1f)
            bubble.dy = 0f
            within = abs(edge) <= tolerance()
            readout.text = if (within) "Level (${fmtAngle(edge)})"
                else "Edge: ${fmtAngle(edge)}"
            modeLabel.text = "Edge mode" + (if (hold) " \u00B7 held" else "")
        } else {
            bubble.dx = (-sin(Math.toRadians(tiltX)) * 2).toFloat().coerceIn(-1f, 1f)
            bubble.dy = (sin(Math.toRadians(tiltY)) * 2).toFloat().coerceIn(-1f, 1f)
            within = abs(tiltX) <= tolerance() && abs(tiltY) <= tolerance()
            readout.text = if (abs(tiltX) < 0.05 && abs(tiltY) < 0.05)
                "Perfectly level (${fmtAngle(0.0)})"
            else "Left-right: ${fmtAngle(tiltX)}  \u00B7  Front-back: ${fmtAngle(tiltY)}"
            modeLabel.text = "Flat mode" + (if (hold) " \u00B7 held" else "")
        }
        bubble.withinTolerance = within
        bubble.invalidate()
        if (within && !wasWithinTolerance) vibrateOnce()
        wasWithinTolerance = within
    }

    override fun onResume() {
        super.onResume()
        applyKeepOn()
        val sensor = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        if (sensor == null) readout.text = "This phone has no motion sensor"
        else sm.registerListener(this, sensor, SensorManager.SENSOR_DELAY_UI)
    }

    override fun onPause() {
        super.onPause()
        sm.unregisterListener(this)
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (hold) return
        rawX = event.values[0]; rawY = event.values[1]; rawZ = event.values[2]
        val alpha = 1f - smoothing() / 100f // higher smoothing = slower follow
        if (!haveReading) {
            smoothX = rawX; smoothY = rawY; smoothZ = rawZ; haveReading = true
        } else {
            smoothX += alpha * (rawX - smoothX)
            smoothY += alpha * (rawY - smoothY)
            smoothZ += alpha * (rawZ - smoothZ)
        }
        updateDisplay()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}

/**
 * Ruler (deep): credit-card (85.60 mm) calibration with persisted factor +
 * badge, draggable caliper markers with live readout, units
 * mm / cm / inch / inch-fraction (1/16), fine-adjust, hold.
 */
class RulerActivity : Activity() {
    private lateinit var rulerView: RulerView
    private lateinit var readout: TextView
    private lateinit var badge: TextView
    private var hold = false
    private var calibrating = false

    private fun prefs() = getSharedPreferences("kd", Context.MODE_PRIVATE)
    private fun unit(): String = prefs().getString("ruler_unit", "cm") ?: "cm"
    private fun pxPerMm(): Float {
        val saved = prefs().getFloat("ruler_px_per_mm", 0f)
        return if (saved > 0) saved else resources.displayMetrics.ydpi / 25.4f
    }
    private fun isCalibrated(): Boolean = prefs().getBoolean("ruler_calibrated", false)

    class RulerView(ctx: Context) : View(ctx) {
        var pxPerMm: Float = ctx.resources.displayMetrics.ydpi / 25.4f
        var markerAmm: Float = 10f   // distance from top zero, mm
        var markerBmm: Float = 50f
        var selected: Int = 1        // 0 = A, 1 = B
        var hold: Boolean = false
        var onMarkersChanged: (() -> Unit)? = null
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Theme.text(ctx); strokeWidth = 3f
            textSize = 13f * ctx.resources.displayMetrics.density
        }
        private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Theme.sub(ctx); strokeWidth = 2f
            textSize = 11f * ctx.resources.displayMetrics.density
        }
        private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            strokeWidth = 5f
        }
        private val ctxRef = ctx
        private var dragging = -1

        private fun yFor(mm: Float): Float = 60f + mm * pxPerMm

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val xCm = width * 0.30f
            val xIn = width * 0.78f
            canvas.drawText("cm", xCm - 24, 40f, paint)
            canvas.drawText("inch", xIn - 30, 40f, paint)
            var mm = 0
            while (true) {
                val y = yFor(mm.toFloat())
                if (y > height - 8) break
                val len = when { mm % 10 == 0 -> 90f; mm % 5 == 0 -> 60f; else -> 36f }
                canvas.drawLine(xCm, y, xCm + len, y, if (mm % 10 == 0) paint else small)
                if (mm % 10 == 0)
                    canvas.drawText("${mm / 10}", xCm - 58, y + 12, paint)
                mm++
            }
            var sixteenth = 0
            while (true) {
                val y = 60f + sixteenth * pxPerMm * 25.4f / 16f
                if (y > height - 8) break
                val len = when {
                    sixteenth % 16 == 0 -> 90f
                    sixteenth % 8 == 0 -> 64f
                    sixteenth % 4 == 0 -> 48f
                    else -> 32f
                }
                canvas.drawLine(xIn, y, xIn + len, y,
                    if (sixteenth % 16 == 0) paint else small)
                if (sixteenth % 16 == 0)
                    canvas.drawText("${sixteenth / 16}", xIn - 58, y + 12, paint)
                sixteenth++
            }
            // Caliper markers
            listOf(markerAmm to 0, markerBmm to 1).forEach { (mmPos, idx) ->
                val y = yFor(mmPos)
                markerPaint.color = if (idx == selected) Theme.error(ctxRef)
                    else Theme.primary(ctxRef)
                canvas.drawLine(10f, y, width - 10f, y, markerPaint)
                canvas.drawCircle(width - 34f, y, 26f, markerPaint)
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (hold) return false
            val maxMm = (height - 70f) / pxPerMm
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    val dA = abs(event.y - yFor(markerAmm))
                    val dB = abs(event.y - yFor(markerBmm))
                    // Only grab a marker when the touch starts near it;
                    // anywhere else the page must still scroll.
                    if (minOf(dA, dB) > 48f * resources.displayMetrics.density) return false
                    parent?.requestDisallowInterceptTouchEvent(true)
                    dragging = if (dA < dB) 0 else 1
                    selected = dragging
                    moveMarker(event.y, maxMm)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (dragging >= 0) { moveMarker(event.y, maxMm); return true }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dragging = -1; return true
                }
            }
            return super.onTouchEvent(event)
        }

        private fun moveMarker(y: Float, maxMm: Float) {
            val mm = ((y - 60f) / pxPerMm).coerceIn(0f, maxMm)
            if (dragging == 0) markerAmm = mm else markerBmm = mm
            invalidate()
            onMarkersChanged?.invoke()
        }

        fun fineAdjust(deltaMm: Float) {
            if (hold) return
            val maxMm = (height - 70f) / pxPerMm
            if (selected == 0) markerAmm = (markerAmm + deltaMm).coerceIn(0f, maxMm)
            else markerBmm = (markerBmm + deltaMm).coerceIn(0f, maxMm)
            invalidate()
            onMarkersChanged?.invoke()
        }

        fun distanceMm(): Float = abs(markerBmm - markerAmm)
    }

    /** Card outline whose width the user matches to a real card (85.60 mm). */
    class CardOutlineView(ctx: Context) : View(ctx) {
        var widthPx: Float = 0f
        private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 5f; color = Theme.primary(ctx)
        }
        private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Theme.sub(ctx)
            textSize = 13f * ctx.resources.displayMetrics.density
            textAlign = Paint.Align.CENTER
        }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = if (widthPx > 0) widthPx else width * 0.9f
            val h = w * 53.98f / 85.60f // standard card aspect
            val left = (width - w) / 2f
            val top = (height - h) / 2f
            canvas.drawRoundRect(RectF(left, top, left + w, top + h), 28f, 28f, outline)
            canvas.drawText("Place your card on this outline", width / 2f,
                top + h / 2f, txt)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val body = screen("Ruler")
        badge = label("", 14f, bold = true)
        body.addView(badge)
        readout = label("", 24f, bold = true).apply { gravity = Gravity.CENTER }
        body.addView(readout)
        rulerView = RulerView(this).apply {
            pxPerMm = this@RulerActivity.pxPerMm()
            onMarkersChanged = { updateReadout() }
        }
        body.addView(rulerView, LinearLayout.LayoutParams(-1, dp(430)))

        val controls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(controls)

        fun renderControls() {
            controls.removeAllViews()
            val unitRow = flowRow()
            listOf("mm" to "mm", "cm" to "cm", "in" to "inch",
                "frac" to "inch fraction").forEach { (value, name) ->
                unitRow.addView(chip(name, unit() == value) {
                    prefs().edit().putString("ruler_unit", value).apply()
                    renderControls(); updateReadout()
                })
            }
            controls.addView(unitRow)
            controls.addView(actionRow(
                smallBtn("-0.1 mm") { rulerView.fineAdjust(-0.1f) },
                smallBtn("+0.1 mm") { rulerView.fineAdjust(0.1f) },
                smallBtn(if (hold) "Release hold" else "Hold") {
                    hold = !hold; rulerView.hold = hold; renderControls()
                }
            ))
            controls.addView(label(
                "Drag the two lines to measure between them. " +
                    "The red line is selected for fine-adjust.",
                13f, color = Theme.sub(this)))

            if (!calibrating) {
                controls.addView(btn("Calibrate with a card (85.60 mm)", Theme.accent2) {
                    calibrating = true; renderControls()
                })
            } else {
                val cardView = CardOutlineView(this)
                controls.addView(cardView, LinearLayout.LayoutParams(-1, dp(230)))
                // Start from current factor so the slider is near the truth.
                var cardWidthPx = pxPerMm() * 85.60f
                cardView.widthPx = cardWidthPx
                val slider = SeekBar(this).apply {
                    max = 1000
                    val screenW = resources.displayMetrics.widthPixels.toFloat()
                    progress = (cardWidthPx / screenW * 1000).toInt().coerceIn(50, 1000)
                    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                            if (!fromUser) return
                            cardWidthPx = screenW * p / 1000f
                            cardView.widthPx = cardWidthPx
                            cardView.invalidate()
                        }
                        override fun onStartTrackingTouch(sb: SeekBar?) {}
                        override fun onStopTrackingTouch(sb: SeekBar?) {}
                    })
                }
                controls.addView(slider)
                controls.addView(actionRow(
                    smallBtn("- fine") {
                        cardWidthPx -= 1f; cardView.widthPx = cardWidthPx
                        cardView.invalidate()
                    },
                    smallBtn("+ fine") {
                        cardWidthPx += 1f; cardView.widthPx = cardWidthPx
                        cardView.invalidate()
                    }
                ))
                controls.addView(btn("Save calibration") {
                    val factor = cardWidthPx / 85.60f
                    prefs().edit()
                        .putFloat("ruler_px_per_mm", factor)
                        .putBoolean("ruler_calibrated", true)
                        .apply()
                    rulerView.pxPerMm = factor
                    rulerView.invalidate()
                    calibrating = false
                    toast("Ruler calibrated")
                    renderControls(); updateReadout()
                })
                controls.addView(btn("Cancel", Theme.danger) {
                    calibrating = false; renderControls()
                })
            }
            if (isCalibrated()) {
                controls.addView(actionRow(smallBtn("Reset calibration", Theme.danger) {
                    prefs().edit().remove("ruler_px_per_mm")
                        .putBoolean("ruler_calibrated", false).apply()
                    rulerView.pxPerMm = pxPerMm()
                    rulerView.invalidate()
                    renderControls(); updateReadout()
                }))
            }
        }
        renderControls()
        updateReadout()
    }

    private fun formatDistance(mm: Float): String = when (unit()) {
        "mm" -> "%.1f mm".format(mm)
        "in" -> "%.2f inch".format(mm / 25.4f)
        "frac" -> {
            val total16 = (mm / 25.4f * 16).toInt()
            val whole = total16 / 16
            var num = total16 % 16
            var den = 16
            while (num > 0 && num % 2 == 0) { num /= 2; den /= 2 }
            when {
                num == 0 -> "$whole inch"
                whole == 0 -> "$num/$den inch"
                else -> "$whole $num/$den inch"
            }
        }
        else -> "%.2f cm".format(mm / 10f)
    }

    private fun updateReadout() {
        badge.text = if (isCalibrated()) "\u2713 Calibrated"
            else "Uncalibrated \u2014 reading is approximate"
        badge.setTextColor(if (isCalibrated()) Theme.secondary(this)
            else Theme.error(this))
        readout.text = formatDistance(rulerView.distanceMm()) +
            if (hold) "  (held)" else ""
    }
}

/**
 * Speedometer (deep): gauge + digital, average speed, trip time/distance,
 * GPS accuracy badge + weak-signal warning, overspeed alert (colour +
 * vibration), km/h / mph, HUD mirror mode, smoothing, pause/resume trip,
 * bad-GPS spike filtering. Foreground only (updates stop in onPause).
 * No compass (removed feature stays removed).
 */
class SpeedActivity : Activity(), LocationListener {
    private lateinit var gauge: GaugeView
    private lateinit var speedText: TextView
    private lateinit var unitLabel: TextView
    private lateinit var statusText: TextView
    private lateinit var statsText: TextView
    private lateinit var hudWrap: LinearLayout
    private lateinit var lm: LocationManager

    private var displaySpeedKmh = 0f
    private var maxSpeedKmh = 0f
    private var distanceM = 0f
    private var last: Location? = null
    private var lastFixAt = 0L
    private var tripStartedAt = 0L
    private var pausedTotalMs = 0L
    private var pauseStartedAt = 0L
    private var tripPaused = false
    private var lastOverspeedVibrate = 0L
    private val handler = Handler(Looper.getMainLooper())

    private fun prefs() = getSharedPreferences("kd", Context.MODE_PRIVATE)
    private fun useMph(): Boolean = prefs().getString("speed_unit", "kmh") == "mph"
    private fun limitKmh(): Int = prefs().getInt("speed_limit", 0)
    private fun convert(kmh: Float): Float = if (useMph()) kmh * 0.621371f else kmh
    private fun unitName(): String = if (useMph()) "mph" else "km/h"

    class GaugeView(ctx: Context) : View(ctx) {
        var speed: Float = 0f          // in display unit
        var maxScale: Float = 160f
        var overspeed: Boolean = false
        var stale: Boolean = false
        private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 26f
            strokeCap = Paint.Cap.ROUND
        }
        private val needle = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            strokeWidth = 8f; strokeCap = Paint.Cap.ROUND
        }
        private val tickTxt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 12f * ctx.resources.displayMetrics.density
            textAlign = Paint.Align.CENTER
        }
        private val ctxRef = ctx

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height * 0.62f
            val r = min(width, height) * 0.42f
            val rect = RectF(cx - r, cy - r, cx + r, cy + r)
            // Background arc 150°..390° (240° sweep)
            arc.color = Theme.surfaceVariant(ctxRef)
            canvas.drawArc(rect, 150f, 240f, false, arc)
            // Speed arc
            val frac = (speed / maxScale).coerceIn(0f, 1f)
            arc.color = when {
                stale -> Theme.outline(ctxRef)
                overspeed -> Theme.error(ctxRef)
                else -> Theme.secondary(ctxRef)
            }
            if (frac > 0) canvas.drawArc(rect, 150f, 240f * frac, false, arc)
            // Ticks + labels every 20
            tickTxt.color = Theme.sub(ctxRef)
            var v = 0f
            while (v <= maxScale) {
                val ang = Math.toRadians((150f + 240f * v / maxScale).toDouble())
                val tx = cx + (r + 34f) * cos(ang).toFloat()
                val ty = cy + (r + 34f) * sin(ang).toFloat()
                canvas.drawText(v.toInt().toString(), tx, ty + 12f, tickTxt)
                v += 20f
            }
            // Needle
            val ang = Math.toRadians((150f + 240f * frac).toDouble())
            needle.color = if (overspeed && !stale) Theme.error(ctxRef)
                else Theme.text(ctxRef)
            canvas.drawLine(cx, cy,
                cx + (r - 30f) * cos(ang).toFloat(),
                cy + (r - 30f) * sin(ang).toFloat(), needle)
            canvas.drawCircle(cx, cy, 14f, needle)
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            updateStats()
            // Weak GPS: no fix for 5s -> mark stale, do not freeze silently
            val stale = lastFixAt > 0 &&
                SystemClock.elapsedRealtime() - lastFixAt > 5000
            if (stale != gauge.stale) {
                gauge.stale = stale
                gauge.invalidate()
                if (stale) statusText.text =
                    "GPS signal weak \u2014 speed may be outdated. Go outdoors."
            }
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val body = screen("Speedometer")
        tripStartedAt = SystemClock.elapsedRealtime()

        hudWrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        gauge = GaugeView(this)
        hudWrap.addView(gauge, LinearLayout.LayoutParams(-1, dp(270)))
        speedText = TextView(this).apply {
            text = "0"; textSize = 76f; gravity = Gravity.CENTER
            setTextColor(Theme.text(this@SpeedActivity))
            typeface = bold()
        }
        hudWrap.addView(speedText)
        unitLabel = label(unitName(), 20f, color = Theme.sub(this)).apply {
            gravity = Gravity.CENTER
        }
        hudWrap.addView(unitLabel)
        body.addView(hudWrap)
        applyHud()

        statusText = label("Starting GPS...", color = Theme.sub(this)).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(12), 0, 0)
        }
        body.addView(statusText)
        statsText = label("", 15f).apply { gravity = Gravity.CENTER }
        body.addView(statsText)

        val controls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(controls)
        fun renderControls() {
            controls.removeAllViews()
            controls.addView(actionRow(
                smallBtn(if (tripPaused) "Resume trip" else "Pause trip") {
                    if (tripPaused) {
                        pausedTotalMs += SystemClock.elapsedRealtime() - pauseStartedAt
                        tripPaused = false
                        last = null
                    } else {
                        pauseStartedAt = SystemClock.elapsedRealtime()
                        tripPaused = true
                    }
                    renderControls(); updateStats()
                },
                smallBtn("Reset trip", Theme.danger) {
                    maxSpeedKmh = 0f; distanceM = 0f; last = null
                    tripStartedAt = SystemClock.elapsedRealtime()
                    pausedTotalMs = 0; tripPaused = false
                    statusText.text = "Trip reset"
                    renderControls(); updateStats()
                }
            ))
            val unitRow = flowRow()
            unitRow.addView(chip("km/h", !useMph()) {
                prefs().edit().putString("speed_unit", "kmh").apply()
                unitLabel.text = unitName(); renderControls(); updateDisplay()
            })
            unitRow.addView(chip("mph", useMph()) {
                prefs().edit().putString("speed_unit", "mph").apply()
                unitLabel.text = unitName(); renderControls(); updateDisplay()
            })
            val hud = prefs().getBoolean("speed_hud", false)
            unitRow.addView(chip("HUD mirror: ${if (hud) "On" else "Off"}", hud) {
                prefs().edit().putBoolean("speed_hud", !hud).apply()
                applyHud(); renderControls()
            })
            controls.addView(unitRow)

            controls.addView(label("Overspeed alert limit (km/h, 0 = off)",
                13f, bold = true, color = Theme.sub(this)))
            val limitRow = flowRow()
            listOf(0, 40, 60, 80, 100, 120).forEach { limit ->
                limitRow.addView(chip(
                    if (limit == 0) "Off" else "$limit", limitKmh() == limit) {
                    prefs().edit().putInt("speed_limit", limit).apply()
                    renderControls(); updateDisplay()
                })
            }
            controls.addView(limitRow)

            controls.addView(label("Smoothing", 13f, bold = true,
                color = Theme.sub(this)))
            controls.addView(SeekBar(this).apply {
                max = 90
                progress = prefs().getInt("speed_smoothing", 40)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                        if (fromUser) prefs().edit().putInt("speed_smoothing", p).apply()
                    }
                    override fun onStartTrackingTouch(sb: SeekBar?) {}
                    override fun onStopTrackingTouch(sb: SeekBar?) {}
                })
            })
            val keepOn = prefs().getBoolean("speed_keep_on", true)
            val keepRow = flowRow()
            keepRow.addView(chip("Keep screen on: ${if (keepOn) "On" else "Off"}", keepOn) {
                prefs().edit().putBoolean("speed_keep_on", !keepOn).apply()
                applyKeepOn(); renderControls()
            })
            controls.addView(keepRow)
            controls.addView(label(
                "Works only while this screen is open (foreground). " +
                    "HUD mode mirrors the display for windshield reflection.",
                13f, color = Theme.sub(this)))
        }
        renderControls()
        lm = getSystemService(LocationManager::class.java)
        applyKeepOn()
        updateStats()
    }

    private fun applyHud() {
        hudWrap.scaleX = if (prefs().getBoolean("speed_hud", false)) -1f else 1f
    }

    private fun applyKeepOn() {
        if (prefs().getBoolean("speed_keep_on", true))
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun tripElapsedMs(): Long {
        val now = SystemClock.elapsedRealtime()
        val pausedNow = if (tripPaused) now - pauseStartedAt else 0
        return now - tripStartedAt - pausedTotalMs - pausedNow
    }

    private fun updateStats() {
        val elapsedSec = tripElapsedMs() / 1000
        val avgKmh = if (elapsedSec > 0) distanceM / elapsedSec * 3.6f else 0f
        val time = "%d:%02d:%02d".format(
            elapsedSec / 3600, (elapsedSec % 3600) / 60, elapsedSec % 60)
        statsText.text =
            "Average: ${convert(avgKmh).toInt()} ${unitName()} \u00B7 " +
                "Max: ${convert(maxSpeedKmh).toInt()} ${unitName()}\n" +
                "Distance: ${"%.2f".format(distanceM / 1000f)} km \u00B7 Trip time: $time" +
                if (tripPaused) " (paused)" else ""
    }

    private fun updateDisplay() {
        val shown = convert(displaySpeedKmh)
        speedText.text = shown.toInt().toString()
        val limit = limitKmh()
        val over = limit > 0 && displaySpeedKmh > limit
        speedText.setTextColor(
            if (over) Theme.error(this) else Theme.text(this))
        gauge.speed = shown
        gauge.maxScale = if (useMph()) 100f else 160f
        gauge.overspeed = over
        gauge.invalidate()
        if (over) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastOverspeedVibrate > 5000) {
                lastOverspeedVibrate = now
                vibrateOnce(250)
            }
            statusText.text = "Overspeed! Limit $limit km/h"
            statusText.setTextColor(Theme.error(this))
        }
    }

    override fun onResume() {
        super.onResume()
        applyKeepOn()
        handler.removeCallbacks(ticker)
        handler.post(ticker)
        startGps()
    }

    private fun startGps() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), 7)
            statusText.text = "Location permission is needed. Please allow it."
            return
        }
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 500L, 0f, this)
            if (lastFixAt == 0L)
                statusText.text = "Looking for GPS signal. It locks faster outdoors."
        } catch (e: Exception) {
            statusText.text = "GPS is not available: ${e.message}"
        }
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(ticker)
        try { lm.removeUpdates(this) } catch (e: Exception) { /* ignore */ }
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onLocationChanged(location: Location) {
        lastFixAt = SystemClock.elapsedRealtime()
        gauge.stale = false

        // --- Bad-GPS spike filter ---
        val accuracy = if (location.hasAccuracy()) location.accuracy else 999f
        val prev = last
        if (prev != null && !tripPaused) {
            val dtSec = (location.time - prev.time) / 1000f
            val dist = prev.distanceTo(location)
            if (dtSec > 0) {
                val impliedKmh = dist / dtSec * 3.6f
                // Teleport spike: implied speed absurd vs reported speed.
                if (impliedKmh > 250f ||
                    (impliedKmh > 120f && abs(impliedKmh - location.speed * 3.6f) > 80f)) {
                    statusText.text = "GPS jump ignored (bad fix)"
                    return
                }
            }
        }
        if (accuracy > 60f) {
            statusText.text = "GPS accuracy very low (\u00B1${accuracy.toInt()} m) \u2014 fix ignored"
            statusText.setTextColor(Theme.error(this))
            return
        }

        val kmh = location.speed * 3.6f
        // Smoothing (exponential), but snap when nearly stopped.
        val alpha = 1f - prefs().getInt("speed_smoothing", 40) / 100f
        displaySpeedKmh = if (kmh < 1f) 0f
            else displaySpeedKmh + alpha * (kmh - displaySpeedKmh)
        if (displaySpeedKmh > maxSpeedKmh) maxSpeedKmh = displaySpeedKmh

        if (!tripPaused && prev != null && accuracy <= 30f) {
            val dist = prev.distanceTo(location)
            // Ignore jitter while standing still.
            if (kmh > 1.5f && dist < 200f) distanceM += dist
        }
        last = location

        val badge = when {
            accuracy <= 10f -> "GPS accuracy: \u00B1${accuracy.toInt()} m (good)"
            accuracy <= 25f -> "GPS accuracy: \u00B1${accuracy.toInt()} m"
            else -> "GPS weak: \u00B1${accuracy.toInt()} m \u2014 speed may be off"
        }
        val limit = limitKmh()
        if (!(limit > 0 && displaySpeedKmh > limit)) {
            statusText.text = badge
            statusText.setTextColor(
                if (accuracy > 25f) Theme.error(this) else Theme.sub(this))
        }
        updateDisplay()
        updateStats()
    }

    override fun onRequestPermissionsResult(requestCode: Int,
                                            permissions: Array<out String>,
                                            grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 7) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startGps()
            else statusText.text =
                "Location permission denied. Allow it in phone Settings > Apps > KD Daily."
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    override fun onProviderEnabled(provider: String) { startGps() }
    override fun onProviderDisabled(provider: String) {
        statusText.text = "GPS is off. Turn on Location in your phone settings."
        statusText.setTextColor(Theme.error(this))
    }
}
