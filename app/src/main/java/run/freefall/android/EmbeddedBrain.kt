package run.freefall.android

import android.content.Context
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Runs the stock Freefall brain (Python, bundled in the APK as `freefall_android.py`
 * + the `freefall` package) on 127.0.0.1, so the phone needs no computer.
 *
 * The bridge module owns the Python server; this object only starts it,
 * forwards its log lines, waits for the port, and stops it on request.
 */
object EmbeddedBrain {
    data class Options(
        val home: String,
        val host: String,
        val port: Int,
        val provider: String,
        val decider: String,
        val stt: String,
        val env: Map<String, String>,
    )

    private val lock = Any()
    private var monitor: Thread? = null
    private var stopper: Thread? = null
    @Volatile private var stopRequested = false

    /** Must run on the main thread before [start]; Chaquopy initializes once per process. */
    fun ensureStarted(context: Context) {
        synchronized(lock) {
            if (!Python.isStarted()) {
                Python.start(AndroidPlatform(context.applicationContext))
            }
        }
    }

    /**
     * Starts the brain asynchronously. [onLog] receives brain stdout/stderr lines;
     * [onDone] fires once: true when the WebSocket port accepts connections, else
     * false with an error. Neither callback fires after [stop].
     */
    fun start(options: Options, onLog: (String) -> Unit, onDone: (Boolean, String?) -> Unit) {
        // A quick stop→start must not let the old stop call kill the new server.
        val prevStopper = synchronized(lock) { stopper }
        if (prevStopper != null && prevStopper.isAlive) {
            try {
                prevStopper.join(6000)
            } catch (_: InterruptedException) {
            }
        }
        val t: Thread
        synchronized(lock) {
            stopRequested = false
            t = Thread({ run(options, onLog, onDone) }, "freefall-brain-monitor").apply { isDaemon = true }
            monitor = t
            stopper = null
        }
        t.start()
    }

    fun stop() {
        val t: Thread?
        val s: Thread
        synchronized(lock) {
            stopRequested = true
            t = monitor
            s = Thread({
                runCatching {
                    if (Python.isStarted()) {
                        Python.getInstance().getModule("freefall_android").callAttr("stop")
                    }
                }
            }, "freefall-brain-stop").apply { isDaemon = true }
            stopper = s
        }
        if (t != null && t.isAlive) s.start()
    }

    private fun run(options: Options, onLog: (String) -> Unit, onDone: (Boolean, String?) -> Unit) {
        try {
            val bridge = Python.getInstance().getModule("freefall_android")
            val env = JSONObject()
            options.env.forEach { (k, v) -> env.put(k, v) }
            val opts = JSONObject()
                .put("home", options.home)
                .put("host", options.host)
                .put("port", options.port)
                .put("provider", options.provider)
                .put("decider", options.decider)
                .put("stt", options.stt)
                .put("env", env)
            bridge.callAttr("start", opts.toString())
            if (stopRequested) {
                runCatching { bridge.callAttr("stop") }
                return
            }
            val deadline = System.currentTimeMillis() + 60_000
            var listening = false
            while (!stopRequested) {
                val lines = JSONArray(bridge.callAttr("logs").toString())
                for (i in 0 until lines.length()) onLog(lines.optString(i))
                val st = JSONObject(bridge.callAttr("status").toString())
                val phase = st.optString("phase")
                if (phase == "error") {
                    if (!stopRequested) onDone(false, st.optString("error").ifEmpty { "Python startup failed" })
                    return
                }
                if (phase == "stopped") {
                    if (!stopRequested) onDone(false, if (listening) "Brain stopped" else "Brain exited unexpectedly")
                    return
                }
                if (!listening) {
                    if (portOpen(options.port)) {
                        listening = true
                        if (!stopRequested) onDone(true, null)
                    } else if (System.currentTimeMillis() > deadline) {
                        runCatching { bridge.callAttr("stop") }
                        if (!stopRequested) onDone(false, "Startup timed out after 60 seconds")
                        return
                    }
                    Thread.sleep(150)
                } else {
                    Thread.sleep(400)
                }
            }
        } catch (e: Throwable) {
            if (!stopRequested) onDone(false, e.message ?: e.javaClass.simpleName)
        }
    }

    private fun portOpen(port: Int): Boolean = try {
        Socket().use { s ->
            s.connect(InetSocketAddress("127.0.0.1", port), 250)
            true
        }
    } catch (_: Throwable) {
        false
    }
}
