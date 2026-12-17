package run.freefall.android

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlin.concurrent.thread

/**
 * Push-to-talk microphone: 24 kHz mono PCM16, chunked in 40 ms frames for the
 * protocol's `audio_in` media frames (kind 2), like PCMChunker in the macOS client.
 */
class VoiceRecorder(
    private val context: Context,
    private val onChunk: (ByteArray) -> Unit,
    private val onError: (String) -> Unit,
) {
    companion object {
        const val SAMPLE_RATE = 24_000
        const val CHUNK_SAMPLES = 960 // 40 ms
        const val CHUNK_BYTES = CHUNK_SAMPLES * 2
    }

    private var record: AudioRecord? = null
    private var worker: Thread? = null
    @Volatile private var running = false
    @Volatile var chunksSent: Int = 0
        private set

    val active: Boolean get() = running

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (running) return true
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            onError("microphone permission is not granted")
            return false
        }
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) {
            onError("microphone does not support 24 kHz mono PCM16")
            return false
        }
        val bufSize = maxOf(minBuf * 2, CHUNK_BYTES * 4)
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufSize,
            )
        } catch (e: Throwable) {
            onError("cannot open microphone: ${e.message}")
            return false
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            onError("microphone is not initialized")
            return false
        }
        record = rec
        chunksSent = 0
        running = true
        try {
            rec.startRecording()
        } catch (e: Throwable) {
            running = false
            record = null
            rec.release()
            onError("cannot start microphone: ${e.message}")
            return false
        }
        worker = thread(name = "freefall-mic", isDaemon = true) {
            val buf = ByteArray(CHUNK_BYTES)
            var filled = 0
            while (running) {
                val n = try {
                    rec.read(buf, filled, buf.size - filled)
                } catch (_: Throwable) {
                    -1
                }
                if (n <= 0) {
                    if (!running) break
                    continue
                }
                filled += n
                if (filled == buf.size) {
                    chunksSent += 1
                    onChunk(buf.copyOf())
                    filled = 0
                }
            }
            // Send the trailing partial chunk too, so a short hold still reaches the brain.
            val tail = filled and 1.inv()
            if (tail > 0) {
                chunksSent += 1
                onChunk(buf.copyOf(tail))
            }
        }
        return true
    }

    fun stop(): Boolean {
        if (!running && record == null) return false
        running = false
        val rec = record
        record = null
        try {
            if (rec != null && rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) rec.stop()
        } catch (_: Throwable) {
        }
        try { worker?.join(500) } catch (_: Throwable) {}
        worker = null
        try { rec?.release() } catch (_: Throwable) {}
        return true
    }
}
