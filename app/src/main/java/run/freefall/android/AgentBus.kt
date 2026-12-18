package run.freefall.android

import android.os.Handler
import android.os.Looper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/** Tiny in-process state + log bus between the foreground service and the activity. */
object AgentBus {
    data class State(
        val running: Boolean = false,
        val label: String = "Idle",
        val detail: String? = null,
        val session: String? = null,
        val info: String? = null,
        val error: String? = null,
        val continuous: Boolean = false,
        val wake: Boolean = false,
        val paused: Boolean = false,
    )

    interface Listener {
        fun onState(state: State)
        fun onLog(line: String)
    }

    @Volatile
    var state = State()
        private set

    private val listeners = CopyOnWriteArrayList<Listener>()
    private val main = Handler(Looper.getMainLooper())
    private val logs = ArrayDeque<String>()
    private val clock = SimpleDateFormat("HH:mm:ss", Locale.US)
    private var logFile: java.io.File? = null

    /** Mirrors every log line to files/freefall.log for adb/run-as debugging. */
    fun init(context: android.content.Context) {
        synchronized(this) {
            if (logFile == null) {
                val f = java.io.File(context.applicationContext.filesDir, "freefall.log")
                // Keep one process worth of log, not an endless file.
                if (f.length() > 256 * 1024) runCatching { f.delete() }
                logFile = f
            }
        }
    }

    fun addListener(l: Listener) {
        listeners.add(l)
        l.onState(state)
        val snapshot = synchronized(logs) { logs.toList() }
        snapshot.forEach { l.onLog(it) }
    }

    fun removeListener(l: Listener) {
        listeners.remove(l)
    }

    @Synchronized
    fun update(transform: (State) -> State) {
        val next = transform(state)
        state = next
        main.post { listeners.forEach { it.onState(next) } }
    }

    fun log(line: String) {
        val stamp = synchronized(clock) { clock.format(Date()) }
        val msg = "$stamp  $line"
        // Also to logcat; some ROMs hide app logs from adb, so mirror to a file too.
        android.util.Log.i("Freefall", line)
        synchronized(this) {
            runCatching { logFile?.appendText(msg + "\n") }
        }
        synchronized(logs) {
            logs.addLast(msg)
            while (logs.size > 300) logs.removeFirst()
        }
        main.post { listeners.forEach { it.onLog(msg) } }
    }
}
