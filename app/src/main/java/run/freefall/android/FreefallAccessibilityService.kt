package run.freefall.android

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Path
import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.Settings
import android.telephony.SmsManager
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONObject
import run.freefall.android.core.AxElementInfo
import run.freefall.android.core.KillSwitch
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android's counterpart to the macOS Accessibility permission: reads the
 * foreground app's accessibility tree (never password fields or what is under
 * them), acts through node actions and accessibility gestures, and turns a
 * double press of Volume Down into Freefall's "Esc twice" stop-everything.
 */
class FreefallAccessibilityService : AccessibilityService() {

    interface Listener {
        fun onForegroundChanged(app: String, pkg: String, focusRole: String?, focusTitle: String?)
        fun onStopGesture()
        fun onAccessibilityReadyChanged(ready: Boolean)
        fun onGestureState(active: Boolean) {}
    }

    companion object {
        @Volatile var instance: FreefallAccessibilityService? = null
            private set
        @Volatile var listener: Listener? = null

        fun isReady(): Boolean = instance != null
    }

    private val main = Handler(Looper.getMainLooper())
    private val stopSwitch = KillSwitch()
    private var lastPkg: String? = null
    private var lastLabel: String? = null
    private var lastPublishAt = 0L
    private var lastFocusKey: String? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        lastPkg = null
        listener?.onAccessibilityReadyChanged(true)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        listener?.onAccessibilityReadyChanged(false)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        listener?.onAccessibilityReadyChanged(false)
        super.onDestroy()
    }

    override fun onInterrupt() {}

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && event.action == KeyEvent.ACTION_DOWN) {
            val l = listener
            if (l != null && stopSwitch.onEscape(SystemClock.uptimeMillis() / 1000.0)) {
                l.onStopGesture()
                return true
            }
        }
        return super.onKeyEvent(event)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val e = event ?: return
        when (e.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_FOCUSED,
            -> publishForeground(e.packageName?.toString())
        }
    }

    private fun publishForeground(eventPkg: String? = null) {
        val pkg = (eventPkg ?: lastPkg)?.takeIf { it != packageName } ?: return
        val label = labelForPackage(pkg) ?: lastLabel ?: return
        val changedPkg = pkg != lastPkg || label != lastLabel
        if (changedPkg) {
            lastPkg = pkg
            lastLabel = label
        }
        val focus = focusedSummary()
        val key = "$pkg|${focus?.first}|${focus?.second}"
        val now = SystemClock.uptimeMillis()
        if (!changedPkg && key == lastFocusKey && now - lastPublishAt < 400) return
        lastFocusKey = key
        lastPublishAt = now
        listener?.onForegroundChanged(label, pkg, focus?.first, focus?.second)
    }

    private fun focusedSummary(): Pair<String, String>? {
        val root = try { rootInActiveWindow } catch (_: Throwable) { null } ?: return null
        val f = try { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) } catch (_: Throwable) { null } ?: return null
        if (f.isPassword) return null
        val role = roleOf(f)
        val title = (f.contentDescription ?: f.text)?.toString()?.take(80) ?: ""
        return role to title
    }

    fun currentLabel(): String? = lastLabel
    fun currentPackageName(): String? = lastPkg

    fun labelForPackage(pkg: String): String? = try {
        val pm = packageManager
        val ai = pm.getApplicationInfo(pkg, 0)
        pm.getApplicationLabel(ai).toString()
    } catch (_: Throwable) {
        pkg.substringAfterLast('.').replaceFirstChar { it.uppercase() }
    }

    private fun roleOf(node: AccessibilityNodeInfo): String {
        val cls = node.className?.toString() ?: return "unknown"
        val simple = cls.substringAfterLast('.')
        if (simple.contains("EditText", ignoreCase = true) ||
            simple.contains("AutoComplete", ignoreCase = true) ||
            simple.contains("TextInput", ignoreCase = true)
        ) return "textfield"
        return when (simple) {
            "Button", "MaterialButton", "ImageButton" -> "button"
            "EditText", "TextInputEditText", "AutoCompleteTextView" -> "textfield"
            "TextView", "AppCompatTextView", "MaterialTextView" -> "text"
            "ImageView", "AppCompatImageView" -> "image"
            "CheckBox", "MaterialCheckBox" -> "checkbox"
            "Switch", "SwitchCompat", "MaterialSwitch" -> "switch"
            "RadioButton", "MaterialRadioButton" -> "radio"
            "ListView", "RecyclerView" -> "list"
            "ScrollView", "NestedScrollView" -> "scrollarea"
            "WebView" -> "webarea"
            "SeekBar", "Slider" -> "slider"
            else -> simple.replaceFirstChar { it.lowercase() }
        }
    }

    private fun isEditableNode(node: AccessibilityNodeInfo): Boolean =
        node.isEditable || roleOf(node) == "textfield"

    /** Roots of the active window and every interactive window (IME, popups, dialogs). */
    private fun windowRoots(): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        try { rootInActiveWindow } catch (_: Throwable) { null }?.let { out.add(it) }
        val wins = try { windows } catch (_: Throwable) { emptyList() }
        for (w in wins) {
            val r = try { w.root } catch (_: Throwable) { null } ?: continue
            if (out.none { it === r || it == r }) out.add(r)
        }
        return out
    }

    private fun findFocusedEditable(roots: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? {
        for (root in roots) {
            val f = try { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) } catch (_: Throwable) { null } ?: continue
            if (isEditableNode(f)) return f
        }
        return null
    }

    /**
     * Type text into the focused editable field through ACTION_SET_TEXT.
     * Secure (password) fields are never read: text replaces instead of appending.
     * Searches every interactive window, because some apps (WeChat) put the chat
     * input in a window that is not rootInActiveWindow while the IME is up.
     */
    fun typeText(text: String): Boolean {
        // A tap and the `type` line can arrive back to back while the app is
        // still opening its input field / keyboard, so retry briefly.
        val deadline = SystemClock.uptimeMillis() + 400
        var roots: List<AccessibilityNodeInfo> = emptyList()
        var focused: AccessibilityNodeInfo? = null
        var node: AccessibilityNodeInfo? = null
        while (true) {
            roots = windowRoots()
            focused = findFocusedEditable(roots)
            // Android has no keyboard broadcast: when nothing is focused (e.g. a
            // launcher search bar), use the first visible editable field on screen.
            node = focused
            if (node == null) {
                for (root in roots) {
                    node = findEditable(root)
                    if (node != null) break
                }
            }
            if (node != null || SystemClock.uptimeMillis() >= deadline) break
            try {
                Thread.sleep(50)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        if (roots.isEmpty()) {
            AgentBus.log("输入失败：没有可访问的窗口")
            return false
        }
        if (node == null) {
            AgentBus.log("输入失败：未找到可编辑输入框（窗口数=${roots.size}）")
            return false
        }
        if (node !== focused) {
            try {
                node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            } catch (_: Throwable) {
            }
        }
        val existing = if (node.isPassword) "" else node.text?.toString().orEmpty()
        val target = existing + text
        if (setNodeText(node, target)) return true
        // Some custom EditTexts reject ACTION_SET_TEXT until clicked/focused;
        // then try a paste through the editor action.
        try { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) } catch (_: Throwable) {}
        try { node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) } catch (_: Throwable) {}
        if (setNodeText(node, target)) return true
        val pasted = try {
            val cm = getSystemService(ClipboardManager::class.java)
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("freehand", target))
                node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            } else false
        } catch (_: Throwable) {
            false
        }
        if (pasted) return true
        AgentBus.log(
            "输入失败：输入框拒绝写入（class=${node.className}，editable=${node.isEditable}，" +
                "focused=${node === focused}）",
        )
        return false
    }

    /** First visible, non-password editable field in the window (breadth-first, capped). */
    private fun findEditable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 1200) {
            val node = queue.removeFirst()
            visited++
            if (node.isPassword) continue
            if (isEditableNode(node)) {
                val visible = try { node.isVisibleToUser } catch (_: Throwable) { false }
                if (visible) return node
            }
            for (i in 0 until node.childCount) {
                val child = try { node.getChild(i) } catch (_: Throwable) { null } ?: continue
                queue.add(child)
            }
        }
        return null
    }

    /** Press the IME action (Return / Done / Send) of the focused editable field. */
    fun imeEnter(): Boolean {
        if (Build.VERSION.SDK_INT < 30) return false
        val node = findFocusedEditable(windowRoots()) ?: return false
        return try {
            node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        } catch (_: Throwable) {
            false
        }
    }

    fun deleteLastChar(): Boolean {
        val node = findFocusedEditable(windowRoots()) ?: return false
        if (!isEditableNode(node)) return false
        if (node.isPassword) return false
        val existing = node.text?.toString().orEmpty()
        if (existing.isEmpty()) return true
        return setNodeText(node, existing.dropLast(1))
    }

    private fun setNodeText(node: AccessibilityNodeInfo, value: String): Boolean {
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        return try {
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } catch (_: Throwable) {
            false
        }
    }

    fun globalAction(name: String): Boolean {
        val action = when (name) {
            "back", "escape", "esc" -> GLOBAL_ACTION_BACK
            // The planner runs with platform=linux, where Super/Win opens the
            // app launcher; Android's launcher is the Home screen.
            "home", "win", "super", "meta", "cmd", "command", "windows" -> GLOBAL_ACTION_HOME
            "recents", "app_switcher", "overview" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quicksettings", "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            "lockscreen", "lock_screen" -> GLOBAL_ACTION_LOCK_SCREEN
            "screenshot" -> GLOBAL_ACTION_TAKE_SCREENSHOT
            else -> return false
        }
        return runOnMainAndWait { try { performGlobalAction(action) } catch (_: Throwable) { false } } ?: false
    }

    /** Tap, double tap, long press, drag and scroll through accessibility gestures. */
    fun gestureTap(x: Float, y: Float, count: Int = 1, durationMs: Long = 45): Boolean {
        for (i in 0 until count.coerceIn(1, 3)) {
            val path = Path().apply { moveTo(x, y) }
            if (!gesture(path, durationMs.coerceAtLeast(1))) return false
            if (i + 1 < count) Thread.sleep(90)
        }
        return true
    }

    fun gestureSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        return gesture(path, durationMs.coerceAtLeast(40))
    }

    private fun gesture(path: Path, durationMs: Long): Boolean {
        val latch = CountDownLatch(1)
        val ok = AtomicBoolean(false)
        main.post {
            listener?.onGestureState(true)
            // Let WindowManager apply FLAG_NOT_TOUCHABLE before the tap is injected,
            // otherwise the overlay chip can still swallow this gesture.
            main.postDelayed({
                try {
                    val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
                    val gd = GestureDescription.Builder().addStroke(stroke).build()
                    val accepted = dispatchGesture(gd, object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            ok.set(true)
                            listener?.onGestureState(false)
                            latch.countDown()
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            listener?.onGestureState(false)
                            latch.countDown()
                        }
                    }, null)
                    if (!accepted) {
                        listener?.onGestureState(false)
                        latch.countDown()
                    }
                } catch (_: Throwable) {
                    listener?.onGestureState(false)
                    latch.countDown()
                }
            }, 50)
        }
        val done = latch.await(durationMs + 2600, TimeUnit.MILLISECONDS)
        if (!done) main.post { listener?.onGestureState(false) }
        return done && ok.get()
    }

    private fun <T> runOnMainAndWait(timeoutMs: Long = 2000, block: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val latch = CountDownLatch(1)
        var result: T? = null
        main.post {
            try { result = block() } catch (_: Throwable) {} finally { latch.countDown() }
        }
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return result
    }

    class AxFail(val code: String, message: String) : Exception(message)
    class BadOpen(message: String) : Exception(message)

    private fun rootNode(): AccessibilityNodeInfo? =
        try { runOnMainAndWait { rootInActiveWindow } } catch (_: Throwable) { null }

    /** Smallest visible, non-password node whose screen bounds contain (x, y). */
    private fun nodeAt(root: AccessibilityNodeInfo, x: Float, y: Float): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var bestArea = Long.MAX_VALUE
        var visited = 0
        fun walk(node: AccessibilityNodeInfo) {
            if (visited > 2500) return
            visited++
            if (node.isPassword) return
            val r = Rect()
            try { node.getBoundsInScreen(r) } catch (_: Throwable) { return }
            if (x < r.left || x >= r.right || y < r.top || y >= r.bottom) return
            val visible = try { node.isVisibleToUser } catch (_: Throwable) { true }
            val area = r.width().toLong() * r.height().toLong()
            if (visible && area in 1 until bestArea) {
                bestArea = area
                best = node
            }
            for (i in 0 until node.childCount) {
                val child = try { node.getChild(i) } catch (_: Throwable) { null } ?: continue
                walk(child)
            }
        }
        walk(root)
        return best
    }

    /** Background mode click: press the clickable node at the point, never a pointer. */
    fun activateAt(x: Float, y: Float, count: Int) {
        val root = rootNode() ?: throw AxFail("off_target_element", "no active window")
        var node: AccessibilityNodeInfo? = nodeAt(root, x, y) ?: throw AxFail("off_target_element", "no element at the point")
        repeat(count.coerceIn(1, 3)) {
            var cur = node
            var clicked = false
            while (cur != null && !clicked) {
                if (cur.isEditable) throw AxFail("background_focus", "focusing a text field would steal the foreground; use Drive mode")
                if (cur.isClickable || cur.isCheckable) {
                    if (!cur.isEnabled) throw AxFail("element_disabled", "element is disabled")
                    clicked = try { cur.performAction(AccessibilityNodeInfo.ACTION_CLICK) } catch (_: Throwable) { false }
                }
                cur = try { cur.parent } catch (_: Throwable) { null }
            }
            if (!clicked) throw AxFail("off_target_element", "nothing clickable at the point")
            node = nodeAt(root, x, y) ?: node
        }
    }

    /** Background mode scroll: the scrollable node at the point scrolls a page. */
    fun scrollAt(x: Float, y: Float, forward: Boolean) {
        val root = rootNode() ?: throw AxFail("off_target_element", "no active window")
        var node: AccessibilityNodeInfo? = nodeAt(root, x, y) ?: throw AxFail("off_target_element", "no element at the point")
        val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        while (node != null) {
            if (node.isScrollable || roleOf(node) in setOf("list", "scrollarea", "webarea")) {
                val ok = try { node.performAction(action) } catch (_: Throwable) { false }
                if (ok) return
            }
            node = try { node.parent } catch (_: Throwable) { null }
        }
        throw AxFail("off_target_element", "nothing scrollable at the point")
    }

    /**
     * Open an app by its launcher label or package, or a URL / bare domain in
     * the default handler. Mirrors the `open "..."` line of the desktop clients.
     * Returns the opened app's display name for `observed.opened_app`.
     */
    @Throws(BadOpen::class)
    fun openTarget(target: String): String {
        val t = target.trim()
        val lower = t.lowercase()
        val pm = packageManager
        if (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("mailto:") || lower.startsWith("tel:")) {
            val view = Intent(Intent.ACTION_VIEW, Uri.parse(t))
            val label = try {
                pm.resolveActivity(view, 0)?.loadLabel(pm)?.toString()
            } catch (_: Throwable) { null } ?: t
            launchOrThrow(view, target)
            return label
        }
        if (Regex("^[A-Za-z0-9-]+(\\.[A-Za-z0-9-]+)+(/\\S*)?$").matches(t) && !t.contains(' ')) {
            val host = t.substringBefore('/').substringBefore(':')
            if (host.substringAfterLast('.').length in 2..24) {
                val view = Intent(Intent.ACTION_VIEW, Uri.parse("https://$t"))
                val label = try {
                    pm.resolveActivity(view, 0)?.loadLabel(pm)?.toString()
                } catch (_: Throwable) { null } ?: t
                launchOrThrow(view, target)
                return label
            }
        }
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = try { pm.queryIntentActivities(launcher, 0) } catch (_: Throwable) { emptyList() }
        fun launchMatch(ri: android.content.pm.ResolveInfo): String {
            val launch = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).apply {
                component = ComponentName(ri.activityInfo.packageName, ri.activityInfo.name)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            }
            val label = ri.loadLabel(pm)?.toString() ?: target
            launchOrThrow(launch, target)
            return label
        }
        val matches = resolved.filter { ri ->
            val label = ri.loadLabel(pm)?.toString().orEmpty()
            label.equals(t, ignoreCase = true) ||
                ri.activityInfo.packageName.equals(t, ignoreCase = true) ||
                ri.activityInfo.name.equals(t, ignoreCase = true)
        }
        if (matches.isNotEmpty()) {
            val packages = matches.map { it.activityInfo.packageName }.distinct()
            if (packages.size > 1) {
                throw BadOpen("\"$target\" matches more than one app; use the package name")
            }
            return launchMatch(matches.first())
        }
        // Localized system apps ("设置", "时钟"): an English/Chinese alias first
        // finds a launcher app by package keyword, then falls back to the
        // standard intent (e.g. Settings even when only "设置" exists).
        val aliasKeywords: List<String>? = when (lower) {
            "settings", "设置", "設定", "系统设置", "系統設定" -> listOf("settings")
            "camera", "相机", "相機" -> listOf("camera")
            "phone", "dialer", "电话", "電話", "拨号" -> listOf("dialer", "phone")
            "clock", "alarm", "时钟", "時鐘", "闹钟", "鬧鐘" -> listOf("clock", "alarm")
            "sms", "mms", "messages", "messaging", "短信", "信息", "消息", "訊息" ->
                listOf("mms", "messaging", "sms", "message")
            "wechat", "weixin", "微信" -> listOf("tencent.mm")
            "contacts", "联系人", "聯絡人", "通讯录", "通訊錄" -> listOf("contacts", "dialer")
            else -> null
        }
        if (aliasKeywords != null) {
            val byPkg = resolved.filter { ri ->
                val p = ri.activityInfo.packageName.lowercase()
                aliasKeywords.any { p.contains(it) }
            }
            val pkgs = byPkg.map { it.activityInfo.packageName }.distinct()
            if (pkgs.size == 1) return launchMatch(byPkg.first())
            val aliasIntent: Intent? = when (lower) {
                "settings", "设置", "設定", "系统设置", "系統設定" -> Intent("android.settings.SETTINGS")
                "camera", "相机", "相機" -> Intent(android.provider.MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
                "phone", "dialer", "电话", "電話", "拨号" -> Intent(Intent.ACTION_DIAL)
                "clock", "alarm", "时钟", "時鐘", "闹钟", "鬧鐘" -> Intent(android.provider.AlarmClock.ACTION_SHOW_ALARMS)
                "sms", "mms", "messages", "messaging", "短信", "信息", "消息", "訊息" ->
                    Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MESSAGING)
                "contacts", "联系人", "聯絡人", "通讯录", "通訊錄" ->
                    Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_CONTACTS)
                else -> null
            }
            if (aliasIntent != null) {
                val label = try {
                    pm.resolveActivity(aliasIntent, 0)?.loadLabel(pm)?.toString()
                } catch (_: Throwable) {
                    null
                } ?: t
                launchOrThrow(aliasIntent, target)
                return label
            }
        }
        val direct = pm.getLaunchIntentForPackage(t)
        if (direct != null) {
            val label = try { pm.getApplicationLabel(pm.getApplicationInfo(t, 0)).toString() } catch (_: Throwable) { t }
            launchOrThrow(direct, target)
            return label
        }
        throw BadOpen("no app or domain named \"$target\"")
    }

    /** Android native alarm through AlarmClock.ACTION_SET_ALARM (clock app handles SKIP_UI). */
    @Throws(BadOpen::class)
    fun setAlarm(hour: Int, minute: Int, label: String?, days: String?): JSONObject {
        val intent = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, minute)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        if (!label.isNullOrBlank()) intent.putExtra(AlarmClock.EXTRA_MESSAGE, label.take(120))
        val dayList = alarmDays(days, hour, minute)
        if (dayList.isNotEmpty()) intent.putIntegerArrayListExtra(AlarmClock.EXTRA_DAYS, ArrayList(dayList))
        val hhmm = String.format(Locale.US, "%02d:%02d", hour, minute)
        launchOrThrow(intent, "alarm $hhmm")
        val obs = JSONObject().put("via", "pid-events").put("alarm", hhmm)
        if (!days.isNullOrEmpty()) obs.put("days", days)
        return obs
    }

    private fun alarmDays(days: String?, hour: Int, minute: Int): List<Int> {
        if (days.isNullOrBlank()) return emptyList()
        val byName = mapOf(
            "sun" to Calendar.SUNDAY, "mon" to Calendar.MONDAY, "tue" to Calendar.TUESDAY,
            "wed" to Calendar.WEDNESDAY, "thu" to Calendar.THURSDAY, "fri" to Calendar.FRIDAY,
            "sat" to Calendar.SATURDAY,
        )
        return when (days) {
            "daily" -> listOf(
                Calendar.SUNDAY, Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY,
                Calendar.THURSDAY, Calendar.FRIDAY, Calendar.SATURDAY,
            )
            "weekdays" -> listOf(
                Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY, Calendar.THURSDAY, Calendar.FRIDAY,
            )
            "weekends" -> listOf(Calendar.SATURDAY, Calendar.SUNDAY)
            "tomorrow" -> {
                // "next HH:MM" is already tomorrow when that time passed today (one-shot).
                // Otherwise the clock app only takes weekdays, so pass tomorrow's weekday;
                // shortcut: that weekly-repeats when the requested time is still ahead today.
                val now = Calendar.getInstance()
                val nowMin = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
                if (hour * 60 + minute <= nowMin) {
                    emptyList()
                } else {
                    now.add(Calendar.DAY_OF_YEAR, 1)
                    listOf(now.get(Calendar.DAY_OF_WEEK))
                }
            }
            else -> days.split(',').mapNotNull { byName[it.trim()] }.distinct()
        }
    }

    /** Android native countdown timer through AlarmClock.ACTION_SET_TIMER. */
    @Throws(BadOpen::class)
    fun setTimer(seconds: Int, label: String?): JSONObject {
        val intent = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        if (!label.isNullOrBlank()) intent.putExtra(AlarmClock.EXTRA_MESSAGE, label.take(120))
        launchOrThrow(intent, "timer $seconds")
        return JSONObject().put("via", "pid-events").put("timer_seconds", seconds)
    }

    private var torchCameraId: String? = null

    /** Android native SMS through SmsManager (needs the SEND_SMS runtime permission). */
    @Throws(BadOpen::class)
    fun sendSms(number: String, text: String): JSONObject {
        if (checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            throw BadOpen("SEND_SMS permission is not granted; grant 短信 in the Freehand app's 权限 page")
        }
        try {
            @Suppress("DEPRECATION")
            val sms = if (Build.VERSION.SDK_INT >= 31) getSystemService(SmsManager::class.java) else SmsManager.getDefault()
            val parts = sms.divideMessage(text)
            if (parts.size > 1) sms.sendMultipartTextMessage(number, null, parts, null, null)
            else sms.sendTextMessage(number, null, text, null, null)
        } catch (e: SecurityException) {
            throw BadOpen("SEND_SMS permission is not granted: ${e.message}")
        } catch (e: Exception) {
            throw BadOpen("SMS failed: ${e.message}")
        }
        return JSONObject().put("via", "pid-events").put("sms_to", number).put("chars", text.length)
    }

    /** Open the dialer with the number filled in (ACTION_DIAL needs no permission). */
    @Throws(BadOpen::class)
    fun dial(number: String): JSONObject {
        launchOrThrow(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", number, null)), "call $number")
        return JSONObject().put("via", "pid-events").put("dialer", number)
    }

    @Throws(BadOpen::class)
    fun openUrl(url: String): JSONObject {
        launchOrThrow(Intent(Intent.ACTION_VIEW, Uri.parse(url)), url)
        return JSONObject().put("via", "pid-events").put("opened_url", url)
    }

    @Throws(BadOpen::class)
    fun navigate(place: String): JSONObject {
        launchOrThrow(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(place))), "navigate $place")
        return JSONObject().put("via", "pid-events").put("navigating_to", place)
    }

    @Throws(BadOpen::class)
    fun shareText(text: String): JSONObject {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        val chooser = Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        launchOrThrow(chooser, "share")
        return JSONObject().put("via", "pid-events").put("shared", true)
    }

    /** Media volume: 0-100, up, down or mute (STREAM_MUSIC). */
    @Throws(BadOpen::class)
    fun setVolume(value: String): JSONObject {
        val am = getSystemService(AudioManager::class.java)
        val stream = AudioManager.STREAM_MUSIC
        val max = am.getStreamMaxVolume(stream).coerceAtLeast(1)
        val cur = am.getStreamVolume(stream)
        val step = (max / 10).coerceAtLeast(1)
        val target = when (value) {
            "up" -> (cur + step).coerceAtMost(max)
            "down" -> (cur - step).coerceAtLeast(0)
            "mute" -> 0
            else -> ((value.toIntOrNull() ?: throw BadOpen("bad volume \"$value\"")) * max / 100).coerceIn(0, max)
        }
        try {
            am.setStreamVolume(stream, target, 0)
        } catch (e: SecurityException) {
            throw BadOpen("system refused the volume change: ${e.message}")
        }
        return JSONObject().put("via", "pid-events").put("volume", target * 100 / max)
    }

    /** Screen brightness: 0-100, up or down (needs the WRITE_SETTINGS special access). */
    @Throws(BadOpen::class)
    fun setBrightness(value: String): JSONObject {
        if (!Settings.System.canWrite(this)) {
            throw BadOpen("WRITE_SETTINGS is not granted; enable 修改系统设置 for Freefall in the 权限 page")
        }
        val cur = Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
        val target = when (value) {
            "up" -> (cur + 26).coerceAtMost(255)
            "down" -> (cur - 26).coerceAtLeast(1)
            else -> ((value.toIntOrNull() ?: throw BadOpen("bad brightness \"$value\"")) * 255 / 100).coerceIn(0, 255)
        }
        try {
            // Write the value before switching to manual: Honor/Huawei ROMs react to the
            // mode change by restoring their saved slider value, dropping a value written first.
            if (!Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, target)) {
                throw BadOpen("writing system settings was refused")
            }
            Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
        } catch (e: SecurityException) {
            throw BadOpen("WRITE_SETTINGS was refused: ${e.message}")
        }
        // Read back what the system actually holds; some ROMs (Honor/Huawei) re-enable
        // auto brightness right after an app write, so the requested value may not stick.
        val after = Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, target)
        val auto = Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, 0) ==
            Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
        return JSONObject().put("via", "pid-events").put("brightness", after * 100 / 255)
            .put("requested", target * 100 / 255).put("auto", auto)
    }

    @Throws(BadOpen::class)
    fun setFlashlight(on: Boolean): JSONObject {
        val cm = getSystemService(CameraManager::class.java)
        val id = torchCameraId ?: try {
            cm.cameraIdList.firstOrNull { cam ->
                cm.getCameraCharacteristics(cam).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: throw BadOpen("this device has no flashlight")
        } catch (e: BadOpen) {
            throw e
        } catch (e: Exception) {
            throw BadOpen("cannot query cameras: ${e.message}")
        }.also { torchCameraId = it }
        try {
            cm.setTorchMode(id, on)
        } catch (e: Exception) {
            throw BadOpen("torch toggle failed: ${e.message}")
        }
        return JSONObject().put("via", "pid-events").put("flashlight", if (on) "on" else "off")
    }

    private fun launchOrThrow(intent: Intent, target: String) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        var error: Throwable? = null
        var ok = false
        val run = {
            try {
                startActivity(intent)
                ok = true
            } catch (t: Throwable) {
                error = t
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            run()
        } else {
            val latch = CountDownLatch(1)
            main.post { run(); latch.countDown() }
            latch.await(2000, TimeUnit.MILLISECONDS)
        }
        if (!ok) throw BadOpen("could not open \"$target\"${error?.message?.let { ": $it" } ?: ""}")
    }

    /**
     * Read the foreground app's accessibility tree for an `ax.query` /
     * Live `find`. Password fields and everything under them are never listed.
     */
    fun collectElements(screenW: Int, screenH: Int, frameW: Int, frameH: Int, max: Int = 150): List<AxElementInfo> {
        val root = rootNode() ?: return emptyList()
        val out = ArrayList<AxElementInfo>()
        val sx = frameW.toDouble() / screenW.coerceAtLeast(1)
        val sy = frameH.toDouble() / screenH.coerceAtLeast(1)
        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (out.size >= max || depth > 40) return
            if (node.isPassword) return
            val visible = try { node.isVisibleToUser } catch (_: Throwable) { false }
            if (visible) {
                val r = Rect()
                node.getBoundsInScreen(r)
                if (r.width() > 0 && r.height() > 0) {
                    val role = roleOf(node)
                    val text = node.text?.toString()?.take(160)
                    val desc = node.contentDescription?.toString()?.take(160)
                    val editable = isEditableNode(node)
                    out.add(
                        AxElementInfo(
                            n = out.size + 1,
                            role = role,
                            title = text ?: desc,
                            label = if (desc != null && desc != text) desc else null,
                            placeholder = if (Build.VERSION.SDK_INT >= 26) node.hintText?.toString()?.take(120) else null,
                            id = node.viewIdResourceName,
                            value = if (editable && !node.isPassword) text else null,
                            enabled = node.isEnabled,
                            x = (r.left * sx).toInt(),
                            y = (r.top * sy).toInt(),
                            w = (r.width() * sx).toInt(),
                            h = (r.height() * sy).toInt(),
                        ),
                    )
                }
            }
            for (i in 0 until node.childCount) {
                if (out.size >= max) return
                val child = try { node.getChild(i) } catch (_: Throwable) { null } ?: continue
                walk(child, depth + 1)
            }
        }
        walk(root, 0)
        return out
    }
}
