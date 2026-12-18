package run.freefall.android

import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import rikka.shizuku.Shizuku
import java.util.concurrent.TimeUnit

/**
 * Optional system-level helper. On a rooted phone it runs commands through
 * `su -c`; with Shizuku running and permission granted it runs them as the
 * shell user (uid 2000). Used as a fallback for text input (uiautomator dump
 * to find the field, then `input tap` / `input text`) and gestures, so the app
 * can still type when an app hides its editable nodes from accessibility.
 */
object PrivilegedShell {
    enum class Mode { NONE, ROOT, SHIZUKU }

    @Volatile private var rootCheckedAt = 0L
    @Volatile private var rootOk = false
    @Volatile private var appContext: Context? = null

    /** Call once with an application context; binds the Shizuku user service if authorized. */
    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        if (shizukuGranted()) ShizukuUserService.ensureBound(app)
    }

    fun rootAvailable(refresh: Boolean = false): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (!refresh && now - rootCheckedAt in 0..20_000) return rootOk
        val out = try {
            val p = ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start()
            val done = p.waitFor(2500, TimeUnit.MILLISECONDS)
            if (!done) {
                p.destroy()
                null
            } else {
                val text = p.inputStream.bufferedReader().use { it.readText() }
                if (p.exitValue() == 0) text else null
            }
        } catch (_: Throwable) {
            null
        }
        rootOk = out != null && out.contains("uid=0")
        rootCheckedAt = now
        return rootOk
    }

    fun shizukuAlive(): Boolean = try {
        Shizuku.pingBinder()
    } catch (_: Throwable) {
        false
    }

    fun shizukuGranted(): Boolean = try {
        shizukuAlive() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    fun mode(refresh: Boolean = false): Mode = when {
        rootAvailable(refresh) -> Mode.ROOT
        shizukuGranted() -> Mode.SHIZUKU
        else -> Mode.NONE
    }

    fun statusText(context: Context? = null): String = when (mode(true)) {
        Mode.ROOT -> "Root access (su) available"
        Mode.SHIZUKU -> if (ShizukuUserService.ready) "Shizuku authorized (user service connected)" else "Shizuku authorized (connecting to user service)"
        Mode.NONE -> if (shizukuAlive()) "Shizuku is running. Permission is needed." else "Root and Shizuku unavailable"
    }

    fun exec(cmd: String, timeoutMs: Long = 6000): String? {
        if (mode() != Mode.ROOT) return null
        val (ok, out) = execProcess(arrayOf("su", "-c", cmd), timeoutMs)
        if (!ok) {
            AgentBus.log("Root command failed: ${cmd.take(60)} → ${out.take(140).replace("\n", " ")}")
            return null
        }
        return out
    }

    fun waitForShizukuService(timeoutMs: Long): Boolean {
        val app = appContext ?: return ShizukuUserService.ready
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        ShizukuUserService.ensureBound(app)
        while (!ShizukuUserService.ready && SystemClock.elapsedRealtime() < deadline) {
            try { Thread.sleep(50) } catch (_: InterruptedException) { break }
        }
        return ShizukuUserService.ready
    }

    private fun execProcess(cmd: Array<String>, timeoutMs: Long): Pair<Boolean, String> {
        return try {
            val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
            val sb = StringBuilder()
            val reader = Thread {
                try {
                    p.inputStream.bufferedReader().use { r ->
                        val buf = CharArray(2048)
                        while (true) {
                            val n = r.read(buf)
                            if (n < 0) break
                            sb.append(buf, 0, n)
                        }
                    }
                } catch (_: Throwable) {
                }
            }.apply { isDaemon = true; start() }
            val done = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!done) {
                p.destroy()
                return false to "timeout after ${timeoutMs}ms"
            }
            reader.join(500)
            val text = sb.toString()
            if (p.exitValue() == 0) true to text else false to text
        } catch (t: Throwable) {
            false to (t.message ?: t.javaClass.simpleName)
        }
    }

    private fun shQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    fun tap(x: Int, y: Int, durationMs: Int = 45): Boolean = when (mode()) {
        Mode.ROOT -> exec("input tap $x $y") != null
        Mode.SHIZUKU -> ShizukuUserService.tap(x, y, durationMs)
        Mode.NONE -> false
    }

    fun clickAt(x: Int, y: Int): Boolean = when (mode()) {
        Mode.SHIZUKU -> ShizukuUserService.clickAt(x, y)
        else -> false
    }

    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean = when (mode()) {
        Mode.ROOT -> exec("input swipe $x1 $y1 $x2 $y2 ${durationMs.toInt().coerceAtLeast(1)}") != null
        Mode.SHIZUKU -> ShizukuUserService.swipe(x1, y1, x2, y2, durationMs)
        Mode.NONE -> false
    }

    /** Root: `input text` (printable ASCII only). Shizuku: UiAutomation text injection (UTF-8). */
    fun inputText(text: String): Boolean {
        if (text.isEmpty()) return false
        return when (mode()) {
            Mode.SHIZUKU -> ShizukuUserService.inputText(text)
            Mode.ROOT -> {
                if (text.any { it.code !in 32..126 }) return false
                val encoded = text.replace(" ", "%s")
                exec("input text ${shQuote(encoded)}") != null
            }
            Mode.NONE -> false
        }
    }

    data class UiNode(
        val cls: String,
        val text: String,
        val desc: String,
        val id: String,
        val bounds: IntArray,
        val focused: Boolean,
    )

    private fun attr(node: String, name: String): String {
        val m = Regex("$name=\"([^\"]*)\"").find(node) ?: return ""
        return m.groupValues[1]
            .replace("&quot;", "\"").replace("&lt;", "<").replace("&gt;", ">")
            .replace("&amp;", "&")
    }

    fun dumpUi(): List<UiNode>? {
        val path = "/data/local/tmp/freefall_ui.xml"
        val xml = exec("uiautomator dump $path >/dev/null 2>&1; cat $path", timeoutMs = 8000) ?: return null
        if (!xml.contains("<hierarchy")) return null
        val out = ArrayList<UiNode>()
        for (m in Regex("<node [^>]*>").findAll(xml)) {
            val raw = m.value
            val boundsMatch = Regex("bounds=\"\\[(\\d+),(\\d+)\\]\\[(\\d+),(\\d+)\\]\"").find(raw) ?: continue
            val b = boundsMatch.groupValues.drop(1).map { it.toIntOrNull() ?: 0 }.toIntArray()
            out.add(
                UiNode(
                    cls = attr(raw, "class"),
                    text = attr(raw, "text"),
                    desc = attr(raw, "content-desc"),
                    id = attr(raw, "resource-id"),
                    bounds = b,
                    focused = attr(raw, "focused") == "true",
                ),
            )
        }
        return out
    }

    /**
     * Find an editable field through `uiautomator dump`, tap its center and
     * inject the text with `input text`. Optionally verify with a second dump.
     * Returns true when input text was injected (and verified if possible).
     */
    fun typeTextViaUi(text: String): Boolean {
        if (mode() == Mode.SHIZUKU) return ShizukuUserService.inputText(text)
        if (mode() != Mode.ROOT) return false
        if (text.isEmpty() || text.any { it.code !in 33..126 }) return false
        val nodes = dumpUi()
        if (nodes == null) {
            AgentBus.log("Privileged input: uiautomator dump failed")
            return false
        }
        fun editable(n: UiNode): Boolean {
            val c = n.cls.lowercase()
            val b = n.bounds
            if (!(c.contains("edittext") || c.contains("textinput") || c.contains("autocomplete"))) return false
            return b.size == 4 && b[2] > b[0] && b[3] > b[1]
        }
        val edit = nodes.filter(::editable)
            .maxByOrNull { (it.bounds[2] - it.bounds[0]) * (it.bounds[3] - it.bounds[1]) }
        if (edit != null) {
            val cx = (edit.bounds[0] + edit.bounds[2]) / 2
            val cy = (edit.bounds[1] + edit.bounds[3]) / 2
            tap(cx, cy)
            Thread.sleep(250)
        } else {
            // No standard EditText: only type if dump shows something focused
            // that looks like an editor, never inject blindly into a launcher.
            val focusedEditor = nodes.firstOrNull { n ->
                n.focused && (n.cls.lowercase().contains("edit") || n.id.lowercase().contains("edit") ||
                    n.id.lowercase().contains("input"))
            }
            if (focusedEditor == null) {
                AgentBus.log("Privileged input: uiautomator nodes=${nodes.size}. No EditText or focused editor found.")
                return false
            }
            val cx = (focusedEditor.bounds[0] + focusedEditor.bounds[2]) / 2
            val cy = (focusedEditor.bounds[1] + focusedEditor.bounds[3]) / 2
            tap(cx, cy)
            Thread.sleep(150)
        }
        if (!inputText(text)) return false
        Thread.sleep(120)
        return true
    }
}
