package net.oxog.phonebox.deskpanel

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import com.whispercpp.whisper.WhisperLib
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * On-device speech-to-text with whisper.cpp (see `android/app/src/main/jni/whisper/`), fixed to Korean via
 * [WhisperLib.fullTranscribeKo]. Not streaming: records the whole hold-to-talk turn, then transcribes it once
 * [stop] or [transcribeFile] is called, same as [Dictation]'s one-shot model.
 */
class WhisperStt(
    private val activity: Activity,
    private val modelId: String,
    private val callback: VoiceSttCallback,
) : VoiceSttEngine {
    override val id: String = modelId
    private val executor = Executors.newSingleThreadExecutor()
    @Volatile private var contextPtr: Long = 0L
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var recording = false
    @Volatile private var activeSession: String? = null
    @Volatile private var cancelled = false

    override fun prepare(): Boolean {
        val model = VoiceModelStore.pathFor(activity, modelId)
        if (model == null || !model.exists()) {
            VoiceSttFactoryError.lastReason = "모델을 먼저 내려받으세요"
            return false
        }
        if (contextPtr != 0L) return true
        val ptr = WhisperLib.initContext(model.absolutePath)
        if (ptr == 0L) {
            VoiceSttFactoryError.lastReason = "모델을 불러오지 못했습니다"
            return false
        }
        contextPtr = ptr
        return true
    }

    override fun start(sessionId: String) {
        executor.execute {
            if (!prepare()) {
                callback(sessionId, "error", "", VoiceSttFactoryError.lastReason ?: "준비되지 않았습니다", id, 0L)
                return@execute
            }
            if (!granted()) {
                callback(sessionId, "error", "", "마이크 권한이 없습니다", id, 0L)
                return@execute
            }
            val r = try {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    SAMPLE_RATE_HZ,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(MIN_BUFFER_BYTES, AudioRecord.getMinBufferSize(SAMPLE_RATE_HZ, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)),
                )
            } catch (e: SecurityException) {
                callback(sessionId, "error", "", "마이크를 열지 못했습니다", id, 0L)
                return@execute
            }
            if (r.state != AudioRecord.STATE_INITIALIZED) {
                r.release()
                callback(sessionId, "error", "", "마이크를 열지 못했습니다", id, 0L)
                return@execute
            }
            activeSession = sessionId
            cancelled = false
            recorder = r
            recording = true
            callback(sessionId, "started", "", "", id, 0L)
            val samples = recordLoop(r, sessionId)
            recording = false
            r.release()
            recorder = null
            if (cancelled || activeSession != sessionId) return@execute
            activeSession = null
            transcribe(sessionId, samples, System.nanoTime())
        }
    }

    /** Reads mic audio as 16-bit PCM, converted to [-1,1] floats, until [stop]/[cancel] or [MAX_MS] passes. */
    private fun recordLoop(r: AudioRecord, sessionId: String): FloatArray {
        val out = ArrayList<Float>(SAMPLE_RATE_HZ * 5)
        val buf = ShortArray(4096)
        r.startRecording()
        val startedAt = System.nanoTime()
        while (recording && activeSession == sessionId && !cancelled) {
            if ((System.nanoTime() - startedAt) / 1_000_000L >= MAX_MS) { recording = false; break }
            val n = r.read(buf, 0, buf.size)
            if (n > 0) for (i in 0 until n) out.add(buf[i] / 32768f)
        }
        r.stop()
        return out.toFloatArray()
    }

    override fun stop(sessionId: String) {
        if (sessionId == activeSession) recording = false
    }

    /** [sessionId] "" (used by MainActivity's onPause/onDestroy) cancels whatever is running. */
    override fun cancel(sessionId: String) {
        if (sessionId.isEmpty() || sessionId == activeSession) {
            cancelled = true
            recording = false
            activeSession = null
        }
    }

    override fun transcribeFile(sessionId: String, file: File): Boolean {
        if (!prepare()) {
            callback(sessionId, "error", "", VoiceSttFactoryError.lastReason ?: "준비되지 않았습니다", id, 0L)
            return false
        }
        val samples = try {
            readWavMono16k(file)
        } catch (e: IllegalArgumentException) {
            callback(sessionId, "error", "", e.message ?: "WAV 파일을 읽지 못했습니다", id, 0L)
            return false
        }
        executor.execute { transcribe(sessionId, samples, System.nanoTime()) }
        return true
    }

    private fun transcribe(sessionId: String, samples: FloatArray, startedAtNanos: Long) {
        val ptr = contextPtr
        if (ptr == 0L) {
            callback(sessionId, "error", "", "준비되지 않았습니다", id, 0L)
            return
        }
        if (samples.isEmpty()) {
            callback(sessionId, "final", "", "", id, 0L)
            return
        }
        val threads = whisperThreadsFor(Build.SUPPORTED_ABIS.firstOrNull() ?: "", Runtime.getRuntime().availableProcessors())
        WhisperLib.fullTranscribeKo(ptr, threads, samples)
        val count = WhisperLib.getTextSegmentCount(ptr)
        val text = (0 until count).joinToString("") { WhisperLib.getTextSegment(ptr, it) }.trim()
        val ms = (System.nanoTime() - startedAtNanos) / 1_000_000L
        callback(sessionId, "final", text, "", id, ms)
    }

    private fun granted() = Build.VERSION.SDK_INT < 23 ||
        activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override fun release() {
        recording = false
        recorder?.let { runCatching { it.stop() }; it.release() }
        recorder = null
        if (contextPtr != 0L) { WhisperLib.freeContext(contextPtr); contextPtr = 0L }
        executor.shutdownNow()
    }

    companion object {
        const val SAMPLE_RATE_HZ = 16_000
        private const val MIN_BUFFER_BYTES = 4096
        private const val MAX_MS = 60_000L

        /**
         * On x86/x86_64 devices (e.g. the emulator used to test this, which has no arm64 native build
         * so `libndk_translation.so` binary-translates the arm64 whisper.cpp library) more than 1 GGML
         * thread calls a syscall the translation layer doesn't support and SIGABRTs. Real arm64 phones
         * run the native library directly and don't hit that, so they get up to 4 threads from the
         * actual core count instead of being stuck at the emulator's 1.
         */
        fun whisperThreadsFor(primaryAbi: String, cores: Int): Int {
            if (primaryAbi.startsWith("x86")) return 1
            return cores.coerceIn(1, 4)
        }

        /**
         * A minimal WAV reader for [transcribeFile] (no microphone on the emulator used to test this): skips the
         * 44-byte header, requires 16-bit PCM mono at exactly [SAMPLE_RATE_HZ], and converts to [-1,1] floats.
         */
        fun readWavMono16k(file: File): FloatArray {
            RandomAccessFile(file, "r").use { raf ->
                if (raf.length() < 44) throw IllegalArgumentException("WAV 파일이 너무 짧습니다")
                val header = ByteArray(44)
                raf.readFully(header)
                val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
                val riff = String(header, 0, 4, Charsets.US_ASCII)
                val wave = String(header, 8, 4, Charsets.US_ASCII)
                if (riff != "RIFF" || wave != "WAVE") throw IllegalArgumentException("WAV 형식이 아닙니다")
                val channels = bb.getShort(22).toInt()
                val sampleRate = bb.getInt(24)
                val bitsPerSample = bb.getShort(34).toInt()
                if (sampleRate != SAMPLE_RATE_HZ) throw IllegalArgumentException("샘플레이트가 16000Hz 가 아닙니다: $sampleRate")
                if (channels != 1) throw IllegalArgumentException("모노 WAV 만 지원합니다")
                if (bitsPerSample != 16) throw IllegalArgumentException("16비트 PCM 만 지원합니다")
                val dataBytes = ByteArray((raf.length() - 44).toInt())
                raf.readFully(dataBytes)
                val samples = FloatArray(dataBytes.size / 2)
                val db = ByteBuffer.wrap(dataBytes).order(ByteOrder.LITTLE_ENDIAN)
                for (i in samples.indices) samples[i] = db.getShort(i * 2) / 32768f
                return samples
            }
        }
    }
}
