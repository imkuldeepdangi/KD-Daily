package com.kuldeep.kddaily

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Canvas
import android.graphics.Paint
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.PlaybackParams
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.OpenableColumns
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Voice Recording (deep).
 *
 * Recordings stay in the same folder/format as before
 * (getExternalFilesDir/recordings folder, .m4a files), so old recordings list and play.
 * Recording is owned by [VoiceEngine] so the foreground service
 * ([VoiceRecordService], background recording with Pause/Stop notification)
 * and the activity share one recorder. If the service cannot start (e.g.
 * manifest entry missing), the activity records directly and says so on
 * screen. Every failure reason is shown on screen, not just toasted.
 *
 * Manifest entries needed (coordinator adds):
 *  - permission FOREGROUND_SERVICE_MICROPHONE
 *  - service .VoiceRecordService foregroundServiceType="microphone"
 *  - provider .RecordingShareProvider authorities="com.kuldeep.kddaily.recordings"
 *    exported=false grantUriPermissions=true
 */
object VoiceEngine {
    var recorder: MediaRecorder? = null
        private set
    var currentFile: File? = null
        private set
    var recording = false
        private set
    var paused = false
        private set
    var lastError: String? = null
    var lastSaved: File? = null
    /** Live amplitude samples 0..1 for the waveform. */
    val amplitudes = mutableListOf<Float>()
    private var startedAt = 0L
    private var pausedTotal = 0L
    private var pauseStartedAt = 0L

    fun dir(ctx: Context): File =
        File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "recordings").apply { mkdirs() }

    fun elapsedMs(): Long {
        if (!recording) return 0
        val now = SystemClock.elapsedRealtime()
        val pausedNow = if (paused) now - pauseStartedAt else 0
        return now - startedAt - pausedTotal - pausedNow
    }

    /** Returns null on success, error message on failure. */
    fun start(ctx: Context, bitRate: Int, channels: Int): String? {
        if (recording) return "Already recording"
        stopPlayerNote()
        val name = "Recording " + SimpleDateFormat("dd MMM hh-mm-ss a", Locale.ENGLISH)
            .format(Date())
        val file = File(dir(ctx), "$name.m4a")
        return try {
            recorder = (if (Build.VERSION.SDK_INT >= 31) MediaRecorder(ctx)
                else @Suppress("DEPRECATION") MediaRecorder()).apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioChannels(channels)
                setAudioEncodingBitRate(bitRate)
                setAudioSamplingRate(44100)
                setOutputFile(file.absolutePath)
                setOnErrorListener { _, what, extra ->
                    lastError = "Recorder error (code $what/$extra). Recording may be incomplete."
                }
                prepare(); start()
            }
            currentFile = file
            recording = true; paused = false
            startedAt = SystemClock.elapsedRealtime()
            pausedTotal = 0; pauseStartedAt = 0
            amplitudes.clear()
            lastError = null; lastSaved = null
            null
        } catch (e: Exception) {
            try { recorder?.release() } catch (x: Exception) { /* ignore */ }
            recorder = null
            file.delete()
            val msg = "Could not start recording: ${e.message ?: e.javaClass.simpleName}. " +
                "Try a lower quality preset."
            lastError = msg
            msg
        }
    }

    private fun stopPlayerNote() { /* activity stops its player before start */ }

    fun pause(): String? {
        if (!recording || paused) return null
        return try {
            recorder?.pause() // API 24+
            paused = true
            pauseStartedAt = SystemClock.elapsedRealtime()
            null
        } catch (e: Exception) {
            val msg = "Pause failed: ${e.message ?: e.javaClass.simpleName}"
            lastError = msg; msg
        }
    }

    fun resume(): String? {
        if (!recording || !paused) return null
        return try {
            recorder?.resume() // API 24+
            pausedTotal += SystemClock.elapsedRealtime() - pauseStartedAt
            paused = false
            null
        } catch (e: Exception) {
            val msg = "Resume failed: ${e.message ?: e.javaClass.simpleName}"
            lastError = msg; msg
        }
    }

    /** Sample current level for the waveform/meter. 0..1 */
    fun sampleLevel(): Float {
        if (!recording || paused) return 0f
        val amp = try { recorder?.maxAmplitude ?: 0 } catch (e: Exception) { 0 }
        val v = (amp / 32767f).coerceIn(0f, 1f)
        amplitudes.add(v)
        if (amplitudes.size > 600) amplitudes.removeAt(0)
        return v
    }

    /** Stops and verifies. Returns saved file or null (reason in lastError). */
    fun stop(ctx: Context): File? {
        if (!recording) return null
        var ok = true
        var failReason = ""
        try { recorder?.stop() } catch (e: Exception) {
            ok = false; failReason = e.message ?: e.javaClass.simpleName
        }
        try { recorder?.release() } catch (e: Exception) { /* ignore */ }
        recorder = null
        recording = false; paused = false
        val f = currentFile
        currentFile = null
        val dur = if (f != null) durationMs(f) else 0L
        if (!ok || f == null || !f.exists() || f.length() == 0L || dur <= 0L) {
            f?.delete()
            lastError = if (failReason.isNotEmpty())
                "Recording failed ($failReason). It was too short or the microphone was busy."
            else "Recording was too short or failed. Please record again."
            return null
        }
        savePeaks(ctx, f)
        lastSaved = f
        lastError = null
        return f
    }

    fun durationMs(f: File): Long = try {
        val r = MediaMetadataRetriever()
        r.setDataSource(f.absolutePath)
        val d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            ?.toLongOrNull() ?: 0L
        r.release()
        d
    } catch (e: Exception) { 0L }

    private fun savePeaks(ctx: Context, f: File) {
        if (amplitudes.isEmpty()) return
        val target = 120
        val peaks = mutableListOf<Float>()
        val step = maxOf(1, amplitudes.size / target)
        var i = 0
        while (i < amplitudes.size) {
            peaks.add(amplitudes.subList(i, minOf(i + step, amplitudes.size)).max())
            i += step
        }
        val list = Store.list(ctx, "voice_wave")
            .filter { it.optString("name") != f.name }.toMutableList()
        list.add(JSONObject().apply {
            put("name", f.name)
            put("peaks", peaks.joinToString(",") { "%.3f".format(it) })
        })
        Store.saveList(ctx, "voice_wave", list.takeLast(200))
    }
}

/** Background recording foreground service with Pause/Resume + Stop actions. */
class VoiceRecordService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            "PAUSE" -> { VoiceEngine.pause(); updateNotification() }
            "RESUME" -> { VoiceEngine.resume(); updateNotification() }
            "STOP" -> {
                VoiceEngine.stop(this)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            else -> {
                val bitRate = intent?.getIntExtra("bitRate", 128000) ?: 128000
                val channels = intent?.getIntExtra("channels", 1) ?: 1
                startForegroundWithNotification()
                val err = VoiceEngine.start(this, bitRate, channels)
                if (err != null) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                } else updateNotification()
            }
        }
        return START_NOT_STICKY
    }

    private fun serviceIntent(action: String, code: Int): PendingIntent =
        PendingIntent.getService(this, code,
            Intent(this, VoiceRecordService::class.java).apply { this.action = action },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    private fun buildNotification(): Notification {
        Remind.ensureChannel(this)
        val open = PendingIntent.getActivity(this, 430001,
            Intent(this, RecorderActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val b = Notification.Builder(this, Remind.CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(
                if (VoiceEngine.paused) "KD Daily \u2014 Recording paused"
                else "KD Daily \u2014 Recording")
            .setContentText("Tap to open Voice Recording")
            .setContentIntent(open)
            .setOngoing(true)
        if (VoiceEngine.paused) {
            b.addAction(Notification.Action.Builder(null, "Resume",
                serviceIntent("RESUME", 430002)).build())
        } else {
            b.addAction(Notification.Action.Builder(null, "Pause",
                serviceIntent("PAUSE", 430003)).build())
        }
        b.addAction(Notification.Action.Builder(null, "Stop",
            serviceIntent("STOP", 430004)).build())
        return b.build()
    }

    private fun startForegroundWithNotification() {
        val n = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(430000, n,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else startForeground(430000, n)
        } catch (e: Exception) {
            VoiceEngine.lastError =
                "Background recording service failed: ${e.message ?: e.javaClass.simpleName}"
            try { startForeground(430000, n) } catch (x: Exception) { /* give up */ }
        }
    }

    private fun updateNotification() {
        try {
            getSystemService(android.app.NotificationManager::class.java)
                .notify(430000, buildNotification())
        } catch (e: Exception) { /* notifications off */ }
    }
}

/** Serves recording files to other apps for Share (no AndroidX FileProvider). */
class RecordingShareProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    private fun fileFor(uri: Uri): File? {
        val ctx = context ?: return null
        val name = uri.lastPathSegment ?: return null
        if (name.contains("/") || name.contains("..")) return null
        val f = File(VoiceEngine.dir(ctx), name)
        return if (f.exists()) f else null
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val f = fileFor(uri) ?: throw java.io.FileNotFoundException(uri.toString())
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?,
                       sortOrder: String?): Cursor {
        val f = fileFor(uri)
        return MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
            .apply { if (f != null) addRow(arrayOf(f.name, f.length())) }
    }

    override fun getType(uri: Uri): String = "audio/mp4"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?,
                        selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?,
                        selectionArgs: Array<out String>?): Int = 0
}

/** Waveform bars; optional progress fraction colours played part. */
class WaveformView(ctx: Context) : View(ctx) {
    var peaks: List<Float> = emptyList()
    var progress: Float = -1f // -1 = no progress colouring
    private val played = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Theme.primary(ctx) }
    private val rest = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Theme.outline(ctx) }
    private val live = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Theme.error(ctx) }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (peaks.isEmpty()) {
            canvas.drawLine(0f, height / 2f, width.toFloat(), height / 2f, rest)
            return
        }
        val slot = width.toFloat() / peaks.size
        val bw = maxOf(2f, slot * 0.6f)
        peaks.forEachIndexed { i, v ->
            val h = maxOf(3f, v * height)
            val x = slot * i + slot / 2f
            val paint = when {
                progress < 0 -> live
                i.toFloat() / peaks.size <= progress -> played
                else -> rest
            }
            canvas.drawRoundRect(x - bw / 2, (height - h) / 2, x + bw / 2,
                (height + h) / 2, bw / 2, bw / 2, paint)
        }
    }
}

class RecorderActivity : Activity() {
    private lateinit var body: LinearLayout
    private var player: MediaPlayer? = null
    private var playingFile: File? = null
    private var selectedFile: File? = null
    private var playbackSpeed = 1f
    private var repeatOn = false
    private var searchQuery = ""
    private var sortBy = "Date"
    private var statusText: TextView? = null
    private var timerLabel: TextView? = null
    private var liveWave: WaveformView? = null
    private var seekBar: SeekBar? = null
    private var playTimeLabel: TextView? = null
    private var seeking = false
    private var lastRecordingState = ""
    private val handler = Handler(Looper.getMainLooper())

    private fun prefs() = getSharedPreferences("kd", Context.MODE_PRIVATE)
    private fun bitRate(): Int = prefs().getInt("voice_bitrate", 128000)
    private fun channels(): Int = prefs().getInt("voice_channels", 1)

    private val tick = object : Runnable {
        override fun run() {
            // Live recording UI
            if (VoiceEngine.recording) {
                val level = VoiceEngine.sampleLevel()
                val sec = (VoiceEngine.elapsedMs() / 1000).toInt()
                timerLabel?.text =
                    (if (VoiceEngine.paused) "Paused  " else "Recording  ") +
                        "%d:%02d".format(sec / 60, sec % 60) +
                        "  \u00B7  level ${(level * 100).toInt()}%"
                liveWave?.let {
                    it.peaks = VoiceEngine.amplitudes.takeLast(90)
                    it.progress = -1f
                    it.invalidate()
                }
            }
            // Recording started/stopped elsewhere (notification) -> refresh
            val state = "${VoiceEngine.recording}/${VoiceEngine.paused}/" +
                "${VoiceEngine.lastSaved?.name}/${VoiceEngine.lastError}"
            if (state != lastRecordingState) {
                val wasRecording = lastRecordingState.startsWith("true")
                lastRecordingState = state
                if (wasRecording && !VoiceEngine.recording) {
                    VoiceEngine.lastSaved?.let { selectedFile = it }
                }
                show()
            }
            // Playback seekbar
            val p = player
            if (p != null && !seeking) {
                try {
                    val dur = p.duration
                    if (dur > 0) {
                        seekBar?.progress = (p.currentPosition * 1000 / dur)
                        playTimeLabel?.text =
                            "${fmtDuration(p.currentPosition.toLong())} / ${fmtDuration(dur.toLong())}"
                    }
                } catch (e: Exception) { /* player released */ }
            }
            handler.postDelayed(this, 200)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        body = screen("Voice Recording")
        sortBy = prefs().getString("voice_sort", "Date") ?: "Date"
        lastRecordingState = "${VoiceEngine.recording}/${VoiceEngine.paused}/" +
            "${VoiceEngine.lastSaved?.name}/${VoiceEngine.lastError}"
        show()
    }

    override fun onResume() {
        super.onResume()
        handler.removeCallbacks(tick)
        handler.post(tick)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(tick)
        // Recording continues in the foreground service; playback keeps
        // playing only while this screen is open.
        if (player?.isPlaying == true) {
            try { player?.pause() } catch (e: Exception) { /* ignore */ }
        }
    }

    private fun fmtDuration(ms: Long): String {
        val sec = (ms / 1000).toInt()
        return "%d:%02d".format(sec / 60, sec % 60)
    }

    private fun fmtSize(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> "%.1f MB".format(bytes / 1048576.0)
        bytes >= 1024 -> "${bytes / 1024} KB"
        else -> "$bytes B"
    }

    private fun recordings(): List<File> {
        val exts = setOf("m4a", "mp3", "aac", "3gp", "wav", "ogg")
        val files = VoiceEngine.dir(this).listFiles()
            ?.filter { it.extension.lowercase() in exts && it.length() > 0 }
            ?: emptyList()
        val filtered = if (searchQuery.isEmpty()) files
            else files.filter { it.nameWithoutExtension.lowercase().contains(searchQuery) }
        return when (sortBy) {
            "Name" -> filtered.sortedBy { it.nameWithoutExtension.lowercase() }
            "Duration" -> filtered.sortedByDescending { VoiceEngine.durationMs(it) }
            "Size" -> filtered.sortedByDescending { it.length() }
            else -> filtered.sortedByDescending { it.lastModified() }
        }
    }

    private fun peaksFor(f: File): List<Float> {
        val saved = Store.list(this, "voice_wave")
            .firstOrNull { it.optString("name") == f.name }
            ?.optString("peaks").orEmpty()
        if (saved.isNotEmpty()) {
            return saved.split(",").mapNotNull { it.toFloatOrNull() }
        }
        // Old recordings have no saved peaks: rough shape from file bytes.
        return try {
            val bytes = f.readBytes()
            if (bytes.isEmpty()) emptyList()
            else {
                val target = 90
                val step = maxOf(1, bytes.size / target)
                (0 until target).map { i ->
                    val start = i * step
                    var sum = 0
                    var count = 0
                    var j = start
                    while (j < minOf(start + step, bytes.size)) {
                        sum += kotlin.math.abs(bytes[j].toInt()); count++; j += 97
                    }
                    if (count == 0) 0.1f else (sum.toFloat() / count / 128f).coerceIn(0.05f, 1f)
                }
            }
        } catch (e: Exception) { emptyList() }
    }

    private fun show() {
        body.removeAllViews()

        // Status / failure reason, always visible on screen
        val status = VoiceEngine.lastError
        statusText = label(status ?: "", 14f, bold = status != null,
            color = if (status != null) Theme.error(this) else Theme.sub(this))
        if (status != null) body.addView(statusText)

        if (VoiceEngine.recording) {
            timerLabel = label("Recording  0:00", 20f, bold = true,
                color = Theme.error(this))
            body.addView(timerLabel)
            liveWave = WaveformView(this).apply {
                layoutParams = LinearLayout.LayoutParams(-1, dp(90))
                peaks = VoiceEngine.amplitudes.takeLast(90)
            }
            body.addView(liveWave)
            body.addView(actionRow(
                smallBtn(if (VoiceEngine.paused) "Resume" else "Pause") {
                    val err = if (VoiceEngine.paused) VoiceEngine.resume()
                        else VoiceEngine.pause()
                    if (err != null) toast(err)
                    // Keep notification in sync
                    sendServiceAction(if (VoiceEngine.paused) "PAUSE" else "RESUME")
                    lastRecordingState = ""
                    show()
                },
                smallBtn("Stop recording", Theme.danger) { stopRecording() }
            ))
            body.addView(label("Recording continues if you leave this screen " +
                "(notification has Pause/Stop).", 13f, color = Theme.sub(this)))
        } else {
            body.addView(btn("Start recording") { startRecording() })
            // Quality presets
            body.addView(label("Quality", 13f, bold = true, color = Theme.sub(this)))
            val qRow = flowRow()
            listOf(64000 to "Voice 64 kbps", 128000 to "Balanced 128 kbps",
                256000 to "High 256 kbps").forEach { (rate, name) ->
                qRow.addView(chip(name, bitRate() == rate) {
                    prefs().edit().putInt("voice_bitrate", rate).apply(); show()
                })
            }
            body.addView(qRow)
            val chRow = flowRow()
            chRow.addView(chip("Mono", channels() == 1) {
                prefs().edit().putInt("voice_channels", 1).apply(); show()
            })
            chRow.addView(chip("Stereo", channels() == 2) {
                prefs().edit().putInt("voice_channels", 2).apply(); show()
            })
            body.addView(chRow)
        }

        // Search + sort (list re-renders alone so typing keeps focus)
        body.addView(sectionTitle("Recordings"))
        val searchIn = input("Search recordings")
        searchIn.setText(searchQuery)
        searchIn.setSelection(searchIn.text.length)
        body.addView(searchIn)
        val sortRow = flowRow()
        listOf("Date", "Name", "Duration", "Size").forEach { s ->
            sortRow.addView(chip("Sort: $s", sortBy == s) {
                sortBy = s; prefs().edit().putString("voice_sort", s).apply(); show()
            })
        }
        body.addView(sortRow)
        val listWrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(listWrap)
        fun renderList() {
            listWrap.removeAllViews()
            val files = recordings()
            listWrap.addView(label("${files.size} recording(s)", 13f,
                color = Theme.sub(this)))
            if (files.isEmpty())
                listWrap.addView(emptyState("recorder", "No recordings yet", ""))
            files.forEach { f -> listWrap.addView(recordingCard(f)) }
        }
        renderList()
        searchIn.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString()?.trim()?.lowercase().orEmpty()
                if (q != searchQuery) { searchQuery = q; renderList() }
            }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
    }

    private fun recordingCard(f: File): LinearLayout {
        val isCurrent = playingFile?.absolutePath == f.absolutePath && player != null
        val isPlaying = isCurrent && player?.isPlaying == true
        val expanded = selectedFile?.absolutePath == f.absolutePath || isCurrent
        val c = card()
        c.addView(label(f.nameWithoutExtension, 16f, bold = true))
        c.addView(label(
            "${fmtDate(f.lastModified())} \u00B7 ${fmtDuration(VoiceEngine.durationMs(f))} \u00B7 ${fmtSize(f.length())}",
            13f, color = Theme.sub(this)))

        if (expanded) {
            val wave = WaveformView(this).apply {
                layoutParams = LinearLayout.LayoutParams(-1, dp(70))
                peaks = peaksFor(f)
                progress = 0f
            }
            c.addView(wave)
            seekBar = SeekBar(this).apply {
                max = 1000
                progress = if (isCurrent) try {
                    val d = player?.duration ?: 0
                    if (d > 0) (player!!.currentPosition * 1000 / d) else 0
                } catch (e: Exception) { 0 } else 0
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                        if (fromUser) {
                            wave.progress = p / 1000f; wave.invalidate()
                        }
                    }
                    override fun onStartTrackingTouch(sb: SeekBar?) { seeking = true }
                    override fun onStopTrackingTouch(sb: SeekBar?) {
                        seeking = false
                        ensurePlayer(f)?.let { p ->
                            try { p.seekTo(p.duration * (sb?.progress ?: 0) / 1000) }
                            catch (e: Exception) { toast("Seek failed: ${e.message}") }
                        }
                    }
                })
            }
            c.addView(seekBar)
            playTimeLabel = label(
                "0:00 / ${fmtDuration(VoiceEngine.durationMs(f))}",
                13f, color = Theme.sub(this))
            c.addView(playTimeLabel)
            c.addView(actionRow(
                smallBtn("-10s") { seekBy(f, -10000) },
                smallBtn(if (isPlaying) "Pause" else "Play") { togglePlay(f) },
                smallBtn("+10s") { seekBy(f, 10000) }
            ))
            val speedRow = flowRow()
            listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f).forEach { s ->
                speedRow.addView(chip("${s}x", playbackSpeed == s) {
                    playbackSpeed = s; applySpeed(); show()
                })
            }
            speedRow.addView(chip("Repeat", repeatOn) {
                repeatOn = !repeatOn
                try { player?.isLooping = repeatOn } catch (e: Exception) { /* ignore */ }
                show()
            })
            c.addView(speedRow)

            // Bookmarks
            val marks = bookmarksFor(f)
            if (marks.isNotEmpty()) {
                c.addView(label("Bookmarks", 13f, bold = true, color = Theme.sub(this)))
                marks.forEach { m ->
                    c.addView(actionRow(
                        smallBtn("${fmtDuration(m.optLong("atMs"))} ${m.optString("label")}") {
                            ensurePlayer(f)?.let { p ->
                                try {
                                    p.seekTo(m.optLong("atMs").toInt())
                                    if (!p.isPlaying) p.start()
                                } catch (e: Exception) {
                                    toast("Could not jump to bookmark: ${e.message}")
                                }
                            }
                            show()
                        },
                        smallBtn("Delete", Theme.danger) {
                            Store.saveList(this, "voice_bookmarks",
                                Store.list(this, "voice_bookmarks")
                                    .filter { it.optLong("id") != m.optLong("id") })
                            show()
                        }
                    ))
                }
            }
            c.addView(actionRow(smallBtn("Add bookmark here") {
                val pos = if (isCurrent) try { player?.currentPosition ?: 0 }
                    catch (e: Exception) { 0 } else 0
                val field = input("Bookmark label (optional)")
                AlertDialog.Builder(this)
                    .setTitle("Bookmark at ${fmtDuration(pos.toLong())}")
                    .setView(field)
                    .setPositiveButton("Add") { _, _ ->
                        val list = Store.list(this, "voice_bookmarks")
                        list.add(JSONObject().apply {
                            put("id", System.currentTimeMillis())
                            put("file", f.name); put("atMs", pos)
                            put("label", field.text.toString().trim())
                        })
                        Store.saveList(this, "voice_bookmarks", list)
                        show()
                    }
                    .setNegativeButton("Cancel", null).show()
            }))
        }

        c.addView(actionRow(
            smallBtn(if (isPlaying) "Pause" else "Play") {
                selectedFile = f; togglePlay(f)
            },
            smallBtn("Rename") { renameRecording(f) },
            smallBtn("Share") { shareRecording(f) },
            smallBtn("Delete", Theme.danger) {
                AlertDialog.Builder(this)
                    .setTitle("Delete recording?")
                    .setMessage(f.nameWithoutExtension)
                    .setPositiveButton("Delete") { _, _ ->
                        if (playingFile?.absolutePath == f.absolutePath) stopPlayer()
                        if (selectedFile?.absolutePath == f.absolutePath) selectedFile = null
                        f.delete()
                        Store.saveList(this, "voice_bookmarks",
                            Store.list(this, "voice_bookmarks")
                                .filter { it.optString("file") != f.name })
                        Store.saveList(this, "voice_wave",
                            Store.list(this, "voice_wave")
                                .filter { it.optString("name") != f.name })
                        show()
                    }
                    .setNegativeButton("Cancel", null).show()
            }
        ))
        c.setOnClickListener {
            selectedFile = if (expanded) null else f
            show()
        }
        return c
    }

    private fun bookmarksFor(f: File): List<JSONObject> =
        Store.list(this, "voice_bookmarks")
            .filter { it.optString("file") == f.name }
            .sortedBy { it.optLong("atMs") }

    private fun renameRecording(f: File) {
        val field = input("Recording name")
        field.setText(f.nameWithoutExtension)
        AlertDialog.Builder(this).setTitle("Rename recording").setView(field)
            .setPositiveButton("Rename") { _, _ ->
                val name = field.text.toString().trim()
                    .replace(Regex("[\\\\/:*?\"<>|]"), "")
                if (name.isEmpty()) { toast("Enter a name"); return@setPositiveButton }
                val target = File(f.parentFile, "$name.${f.extension}")
                if (target.exists()) { toast("A recording with that name exists"); return@setPositiveButton }
                if (playingFile?.absolutePath == f.absolutePath) stopPlayer()
                if (f.renameTo(target)) {
                    // Move bookmarks + waveform to the new name
                    val marks = Store.list(this, "voice_bookmarks")
                    marks.forEach { if (it.optString("file") == f.name) it.put("file", target.name) }
                    Store.saveList(this, "voice_bookmarks", marks)
                    val waves = Store.list(this, "voice_wave")
                    waves.forEach { if (it.optString("name") == f.name) it.put("name", target.name) }
                    Store.saveList(this, "voice_wave", waves)
                    selectedFile = target
                    toast("Renamed")
                } else toast("Rename failed")
                show()
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun shareRecording(f: File) {
        val uri = Uri.Builder()
            .scheme("content")
            .authority("com.kuldeep.kddaily.recordings")
            .appendPath(f.name)
            .build()
        try {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type = "audio/mp4"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }, "Share recording"))
        } catch (e: Exception) {
            toast("Share failed: ${e.message ?: "no app found"}")
        }
    }

    // ---------- recording control ----------
    private fun sendServiceAction(action: String) {
        try {
            startService(Intent(this, VoiceRecordService::class.java)
                .apply { this.action = action })
        } catch (e: Exception) { /* service not running; engine already updated */ }
    }

    private fun startRecording() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 6)
            return
        }
        stopPlayer()
        VoiceEngine.lastError = null
        // Prefer the foreground service (background recording). If it cannot
        // start (manifest entry not added yet), record directly and say so.
        var serviceStarted = false
        try {
            val svc = Intent(this, VoiceRecordService::class.java).apply {
                putExtra("bitRate", bitRate()); putExtra("channels", channels())
            }
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc)
            else startService(svc)
            serviceStarted = true
        } catch (e: Exception) {
            serviceStarted = false
        }
        handler.postDelayed({
            if (!VoiceEngine.recording) {
                val err = VoiceEngine.start(this, bitRate(), channels())
                if (err == null && serviceStarted) {
                    VoiceEngine.lastError =
                        "Background service did not start; recording in-app only. " +
                        "Keep the app open."
                }
                if (err != null) toast(err)
                lastRecordingState = ""
                show()
            }
        }, 700)
        show()
    }

    private fun stopRecording() {
        sendServiceAction("STOP")
        handler.postDelayed({
            if (VoiceEngine.recording) {
                // Service did not handle it; stop directly.
                VoiceEngine.stop(this)
            }
            VoiceEngine.lastSaved?.let {
                selectedFile = it
                toast("Recording saved (${fmtDuration(VoiceEngine.durationMs(it))})")
            }
            VoiceEngine.lastError?.let { toast(it) }
            lastRecordingState = ""
            show()
        }, 400)
    }

    // ---------- playback ----------
    private fun ensurePlayer(f: File): MediaPlayer? {
        if (playingFile?.absolutePath == f.absolutePath && player != null) return player
        stopPlayer()
        return try {
            player = MediaPlayer().apply {
                setDataSource(f.absolutePath)
                isLooping = repeatOn
                setOnCompletionListener {
                    if (!repeatOn) { stopPlayer(); show() }
                }
                setOnErrorListener { _, what, extra ->
                    VoiceEngine.lastError =
                        "This recording could not be played (error $what/$extra)."
                    toast(VoiceEngine.lastError!!)
                    stopPlayer(); show()
                    true
                }
                prepare()
            }
            playingFile = f
            applySpeed()
            player
        } catch (e: Exception) {
            stopPlayer()
            VoiceEngine.lastError =
                "This recording could not be played: ${e.message ?: e.javaClass.simpleName}"
            toast(VoiceEngine.lastError!!)
            show()
            null
        }
    }

    private fun applySpeed() {
        try {
            player?.playbackParams = PlaybackParams().setSpeed(playbackSpeed)
        } catch (e: Exception) { /* some files reject speed change */ }
    }

    private fun togglePlay(f: File) {
        selectedFile = f
        val p = ensurePlayer(f) ?: return
        try {
            if (p.isPlaying) p.pause() else p.start()
        } catch (e: Exception) {
            VoiceEngine.lastError = "Playback failed: ${e.message ?: e.javaClass.simpleName}"
            toast(VoiceEngine.lastError!!)
        }
        show()
    }

    private fun seekBy(f: File, deltaMs: Int) {
        selectedFile = f
        val p = ensurePlayer(f) ?: return
        try {
            val target = (p.currentPosition + deltaMs).coerceIn(0, p.duration)
            p.seekTo(target)
        } catch (e: Exception) { toast("Seek failed: ${e.message}") }
        show()
    }

    private fun stopPlayer() {
        try { player?.stop() } catch (e: Exception) { /* already stopped */ }
        player?.release(); player = null; playingFile = null
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>,
                                            grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 6) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startRecording()
            else {
                VoiceEngine.lastError =
                    "Microphone permission is needed to record. Allow it in phone Settings > Apps > KD Daily."
                show()
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(tick)
        stopPlayer()
        // Recording is NOT stopped here: the foreground service owns it.
    }
}
