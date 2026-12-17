package com.kuldeep.kddaily

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.widget.LinearLayout
import org.json.JSONObject
import java.io.File
import java.util.Locale

class VoiceNoteActivity : Activity() {
    private lateinit var body: LinearLayout
    private lateinit var statusLabel: android.widget.TextView
    private var recognizer: SpeechRecognizer? = null
    private var listening = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        body = screen("Voice Notes", "Speak and it becomes a note")
        statusLabel = label("Tap the button and start speaking.", color = Theme.sub(this))
        body.addView(statusLabel)
        body.addView(btn("Start speaking") { startListening() })
        showNotes()
    }

    private fun showNotes() {
        // Remove old note cards (keep first 2 views: status + button)
        while (body.childCount > 2) body.removeViewAt(2)
        val notes = Store.list(this, "notes")
        body.addView(sectionTitle("Your notes"))
        if (notes.isEmpty()) body.addView(emptyState("voice", "No notes yet", "Your voice notes will appear here."))
        notes.take(20).forEach { n ->
            val c = card()
            c.addView(label(n.optString("title"), 16f, bold = true))
            if (n.optString("text").isNotEmpty()) c.addView(label(n.optString("text")))
            c.addView(label(fmtDate(n.optLong("at")), 12f, color = Theme.sub(this)))
            body.addView(c)
        }
    }

    private fun startListening() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 5)
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            toast("Speech recognition is not available on this phone")
            return
        }
        if (listening) { recognizer?.stopListening(); return }
        recognizer?.destroy()
        recognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    listening = true; statusLabel.text = "Listening... speak now"
                }
                override fun onResults(results: Bundle?) {
                    listening = false
                    val text = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()?.trim().orEmpty()
                    if (text.isEmpty()) {
                        statusLabel.text = "I did not hear anything. Please try again."
                        return
                    }
                    val notes = Store.list(this@VoiceNoteActivity, "notes")
                    notes.add(0, JSONObject().apply {
                        put("id", System.currentTimeMillis())
                        put("title", text.take(40))
                        put("text", text)
                        put("at", System.currentTimeMillis())
                    })
                    Store.saveList(this@VoiceNoteActivity, "notes", notes)
                    statusLabel.text = "Note saved: $text"
                    showNotes()
                }
                override fun onError(error: Int) {
                    listening = false
                    statusLabel.text = "Could not hear you (error $error). Try again. Some phones need an internet connection for this."
                }
                override fun onEndOfSpeech() { listening = false }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
        }
        recognizer?.startListening(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        recognizer?.destroy()
    }
}

class RecorderActivity : Activity() {
    private lateinit var body: LinearLayout
    private var recorder: MediaRecorder? = null
    private var currentFile: File? = null
    private var player: MediaPlayer? = null
    private var recording = false

    private fun dir(): File = File(getExternalFilesDir(null), "recordings").apply { mkdirs() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        body = screen("Voice Recording", "Record, play back, manage")
        show()
    }

    private fun show() {
        body.removeAllViews()
        body.addView(btn(if (recording) "Stop recording" else "Start recording",
            if (recording) Theme.danger else Theme.accent) {
            if (recording) stopRecording() else startRecording()
        })
        val files = dir().listFiles()?.filter { it.extension == "m4a" }
            ?.sortedByDescending { it.lastModified() } ?: emptyList()
        body.addView(sectionTitle("Recordings (${files.size})"))
        if (files.isEmpty()) body.addView(emptyState("recorder", "No recordings yet", "Tap Start recording to make your first one."))
        files.forEach { f ->
            val c = card()
            c.addView(label(f.nameWithoutExtension, 16f, bold = true))
            c.addView(label("${fmtDate(f.lastModified())} • ${f.length() / 1024} KB",
                13f, color = Theme.sub(this)))
            c.addView(row(
                smallBtn("Play") { play(f) },
                smallBtn("Stop", Theme.accent2) { player?.stop(); player?.release(); player = null },
                smallBtn("Delete", Theme.danger) { f.delete(); show() }
            ))
            body.addView(c)
        }
    }

    private fun startRecording() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 6)
            return
        }
        val name = "Recording " + java.text.SimpleDateFormat("dd MMM hh-mm a", Locale.getDefault())
            .format(java.util.Date())
        currentFile = File(dir(), "$name.m4a")
        recorder = MediaRecorder().apply {
            setAudioSource(MediaRecorder.AudioSource.MIC)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            setAudioEncodingBitRate(128000)
            setAudioSamplingRate(44100)
            setOutputFile(currentFile!!.absolutePath)
            prepare(); start()
        }
        recording = true
        toast("Recording started")
        show()
    }

    private fun stopRecording() {
        try { recorder?.stop() } catch (e: Exception) { currentFile?.delete() }
        recorder?.release(); recorder = null
        recording = false
        toast("Recording saved")
        show()
    }

    private fun play(f: File) {
        player?.release()
        player = MediaPlayer().apply {
            setDataSource(f.absolutePath)
            prepare(); start()
            setOnCompletionListener { release(); player = null }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (recording) { try { recorder?.stop() } catch (e: Exception) {} }
        recorder?.release(); player?.release()
    }
}
