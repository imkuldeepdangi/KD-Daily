package com.kuldeep.kddaily

import android.app.Activity
import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.util.DisplayMetrics
import android.widget.LinearLayout
import android.widget.VideoView
import java.io.File
import java.util.Locale

class ScreenRecordService : Service() {
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var recorder: MediaRecorder? = null
    private var outputFile: File? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") {
            stopRecording()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        Remind.ensureChannel(this)
        val notification = Notification.Builder(this, Remind.CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("KD Daily \u2014 Screen recording in progress")
            .setContentText("Open the app to stop recording")
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(4242, notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(4242, notification)
        }
        @Suppress("DEPRECATION")
        val resultCode = intent?.getIntExtra("resultCode", Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        @Suppress("DEPRECATION")
        val data: Intent? = intent?.getParcelableExtra("data")
        if (data == null || resultCode != Activity.RESULT_OK) { stopSelf(); return START_NOT_STICKY }
        try {
            startRecording(resultCode, data)
            isRecording = true
        } catch (e: Exception) {
            isRecording = false
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startRecording(resultCode: Int, data: Intent) {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        projection = mpm.getMediaProjection(resultCode, data)
        val metrics = resources.displayMetrics
        val width = metrics.widthPixels
        val height = metrics.heightPixels
        val density = metrics.densityDpi
        val dir = File(getExternalFilesDir(null), "screen-recordings").apply { mkdirs() }
        val name = "Screen " + java.text.SimpleDateFormat("dd MMM hh-mm a", Locale.getDefault())
            .format(java.util.Date())
        outputFile = File(dir, "$name.mp4")
        recorder = MediaRecorder().apply {
            setVideoSource(MediaRecorder.VideoSource.SURFACE)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            setVideoSize(width, height)
            setVideoFrameRate(30)
            setVideoEncodingBitRate(6_000_000)
            setOutputFile(outputFile!!.absolutePath)
            prepare()
        }
        projection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopRecording() }
        }, null)
        virtualDisplay = projection?.createVirtualDisplay(
            "KD Daily Screen", width, height, density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            recorder!!.surface, null, null
        )
        recorder?.start()
    }

    private fun stopRecording() {
        isRecording = false
        try { recorder?.stop() } catch (e: Exception) { outputFile?.delete() }
        recorder?.release(); recorder = null
        virtualDisplay?.release(); virtualDisplay = null
        try { projection?.stop() } catch (e: Exception) {}
        projection = null
    }

    companion object { @Volatile var isRecording = false }
}

class ScreenRecordActivity : Activity() {
    private lateinit var body: LinearLayout
    private lateinit var mpm: MediaProjectionManager

    private fun dir(): File = File(getExternalFilesDir(null), "screen-recordings").apply { mkdirs() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mpm = getSystemService(MediaProjectionManager::class.java)
        body = screen("Screen Recording", "Records everything on your screen")
        show()
    }

    override fun onResume() { super.onResume(); show() }

    private fun show() {
        body.removeAllViews()
        val recording = ScreenRecordService.isRecording
        body.addView(btn(
            if (recording) "Stop recording" else "Start screen recording",
            if (recording) Theme.danger else Theme.accent
        ) {
            if (recording) {
                startService(Intent(this, ScreenRecordService::class.java).apply { action = "STOP" })
                toast("Recording saved")
                body.postDelayed({ show() }, 800)
            } else {
                @Suppress("DEPRECATION")
                startActivityForResult(mpm.createScreenCaptureIntent(), 55)
            }
        })
        body.addView(label(
            "Your phone will ask for permission when you start. Tap \u2018Start now\u2019. " +
                "A notification stays visible while recording. Do not record screens that show passwords.",
            13f, color = Theme.sub(this)
        ))
        val files = dir().listFiles()?.filter { it.extension == "mp4" && it.length() > 0 }
            ?.sortedByDescending { it.lastModified() } ?: emptyList()
        body.addView(sectionTitle("Recordings (${files.size})"))
        if (files.isEmpty()) body.addView(emptyState("screen", "No screen recordings yet", "Start one above and it will appear here."))
        files.forEach { f ->
            val c = card()
            c.addView(label(f.nameWithoutExtension, 16f, bold = true))
            c.addView(label("${fmtDate(f.lastModified())} • ${f.length() / 1024 / 1024} MB",
                13f, color = Theme.sub(this)))
            c.addView(row(
                smallBtn("Play") { playHere(f) },
                smallBtn("Delete", Theme.danger) { f.delete(); show() }
            ))
            body.addView(c)
        }
    }

    private fun playHere(f: File) {
        val video = VideoView(this).apply {
            setVideoURI(Uri.fromFile(f))
            layoutParams = LinearLayout.LayoutParams(-1, dp(420))
            setOnPreparedListener { it.start() }
        }
        body.addView(video, 2)
        video.requestFocus()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 55) {
            if (resultCode == RESULT_OK && data != null) {
                val svc = Intent(this, ScreenRecordService::class.java).apply {
                    putExtra("resultCode", resultCode)
                    putExtra("data", data)
                }
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc) else startService(svc)
                toast("Recording started")
                body.postDelayed({ show() }, 800)
            } else {
                toast("Permission denied, recording did not start")
            }
        }
    }
}
