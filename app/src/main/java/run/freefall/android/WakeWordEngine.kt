package run.freefall.android

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/**
 * Offline wake-word listener (Vosk small English model). While the service is
 * running it keeps a 16 kHz AudioRecord open, decodes speech locally, and
 * calls [onWake] when the wake phrase is heard. The model (~40 MB) is
 * downloaded once into app files; no audio leaves the phone for wake detection.
 */
class WakeWordEngine(
    private val context: Context,
    private val phrases: List<String> = listOf("hey freehand", "okay freehand", "hey free hand", "okay free hand"),
    private val onReady: () -> Unit,
    private val onWake: (String) -> Unit,
    private val onError: (String) -> Unit,
) {
    @Volatile private var running = false
    @Volatile private var record: AudioRecord? = null
    private var thread: Thread? = null
    @Volatile private var download: Call? = null
    private val wakePhrases = WakePhrase(phrases)

    val active: Boolean get() = running

    fun start() {
        if (running) return
        running = true
        thread = Thread({ runLoop() }, "freehand-wake").apply { isDaemon = true; start() }
    }

    fun stop() {
        if (!running && thread == null) return
        running = false
        download?.cancel()
        runCatching { record?.stop() }
        try { thread?.join(600) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        thread = null
        record = null
    }

    @SuppressLint("MissingPermission")
    private fun runLoop() {
        var recognizer: Recognizer? = null
        var model: Model? = null
        var rec: AudioRecord? = null
        var heard: String? = null
        try {
            val dir = ensureModel()
            if (!running) return
            LibVosk.setLogLevel(LogLevel.WARNINGS)
            model = Model(dir.absolutePath)
            recognizer = Recognizer(model, SAMPLE_RATE.toFloat())
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuf <= 0) {
                onError("Microphone does not support 16 kHz PCM16")
                return
            }
            rec = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf * 2, 6400),
            )
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                onError("Could not initialize wake microphone")
                return
            }
            record = rec
            rec.startRecording()
            if (!running) return
            onReady()
            val buf = ShortArray(1600) // 100 ms at 16 kHz
            while (running) {
                val n = rec.read(buf, 0, buf.size)
                if (!running) break
                if (n < 0) throw IOException("Wake microphone read failed ($n)")
                if (n == 0) continue
                val final = recognizer.acceptWaveForm(buf, n)
                val result = if (final) JSONObject(recognizer.result).optString("text")
                    else JSONObject(recognizer.partialResult).optString("partial")
                heard = wakePhrases.match(result)
                if (heard != null) break
            }
        } catch (t: Throwable) {
            if (running) onError(t.message ?: t.javaClass.simpleName)
        } finally {
            runCatching { rec?.stop() }
            runCatching { rec?.release() }
            record = null
            runCatching { recognizer?.close() }
            runCatching { model?.close() }
            val deliverWake = running
            running = false
            if (deliverWake) heard?.let(onWake)
        }
    }

    private fun ensureModel(): File = synchronized(modelLock) {
        val target = File(context.filesDir, MODEL_DIR)
        val ready = File(target, ".verified-$MODEL_SHA256")
        if (ready.isFile && File(target, "am/final.mdl").isFile &&
            File(target, "conf/model.conf").isFile) return@synchronized target

        val zip = File(context.cacheDir, "$MODEL_DIR.zip.part")
        val staging = File(context.filesDir, "$MODEL_DIR.staging")
        try {
            check(running) { "Wake model setup canceled" }
            AgentBus.log("Wake word: downloading offline English model (~40 MB)…")
            val digest = MessageDigest.getInstance("SHA-256")
            val call = http.newCall(Request.Builder().url(MODEL_URL).build())
            download = call
            if (!running) call.cancel()
            call.execute().use { response ->
                if (!response.isSuccessful) throw IOException("Wake model download failed (HTTP ${response.code})")
                val body = response.body ?: throw IOException("Wake model download returned no content")
                body.byteStream().use { input ->
                    FileOutputStream(zip).use { out ->
                        val buf = ByteArray(64 * 1024)
                        var total = 0L
                        while (running) {
                            val n = input.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > MAX_ARCHIVE_BYTES) throw IOException("Wake model download exceeded the size limit")
                            digest.update(buf, 0, n)
                            out.write(buf, 0, n)
                        }
                    }
                }
            }
            check(running) { "Wake model setup canceled" }
            val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
            check(sha256 == MODEL_SHA256) { "Wake model download checksum did not match" }
            download = null
            AgentBus.log("Wake word: extracting offline model…")
            staging.deleteRecursively()
            check(staging.mkdir()) { "Could not create the wake model staging directory" }
            val root = staging.canonicalPath + File.separator
            ZipInputStream(zip.inputStream().buffered()).use { zin ->
                while (running) {
                    val entry = zin.nextEntry ?: break
                    val name = entry.name.removePrefix("$MODEL_DIR/")
                    if (name == entry.name || name.isEmpty()) continue
                    val out = File(staging, name)
                    check(out.canonicalPath.startsWith(root)) { "Invalid wake model archive entry" }
                    if (entry.isDirectory) out.mkdirs()
                    else {
                        out.parentFile?.mkdirs()
                        FileOutputStream(out).use { zin.copyTo(it) }
                    }
                }
            }
            check(running) { "Wake model setup canceled" }
            check(File(staging, "am/final.mdl").isFile && File(staging, "conf/model.conf").isFile) {
                "Extracted wake model is incomplete"
            }
            File(staging, ready.name).createNewFile()
            check(target.deleteRecursively() && staging.renameTo(target)) { "Could not install the wake model" }
            AgentBus.log("Wake word: offline model ready")
            target
        } finally {
            download = null
            zip.delete()
            staging.deleteRecursively()
        }
    }

    companion object {
        private const val MAX_ARCHIVE_BYTES = 50L * 1024 * 1024
        private const val MODEL_SHA256 = "30f26242c4eb449f948e42cb302dd7a686cb29a3423a8367f99ff41780942498"
        private val modelLock = Any()
        private val http = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build()

        const val SAMPLE_RATE = 16000
        const val MODEL_DIR = "vosk-model-small-en-us-0.15"
        const val MODEL_URL = "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip"
    }
}
