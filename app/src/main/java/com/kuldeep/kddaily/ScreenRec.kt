package com.kuldeep.kddaily

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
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
import android.widget.SeekBar
import android.widget.TextView
import android.widget.VideoView
import java.io.File
import java.util.Locale
import kotlin.math.max

/**
 * Screen Recording with both voices: internal (phone) audio + microphone,
 * mixed by the custom pipeline in ScreenAudio.kt.
 *
 * Settings live in SharedPreferences so the service can read them directly:
 *   scr_audio_mode (NONE/MIC/INTERNAL/BOTH, default BOTH on Android 10+)
 *   scr_mic_vol / scr_internal_vol (0..150, default 100)
 *   scr_echo_reduction (default true), scr_quality (preset index),
 *   scr_audio_bitrate (bps), scr_countdown (3-second countdown, default false)
 */
data class ScreenQuality(val name: String, val longEdge: Int, val fps: Int, val bitrate: Int)

val SCREEN_QUALITIES = listOf(
    ScreenQuality("Low", 854, 24, 2_000_000),
    ScreenQuality("Balanced", 1280, 30, 4_500_000),
    ScreenQuality("High", 1920, 30, 8_000_000),
    ScreenQuality("Maximum", 2560, 30, 12_000_000)
)

object ScreenRecPrefs {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("kd", Context.MODE_PRIVATE)

    fun mode(ctx: Context): ScreenAudioMode {
        val saved = prefs(ctx).getString("scr_audio_mode", null)
        var mode = try {
            if (saved == null) ScreenAudioMode.BOTH else ScreenAudioMode.valueOf(saved)
        } catch (e: Exception) { ScreenAudioMode.BOTH }
        // Internal capture does not exist before Android 10.
        if (Build.VERSION.SDK_INT < 29 &&
            (mode == ScreenAudioMode.INTERNAL || mode == ScreenAudioMode.BOTH)) {
            mode = ScreenAudioMode.MIC
        }
        return mode
    }

    fun setMode(ctx: Context, mode: ScreenAudioMode) {
        prefs(ctx).edit().putString("scr_audio_mode", mode.name).apply()
    }
    fun micVol(ctx: Context) = prefs(ctx).getInt("scr_mic_vol", 100)
    fun internalVol(ctx: Context) = prefs(ctx).getInt("scr_internal_vol", 100)
    fun setMicVol(ctx: Context, v: Int) { prefs(ctx).edit().putInt("scr_mic_vol", v).apply() }
    fun setInternalVol(ctx: Context, v: Int) {
        prefs(ctx).edit().putInt("scr_internal_vol", v).apply()
    }
    fun echoReduction(ctx: Context) = prefs(ctx).getBoolean("scr_echo_reduction", true)
    fun setEchoReduction(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean("scr_echo_reduction", on).apply()
    }
    fun qualityIndex(ctx: Context) =
        prefs(ctx).getInt("scr_quality", 1).coerceIn(0, SCREEN_QUALITIES.size - 1)
    fun setQualityIndex(ctx: Context, i: Int) { prefs(ctx).edit().putInt("scr_quality", i).apply() }
    fun audioBitrate(ctx: Context) = prefs(ctx).getInt("scr_audio_bitrate", 128_000)
    fun setAudioBitrate(ctx: Context, bps: Int) {
        prefs(ctx).edit().putInt("scr_audio_bitrate", bps).apply()
    }
    fun countdown(ctx: Context) = prefs(ctx).getBoolean("scr_countdown", false)
    fun setCountdown(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean("scr_countdown", on).apply()
    }
}

class ScreenRecordService : Service() {
    private var projection: MediaProjection? = null
    private var engine: ScreenCaptureEngine? = null
    private var outputFile: File? = null
    private var stopping = false
    private var countdownHandler: Handler? = null
    private var pendingResultCode = Activity.RESULT_CANCELED
    private var pendingData: Intent? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            "STOP" -> { finishRecording(); return START_NOT_STICKY }
            "PAUSE" -> { setPaused(true); return START_NOT_STICKY }
            "RESUME" -> { setPaused(false); return START_NOT_STICKY }
        }
        if (isRecording) return START_NOT_STICKY
        stopping = false
        lastError = null
        lastNote = null
        micLevel = 0f; internalLevel = 0f; countdownSec = 0; isPaused = false

        Remind.ensureChannel(this)
        // Android 14+: the mediaProjection foreground service must be running
        // before getMediaProjection() is called. The microphone type is added
        // when the mic is used; if the manifest/permission for it is missing
        // on this build, fall back to mediaProjection only instead of failing.
        val mode = ScreenRecPrefs.mode(this)
        val wantsMic = mode == ScreenAudioMode.MIC || mode == ScreenAudioMode.BOTH
        if (Build.VERSION.SDK_INT >= 29) {
            var type = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            if (wantsMic && Build.VERSION.SDK_INT >= 30) {
                type = type or android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            try {
                startForeground(NOTIF_ID, buildNotification("Preparing…"), type)
            } catch (e: Exception) {
                try {
                    startForeground(NOTIF_ID, buildNotification("Preparing…"),
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
                } catch (e2: Exception) {
                    lastError = "Could not start the recording service: ${e2.message}"
                    stopSelf()
                    return START_NOT_STICKY
                }
            }
        } else {
            startForeground(NOTIF_ID, buildNotification("Preparing…"))
        }

        pendingResultCode = intent?.getIntExtra("resultCode", Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        pendingData = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra("data", Intent::class.java)
        } else {
            @Suppress("DEPRECATION") intent?.getParcelableExtra("data")
        }
        if (pendingData == null || pendingResultCode != Activity.RESULT_OK) {
            lastError = "Screen recording permission was not granted."
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        isRecording = true
        if (ScreenRecPrefs.countdown(this)) {
            countdownSec = 3
            updateNotification("Recording starts in 3…")
            val handler = Handler(Looper.getMainLooper())
            countdownHandler = handler
            val step = object : Runnable {
                override fun run() {
                    if (stopping) return
                    countdownSec--
                    if (countdownSec > 0) {
                        updateNotification("Recording starts in $countdownSec…")
                        handler.postDelayed(this, 1000)
                    } else {
                        beginRecording()
                    }
                }
            }
            handler.postDelayed(step, 1000)
        } else {
            beginRecording()
        }
        return START_NOT_STICKY
    }

    private fun beginRecording() {
        countdownSec = 0
        try {
            val mpm = getSystemService(MediaProjectionManager::class.java)
            projection = mpm.getMediaProjection(pendingResultCode, pendingData!!)
                ?: throw IllegalStateException("MediaProjection unavailable")
            // Android 14+ requires the callback before createVirtualDisplay().
            projection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    if (!stopping && isRecording) finishRecording()
                }
            }, Handler(Looper.getMainLooper()))

            val dir = File(getExternalFilesDir(null) ?: filesDir, "screen-recordings")
                .apply { mkdirs() }
            val name = "Screen " + java.text.SimpleDateFormat("dd MMM hh-mm-ss a", Locale.ENGLISH)
                .format(java.util.Date())
            outputFile = File(dir, "$name.mp4")

            val mode = ScreenRecPrefs.mode(this)
            val startQuality = ScreenRecPrefs.qualityIndex(this)
            var lastFailure: Exception? = null
            var startedAtQuality = -1
            // Encoder step-down: if the chosen quality cannot start, retry lower.
            for (qi in startQuality downTo 0) {
                val quality = SCREEN_QUALITIES[qi]
                val (width, height) = scaledSize(quality.longEdge)
                val config = ScreenCaptureConfig(
                    width = width, height = height, fps = quality.fps,
                    videoBitrate = quality.bitrate, audioMode = mode,
                    micGain = ScreenRecPrefs.micVol(this) / 100f,
                    internalGain = ScreenRecPrefs.internalVol(this) / 100f,
                    echoReduction = ScreenRecPrefs.echoReduction(this),
                    audioBitrate = ScreenRecPrefs.audioBitrate(this)
                )
                val candidate = ScreenCaptureEngine(
                    this, projection!!, config, outputFile!!,
                    resources.displayMetrics.densityDpi,
                    onLevels = { mic, internal -> micLevel = mic; internalLevel = internal },
                    onError = { message -> if (lastError == null) lastError = message }
                )
                try {
                    candidate.start()
                    engine = candidate
                    startedAtQuality = qi
                    break
                } catch (e: Exception) {
                    candidate.abort()
                    lastFailure = e
                    val msg = e.message ?: ""
                    // Permission/source problems will not be fixed by lower quality.
                    if (msg.contains("Microphone") || msg.contains("Internal audio") ||
                        msg.contains("permission")) break
                }
            }
            if (engine == null) {
                throw lastFailure ?: IllegalStateException("Recording could not start")
            }
            if (startedAtQuality in 0 until startQuality) {
                lastNote = "Encoder could not start at ${SCREEN_QUALITIES[startQuality].name} " +
                    "quality, so recording at ${SCREEN_QUALITIES[startedAtQuality].name} instead."
            }
            recordingStartedWall = System.currentTimeMillis()
            pausedTotalMs = 0L; pausedSinceWall = 0L; isPaused = false
            updateNotification(recordingText())
        } catch (e: Exception) {
            isRecording = false
            lastError = "Could not start recording: ${e.message ?: e.javaClass.simpleName}"
            cleanupProjection()
            outputFile?.delete()
            outputFile = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun scaledSize(longEdgeCap: Int): Pair<Int, Int> {
        val metrics = resources.displayMetrics
        var width = metrics.widthPixels
        var height = metrics.heightPixels
        val longEdge = max(width, height)
        if (longEdge > longEdgeCap) {
            val scale = longEdgeCap.toFloat() / longEdge
            width = (width * scale).toInt()
            height = (height * scale).toInt()
        }
        width = max(320, width / 2 * 2)
        height = max(320, height / 2 * 2)
        return width to height
    }

    private fun recordingText(): String = when (ScreenRecPrefs.mode(this)) {
        ScreenAudioMode.BOTH -> "Recording screen + internal audio + microphone"
        ScreenAudioMode.INTERNAL -> "Recording screen + internal audio"
        ScreenAudioMode.MIC -> "Recording screen + microphone"
        ScreenAudioMode.NONE -> "Recording screen (no audio)"
    }

    private fun setPaused(pause: Boolean) {
        val eng = engine ?: return
        if (pause && !isPaused) {
            eng.pause()
            isPaused = true
            pausedSinceWall = System.currentTimeMillis()
            updateNotification("Paused — tap Resume to continue")
        } else if (!pause && isPaused) {
            eng.resume()
            isPaused = false
            if (pausedSinceWall > 0) pausedTotalMs += System.currentTimeMillis() - pausedSinceWall
            pausedSinceWall = 0L
            updateNotification(recordingText())
        }
    }

    private fun finishRecording() {
        if (stopping) return
        stopping = true
        countdownHandler?.removeCallbacksAndMessages(null)
        countdownSec = 0
        val eng = engine
        engine = null
        val file = outputFile
        val wasRecording = isRecording
        isRecording = false
        isPaused = false
        if (eng == null) {
            // Stopped during countdown / before the engine started.
            cleanupProjection()
            file?.delete()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        // Finalising the MP4 can take a moment; keep it off the main thread.
        Thread {
            var failure: String? = null
            try { eng.stop() } catch (e: Exception) { failure = e.message }
            val mode = ScreenRecPrefs.mode(this)
            val verified = failure == null && file != null && file.exists() &&
                file.length() > 0 && verifyFile(file)
            if (wasRecording && !verified) {
                file?.delete()
                lastError = failure ?: "Recording was too short or failed. Please record again."
            } else if (wasRecording && file != null) {
                lastSavedName = file.nameWithoutExtension
                val notes = mutableListOf<String>()
                lastNote?.let { notes.add(it) }
                if ((mode == ScreenAudioMode.INTERNAL || mode == ScreenAudioMode.BOTH) &&
                    eng.internalPeakOverall < 0.01f) {
                    notes.add("Internal audio was silent in this recording. " +
                        "Some apps block their sound from being captured, or nothing was playing.")
                }
                if ((mode == ScreenAudioMode.MIC || mode == ScreenAudioMode.BOTH) &&
                    eng.micPeakOverall < 0.01f) {
                    notes.add("Microphone was silent in this recording.")
                }
                lastNote = notes.joinToString(" ").ifEmpty { null }
            }
            cleanupProjection()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }.start()
    }

    private fun verifyFile(file: File): Boolean = try {
        val retriever = MediaMetadataRetriever()
        retriever.setDataSource(file.absolutePath)
        val duration = retriever.extractMetadata(
            MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        val hasVideo = retriever.extractMetadata(
            MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes"
        retriever.release()
        duration > 0 && hasVideo
    } catch (e: Exception) { false }

    private fun cleanupProjection() {
        try { projection?.stop() } catch (e: Exception) { /* ignore */ }
        projection = null
        pendingData = null
    }

    private fun buildNotification(text: String): Notification {
        val stopIntent = PendingIntent.getService(
            this, 4243,
            Intent(this, ScreenRecordService::class.java).apply { action = "STOP" },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val pauseResumeIntent = PendingIntent.getService(
            this, 4245,
            Intent(this, ScreenRecordService::class.java).apply {
                action = if (isPaused) "RESUME" else "PAUSE"
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openIntent = PendingIntent.getActivity(
            this, 4244,
            Intent(this, ScreenRecordActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, Remind.CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("KD Daily — Screen recording")
            .setContentText(text)
            .setContentIntent(openIntent)
            .addAction(Notification.Action.Builder(null,
                if (isPaused) "Resume" else "Pause", pauseResumeIntent).build())
            .addAction(Notification.Action.Builder(null, "Stop", stopIntent).build())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun updateNotification(text: String) {
        try {
            getSystemService(android.app.NotificationManager::class.java)
                ?.notify(NOTIF_ID, buildNotification(text))
        } catch (e: SecurityException) { /* notifications off; recording continues */ }
    }

    override fun onDestroy() {
        if (isRecording && !stopping) {
            // Last-resort finalise so the MP4 is not left corrupt.
            val eng = engine
            engine = null
            isRecording = false
            if (eng != null) Thread { try { eng.stop() } catch (e: Exception) { /* ignore */ } }.start()
            cleanupProjection()
        }
        super.onDestroy()
    }

    companion object {
        private const val NOTIF_ID = 4242
        @Volatile var isRecording = false
        @Volatile var isPaused = false
        @Volatile var countdownSec = 0
        @Volatile var micLevel = 0f
        @Volatile var internalLevel = 0f
        @Volatile var recordingStartedWall = 0L
        @Volatile var pausedTotalMs = 0L
        @Volatile var pausedSinceWall = 0L
        @Volatile var lastError: String? = null
        @Volatile var lastNote: String? = null
        @Volatile var lastSavedName: String? = null

        fun elapsedMs(): Long {
            if (recordingStartedWall == 0L) return 0L
            var elapsed = System.currentTimeMillis() - recordingStartedWall - pausedTotalMs
            if (isPaused && pausedSinceWall > 0) {
                elapsed -= System.currentTimeMillis() - pausedSinceWall
            }
            return elapsed.coerceAtLeast(0L)
        }
    }
}

class ScreenRecordActivity : Activity() {
    private lateinit var body: LinearLayout
    private lateinit var mpm: MediaProjectionManager
    private var playingFile: File? = null

    private val handler = Handler(Looper.getMainLooper())
    private var builtRecordingState: Boolean? = null
    private var elapsedView: TextView? = null
    private var micMeter: LevelMeterView? = null
    private var internalMeter: LevelMeterView? = null

    // Pre-recording microphone level test.
    @Volatile private var micTestLevel = 0f
    @Volatile private var micTestRunning = false
    private var micTestRecord: AudioRecord? = null
    private var micTestThread: Thread? = null

    private val poll = object : Runnable {
        override fun run() {
            val recording = ScreenRecordService.isRecording
            if (builtRecordingState != recording) {
                show()
            } else {
                elapsedView?.text = when {
                    ScreenRecordService.countdownSec > 0 ->
                        "Starting in ${ScreenRecordService.countdownSec}…"
                    recording -> {
                        val sec = ScreenRecordService.elapsedMs() / 1000
                        "%d:%02d%s".format(sec / 60, sec % 60,
                            if (ScreenRecordService.isPaused) "  ·  Paused" else "")
                    }
                    else -> ""
                }
                micMeter?.level = if (recording) ScreenRecordService.micLevel else micTestLevel
                internalMeter?.level = if (recording) ScreenRecordService.internalLevel else 0f
            }
            handler.postDelayed(this, 200)
        }
    }

    private fun dir(): File =
        File(getExternalFilesDir(null) ?: filesDir, "screen-recordings").apply { mkdirs() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mpm = getSystemService(MediaProjectionManager::class.java)
        body = screen("Screen Recording", "Screen + phone sound + your voice, mixed together")
        show()
    }

    override fun onResume() {
        super.onResume()
        show()
        handler.removeCallbacks(poll)
        handler.post(poll)
        maybeStartMicTest()
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(poll)
        stopMicTest()
    }

    override fun onDestroy() {
        handler.removeCallbacks(poll)
        stopMicTest()
        super.onDestroy()
    }

    private fun hasMicPermission(): Boolean =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun maybeStartMicTest() {
        val mode = ScreenRecPrefs.mode(this)
        if (ScreenRecordService.isRecording || micTestRunning) return
        if (mode != ScreenAudioMode.MIC && mode != ScreenAudioMode.BOTH) return
        if (!hasMicPermission()) return
        try {
            val minBuf = AudioRecord.getMinBufferSize(48_000,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuf <= 0) return
            @Suppress("MissingPermission")
            val record = AudioRecord(MediaRecorder.AudioSource.MIC, 48_000,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                max(minBuf * 2, 8192))
            if (record.state != AudioRecord.STATE_INITIALIZED) { record.release(); return }
            micTestRecord = record
            micTestRunning = true
            record.startRecording()
            micTestThread = Thread {
                val buf = ShortArray(1024)
                while (micTestRunning) {
                    val n = try { record.read(buf, 0, buf.size) } catch (e: Exception) { -1 }
                    if (n > 0) {
                        var peak = 0
                        for (i in 0 until n) {
                            val v = kotlin.math.abs(buf[i].toInt())
                            if (v > peak) peak = v
                        }
                        micTestLevel = peak / 32768f
                    } else if (n < 0) break
                }
            }.apply { isDaemon = true; start() }
        } catch (e: Exception) { micTestRunning = false }
    }

    private fun stopMicTest() {
        micTestRunning = false
        try { micTestRecord?.stop() } catch (e: Exception) { /* ignore */ }
        try { micTestRecord?.release() } catch (e: Exception) { /* ignore */ }
        micTestRecord = null
        micTestThread = null
        micTestLevel = 0f
    }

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
        builtRecordingState = recording
        elapsedView = null; micMeter = null; internalMeter = null
        if (recording) buildRecordingUi() else buildSetupUi()
        buildRecordingsList()
    }

    private fun buildRecordingUi() {
        val c = tonalCard()
        elapsedView = label("", 40f, bold = true,
            color = Theme.onPrimaryContainer(this)).apply {
            gravity = android.view.Gravity.CENTER
        }
        c.addView(elapsedView)
        c.addView(label("Microphone", 13f, color = Theme.onPrimaryContainer(this)))
        micMeter = LevelMeterView(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(10)).apply { bottomMargin = dp(8) }
        }
        c.addView(micMeter)
        c.addView(label("Internal audio", 13f, color = Theme.onPrimaryContainer(this)))
        internalMeter = LevelMeterView(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(10)).apply { bottomMargin = dp(8) }
        }
        c.addView(internalMeter)
        if (ScreenRecPrefs.mode(this) == ScreenAudioMode.INTERNAL ||
            ScreenRecPrefs.mode(this) == ScreenAudioMode.BOTH) {
            c.addView(label("If the internal bar never moves, that app is blocking " +
                "its sound from being captured — the recording will be silent for it.",
                12f, color = Theme.onPrimaryContainer(this)))
        }
        body.addView(c)
        body.addView(actionRow(
            smallBtn(if (ScreenRecordService.isPaused) "Resume" else "Pause", Theme.accent2) {
                if (ScreenRecordService.countdownSec > 0) {
                    toast("Wait for the countdown to finish")
                    return@smallBtn
                }
                startService(Intent(this, ScreenRecordService::class.java).apply {
                    action = if (ScreenRecordService.isPaused) "RESUME" else "PAUSE"
                })
                body.postDelayed({ show() }, 300)
            },
            smallBtn("Stop recording", Theme.danger) {
                val inCountdown = ScreenRecordService.countdownSec > 0
                startService(Intent(this, ScreenRecordService::class.java).apply { action = "STOP" })
                body.postDelayed({
                    when {
                        ScreenRecordService.lastError != null ->
                            toast(ScreenRecordService.lastError!!)
                        inCountdown -> toast("Recording cancelled")
                        else -> toast("Recording saved")
                    }
                    show()
                }, 1200)
            }
        ))
        body.addView(label("You can leave this screen — recording continues. " +
            "Pause and Stop are also in the notification.", 13f, color = Theme.sub(this)))
    }

    private fun buildSetupUi() {
        val mode = ScreenRecPrefs.mode(this)
        body.addView(btn("Start screen recording") { startFlow() })
        ScreenRecordService.lastError?.let {
            body.addView(label(it, 14f, color = Theme.error(this)))
        }
        ScreenRecordService.lastNote?.let {
            body.addView(label(it, 14f, color = Theme.sub(this)))
        }
        body.addView(label("Android will ask for permission — tap 'Start now'.",
            13f, color = Theme.sub(this)))

        body.addView(sectionTitle("Audio"))
        val modeRow = flowRow()
        val internalSupported = Build.VERSION.SDK_INT >= 29
        listOf(
            ScreenAudioMode.BOTH to "Internal + Mic",
            ScreenAudioMode.INTERNAL to "Internal only",
            ScreenAudioMode.MIC to "Microphone only",
            ScreenAudioMode.NONE to "No audio"
        ).forEach { (value, name) ->
            val needsInternal = value == ScreenAudioMode.BOTH || value == ScreenAudioMode.INTERNAL
            val chipView = chip(name, mode == value) {
                ScreenRecPrefs.setMode(this, value)
                stopMicTest(); show(); maybeStartMicTest()
            }
            if (needsInternal && !internalSupported) {
                chipView.isEnabled = false
                chipView.alpha = 0.4f
            }
            modeRow.addView(chipView)
        }
        body.addView(modeRow)
        if (!internalSupported) {
            body.addView(label("Internal audio needs Android 10 or newer, so it is " +
                "off on this phone. Microphone and No audio still work.",
                13f, color = Theme.sub(this)))
        }

        val meterCard = card()
        meterCard.addView(label("Microphone level", 14f, bold = true))
        micMeter = LevelMeterView(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(10)).apply { bottomMargin = dp(8) }
            enabledMeter = mode == ScreenAudioMode.MIC || mode == ScreenAudioMode.BOTH
        }
        meterCard.addView(micMeter)
        if ((mode == ScreenAudioMode.MIC || mode == ScreenAudioMode.BOTH) && !hasMicPermission()) {
            meterCard.addView(label("Microphone permission is needed to hear your voice " +
                "and to show this level.", 13f, color = Theme.sub(this)))
            meterCard.addView(smallBtn("Allow microphone") {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 58)
            })
        }
        meterCard.addView(label("Internal audio level", 14f, bold = true))
        internalMeter = LevelMeterView(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(10)).apply { bottomMargin = dp(8) }
            enabledMeter = false
        }
        meterCard.addView(internalMeter)
        meterCard.addView(label("Internal level can only be measured while recording " +
            "(Android needs the screen-capture permission first). It will show live " +
            "on this screen and in the recording controls.",
            13f, color = Theme.sub(this)))
        body.addView(meterCard)

        // Volume sliders
        val volCard = card()
        volCard.addView(label("Microphone volume: ${ScreenRecPrefs.micVol(this)}%", 14f, bold = true))
        val micVolLabel = volCard.getChildAt(0) as TextView
        volCard.addView(SeekBar(this).apply {
            max = 150; progress = ScreenRecPrefs.micVol(this@ScreenRecordActivity)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    micVolLabel.text = "Microphone volume: $progress%"
                    ScreenRecPrefs.setMicVol(this@ScreenRecordActivity, progress)
                }
                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) {}
            })
        })
        volCard.addView(label("Internal volume: ${ScreenRecPrefs.internalVol(this)}%", 14f, bold = true))
        val intVolLabel = volCard.getChildAt(2) as TextView
        volCard.addView(SeekBar(this).apply {
            max = 150; progress = ScreenRecPrefs.internalVol(this@ScreenRecordActivity)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    intVolLabel.text = "Internal volume: $progress%"
                    ScreenRecPrefs.setInternalVol(this@ScreenRecordActivity, progress)
                }
                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) {}
            })
        })
        val echoRow = flowRow()
        echoRow.addView(chip("Echo reduction", ScreenRecPrefs.echoReduction(this)) {
            ScreenRecPrefs.setEchoReduction(this, !ScreenRecPrefs.echoReduction(this)); show()
        })
        echoRow.addView(chip("3-second countdown", ScreenRecPrefs.countdown(this)) {
            ScreenRecPrefs.setCountdown(this, !ScreenRecPrefs.countdown(this)); show()
        })
        volCard.addView(echoRow)
        body.addView(volCard)

        body.addView(sectionTitle("Quality"))
        val qualityRow = flowRow()
        SCREEN_QUALITIES.forEachIndexed { index, quality ->
            val mbPerMin = (quality.bitrate + ScreenRecPrefs.audioBitrate(this)) *
                60.0 / 8.0 / 1_000_000.0
            qualityRow.addView(chip(
                "${quality.name} · ${quality.longEdge}p · ${quality.fps}fps · " +
                    "%.0f MB/min".format(mbPerMin),
                ScreenRecPrefs.qualityIndex(this) == index) {
                ScreenRecPrefs.setQualityIndex(this, index); show()
            })
        }
        body.addView(qualityRow)
        val audioRow = flowRow()
        listOf(96_000 to "Audio 96 kbps", 128_000 to "Audio 128 kbps",
            192_000 to "Audio 192 kbps").forEach { (bps, name) ->
            audioRow.addView(chip(name, ScreenRecPrefs.audioBitrate(this) == bps) {
                ScreenRecPrefs.setAudioBitrate(this, bps); show()
            })
        }
        body.addView(audioRow)

        val limits = card()
        limits.addView(label("Good to know", 15f, bold = true))
        limits.addView(label(
            "• Some apps (banking, DRM video) block internal audio and screen " +
                "capture — their sound will be silent and the picture may be black. " +
                "There is no workaround.\n" +
                "• Calls, alarms and notification sounds are not captured.\n" +
                "• On speaker, the phone's sound can echo back into the microphone. " +
                "Echo reduction helps on some phones; headphones are the reliable fix.",
            13f, color = Theme.sub(this)))
        body.addView(limits)
    }

    private fun buildRecordingsList() {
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
                    AlertDialog.Builder(this)
                        .setTitle("Delete this recording?")
                        .setMessage(f.name)
                        .setPositiveButton("Delete") { _, _ ->
                            if (playingFile?.absolutePath == f.absolutePath) playingFile = null
                            f.delete(); show()
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            ))
            body.addView(c)
        }
    }

    // ------------------------------------------------------------ Start flow
    private fun startFlow() {
        val mode = ScreenRecPrefs.mode(this)
        if ((mode == ScreenAudioMode.MIC || mode == ScreenAudioMode.BOTH) &&
            !hasMicPermission()) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 56)
            return
        }
        checkNotificationThenCapture()
    }

    private fun checkNotificationThenCapture() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED) {
            // Ask once; recording still works if refused, the notification
            // controls just stay hidden.
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 57)
            return
        }
        launchCaptureConsent()
    }

    private fun launchCaptureConsent() {
        stopMicTest()
        ScreenRecordService.lastError = null
        ScreenRecordService.lastNote = null
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), 55)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED
        when (requestCode) {
            56 -> {
                if (granted) {
                    checkNotificationThenCapture()
                } else {
                    val fallback = if (Build.VERSION.SDK_INT >= 29)
                        ScreenAudioMode.INTERNAL else ScreenAudioMode.NONE
                    val fallbackName = if (fallback == ScreenAudioMode.INTERNAL)
                        "internal audio only" else "no audio"
                    AlertDialog.Builder(this)
                        .setTitle("Microphone permission denied")
                        .setMessage("Your voice cannot be recorded without it. " +
                            "Continue with $fallbackName instead?")
                        .setPositiveButton("Continue without mic") { _, _ ->
                            ScreenRecPrefs.setMode(this, fallback)
                            show()
                            checkNotificationThenCapture()
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            }
            57 -> launchCaptureConsent()
            58 -> { show(); maybeStartMicTest() }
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
                    if (ScreenRecordService.isRecording) {
                        toast(if (ScreenRecPrefs.countdown(this))
                            "Recording starting…" else "Recording started")
                    } else {
                        ScreenRecordService.lastError?.let { toast(it) }
                    }
                    show()
                }, 900)
            } else {
                toast("Permission denied, recording did not start")
                maybeStartMicTest()
            }
        }
    }
}
