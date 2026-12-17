package com.kuldeep.kddaily

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.min

class LevelActivity : Activity(), SensorEventListener {
    private lateinit var bubble: BubbleView
    private lateinit var readout: TextView
    private lateinit var sm: SensorManager

    class BubbleView(ctx: Context) : View(ctx) {
        var dx = 0f; var dy = 0f
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 6f; color = Theme.primary(ctx)
        }
        private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Theme.secondary(ctx) }
        private val cross = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 3f; color = Theme.outline(ctx)
        }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f; val cy = height / 2f
            val r = min(width, height) / 2f - 30f
            canvas.drawCircle(cx, cy, r, ring)
            canvas.drawCircle(cx, cy, r * 0.35f, cross)
            canvas.drawLine(cx - r, cy, cx + r, cy, cross)
            canvas.drawLine(cx, cy - r, cx, cy + r, cross)
            val bx = cx + (dx.coerceIn(-1f, 1f) * (r - 40f))
            val by = cy + (dy.coerceIn(-1f, 1f) * (r - 40f))
            canvas.drawCircle(bx, by, 36f, dot)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val body = screen("Level", "Place your phone down. Bubble in the centre means level")
        bubble = BubbleView(this)
        body.addView(bubble, android.widget.LinearLayout.LayoutParams(-1, dp(360)))
        readout = label("0.0°", 22f, bold = true).apply { gravity = Gravity.CENTER }
        body.addView(readout)
        sm = getSystemService(SensorManager::class.java)
    }

    override fun onResume() {
        super.onResume()
        sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
            sm.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        } ?: run { readout.text = "This phone has no motion sensor" }
    }

    override fun onPause() { super.onPause(); sm.unregisterListener(this) }

    override fun onSensorChanged(event: SensorEvent) {
        val (x, y, z) = Triple(event.values[0], event.values[1], event.values[2])
        bubble.dx = -x / 9.81f
        bubble.dy = y / 9.81f
        bubble.invalidate()
        val tiltX = Math.toDegrees(atan2(x.toDouble(), z.toDouble()))
        val tiltY = Math.toDegrees(atan2(y.toDouble(), z.toDouble()))
        val flat = abs(tiltX) < 1.0 && abs(tiltY) < 1.0
        readout.text = if (flat) "Perfectly level (0.0\u00B0)"
            else "Left-right: ${"%.1f".format(tiltX)}\u00B0  \u00B7  Front-back: ${"%.1f".format(tiltY)}\u00B0"
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}

class RulerActivity : Activity() {
    class RulerView(ctx: Context) : View(ctx) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Theme.text(ctx); strokeWidth = 3f; textSize = 34f
        }
        private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Theme.text(ctx); strokeWidth = 2f; textSize = 26f
        }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val metrics = resources.displayMetrics
            val pxPerCm = metrics.ydpi / 2.54f
            val pxPerInch = metrics.ydpi
            val xCm = width * 0.32f
            val xIn = width * 0.72f
            canvas.drawText("cm", xCm - 20, 44f, paint)
            canvas.drawText("inch", xIn - 34, 44f, paint)
            var mm = 0
            while (true) {
                val y = 70f + mm * pxPerCm / 10f
                if (y > height - 10) break
                val len = when { mm % 10 == 0 -> 90f; mm % 5 == 0 -> 60f; else -> 36f }
                canvas.drawLine(xCm, y, xCm + len, y, if (mm % 10 == 0) paint else small)
                if (mm % 10 == 0) canvas.drawText("${mm / 10}", xCm - 56, y + 12, paint)
                mm++
            }
            var eighth = 0
            while (true) {
                val y = 70f + eighth * pxPerInch / 8f
                if (y > height - 10) break
                val len = when { eighth % 8 == 0 -> 90f; eighth % 4 == 0 -> 60f; else -> 36f }
                canvas.drawLine(xIn, y, xIn + len, y, if (eighth % 8 == 0) paint else small)
                if (eighth % 8 == 0) canvas.drawText("${eighth / 8}", xIn - 56, y + 12, paint)
                eighth++
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val body = screen("Ruler", "On-screen scale for small objects. Approximate, based on your display")
        body.addView(RulerView(this), android.widget.LinearLayout.LayoutParams(-1, dp(560)))
    }
}

class SpeedActivity : Activity(), LocationListener {
    private lateinit var speedText: TextView
    private lateinit var statusText: TextView
    private var maxSpeed = 0f
    private var distance = 0f
    private var last: Location? = null
    private lateinit var lm: LocationManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val body = screen("Speedometer", "GPS speed. Works best outdoors")
        speedText = TextView(this).apply {
            text = "0"; textSize = 90f; gravity = Gravity.CENTER
            setTextColor(Theme.text(this@SpeedActivity))
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD)
            setPadding(0, dp(24), 0, 0)
        }
        body.addView(speedText)
        body.addView(label("km/h", 20f, color = Theme.sub(this)).apply { gravity = Gravity.CENTER })
        statusText = label("Starting GPS...", color = Theme.sub(this)).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(16), 0, 0)
        }
        body.addView(statusText)
        body.addView(btn("Reset max speed and distance", Theme.accent2) {
            maxSpeed = 0f; distance = 0f; last = null
            statusText.text = "Reset done"
        })
        lm = getSystemService(LocationManager::class.java)
    }

    override fun onResume() {
        super.onResume()
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), 7)
            statusText.text = "Location permission is needed. Please allow it."
            return
        }
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 500L, 0f, this)
            statusText.text = "Looking for GPS signal. It locks faster outdoors."
        } catch (e: Exception) {
            statusText.text = "GPS is not available: ${e.message}"
        }
    }

    override fun onPause() {
        super.onPause()
        try { lm.removeUpdates(this) } catch (e: Exception) {}
    }

    override fun onLocationChanged(location: Location) {
        val kmh = location.speed * 3.6f
        speedText.text = "${kmh.toInt()}"
        if (kmh > maxSpeed) maxSpeed = kmh
        last?.let { distance += it.distanceTo(location) }
        last = location
        statusText.text = "Max: ${maxSpeed.toInt()} km/h \u00B7 Distance: ${"%.2f".format(distance / 1000f)} km" +
            " \u00B7 GPS accuracy: \u00B1${location.accuracy.toInt()} m"
    }

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {
        statusText.text = "GPS is off. Turn on Location in your phone settings."
    }
}
