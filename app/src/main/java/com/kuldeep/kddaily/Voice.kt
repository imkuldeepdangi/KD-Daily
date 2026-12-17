package com.kuldeep.kddaily

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File
import java.util.Locale

/**
 * Voice Recording.
 *
 * v1.2.0 fix notes: the old version gave no feedback when anything failed —
 * tapping Record before granting the microphone permission did nothing after
 * the grant, a too-short/failed recording was deleted while still saying
 * "saved", and Play failed silently on a bad file. Now: permission grant
 * starts recording automatically, the recording is verified (real duration
 * read back from the file) before it is listed, playback is a proper
 * play/pause toggle with error messages, and every file shows its duration.
 */
class RecorderActivity : Activity() {
    private lateinit var body: LinearLayout
    private var recorder: MediaRecorder? = null
    private var currentFile: File? = null
    private var player: MediaPlayer? = null
    private var playingFile: File? = null
    private var recording = false
    private var recordStartedAt = 0L
    private var timerLabel: TextView? = null
    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            if (!recording) return
            val sec = ((SystemClock.elapsedRealtime() - recordStartedAt) / 1000).toInt()
            timerLabel?.text = "Recording  %d:%02d".format(sec / 60, sec % 60)
            handler.postDelayed(this, 500)
        }
    }

    private fun dir(): File =
        File(getExternalFilesDir(null) ?: filesDir, "recordings").apply { mkdirs() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        body = screen("Voice Recording")
        show()
    }

    private fun durationMs(f: File): Long = try {
        val r = MediaMetadataRetriever()
        r.setDataSource(f.absolutePath)
        val d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        r.release()
        d
    } catch (e: Exception) { 0L }

    private fun fmtDuration(ms: Long): String {
        val sec = (ms / 1000).toInt()
        return "%d:%02d".format(sec / 60, sec % 60)
    }

    private fun show() {
        body.removeAllViews()
        if (recording) {
            timerLabel = label("Recording  0:00", 18f, bold = true, color = Theme.error(this))
            body.addView(timerLabel)
        }
        body.addView(btn(if (recording) "Stop recording" else "Start recording",
            if (recording) Theme.danger else Theme.accent) {
            if (recording) stopRecording() else startRecording()
        })
        val files = dir().listFiles()?.filter { it.extension == "m4a" && it.length() > 0 }
            ?.sortedByDescending { it.lastModified() } ?: emptyList()
        body.addView(sectionTitle("Recordings (${files.size})"))
        if (files.isEmpty()) body.addView(emptyState("recorder", "No recordings yet", ""))
        files.forEach { f ->
            val isPlaying = playingFile?.absolutePath == f.absolutePath && player?.isPlaying == true
            val c = card()
            c.addView(label(f.nameWithoutExtension, 16f, bold = true))
            c.addView(label(
                "${fmtDate(f.lastModified())} • ${fmtDuration(durationMs(f))} • ${f.length() / 1024} KB",
                13f, color = Theme.sub(this)))
            c.addView(actionRow(
                smallBtn(if (isPlaying) "Pause" else "Play") { togglePlay(f) },
                smallBtn("Delete", Theme.danger) {
                    if (playingFile?.absolutePath == f.absolutePath) stopPlayer()
                    f.delete(); show()
                }
            ))
            body.addView(c)
        }
    }

    private fun startRecording() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 6)
            return
        }
        stopPlayer()
        val name = "Recording " + java.text.SimpleDateFormat("dd MMM hh-mm-ss a", Locale.ENGLISH)
            .format(java.util.Date())
        currentFile = File(dir(), "$name.m4a")
        try {
            recorder = (if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else @Suppress("DEPRECATION") MediaRecorder()).apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioChannels(1)
                setAudioEncodingBitRate(128000)
                setAudioSamplingRate(44100)
                setOutputFile(currentFile!!.absolutePath)
                setOnErrorListener { _, _, _ ->
                    runOnUiThread { toast("Recording failed. Please try again.") }
                }
                prepare(); start()
            }
        } catch (e: Exception) {
            recorder?.release(); recorder = null
            currentFile?.delete(); currentFile = null
            toast("Could not start recording: ${e.message ?: "unknown error"}")
            return
        }
        recording = true
        recordStartedAt = SystemClock.elapsedRealtime()
        show()
        handler.post(tick)
    }

    private fun stopRecording() {
        handler.removeCallbacks(tick)
        var ok = true
        try { recorder?.stop() } catch (e: Exception) { ok = false }
        recorder?.release(); recorder = null
        recording = false
        val f = currentFile
        currentFile = null
        // Verify the file really contains audio before calling it saved.
        if (!ok || f == null || !f.exists() || f.length() == 0L || durationMs(f) <= 0L) {
            f?.delete()
            toast("Recording was too short or failed. Please record again.")
        } else {
            toast("Recording saved (${fmtDuration(durationMs(f))})")
        }
        show()
    }

    private fun togglePlay(f: File) {
        if (playingFile?.absolutePath == f.absolutePath && player != null) {
            if (player!!.isPlaying) player!!.pause() else player!!.start()
            show()
            return
        }
        stopPlayer()
        try {
            player = MediaPlayer().apply {
                setDataSource(f.absolutePath)
                setOnCompletionListener { stopPlayer(); show() }
                setOnErrorListener { _, _, _ ->
                    toast("This recording could not be played.")
                    stopPlayer(); show()
                    true
                }
                prepare(); start()
            }
            playingFile = f
        } catch (e: Exception) {
            stopPlayer()
            toast("This recording could not be played.")
        }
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
            else toast("Microphone permission is needed to record.")
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(tick)
        if (recording) {
            try { recorder?.stop() } catch (e: Exception) { currentFile?.delete() }
        }
        recorder?.release()
        stopPlayer()
    }
}
