package com.kuldeep.kddaily

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.media.projection.MediaProjection
import android.os.Build
import android.view.View
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Custom screen-recording pipeline (MediaRecorder cannot mix two audio
 * sources, so this is hand-built):
 *
 *   Screen -> VirtualDisplay -> H.264 MediaCodec (surface input)
 *   Internal audio (AudioPlaybackCapture, API 29+) --+
 *   Microphone (AudioRecord, 48 kHz PCM) -------------+-> gain + soft
 *        limiter mixer -> AAC MediaCodec -> one audio track in MediaMuxer MP4
 *
 * Sync: one monotonic start time. Video PTS comes from the encoder surface
 * clock minus start (minus paused time). Audio PTS comes from the mixed
 * sample count. Each source feeds a ring buffer; the mixer always produces
 * exactly as many samples as wall-clock time demands — a late/silent source
 * is padded with silence, a source running ahead is trimmed. That keeps
 * lip-sync over long recordings and through pause/resume.
 */
enum class ScreenAudioMode { NONE, MIC, INTERNAL, BOTH }

data class ScreenCaptureConfig(
    val width: Int,
    val height: Int,
    val fps: Int,
    val videoBitrate: Int,
    val audioMode: ScreenAudioMode,
    val micGain: Float,        // 0f..1.5f
    val internalGain: Float,   // 0f..1.5f
    val echoReduction: Boolean,
    val audioBitrate: Int
)

class ScreenCaptureEngine(
    private val ctx: Context,
    private val projection: MediaProjection,
    private val config: ScreenCaptureConfig,
    private val outputFile: File,
    private val densityDpi: Int,
    private val onLevels: (mic: Float, internal: Float) -> Unit,
    private val onError: (String) -> Unit
) {
    companion object {
        const val SAMPLE_RATE = 48_000
        private const val CHUNK_FRAMES = 1024          // per channel
        private const val MAX_RING_FRAMES = SAMPLE_RATE // 1 second per source
    }

    @Volatile var isPaused = false
        private set
    @Volatile private var stopping = false
    @Volatile private var started = false

    /** Highest internal-audio peak seen (0..1); near 0 = app blocked capture. */
    @Volatile var internalPeakOverall = 0f
        private set
    @Volatile var micPeakOverall = 0f
        private set
    @Volatile var videoSamplesWritten = 0
        private set

    private var virtualDisplay: VirtualDisplay? = null
    private var videoCodec: MediaCodec? = null
    private var audioCodec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var micRecord: AudioRecord? = null
    private var internalRecord: AudioRecord? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null

    private val micRing = ShortRing(MAX_RING_FRAMES)            // mono frames
    private val internalRing = ShortRing(MAX_RING_FRAMES * 2)   // stereo samples

    private var startNanos = 0L
    private var pausedAccumNanos = 0L
    private var pauseStartNanos = 0L
    private var producedFrames = 0L   // mixed audio frames fed (or dropped) so far

    private val threads = mutableListOf<Thread>()

    // Muxer state, guarded by muxerLock.
    private val muxerLock = Object()
    private var muxerStarted = false
    private var videoTrack = -1
    private var audioTrack = -1
    private data class PendingSample(val isVideo: Boolean, val data: ByteArray,
                                     val ptsUs: Long, val flags: Int)
    private val pending = java.util.ArrayDeque<PendingSample>()

    private fun wantsMic() = config.audioMode == ScreenAudioMode.MIC ||
        config.audioMode == ScreenAudioMode.BOTH
    private fun wantsInternal() = config.audioMode == ScreenAudioMode.INTERNAL ||
        config.audioMode == ScreenAudioMode.BOTH
    private fun wantsAudio() = config.audioMode != ScreenAudioMode.NONE

    /** Throws with a user-readable reason if any stage cannot start. */
    fun start() {
        check(!started) { "Recording already started" }
        // --- Video encoder (surface input) ---
        val videoFormat = MediaFormat.createVideoFormat(
            MediaFormat.MIMETYPE_VIDEO_AVC, config.width, config.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, config.videoBitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, config.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        }
        videoCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
            configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        val surface = videoCodec!!.createInputSurface()

        // --- Audio sources ---
        if (wantsMic()) micRecord = createMicRecord()
        if (wantsInternal()) {
            if (Build.VERSION.SDK_INT < 29) {
                throw IllegalStateException(
                    "Internal audio needs Android 10 or newer on this phone.")
            }
            internalRecord = createInternalRecord()
        }
        if (wantsAudio()) {
            val audioFormat = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 2).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, config.audioBitrate)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, CHUNK_FRAMES * 2 * 2)
            }
            audioCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                configure(audioFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
        }

        muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

        videoCodec!!.start()
        audioCodec?.start()
        micRecord?.startRecording()
        internalRecord?.startRecording()
        if (micRecord != null && micRecord!!.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            throw IllegalStateException("Microphone could not start. Check the mic permission.")
        }
        if (internalRecord != null &&
            internalRecord!!.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            throw IllegalStateException("Internal audio capture could not start on this phone.")
        }

        startNanos = System.nanoTime()
        virtualDisplay = projection.createVirtualDisplay(
            "KD Daily Screen", config.width, config.height, densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null
        ) ?: throw IllegalStateException("Virtual display could not be created")

        started = true
        startThread("kd-video-drain") { drainVideo() }
        if (wantsAudio()) {
            startThread("kd-audio-drain") { drainAudio() }
            micRecord?.let { rec -> startThread("kd-mic-read") { readMic(rec) } }
            internalRecord?.let { rec -> startThread("kd-internal-read") { readInternal(rec) } }
            startThread("kd-audio-mix") { mixLoop() }
        }
    }

    private fun createMicRecord(): AudioRecord {
        val source = if (config.echoReduction)
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        else MediaRecorder.AudioSource.MIC
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) throw IllegalStateException("Microphone is not available on this phone.")
        @Suppress("MissingPermission") // caller checks RECORD_AUDIO before starting
        val record = AudioRecord(source, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, max(minBuf * 2, SAMPLE_RATE / 2))
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            throw IllegalStateException("Microphone could not be opened. Another app may be using it.")
        }
        if (config.echoReduction) {
            // Device-dependent: helps on many phones, guarantees nothing.
            // Headphones are still the reliable echo fix (said in the UI).
            try {
                if (AcousticEchoCanceler.isAvailable()) {
                    echoCanceler = AcousticEchoCanceler.create(record.audioSessionId)
                        ?.apply { enabled = true }
                }
                if (NoiseSuppressor.isAvailable()) {
                    noiseSuppressor = NoiseSuppressor.create(record.audioSessionId)
                        ?.apply { enabled = true }
                }
            } catch (e: Exception) { /* echo reduction is best-effort */ }
        }
        return record
    }

    private fun createInternalRecord(): AudioRecord {
        val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        @Suppress("MissingPermission") // playback capture needs RECORD_AUDIO too
        val record = AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(max(minBuf * 2, SAMPLE_RATE))
            .setAudioPlaybackCaptureConfig(captureConfig)
            .build()
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            throw IllegalStateException("Internal audio capture is not available on this phone.")
        }
        return record
    }

    fun pause() {
        if (!started || stopping || isPaused) return
        isPaused = true
        pauseStartNanos = System.nanoTime()
    }

    fun resume() {
        if (!started || stopping || !isPaused) return
        pausedAccumNanos += System.nanoTime() - pauseStartNanos
        isPaused = false
        // Fresh keyframe so playback is clean right after the pause gap.
        try {
            videoCodec?.setParameters(android.os.Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            })
        } catch (e: Exception) { /* ignore */ }
    }

    /**
     * Finalises the MP4. Blocking — call from a background thread.
     * Throws if nothing usable was recorded.
     */
    fun stop() {
        if (stopping) return
        stopping = true
        val wasPaused = isPaused
        isPaused = false
        if (wasPaused) pausedAccumNanos += System.nanoTime() - pauseStartNanos

        // End video input; the mixer thread queues audio EOS when it exits.
        try { videoCodec?.signalEndOfInputStream() } catch (e: Exception) { /* ignore */ }
        // Unblock the source reader threads.
        try { micRecord?.stop() } catch (e: Exception) { /* ignore */ }
        try { internalRecord?.stop() } catch (e: Exception) { /* ignore */ }

        threads.forEach { it.join(3_000) }

        var failure: String? = null
        synchronized(muxerLock) {
            if (muxerStarted) {
                try { muxer?.stop() } catch (e: Exception) {
                    failure = "Recording could not be finalised: ${e.message}"
                }
            } else if (started) {
                failure = "Recording was too short or the encoder produced no video."
            }
            try { muxer?.release() } catch (e: Exception) { /* ignore */ }
            muxer = null
        }
        releaseAll()
        if (failure != null) throw IllegalStateException(failure)
        if (started && videoSamplesWritten == 0) {
            throw IllegalStateException("No video frames were recorded. Please record again.")
        }
    }

    /** Release everything without finalising (start-up failure path). */
    fun abort() {
        stopping = true
        isPaused = false
        try { micRecord?.stop() } catch (e: Exception) { /* ignore */ }
        try { internalRecord?.stop() } catch (e: Exception) { /* ignore */ }
        threads.forEach { it.join(1_000) }
        synchronized(muxerLock) {
            try { muxer?.release() } catch (e: Exception) { /* ignore */ }
            muxer = null
        }
        releaseAll()
    }

    private fun releaseAll() {
        try { virtualDisplay?.release() } catch (e: Exception) { /* ignore */ }
        virtualDisplay = null
        try { videoCodec?.stop() } catch (e: Exception) { /* ignore */ }
        try { videoCodec?.release() } catch (e: Exception) { /* ignore */ }
        videoCodec = null
        try { audioCodec?.stop() } catch (e: Exception) { /* ignore */ }
        try { audioCodec?.release() } catch (e: Exception) { /* ignore */ }
        audioCodec = null
        try { echoCanceler?.release() } catch (e: Exception) { /* ignore */ }
        echoCanceler = null
        try { noiseSuppressor?.release() } catch (e: Exception) { /* ignore */ }
        noiseSuppressor = null
        try { micRecord?.release() } catch (e: Exception) { /* ignore */ }
        micRecord = null
        try { internalRecord?.release() } catch (e: Exception) { /* ignore */ }
        internalRecord = null
    }

    private fun startThread(name: String, block: () -> Unit) {
        threads.add(Thread({
            try { block() } catch (e: Exception) {
                if (!stopping) onError("Recording error: ${e.message ?: e.javaClass.simpleName}")
            }
        }, name).apply { isDaemon = true; start() })
    }

    // ---- Source readers ------------------------------------------------------
    private fun readMic(record: AudioRecord) {
        val buf = ShortArray(CHUNK_FRAMES)
        while (!stopping) {
            val n = try { record.read(buf, 0, buf.size) } catch (e: Exception) { -1 }
            if (n > 0) {
                if (!isPaused) micRing.write(buf, 0, n)
            } else if (n < 0) {
                if (!stopping) onError("Microphone stopped during recording.")
                return
            }
        }
    }

    private fun readInternal(record: AudioRecord) {
        val buf = ShortArray(CHUNK_FRAMES * 2)
        while (!stopping) {
            val n = try { record.read(buf, 0, buf.size) } catch (e: Exception) { -1 }
            if (n > 0) {
                if (!isPaused) internalRing.write(buf, 0, n)
            } else if (n < 0) {
                if (!stopping) onError("Internal audio capture stopped during recording.")
                return
            }
        }
    }

    // ---- Mixer -----------------------------------------------------------------
    private fun activeElapsedNanos(): Long {
        var elapsed = System.nanoTime() - startNanos - pausedAccumNanos
        if (isPaused) elapsed -= System.nanoTime() - pauseStartNanos
        return max(0L, elapsed)
    }

    private fun mixLoop() {
        val micBuf = ShortArray(CHUNK_FRAMES)
        val intBuf = ShortArray(CHUNK_FRAMES * 2)
        val outBytes = ByteArray(CHUNK_FRAMES * 2 * 2)
        while (!stopping) {
            if (isPaused) { Thread.sleep(20); continue }
            val targetFrames = activeElapsedNanos() * SAMPLE_RATE / 1_000_000_000L
            if (producedFrames + CHUNK_FRAMES > targetFrames) {
                Thread.sleep(5)
                continue
            }
            // Drift control: a source more than ~0.5s ahead gets trimmed back
            // to ~0.25s; a source behind is padded with silence below.
            trimRing(micRing, SAMPLE_RATE / 2, SAMPLE_RATE / 4)
            trimRing(internalRing, SAMPLE_RATE, SAMPLE_RATE / 2)
            java.util.Arrays.fill(micBuf, 0)
            java.util.Arrays.fill(intBuf, 0)
            if (wantsMic()) micRing.readInto(micBuf, 0, CHUNK_FRAMES)
            if (wantsInternal()) internalRing.readInto(intBuf, 0, CHUNK_FRAMES * 2)

            var micPeak = 0f
            var intPeak = 0f
            val bb = ByteBuffer.wrap(outBytes).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until CHUNK_FRAMES) {
                val mic = micBuf[i] / 32768f
                val left = intBuf[i * 2] / 32768f
                val right = intBuf[i * 2 + 1] / 32768f
                micPeak = max(micPeak, abs(mic))
                intPeak = max(intPeak, max(abs(left), abs(right)))
                val mixedL = softLimit(mic * config.micGain + left * config.internalGain)
                val mixedR = softLimit(mic * config.micGain + right * config.internalGain)
                bb.putShort((mixedL * 32767f).toInt().coerceIn(-32768, 32767).toShort())
                bb.putShort((mixedR * 32767f).toInt().coerceIn(-32768, 32767).toShort())
            }
            micPeakOverall = max(micPeakOverall, micPeak)
            internalPeakOverall = max(internalPeakOverall, intPeak)
            onLevels(micPeak, intPeak)

            val ptsUs = producedFrames * 1_000_000L / SAMPLE_RATE
            feedAudioEncoder(outBytes, ptsUs)
            producedFrames += CHUNK_FRAMES
        }
        // End of stream for the AAC encoder.
        try {
            val codec = audioCodec ?: return
            val index = codec.dequeueInputBuffer(100_000)
            if (index >= 0) {
                codec.queueInputBuffer(index, 0, 0,
                    producedFrames * 1_000_000L / SAMPLE_RATE,
                    MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }
        } catch (e: Exception) { /* drain thread will time out and exit */ }
    }

    private fun trimRing(ring: ShortRing, maxAhead: Int, keep: Int) {
        val available = ring.available()
        if (available > maxAhead) ring.drop(available - keep)
    }

    /** Gentle tanh knee above 0.8 so mic+internal peaks do not clip harshly. */
    private fun softLimit(x: Float): Float {
        val a = abs(x)
        if (a <= 0.8f) return x
        val over = (a - 0.8f) / 0.2f
        val limited = 0.8f + 0.2f * Math.tanh(over.toDouble()).toFloat()
        return if (x < 0) -limited else limited
    }

    private fun feedAudioEncoder(pcm: ByteArray, ptsUs: Long) {
        val codec = audioCodec ?: return
        try {
            val index = codec.dequeueInputBuffer(10_000)
            if (index < 0) return // encoder busy: drop this chunk, PTS gap keeps sync
            val input = codec.getInputBuffer(index) ?: return
            input.clear()
            input.put(pcm, 0, min(pcm.size, input.remaining()))
            codec.queueInputBuffer(index, 0, pcm.size, ptsUs, 0)
        } catch (e: Exception) {
            if (!stopping) onError("Audio encoder error: ${e.message}")
        }
    }

    // ---- Encoder drains ---------------------------------------------------------
    private fun drainVideo() {
        val codec = videoCodec ?: return
        val info = MediaCodec.BufferInfo()
        var lastPtsUs = -1L
        while (true) {
            val index = try { codec.dequeueOutputBuffer(info, 10_000) }
                catch (e: Exception) { break }
            when {
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    onTrackFormat(isVideo = true, format = codec.outputFormat)
                }
                index >= 0 -> {
                    val buffer = codec.getOutputBuffer(index)
                    val isEos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    if (buffer != null && info.size > 0 && !isPaused &&
                        info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        // Surface PTS is on the monotonic clock; make it relative
                        // to recording start, excluding paused time.
                        var ptsUs = info.presentationTimeUs - startNanos / 1000 -
                            pausedAccumNanos / 1000
                        if (ptsUs < 0) ptsUs = 0
                        if (ptsUs <= lastPtsUs) ptsUs = lastPtsUs + 1
                        lastPtsUs = ptsUs
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        writeSample(isVideo = true, buffer = buffer,
                            ptsUs = ptsUs, flags = info.flags)
                    }
                    try { codec.releaseOutputBuffer(index, false) } catch (e: Exception) { /* ignore */ }
                    if (isEos) return
                }
                stopping && index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    // EOS should arrive after signalEndOfInputStream; do not hang forever.
                    // (stop() joins with a timeout as a second guard.)
                    if (videoSamplesWritten > 0) {
                        // keep waiting a little for EOS via loop timeout
                    }
                }
            }
            if (stopping && index == MediaCodec.INFO_TRY_AGAIN_LATER &&
                System.nanoTime() - stopWaitStart() > 2_500_000_000L) return
        }
    }

    @Volatile private var stopWaitStartNanos = 0L
    private fun stopWaitStart(): Long {
        if (stopWaitStartNanos == 0L) stopWaitStartNanos = System.nanoTime()
        return stopWaitStartNanos
    }

    private fun drainAudio() {
        val codec = audioCodec ?: return
        val info = MediaCodec.BufferInfo()
        var lastPtsUs = -1L
        while (true) {
            val index = try { codec.dequeueOutputBuffer(info, 10_000) }
                catch (e: Exception) { break }
            when {
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    onTrackFormat(isVideo = false, format = codec.outputFormat)
                }
                index >= 0 -> {
                    val buffer = codec.getOutputBuffer(index)
                    val isEos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    if (buffer != null && info.size > 0 &&
                        info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        var ptsUs = info.presentationTimeUs
                        if (ptsUs <= lastPtsUs) ptsUs = lastPtsUs + 1
                        lastPtsUs = ptsUs
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        writeSample(isVideo = false, buffer = buffer,
                            ptsUs = ptsUs, flags = info.flags)
                    }
                    try { codec.releaseOutputBuffer(index, false) } catch (e: Exception) { /* ignore */ }
                    if (isEos) return
                }
            }
            if (stopping && index == MediaCodec.INFO_TRY_AGAIN_LATER &&
                System.nanoTime() - stopWaitStart() > 2_500_000_000L) return
        }
    }

    private fun onTrackFormat(isVideo: Boolean, format: MediaFormat) {
        synchronized(muxerLock) {
            val m = muxer ?: return
            if (isVideo && videoTrack < 0) videoTrack = m.addTrack(format)
            if (!isVideo && audioTrack < 0) audioTrack = m.addTrack(format)
            val ready = videoTrack >= 0 && (!wantsAudio() || audioTrack >= 0)
            if (ready && !muxerStarted) {
                m.start()
                muxerStarted = true
                // Flush anything encoded before both tracks were known.
                while (pending.isNotEmpty()) {
                    val sample = pending.removeFirst()
                    writeToMuxer(sample)
                }
            }
        }
    }

    private fun writeSample(isVideo: Boolean, buffer: ByteBuffer, ptsUs: Long, flags: Int) {
        val data = ByteArray(buffer.remaining())
        buffer.get(data)
        synchronized(muxerLock) {
            val sample = PendingSample(isVideo, data, ptsUs, flags)
            if (muxerStarted) writeToMuxer(sample)
            else {
                if (pending.size > 900) pending.removeFirst() // ~30s safety cap
                pending.addLast(sample)
            }
        }
    }

    private fun writeToMuxer(sample: PendingSample) {
        val m = muxer ?: return
        val track = if (sample.isVideo) videoTrack else audioTrack
        if (track < 0) return
        val info = MediaCodec.BufferInfo().apply {
            set(0, sample.data.size, sample.ptsUs,
                sample.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME)
        }
        try {
            m.writeSampleData(track, ByteBuffer.wrap(sample.data), info)
            if (sample.isVideo) videoSamplesWritten++
        } catch (e: Exception) {
            if (!stopping) onError("Could not write recording: ${e.message}")
        }
    }
}

/** Fixed-size circular buffer of PCM shorts, safe for one writer + one reader. */
class ShortRing(private val capacity: Int) {
    private val data = ShortArray(capacity)
    private var head = 0   // read position
    private var size = 0

    @Synchronized fun available(): Int = size

    @Synchronized fun write(src: ShortArray, offset: Int, length: Int) {
        var remaining = length
        var srcPos = offset
        while (remaining > 0) {
            val tail = (head + size) % capacity
            val chunk = min(remaining, min(capacity - tail, capacity - size))
            if (chunk <= 0) {
                // Full: drop the oldest samples to make room.
                val dropCount = min(remaining, size)
                head = (head + dropCount) % capacity
                size -= dropCount
                continue
            }
            System.arraycopy(src, srcPos, data, tail, chunk)
            size += chunk
            srcPos += chunk
            remaining -= chunk
        }
    }

    /** Reads up to [length] samples; returns how many were actually read. */
    @Synchronized fun readInto(dst: ShortArray, offset: Int, length: Int): Int {
        val count = min(length, size)
        var remaining = count
        var dstPos = offset
        while (remaining > 0) {
            val chunk = min(remaining, capacity - head)
            System.arraycopy(data, head, dst, dstPos, chunk)
            head = (head + chunk) % capacity
            size -= chunk
            dstPos += chunk
            remaining -= chunk
        }
        return count
    }

    @Synchronized fun drop(count: Int) {
        val n = min(count, size)
        head = (head + n) % capacity
        size -= n
    }
}

/** Simple horizontal level meter (0..1), coloured with the app theme. */
class LevelMeterView(ctx: Context) : View(ctx) {
    var level: Float = 0f
        set(value) { field = value.coerceIn(0f, 1f); invalidate() }
    var enabledMeter: Boolean = true
        set(value) { field = value; invalidate() }

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fgPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val height = (10 * resources.displayMetrics.density).toInt()
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), height)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val radius = height / 2f
        bgPaint.color = Theme.surfaceVariant(context)
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), radius, radius, bgPaint)
        if (!enabledMeter || level <= 0.01f) return
        fgPaint.color = when {
            level > 0.92f -> Theme.error(context)
            level > 0.7f -> Theme.amber
            else -> Theme.secondary(context)
        }
        // Perceptual-ish scale so quiet speech still moves the bar.
        val fraction = min(1f, Math.sqrt(level.toDouble()).toFloat() * 1.15f)
        canvas.drawRoundRect(0f, 0f, width * fraction, height.toFloat(), radius, radius, fgPaint)
    }
}
