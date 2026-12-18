package run.freefall.android

import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.app.UiAutomation
import android.os.Build
import android.os.Bundle
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.graphics.Bitmap
import android.graphics.Rect
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.lang.reflect.InvocationTargetException
import kotlin.system.exitProcess

/**
 * Shizuku user service running as the shell user (UID 2000). It mirrors the
 * input primitives from colonelpanic8/freefall's ShizukuControlUserService:
 * UiAutomation gives shell-level touch/key injection, window tree access and
 * ACTION_SET_TEXT even when the app's own accessibility service cannot see the
 * field. Only fixed primitives are exposed, never arbitrary shell commands.
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
class DeviceControlService : IDeviceControl.Stub() {
    private var thread: HandlerThread? = null
    private var automation: UiAutomation? = null
    private val lock = Any()

    override fun destroy() {
        synchronized(lock) {
            runCatching { UiAutomation::class.java.getMethod("disconnect").invoke(automation) }
            automation = null
            thread?.quitSafely()
            thread = null
        }
        exitProcess(0)
    }

    private fun <T> withAutomation(fallback: T, block: (UiAutomation) -> T): T = synchronized(lock) {
        return try {
            val a = ensureAutomation()
            block(a)
        } catch (t: Throwable) {
            runCatching { android.util.Log.i("Freefall", "Shizuku input injection failed: ${t.message ?: t.javaClass.simpleName}") }
            fallback
        }
    }

    private fun ensureAutomation(): UiAutomation {
        automation?.let { return it }
        val ht = HandlerThread("freehand-device-control").also { it.start() }
        try {
            val connectionType = Class.forName("android.app.IUiAutomationConnection")
            val connection = Class.forName("android.app.UiAutomationConnection").getConstructor().newInstance()
            val a = UiAutomation::class.java
                .getConstructor(Looper::class.java, connectionType)
                .newInstance(ht.looper, connection)
            try {
                UiAutomation::class.java.getMethod("connect", Int::class.javaPrimitiveType)
                    .invoke(a, FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
            a.serviceInfo = a.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
            thread = ht
            automation = a
            runCatching { android.util.Log.i("Freefall", "Shizuku UserService UiAutomation connected") }
            return a
        } catch (t: Throwable) {
            ht.quitSafely()
            throw t
        }
    }

    override fun tap(x: Int, y: Int, durationMs: Int): Boolean = withAutomation(false) { a ->
        gesture(a, x, y, x, y, durationMs.toLong().coerceIn(1, 2000))
    }

    override fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): Boolean = withAutomation(false) { a ->
        gesture(a, x1, y1, x2, y2, durationMs.toLong().coerceIn(1, 2000))
    }

    override fun key(keyCode: Int): Boolean = withAutomation(false) { a ->
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0).apply { source = InputDevice.SOURCE_KEYBOARD }
        val up = KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, keyCode, 0).apply { source = InputDevice.SOURCE_KEYBOARD }
        a.injectInputEvent(down, true) && a.injectInputEvent(up, true)
    }

    override fun hasFocusedText(): Boolean = withAutomation(false) { a -> findFocusedEditable(a) != null }

    override fun screenshot(): Bitmap? = synchronized(lock) {
        return try {
            ensureAutomation().takeScreenshot()
        } catch (t: Throwable) {
            runCatching { android.util.Log.i("Freefall", "Shizuku screenshot failed:${t.message ?: t.javaClass.simpleName}") }
            null
        }
    }

    override fun clickAt(x: Int, y: Int): Boolean = withAutomation(false) { a ->
        val roots = appRoots(a)
        for (root in roots) {
            val node = nodeAt(root, x.toFloat(), y.toFloat()) ?: continue
            if (clickNode(node)) return@withAutomation true
        }
        false
    }

    override fun clickText(text: String): Boolean = withAutomation(false) { a ->
        val wanted = text.trim()
        if (wanted.isEmpty()) return@withAutomation false
        for (root in appRoots(a)) {
            val node = findText(root, wanted)
            if (node != null && clickNode(node)) return@withAutomation true
        }
        false
    }

    /** Window roots of real apps, skipping the IME and this app's overlay windows. */
    private fun appRoots(a: UiAutomation): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        val seen = HashSet<Int>()
        fun add(root: AccessibilityNodeInfo?, windowType: Int) {
            if (root == null) return
            if (windowType == AccessibilityWindowInfo.TYPE_INPUT_METHOD) return
            if (root.packageName?.toString() == "run.freefall.android") return
            if (seen.add(System.identityHashCode(root))) out.add(root)
        }
        add(runCatching { a.rootInActiveWindow }.getOrNull(), AccessibilityWindowInfo.TYPE_APPLICATION)
        try {
            for (w in a.windows) {
                if (w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
                add(runCatching { w.root }.getOrNull(), w.type)
            }
        } catch (_: Throwable) {
        }
        return out
    }

    private fun nodeAt(root: AccessibilityNodeInfo, x: Float, y: Float): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var bestArea = Long.MAX_VALUE
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 1500) {
            val node = queue.removeFirst()
            visited++
            if (runCatching { node.isPassword }.getOrDefault(false)) continue
            val r = Rect()
            try { node.getBoundsInScreen(r) } catch (_: Throwable) { continue }
            if (x >= r.left && x < r.right && y >= r.top && y < r.bottom) {
                val visible = runCatching { node.isVisibleToUser }.getOrDefault(true)
                val area = r.width().toLong() * r.height().toLong()
                if (visible && area in 1 until bestArea) {
                    bestArea = area
                    best = node
                }
            }
            for (i in 0 until node.childCount) {
                val child = try { node.getChild(i) } catch (_: Throwable) { null } ?: continue
                queue.add(child)
            }
        }
        return best
    }

    private fun findText(root: AccessibilityNodeInfo, wanted: String): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 1500) {
            val node = queue.removeFirst()
            visited++
            val text = runCatching { node.text?.toString()?.trim() }.getOrNull().orEmpty()
            val desc = runCatching { node.contentDescription?.toString()?.trim() }.getOrNull().orEmpty()
            if (text == wanted || desc == wanted) {
                val visible = runCatching { node.isVisibleToUser }.getOrDefault(true)
                if (visible) return node
            }
            for (i in 0 until node.childCount) {
                val child = try { node.getChild(i) } catch (_: Throwable) { null } ?: continue
                queue.add(child)
            }
        }
        return null
    }

    private fun clickNode(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        while (cur != null) {
            val editable = isEditable(cur)
            val clickable = runCatching { cur.isClickable || cur.isCheckable }.getOrDefault(false)
            if (editable) {
                runCatching { cur.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
                runCatching { cur.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
                return true
            }
            if (clickable) {
                val enabled = runCatching { cur.isEnabled }.getOrDefault(true)
                if (enabled) {
                    val ok = runCatching { cur.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
                    if (ok) return true
                }
            }
            cur = try { cur.parent } catch (_: Throwable) { null }
        }
        return false
    }

    override fun inputText(text: String, clear: Boolean): Boolean = withAutomation(false) { a ->
        val field = findFocusedEditable(a)
        if (field != null) {
            val existing = if (field.isPassword) "" else field.text?.toString().orEmpty()
            val target = if (clear) text else existing + text
            if (setText(field, target)) return@withAutomation true
            // Some custom fields only accept pasted text.
            if (tryPaste(a, field, target)) return@withAutomation true
        }
        // Hidden/custom field: inject keyboard events only while an IME window
        // is up (that means some editable field has focus).
        val imeUp = try {
            a.windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        } catch (_: Throwable) {
            false
        }
        if (!imeUp && field == null) return@withAutomation false
        if (clear && field == null) return@withAutomation false
        injectKeys(a, text)
    }

    private fun findFocusedEditable(a: UiAutomation): AccessibilityNodeInfo? {
        val roots = ArrayList<AccessibilityNodeInfo>()
        try { a.rootInActiveWindow } catch (_: Throwable) { null }?.let { roots.add(it) }
        try {
            for (w in a.windows) {
                val r = try { w.root } catch (_: Throwable) { null } ?: continue
                if (roots.none { it === r || it == r }) roots.add(r)
            }
        } catch (_: Throwable) {
        }
        for (root in roots) {
            val f = try { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) } catch (_: Throwable) { null } ?: continue
            if (isEditable(f)) return f
        }
        // Some apps do not report FOCUS_INPUT to the shell automation; take a
        // visible editable node if there is one.
        for (root in roots) {
            val node = findEditable(root)
            if (node != null) return node
        }
        return null
    }

    private fun isEditable(node: AccessibilityNodeInfo): Boolean {
        val cls = node.className?.toString()?.lowercase().orEmpty()
        return node.isEditable || cls.contains("edittext") || cls.contains("textinput") || cls.contains("autocomplete")
    }

    private fun findEditable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 1200) {
            val node = queue.removeFirst()
            visited++
            val password = runCatching { node.isPassword }.getOrDefault(false)
            if (password) continue
            if (isEditable(node)) {
                val visible = runCatching { node.isVisibleToUser }.getOrDefault(true)
                if (visible) return node
            }
            for (i in 0 until node.childCount) {
                val child = try { node.getChild(i) } catch (_: Throwable) { null } ?: continue
                queue.add(child)
            }
        }
        return null
    }

    private fun setText(node: AccessibilityNodeInfo, text: String): Boolean {
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        return try { node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) } catch (_: Throwable) { false }
    }

    private fun tryPaste(a: UiAutomation, node: AccessibilityNodeInfo, text: String): Boolean {
        return try {
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        } catch (_: Throwable) {
            false
        }
    }

    private fun injectKeys(a: UiAutomation, text: String): Boolean {
        val events = try {
            KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(text.toCharArray())
        } catch (_: Throwable) {
            null
        } ?: return false
        if (events.isEmpty()) return false
        for (e in events) {
            val sourced = KeyEvent.changeFlags(e, e.flags).apply { source = InputDevice.SOURCE_KEYBOARD }
            if (!a.injectInputEvent(sourced, true)) return false
        }
        return true
    }

    private fun gesture(a: UiAutomation, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean {
        val downTime = SystemClock.uptimeMillis()
        fun ev(action: Int, x: Float, y: Float, eventTime: Long): MotionEvent =
            MotionEvent.obtain(downTime, eventTime, action, x, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
        var e = ev(MotionEvent.ACTION_DOWN, x1.toFloat(), y1.toFloat(), downTime)
        try {
            if (!a.injectInputEvent(e, true)) return false
        } finally { e.recycle() }
        val steps = (durationMs / 16).coerceAtLeast(1).toInt()
        var x = x1.toFloat()
        var y = y1.toFloat()
        try {
            for (step in 1..steps) {
                val due = downTime + durationMs * step / steps
                SystemClock.sleep((due - SystemClock.uptimeMillis()).coerceAtLeast(0))
                x = x1 + (x2 - x1) * step.toFloat() / steps
                y = y1 + (y2 - y1) * step.toFloat() / steps
                if (step < steps && (x1 != x2 || y1 != y2)) {
                    e = ev(MotionEvent.ACTION_MOVE, x, y, SystemClock.uptimeMillis())
                    try {
                        if (!a.injectInputEvent(e, true)) return false
                    } finally { e.recycle() }
                }
            }
            e = ev(MotionEvent.ACTION_UP, x, y, SystemClock.uptimeMillis())
            try {
                if (!a.injectInputEvent(e, true)) return false
            } finally { e.recycle() }
            return true
        } catch (_: Throwable) {
            e = ev(MotionEvent.ACTION_CANCEL, x, y, SystemClock.uptimeMillis())
            try { a.injectInputEvent(e, true) } catch (_: Throwable) {} finally { e.recycle() }
            return false
        }
    }

    private companion object {
        const val FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES = 0x1
    }
}
