package com.kuldeep.kddaily

import android.app.Activity
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.LinearLayout
import android.widget.MediaController
import android.widget.VideoView
import java.io.File
import java.util.Locale
import kotlin.math.max

/**
 * Screen Recording.
 *
 * v1.2.0 fix notes: the old version recorded at the phone's full native
 * resolution (often 1080x2400 or higher, sometimes with odd dimensions).
 * Many phone encoders reject that in MediaRecorder.prepare()/start(), and
 * the failure was swallowed — the app said "Recording started" but nothing
 * was recorded. Now the video is scaled to a safe size (long edge max
 * 1280, both dimensions even), the bitrate matches the size, failures are
 * reported to the user with the reason, the saved file is verified, and
 * the notification has a Stop action.
 */
class ScreenRecordService : Service() {
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var recorder: MediaRecorder? = null
    private var outputFile: File? = null
    private var stopping = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") {
            finishRecording()
            return START_NOT_STICKY
        }
        Remind.ensureChannel(this)
        val stopIntent = PendingIntent.getService(
            this, 4243,
            Intent(this, ScreenRecordService::class.java).apply { action = "STOP" },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openIntent = PendingIntent.getActivity(
            this, 4244,
            Intent(this, ScreenRecordActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(this, Remind.CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("KD Daily — Screen recording in progress")
            .setContentText("Tap Stop when you are done")
            .setContentIntent(openIntent)
            .addAction(Notification.Action.Builder(null, "Stop", stopIntent).build())
            .setOngoing(true)
            .build()
        // Android 14+: the mediaProjection foreground service must be running
        // before getMediaProjection() is called.
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(4242, notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(4242, notification)
        }
        val resultCode = intent?.getIntExtra("resultCode", Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra("data", Intent::class.java)
        } else {
            @Suppress("DEPRECATION") intent?.getParcelableExtra("data")
        }
        if (data == null || resultCode != Activity.RESULT_OK) {
            lastError = "Screen recording permission was not granted."
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            startRecording(resultCode, data)
            isRecording = true
            lastError = null
        } catch (e: Exception) {
            isRecording = false
            lastError = "Could not start recording: ${e.message ?: e.javaClass.simpleName}"
            cleanup(deleteFile = true)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startRecording(resultCode: Int, data: Intent) {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        projection = mpm.getMediaProjection(resultCode, data)
            ?: throw IllegalStateException("MediaProjection unavailable")
        val metrics = resources.displayMetrics
        // Scale down to an encoder-safe size: long edge <= 1280, even numbers.
        var width = metrics.widthPixels
        var height = metrics.heightPixels
        val longEdge = max(width, height)
        if (longEdge > 1280) {
            val scale = 1280f / longEdge
            width = (width * scale).toInt()
            height = (height * scale).toInt()
        }
        width = max(320, width / 2 * 2)
        height = max(320, height / 2 * 2)
        val density = metrics.densityDpi
        val dir = File(getExternalFilesDir(null) ?: filesDir, "screen-recordings").apply { mkdirs() }
        val name = "Screen " + java.text.SimpleDateFormat("dd MMM hh-mm-ss a", Locale.ENGLISH)
            .format(java.util.Date())
        outputFile = File(dir, "$name.mp4")
        recorder = (if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this)
                    else @Suppress("DEPRECATION") MediaRecorder()).apply {
            setVideoSource(MediaRecorder.VideoSource.SURFACE)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            setVideoSize(width, height)
            setVideoFrameRate(30)
            // ~0.15 bits per pixel per frame, clamped to a safe range.
            setVideoEncodingBitRate((width * height * 30 * 0.15).toInt().coerceIn(1_500_000, 8_000_000))
            setOutputFile(outputFile!!.absolutePath)
            prepare()
        }
        // Android 14+ requires the callback before createVirtualDisplay().
        projection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                if (!stopping) finishRecording()
            }
        }, Handler(Looper.getMainLooper()))
        virtualDisplay = projection?.createVirtualDisplay(
            "KD Daily Screen", width, height, density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            recorder!!.surface, null, null
        ) ?: throw IllegalStateException("Virtual display could not be created")
        recorder?.start()
    }

    private fun finishRecording() {
        if (stopping) return
        stopping = true
        val wasRecording = isRecording
        isRecording = false
        var ok = true
        try { recorder?.stop() } catch (e: Exception) { ok = false }
        val f = outputFile
        cleanup(deleteFile = false)
        if (wasRecording && (!ok || f == null || !f.exists() || f.length() == 0L)) {
            f?.delete()
            lastError = "Recording was too short or failed. Please record again."
        } else if (wasRecording) {
            lastError = null
            lastSavedName = f?.nameWithoutExtension
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun cleanup(deleteFile: Boolean) {
        try { recorder?.release() } catch (e: Exception) { /* ignore */ }
        recorder = null
        try { virtualDisplay?.release() } catch (e: Exception) { /* ignore */ }
        virtualDisplay = null
        try { projection?.stop() } catch (e: Exception) { /* ignore */ }
        projection = null
        if (deleteFile) outputFile?.delete()
        outputFile = null
    }

    override fun onDestroy() {
        if (isRecording) {
            isRecording = false
            try { recorder?.stop() } catch (e: Exception) { outputFile?.delete() }
        }
        cleanup(deleteFile = false)
        super.onDestroy()
    }

    companion object {
        @Volatile var isRecording = false
        @Volatile var lastError: String? = null
        @Volatile var lastSavedName: String? = null
    }
}

class ScreenRecordActivity : Activity() {
    private lateinit var body: LinearLayout
    private lateinit var mpm: MediaProjectionManager
    private var playingFile: File? = null

    private fun dir(): File =
        File(getExternalFilesDir(null) ?: filesDir, "screen-recordings").apply { mkdirs() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mpm = getSystemService(MediaProjectionManager::class.java)
        body = screen("Screen Recording")
        show()
    }

    override fun onResume() { super.onResume(); show() }

    private fun durationMs(f: File): Long = try {
        val r = MediaMetadataRetriever()
        r.setDataSource(f.absolutePath)
        val d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        r.release()
        d
    } catch (e: Exception) { 0L }

    private fun show() {
        body.removeAllViews()
        val recording = ScreenRecordService.isRecording
        body.addView(btn(
            if (recording) "Stop recording" else "Start screen recording",
            if (recording) Theme.danger else Theme.accent
        ) {
            if (recording) {
                startService(Intent(this, ScreenRecordService::class.java).apply { action = "STOP" })
                body.postDelayed({
                    ScreenRecordService.lastError?.let { toast(it) }
                        ?: toast("Recording saved")
                    show()
                }, 900)
            } else {
                ScreenRecordService.lastError = null
                @Suppress("DEPRECATION")
                startActivityForResult(mpm.createScreenCaptureIntent(), 55)
            }
        })
        if (!recording) {
            body.addView(label(
                "Android will ask for permission — tap \u2018Start now\u2019.",
                13f, color = Theme.sub(this)
            ))
            ScreenRecordService.lastError?.let {
                body.addView(label(it, 14f, color = Theme.error(this)))
            }
        }
        val files = dir().listFiles()?.filter { it.extension == "mp4" && it.length() > 0 }
            ?.sortedByDescending { it.lastModified() } ?: emptyList()
        body.addView(sectionTitle("Recordings (${files.size})"))
        if (files.isEmpty()) body.addView(emptyState("screen", "No screen recordings yet", ""))
        files.forEach { f ->
            val c = card()
            c.addView(label(f.nameWithoutExtension, 16f, bold = true))
            val durSec = (durationMs(f) / 1000).toInt()
            c.addView(label(
                "${fmtDate(f.lastModified())} • %d:%02d • %.1f MB".format(
                    durSec / 60, durSec % 60, f.length() / 1024.0 / 1024.0),
                13f, color = Theme.sub(this)
            ))
            if (playingFile?.absolutePath == f.absolutePath) {
                val video = VideoView(this).apply {
                    setVideoURI(Uri.fromFile(f))
                    layoutParams = LinearLayout.LayoutParams(-1, dp(420)).apply {
                        topMargin = dp(8); bottomMargin = dp(8)
                    }
                    setMediaController(MediaController(this@ScreenRecordActivity).also {
                        it.setAnchorView(this)
                    })
                    setOnPreparedListener { it.start() }
                    setOnErrorListener { _, _, _ ->
                        toast("This recording could not be played.")
                        playingFile = null; show()
                        true
                    }
                }
                c.addView(video)
            }
            c.addView(actionRow(
                smallBtn(if (playingFile?.absolutePath == f.absolutePath) "Close" else "Play") {
                    playingFile = if (playingFile?.absolutePath == f.absolutePath) null else f
                    show()
                },
                smallBtn("Delete", Theme.danger) {
                    if (playingFile?.absolutePath == f.absolutePath) playingFile = null
                    f.delete(); show()
                }
            ))
            body.addView(c)
        }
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
                body.postDelayed({
                    if (ScreenRecordService.isRecording) toast("Recording started")
                    else ScreenRecordService.lastError?.let { toast(it) }
                    show()
                }, 900)
            } else {
                toast("Permission denied, recording did not start")
            }
        }
    }
}
