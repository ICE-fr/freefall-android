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
        // Also to logcat so `adb logcat -s Freefall` debug is possible.
        android.util.Log.i("Freefall", line)
        synchronized(logs) {
            logs.addLast(msg)
            while (logs.size > 300) logs.removeFirst()
        }
        main.post { listeners.forEach { it.onLog(msg) } }
    }
}
