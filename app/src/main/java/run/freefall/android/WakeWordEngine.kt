package run.freefall.android

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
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
    private val phrases: List<String> = listOf("hey freehand", "okay freehand", "hey free hand"),
    private val onReady: () -> Unit,
    private val onWake: (String) -> Unit,
    private val onError: (String) -> Unit,
) {
    @Volatile private var running = false
    @Volatile private var record: AudioRecord? = null
    private var thread: Thread? = null
    private val normalized = phrases.map { normalize(it) }.filter { it.isNotEmpty() }

    val active: Boolean get() = running

    fun start() {
        if (running) return
        running = true
        thread = Thread({ runLoop() }, "freehand-wake").apply { isDaemon = true; start() }
    }

    fun stop() {
        if (!running && thread == null) return
        running = false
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
        try {
            val dir = ensureModel()
            if (!running) return
            LibVosk.setLogLevel(LogLevel.WARNINGS)
            model = Model(dir.absolutePath)
            recognizer = Recognizer(model, 16000.0f)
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
                rec.release()
                onError("Could not initialize wake microphone")
                return
            }
            record = rec
            rec.startRecording()
            if (!running) return
            onReady()
            val buf = ShortArray(1600) // 100 ms at 16 kHz
            while (running) {
                val n = try { rec.read(buf, 0, buf.size) } catch (_: Throwable) { -1 }
                if (n <= 0) {
                    if (!running) break
                    continue
                }
                val r = recognizer
                var text: String? = null
                if (r.acceptWaveForm(buf, n)) {
                    text = org.json.JSONObject(r.result).optString("text", "")
                } else {
                    text = JSONObject(r.partialResult).optString("partial", "")
                }
                val hit = matchPhrase(text)
                if (hit != null) {
                    running = false
                    onWake(hit)
                    break
                }
            }
        } catch (t: Throwable) {
            if (running) onError(t.message ?: t.javaClass.simpleName)
        } finally {
            running = false
            runCatching { rec?.stop() }
            runCatching { rec?.release() }
            record = null
            runCatching { recognizer?.close() }
            runCatching { model?.close() }
        }
    }

    private fun matchPhrase(text: String?): String? {
        if (text.isNullOrBlank()) return null
        val norm = normalize(text)
        if (norm.isEmpty()) return null
        for (i in normalized.indices) {
            if (norm.contains(normalized[i])) return phrases.getOrNull(i) ?: phrases.first()
        }
        return null
    }

    private fun normalize(s: String): String {
        val sb = StringBuilder(s.length)
        for (c in s.lowercase(Locale.ROOT)) {
            if (c.isLetterOrDigit()) sb.append(c)
        }
        return sb.toString()
    }

    private fun modelDir(): File = File(context.filesDir, MODEL_DIR)

    private fun ensureModel(): File {
        val dir = modelDir()
        if (File(dir, "am/final.mdl").isFile() && File(dir, "conf/model.conf").isFile()) return dir
        val zip = File(context.cacheDir, "$MODEL_DIR.zip")
        val tmp = File(context.cacheDir, "$MODEL_DIR.zip.part")
        if (tmp.isFile() && tmp.length() > 10_000_000) {
            tmp.renameTo(zip)
        }
        if (!zip.isFile() || zip.length() < 10_000_000) {
            AgentBus.log("Wake word: downloading offline English model (~40 MB)…")
            val client = OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(120, TimeUnit.SECONDS)
                .build()
            val req = Request.Builder().url(MODEL_URL).build()
            val resp = client.newCall(req).execute()
            resp.use { r ->
                if (!r.isSuccessful) throw IllegalStateException("Model download failed HTTP ${r.code}")
                val body = r.body ?: throw IllegalStateException("Model download failed: empty response")
                val total = body.contentLength()
                var done = 0L
                var nextLog = 25
                body.byteStream().use { input ->
                    FileOutputStream(tmp).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            if (!running) throw IllegalStateException("Cancelled")
                            out.write(buf, 0, n)
                            done += n
                            if (total > 0) {
                                val pct = (done * 100 / total).toInt()
                                if (pct >= nextLog) {
                                    AgentBus.log("Wake word: model download $pct%")
                                    nextLog = ((pct / 25) + 1) * 25
                                }
                            }
                        }
                    }
                }
            }
            if (!tmp.renameTo(zip)) {
                tmp.copyTo(zip, overwrite = true)
                tmp.delete()
            }
        }
        AgentBus.log("Wake word: extracting offline model…")
        val root = context.filesDir
        val rootPath = root.canonicalPath
        ZipInputStream(zip.inputStream().buffered()).use { zin ->
            while (true) {
                val entry = zin.nextEntry ?: break
                val out = File(root, entry.name)
                val canon = out.canonicalPath
                if (!canon.startsWith(rootPath + File.separator)) continue
                if (entry.isDirectory) {
                    out.mkdirs()
                } else {
                    out.parentFile?.mkdirs()
                    FileOutputStream(out).use { fos -> zin.copyTo(fos) }
                }
            }
        }
        if (!File(dir, "am/final.mdl").isFile()) throw IllegalStateException("Extracted model is incomplete")
        runCatching { zip.delete() }
        AgentBus.log("Wake word: offline model ready")
        return dir
    }

    companion object {
        const val SAMPLE_RATE = 16000
        const val MODEL_DIR = "vosk-model-small-en-us-0.15"
        const val MODEL_URL = "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip"
    }
}
