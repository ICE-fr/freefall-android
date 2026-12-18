package run.freefall.android

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import run.freefall.android.core.Draw
import run.freefall.android.core.DrawSpec
import run.freefall.android.core.Mapping
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * The Android counterpart of the macOS companion overlay: a draggable status
 * chip with push-to-talk, the `say` bubble, the confirmation pill with a
 * countdown (Cancel / Now, timeout = deny) and the drawing layer that renders
 * the brain's draw lines (`box`, `circle`, `arrow`, `label`, `card`, `pen`,
 * `answer`, ...) in the coordinates of the frame they were planned on.
 *
 * Every window is TYPE_APPLICATION_OVERLAY and needs SYSTEM_ALERT_WINDOW.
 */
class OverlayController(
    private val context: Context,
    private val prefs: Prefs,
    private val cb: Callbacks,
) {
    interface Callbacks {
        fun onMicDown()
        fun onMicUp()
        fun onOpenApp()
        fun onStopAll()
        fun onConfirmReply(confirmId: String, approved: Boolean)
    }

    companion object {
        val ACCENT: Int = Color.parseColor("#5B8CFF")
        val BG: Int = Color.parseColor("#EE151924")
        val BG_SOLID: Int = Color.parseColor("#F41B2030")
        val TEXT: Int = Color.parseColor("#EDEFF5")
        val MUTED: Int = Color.parseColor("#9AA3B2")
        const val CONFIRM_COLOR = "#FF9F0A"
    }

    private val main = Handler(Looper.getMainLooper())
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val density = context.resources.displayMetrics.density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop

    private var attached = false
    private var chip: LinearLayout? = null
    private var chipLp: WindowManager.LayoutParams? = null
    private var chipDot: View? = null
    private var chipText: TextView? = null
    private var chipMic: TextView? = null
    private var chipLabel: String = "Idle"
    private var chipDetail: String? = null
    private var chipPassThrough = false
    private var bubble: TextView? = null
    private var bubbleHide: Runnable? = null
    private var confirm: LinearLayout? = null
    private var confirmId: String? = null
    private var confirmSummary: TextView? = null
    private var confirmCount: TextView? = null
    private var confirmDeadline = 0L
    private var confirmTotalMs = 0L
    private var drawView: DrawOverlayView? = null

    private fun dp(v: Float): Float = v * density
    private fun sp(v: Float): Float = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, context.resources.displayMetrics)

    private fun rounded(color: Int, radiusDp: Float, strokeColor: Int? = null, strokeDp: Float = 1f): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp)
            if (strokeColor != null) setStroke(dp(strokeDp).toInt().coerceAtLeast(1), strokeColor)
        }

    private fun overlayLp(w: Int, h: Int, flags: Int, gravity: Int = Gravity.TOP or Gravity.START): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            w, h, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, flags, PixelFormat.TRANSLUCENT,
        ).apply { this.gravity = gravity }

    private val baseFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS

    /** Adds the overlay windows. Returns false when SYSTEM_ALERT_WINDOW is not granted. */
    fun attach(): Boolean {
        if (attached) return true
        if (!android.provider.Settings.canDrawOverlays(context)) return false
        return try {
            addDrawLayer()
            if (prefs.showOverlayChip) addChip()
            addBubble()
            attached = true
            true
        } catch (e: Throwable) {
            AgentBus.log("Could not create the overlay: ${e.message}")
            detach()
            false
        }
    }

    fun detach() {
        resolveConfirm(false)
        removeBubble()
        confirm?.let { runCatching { wm.removeView(it) } }
        confirm = null
        chip?.let { runCatching { wm.removeView(it) } }
        chip = null
        chipPassThrough = false
        drawView?.let { runCatching { wm.removeView(it) } }
        drawView = null
        attached = false
    }

    /** Shows or hides the desktop status chip live (no restart needed). */
    fun setChipVisible(visible: Boolean) {
        onMain {
            if (visible) {
                if (attached && chip == null) runCatching { addChip() }
            } else {
                chip?.let { runCatching { wm.removeView(it) } }
                chip = null
                chipLp = null
                chipDot = null
                chipText = null
                chipMic = null
                chipPassThrough = false
            }
        }
    }

    /** While true, taps pass through the status chip to the app underneath. */
    fun setChipPassThrough(passThrough: Boolean) {
        onMain {
            val c = chip ?: return@onMain
            val lp = chipLp ?: return@onMain
            if (chipPassThrough == passThrough) return@onMain
            chipPassThrough = passThrough
            val flag = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            lp.flags = if (passThrough) lp.flags or flag else lp.flags and flag.inv()
            runCatching { wm.updateViewLayout(c, lp) }
        }
    }

    val isAttached: Boolean get() = attached

    // ------------------------------------------------------------ chip

    private fun addDrawLayer() {
        val view = DrawOverlayView(context)
        val lp = overlayLp(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        )
        // Android 12+ blocks touches that pass through another app's overlay when the
        // window is more than 80% opaque; keeping this pass-through layer at 0.8
        // stops the drawing layer from swallowing gestures meant for the app below.
        lp.alpha = 0.8f
        wm.addView(view, lp)
        drawView = view
    }

    private fun addChip() {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(BG, 22f, Color.parseColor("#555B8CFF"), 1f)
            setPadding(dp(12f).toInt(), dp(6f).toInt(), dp(6f).toInt(), dp(6f).toInt())
        }
        val dot = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(MUTED)
            }
        }
        val labelTv = TextView(context).apply {
            setTextColor(TEXT)
            textSize = 13f
            maxWidth = dp(170f).toInt()
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(8f).toInt(), 0, dp(8f).toInt(), 0)
        }
        val labelWrap = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(dot, LinearLayout.LayoutParams(dp(9f).toInt(), dp(9f).toInt()))
            addView(labelTv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        val mic = TextView(context).apply {
            text = "Hold to talk"
            setTextColor(Color.WHITE)
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            background = rounded(ACCENT, 15f)
            setPadding(dp(10f).toInt(), dp(6f).toInt(), dp(10f).toInt(), dp(6f).toInt())
        }
        val stop = TextView(context).apply {
            text = "■"
            setTextColor(Color.parseColor("#FF6B6B"))
            textSize = 13f
            background = rounded(Color.parseColor("#22FFFFFF"), 15f)
            setPadding(dp(9f).toInt(), dp(6f).toInt(), dp(9f).toInt(), dp(6f).toInt())
        }
        root.addView(labelWrap)
        root.addView(mic, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(4f).toInt()
        })
        root.addView(stop, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(4f).toInt()
        })

        val lp = overlayLp(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            baseFlags,
        ).apply {
            val sx = prefs.overlayX
            val sy = prefs.overlayY
            x = if (sx >= 0) sx else dp(12f).toInt()
            y = if (sy >= 0) sy else dp(72f).toInt()
        }

        // Drag the chip by its label; a tap without movement opens the app.
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        labelWrap.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = e.rawX
                    downRawY = e.rawY
                    startX = lp.x
                    startY = lp.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downRawX
                    val dy = e.rawY - downRawY
                    if (Math.abs(dx) > slop || Math.abs(dy) > slop) moved = true
                    if (moved) {
                        lp.x = startX + dx.toInt()
                        lp.y = startY + dy.toInt()
                        runCatching { wm.updateViewLayout(root, lp) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (moved) {
                        prefs.overlayX = lp.x
                        prefs.overlayY = lp.y
                        positionBubble()
                    } else if (e.actionMasked == MotionEvent.ACTION_UP) {
                        v.performClick()
                        cb.onOpenApp()
                    }
                    true
                }
                else -> false
            }
        }
        mic.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    mic.alpha = 0.65f
                    cb.onMicDown()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mic.alpha = 1f
                    if (e.actionMasked == MotionEvent.ACTION_UP) v.performClick()
                    cb.onMicUp()
                    true
                }
                else -> false
            }
        }
        stop.setOnClickListener { cb.onStopAll() }

        wm.addView(root, lp)
        chip = root
        chipLp = lp
        chipDot = dot
        chipText = labelTv
        chipMic = mic
        renderChip()
    }

    fun setLabel(label: String, detail: String?) {
        chipLabel = label
        chipDetail = detail
        onMain { renderChip() }
    }

    private fun renderChip() {
        val dot = chipDot ?: return
        val color = when (chipLabel) {
            "Listening" -> Color.parseColor("#30D158")
            "Thinking", "Working", "Speaking" -> ACCENT
            "Paused", "Waiting for you" -> Color.parseColor("#FF9F0A")
            else -> MUTED
        }
        (dot.background as? GradientDrawable)?.setColor(color)
        val d = chipDetail?.takeIf { it.isNotBlank() }
        chipText?.text = if (d != null) "$chipLabel · ${d.take(60)}" else chipLabel
    }

    fun setMicActive(active: Boolean) {
        onMain { chipMic?.alpha = if (active) 0.65f else 1f }
    }

    // ------------------------------------------------------------ say bubble

    private fun addBubble() {
        val tv = TextView(context).apply {
            setTextColor(TEXT)
            textSize = 15f
            maxWidth = dp(300f).toInt()
            background = rounded(BG, 16f, Color.parseColor("#335B8CFF"), 1f)
            setPadding(dp(14f).toInt(), dp(10f).toInt(), dp(14f).toInt(), dp(10f).toInt())
            visibility = View.GONE
        }
        val lp = overlayLp(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            baseFlags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
        )
        lp.alpha = 0.8f
        wm.addView(tv, lp)
        bubble = tv
        positionBubble()
    }

    private fun positionBubble() {
        val tv = bubble ?: return
        val lp = tv.layoutParams as? WindowManager.LayoutParams ?: return
        val sx = prefs.overlayX
        val sy = prefs.overlayY
        lp.x = if (sx >= 0) sx else dp(12f).toInt()
        lp.y = (if (sy >= 0) sy else dp(72f).toInt()) + dp(54f).toInt()
        runCatching { wm.updateViewLayout(tv, lp) }
    }

    fun say(text: String) {
        if (text.isBlank()) return
        onMain {
            val tv = bubble ?: return@onMain
            bubbleHide?.let { main.removeCallbacks(it) }
            tv.text = text.take(600)
            tv.visibility = View.VISIBLE
            positionBubble()
            val hide = Runnable { tv.visibility = View.GONE }
            bubbleHide = hide
            main.postDelayed(hide, max(2600L, min(12000L, 1400L + text.length * 70L)))
        }
    }

    private fun removeBubble() {
        bubbleHide?.let { main.removeCallbacks(it) }
        bubble?.let { runCatching { wm.removeView(it) } }
        bubble = null
    }

    // ------------------------------------------------------------ confirm pill

    fun showConfirm(confirmId: String, summary: String, countdownS: Double) {
        onMain {
            resolveConfirm(false)
            if (!attached) return@onMain
            val box = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(BG_SOLID, 18f, Color.parseColor("#CCFF9F0A"), 1.5f)
                setPadding(dp(18f).toInt(), dp(14f).toInt(), dp(18f).toInt(), dp(14f).toInt())
            }
            val title = TextView(context).apply {
                text = "Confirmation required"
                setTextColor(Color.parseColor(CONFIRM_COLOR))
                textSize = 12f
                setTypeface(typeface, Typeface.BOLD)
            }
            val body = TextView(context).apply {
                text = summary.take(500)
                setTextColor(TEXT)
                textSize = 15f
                setPadding(0, dp(6f).toInt(), 0, dp(6f).toInt())
            }
            val count = TextView(context).apply {
                setTextColor(MUTED)
                textSize = 12f
            }
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
            }
            val cancel = TextView(context).apply {
                text = "Cancel"
                setTextColor(TEXT)
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                background = rounded(Color.parseColor("#22FFFFFF"), 16f, Color.parseColor("#44FFFFFF"), 1f)
                setPadding(dp(18f).toInt(), dp(9f).toInt(), dp(18f).toInt(), dp(9f).toInt())
                setOnClickListener { resolveConfirm(false) }
            }
            val now = TextView(context).apply {
                text = "Run now"
                setTextColor(Color.WHITE)
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                background = rounded(ACCENT, 16f)
                setPadding(dp(18f).toInt(), dp(9f).toInt(), dp(18f).toInt(), dp(9f).toInt())
                setOnClickListener { resolveConfirm(true) }
            }
            row.addView(cancel)
            row.addView(now, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8f).toInt()
            })
            box.addView(title)
            box.addView(body)
            box.addView(count)
            box.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8f).toInt()
            })
            val screenW = context.resources.displayMetrics.widthPixels
            val width = min(screenW - dp(32f).toInt(), dp(420f).toInt()).coerceAtLeast(dp(240f).toInt())
            val lp = overlayLp(
                width,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            ).apply { y = dp(92f).toInt() }
            wm.addView(box, lp)
            confirm = box
            this.confirmId = confirmId
            confirmSummary = body
            confirmCount = count
            confirmTotalMs = (countdownS * 1000.0).toLong().coerceAtLeast(1000L)
            confirmDeadline = SystemClock.uptimeMillis() + confirmTotalMs
            main.post(tickConfirm)
        }
    }

    private val tickConfirm = object : Runnable {
        override fun run() {
            if (confirmId == null) return
            val left = confirmDeadline - SystemClock.uptimeMillis()
            if (left <= 0) {
                resolveConfirm(false)
                return
            }
            val secs = (left + 999) / 1000
            confirmCount?.text = String.format(Locale.US, "Automatically denied in %d seconds", secs)
            main.postDelayed(this, 200)
        }
    }

    private fun resolveConfirm(approved: Boolean) {
        val id = confirmId ?: return
        confirmId = null
        main.removeCallbacks(tickConfirm)
        confirm?.let { runCatching { wm.removeView(it) } }
        confirm = null
        confirmSummary = null
        confirmCount = null
        cb.onConfirmReply(id, approved)
    }

    /** Called when the connection closes: an unanswered confirmation is a denial. */
    fun cancelConfirm() {
        onMain { resolveConfirm(false) }
    }

    // ------------------------------------------------------------ drawings

    /** Adds one drawing; returns false when the on-screen limit is reached. */
    fun addDrawing(spec: DrawSpec, mapping: Mapping): Boolean {
        var ok = false
        onMain {
            val v = drawView
            if (v == null) {
                ok = false
            } else {
                ok = v.add(spec, mapping)
            }
        }
        return ok
    }

    fun eraseDrawing(id: String) = onMain { drawView?.eraseId(id) }
    fun eraseRect(x: Double, y: Double, w: Double, h: Double, mapping: Mapping) = onMain { drawView?.eraseRect(x, y, w, h, mapping) }
    fun clearDrawings() = onMain { drawView?.clear() }

    /** Runs [block] on the main thread and waits when called from a worker. */
    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
            return
        }
        val latch = CountDownLatch(1)
        main.post {
            try {
                block()
            } finally {
                latch.countDown()
            }
        }
        latch.await(1500, TimeUnit.MILLISECONDS)
    }
}

/**
 * Full-screen, non-touchable drawing layer. Coordinates arrive in frame pixels
 * and are mapped to screen pixels through the frame's [Mapping].
 */
class DrawOverlayView(context: Context) : View(context) {
    private data class Shape(
        val id: String?,
        val spec: DrawSpec,
        val mapping: Mapping,
        val argb: Int,
        val widthPx: Float,
        val expireAt: Double?,
    )

    private val shapes = ArrayList<Shape>()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val density = resources.displayMetrics.density
    private val ticker = object : Runnable {
        override fun run() {
            invalidate()
            // Kept drawings do not fade, so the ticker stops once only kept shapes remain.
            if (shapes.any { it.expireAt != null }) postDelayed(this, 100)
        }
    }

    private fun dp(v: Float): Float = v * density
    private fun sp(v: Float): Float = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)

    private fun nowS(): Double = SystemClock.uptimeMillis() / 1000.0

    fun add(spec: DrawSpec, mapping: Mapping): Boolean {
        val now = nowS()
        shapes.removeAll { it.expireAt != null && it.expireAt <= now }
        if (spec.id != null) shapes.removeAll { it.id == spec.id }
        if (shapes.size >= Draw.MAX_DRAWINGS) return false
        val ttlMs = when {
            spec.keep -> null
            spec.verb == "answer" -> 20_000.0
            else -> Draw.DEFAULT_TTL_MS.toDouble()
        }
        val argb = Draw.colorArgb(spec.color, defaultColor(spec.verb))
        val widthPx = spec.width?.let { dp(it.toFloat().coerceIn(1f, 24f)) } ?: when (spec.verb) {
            "pen" -> dp(3.5f)
            "marker" -> dp(15f)
            "highlight" -> 0f
            else -> dp(3f)
        }
        shapes.add(Shape(spec.id, spec, mapping, argb, widthPx, ttlMs?.let { now + it / 1000.0 }))
        removeCallbacks(ticker)
        post(ticker)
        invalidate()
        return true
    }

    private fun defaultColor(verb: String): Int = when (verb) {
        "highlight", "marker" -> 0xFFFFD60A.toInt()
        "pen" -> 0xFFFF453A.toInt()
        "label", "card", "text", "answer" -> 0xFFFFFFFF.toInt()
        else -> 0xFF0A84FF.toInt()
    }

    fun eraseId(id: String) {
        if (shapes.removeAll { it.id == id }) invalidate()
    }

    fun eraseRect(x: Double, y: Double, w: Double, h: Double, m: Mapping) {
        val l = m.x(x)
        val t = m.y(y)
        val r = m.x(x + w)
        val b = m.y(y + h)
        val changed = shapes.removeAll { s ->
            val (ax, ay) = anchor(s)
            ax in l..r && ay in t..b
        }
        if (changed) invalidate()
    }

    private fun anchor(s: Shape): Pair<Double, Double> {
        val a = s.spec
        val m = s.mapping
        val fx = a.x ?: a.x1 ?: 0.0
        val fy = a.y ?: a.y1 ?: 0.0
        return m.x(fx) to m.y(fy)
    }

    fun clear() {
        if (shapes.isNotEmpty()) {
            shapes.clear()
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val now = nowS()
        shapes.removeAll { it.expireAt != null && it.expireAt <= now }
        for (s in shapes) {
            val expire = s.expireAt
            val fade = if (expire == null) 1.0 else min(1.0, max(0.0, (expire - now) / 0.8))
            drawShape(canvas, s, fade.toFloat())
        }
    }

    private fun withAlpha(color: Int, factor: Float): Int {
        val a = (Color.alpha(color) * factor).toInt().coerceIn(0, 255)
        return (a shl 24) or (color and 0x00FFFFFF)
    }

    private fun drawShape(canvas: Canvas, s: Shape, fade: Float) {
        val m = s.mapping
        val a = s.spec
        fun X(v: Double) = m.x(v).toFloat()
        fun Y(v: Double) = m.y(v).toFloat()
        fun SX(v: Double) = m.sx(v).toFloat()
        fun SY(v: Double) = m.sy(v).toFloat()
        val color = withAlpha(s.argb, fade)
        val sw = s.widthPx.coerceAtLeast(dp(1.5f))
        stroke.color = color
        stroke.strokeWidth = sw
        fill.color = color

        when (a.verb) {
            "box", "highlight" -> {
                val l = X(a.x!!); val t = Y(a.y!!)
                val r = X(a.x + a.w!!); val b = Y(a.y + a.h!!)
                val rad = dp(6f)
                if (a.verb == "highlight") {
                    fill.color = withAlpha(s.argb, fade * 0.28f)
                    canvas.drawRoundRect(l, t, r, b, rad, rad, fill)
                    stroke.strokeWidth = dp(1.5f)
                    stroke.color = withAlpha(s.argb, fade * 0.85f)
                    canvas.drawRoundRect(l, t, r, b, rad, rad, stroke)
                } else {
                    canvas.drawRoundRect(l, t, r, b, rad, rad, stroke)
                }
                a.label?.let { drawLabelPill(canvas, it, l, max(0f, t - dp(30f)), s.argb, fade, 13f) }
            }
            "circle" -> {
                val r = (SX(a.r!!) + SY(a.r!!)) / 2f
                val cx = X(a.x!!)
                val cy = Y(a.y!!)
                canvas.drawCircle(cx, cy, r.coerceAtLeast(dp(4f)), stroke)
                a.label?.let { drawLabelPill(canvas, it, cx - dp(20f), max(0f, cy - r - dp(32f)), s.argb, fade, 13f) }
            }
            "ellipse" -> {
                val l = X(a.x!!); val t = Y(a.y!!)
                val r = X(a.x + a.w!!); val b = Y(a.y + a.h!!)
                canvas.drawOval(l, t, r, b, stroke)
                a.label?.let { drawLabelPill(canvas, it, l, max(0f, t - dp(30f)), s.argb, fade, 13f) }
            }
            "line" -> canvas.drawLine(X(a.x1!!), Y(a.y1!!), X(a.x2!!), Y(a.y2!!), stroke)
            "arrow" -> {
                val x1 = X(a.x1!!); val y1 = Y(a.y1!!)
                val x2 = X(a.x2!!); val y2 = Y(a.y2!!)
                val path = Path()
                path.moveTo(x1, y1)
                if (a.straight) {
                    path.lineTo(x2, y2)
                } else {
                    val mx = (x1 + x2) / 2f
                    val my = (y1 + y2) / 2f
                    val nx = -(y2 - y1)
                    val ny = x2 - x1
                    val len = max(1f, kotlin.math.hypot(nx, ny))
                    val bend = min(dp(36f), len * 0.12f)
                    path.quadTo(mx + nx / len * bend, my + ny / len * bend, x2, y2)
                }
                canvas.drawPath(path, stroke)
                val angle = atan2((y2 - y1).toDouble(), (x2 - x1).toDouble())
                val head = dp(15f)
                for (side in listOf(-0.45, 0.45)) {
                    canvas.drawLine(
                        x2, y2,
                        x2 - (head * cos(angle + side)).toFloat(),
                        y2 - (head * sin(angle + side)).toFloat(),
                        stroke,
                    )
                }
                a.label?.let { drawLabelPill(canvas, it, x2 + dp(8f), max(0f, y2 - dp(34f)), s.argb, fade, 13f) }
            }
            "stroke" -> {
                if (a.pts.size >= 2) {
                    val path = Path()
                    path.moveTo(X(a.pts[0].first), Y(a.pts[0].second))
                    for (i in 1 until a.pts.size) path.lineTo(X(a.pts[i].first), Y(a.pts[i].second))
                    canvas.drawPath(path, stroke)
                }
            }
            "pen", "marker" -> {
                var fx = a.x ?: 0.0
                var fy = a.y ?: 0.0
                val path = Path()
                path.moveTo(X(fx), Y(fy))
                for ((dx, dy) in a.moves) {
                    fx += dx
                    fy += dy
                    path.lineTo(X(fx), Y(fy))
                }
                if (a.verb == "marker") {
                    stroke.color = withAlpha(s.argb, fade * 0.55f)
                    stroke.strokeWidth = if (s.widthPx > dp(1.5f)) s.widthPx else dp(15f)
                }
                canvas.drawPath(path, stroke)
            }
            "step" -> {
                val cx = X(a.x!!); val cy = Y(a.y!!)
                val r = dp(15f)
                fill.color = s.argb
                canvas.drawCircle(cx, cy, r, fill)
                stroke.color = withAlpha(0xFFFFFFFF.toInt(), fade)
                stroke.strokeWidth = dp(1.5f)
                canvas.drawCircle(cx, cy, r, stroke)
                text.color = withAlpha(0xFFFFFFFF.toInt(), fade)
                text.textSize = sp(13f)
                text.textAlign = Paint.Align.CENTER
                val fm = text.fontMetrics
                canvas.drawText((a.step ?: 1).toString(), cx, cy - (fm.ascent + fm.descent) / 2f, text)
                text.textAlign = Paint.Align.LEFT
                a.label?.let { drawLabelPill(canvas, it, cx + r + dp(6f), max(0f, cy - dp(18f)), s.argb, fade, 13f) }
            }
            "label" -> {
                drawLabelPill(canvas, a.text.orEmpty(), X(a.x!!), Y(a.y!!), s.argb, fade, 13f, whiteText = false)
            }
            "text" -> {
                val t = a.text.orEmpty()
                if (t.isNotEmpty()) {
                    text.textSize = sp(15f)
                    text.textAlign = Paint.Align.LEFT
                    val lines = wrap(t, text, dp(280f))
                    val fm = text.fontMetrics
                    val lh = fm.descent - fm.ascent + dp(2f)
                    val tx = X(a.x!!)
                    var ty = Y(a.y!!) - fm.ascent
                    for (line in lines) {
                        text.style = Paint.Style.STROKE
                        text.strokeWidth = dp(4f)
                        text.color = withAlpha(0xFF000000.toInt(), fade * 0.75f)
                        canvas.drawText(line, tx, ty, text)
                        text.style = Paint.Style.FILL
                        text.color = withAlpha(s.argb, fade)
                        canvas.drawText(line, tx, ty, text)
                        ty += lh
                    }
                }
            }
            "card", "answer" -> drawCard(canvas, s, fade)
            "erase" -> {}
        }
    }

    private fun drawCard(canvas: Canvas, s: Shape, fade: Float) {
        val a = s.spec
        val m = s.mapping
        val raw = if (a.verb == "answer") plainMarkdown(a.text.orEmpty()) else a.text.orEmpty()
        if (raw.isBlank()) return
        text.textSize = sp(if (a.verb == "answer") 15f else 14f)
        text.typeface = Typeface.create(Typeface.DEFAULT, if (a.verb == "answer") Typeface.NORMAL else Typeface.BOLD)
        val maxW = if (a.verb == "answer") min(width - dp(32f), dp(340f)) else min(width - dp(24f), dp(280f))
        val padH = dp(14f)
        val padV = dp(11f)
        val lines = wrap(raw, text, maxW - padH * 2)
        val fm = text.fontMetrics
        val lh = fm.descent - fm.ascent + dp(3f)
        val contentW = lines.maxOfOrNull { text.measureText(it) } ?: dp(40f)
        val boxW = (contentW + padH * 2).coerceIn(dp(72f), maxW)
        val boxH = lh * lines.size + padV * 2
        val left: Float
        val top: Float
        if (a.verb == "answer" && a.x == null) {
            left = (width - boxW) / 2f
            top = max(dp(72f), height * 0.16f)
        } else {
            left = m.x(a.x ?: 0.0).toFloat().coerceIn(dp(6f), max(dp(6f), width - boxW - dp(6f)))
            top = m.y(a.y ?: 0.0).toFloat().coerceIn(dp(6f), max(dp(6f), height - boxH - dp(6f)))
        }
        val rad = dp(14f)
        fill.color = withAlpha(0xF210131C.toInt(), fade)
        canvas.drawRoundRect(left, top, left + boxW, top + boxH, rad, rad, fill)
        stroke.color = withAlpha(s.argb, fade * 0.9f)
        stroke.strokeWidth = dp(1.5f)
        canvas.drawRoundRect(left, top, left + boxW, top + boxH, rad, rad, stroke)
        text.color = withAlpha(0xFFEDEFF5.toInt(), fade)
        text.textAlign = Paint.Align.LEFT
        var ty = top + padV - fm.ascent
        for (line in lines) {
            canvas.drawText(line, left + padH, ty, text)
            ty += lh
        }
    }

    private fun drawLabelPill(
        canvas: Canvas,
        raw: String,
        leftIn: Float,
        topIn: Float,
        accent: Int,
        fade: Float,
        sizeSp: Float,
        whiteText: Boolean = true,
    ) {
        val t = raw.trim()
        if (t.isEmpty()) return
        text.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        text.textSize = sp(sizeSp)
        text.textAlign = Paint.Align.LEFT
        val lines = t.split('\n').filter { it.isNotEmpty() }.take(4).ifEmpty { listOf(t) }
        val padH = dp(9f)
        val padV = dp(5f)
        val fm = text.fontMetrics
        val lh = fm.descent - fm.ascent + dp(1f)
        val w = (lines.maxOf { text.measureText(it) } + padH * 2).coerceAtMost(width - dp(16f))
        val h = lh * lines.size + padV * 2
        val left = leftIn.coerceIn(dp(4f), max(dp(4f), width - w - dp(4f)))
        val top = topIn.coerceIn(dp(4f), max(dp(4f), height - h - dp(4f)))
        val rad = dp(9f)
        fill.color = withAlpha(0xF010131C.toInt(), fade)
        canvas.drawRoundRect(left, top, left + w, top + h, rad, rad, fill)
        stroke.color = withAlpha(accent, fade * 0.9f)
        stroke.strokeWidth = dp(1.2f)
        canvas.drawRoundRect(left, top, left + w, top + h, rad, rad, stroke)
        text.color = withAlpha(if (whiteText) 0xFFFFFFFF.toInt() else accent, fade)
        var ty = top + padV - fm.ascent
        for (line in lines) {
            canvas.drawText(line, left + padH, ty, text)
            ty += lh
        }
    }

    private fun wrap(source: String, paint: Paint, maxW: Float): List<String> {
        val out = ArrayList<String>()
        for (para in source.split('\n')) {
            if (para.isEmpty()) {
                out.add("")
                continue
            }
            var rest = para
            while (rest.isNotEmpty()) {
                val count = paint.breakText(rest, true, maxW, null).coerceAtLeast(1)
                var cut = count
                if (count < rest.length) {
                    val sp = rest.lastIndexOf(' ', count)
                    if (sp > count / 2) cut = sp
                }
                out.add(rest.substring(0, cut).trimEnd())
                rest = rest.substring(cut).trimStart()
            }
        }
        return out.ifEmpty { listOf("") }
    }

    /** Light markdown -> plain text for the answer card (headings, bullets, bold, code). */
    private fun plainMarkdown(md: String): String {
        val sb = StringBuilder()
        for (raw in md.split('\n')) {
            var line = raw.trimEnd()
            if (line.startsWith("```")) continue
            line = line.replace(Regex("^#{1,6}\\s*"), "")
            line = line.replace(Regex("^[-*+]\\s+"), "• ")
            line = line.replace(Regex("\\*\\*(.+?)\\*\\*"), "$1")
            line = line.replace(Regex("__(.+?)__"), "$1")
            line = line.replace("`", "")
            sb.append(line).append('\n')
        }
        return sb.toString().trim()
    }
}
