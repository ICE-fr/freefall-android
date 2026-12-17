package run.freefall.android

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.WindowManager
import java.io.ByteArrayOutputStream
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Continuous, change-gated screen stream through MediaProjection, matching
 * the macOS Capture.swift behaviour: frames go out when the picture changes
 * (or at a 1 s heartbeat), downscaled to a 1280 px long edge, JPEG quality 0.7.
 */
class ScreenCapture(
    private val context: Context,
    private val clock: () -> Double,
    private val listener: Listener,
) {
    interface Listener {
        fun onFrame(jpeg: ByteArray, width: Int, height: Int, captured: Double, scale: Double)
        fun onCaptureStopped(reason: String)
        fun onCaptureError(message: String)
    }

    companion object {
        const val MAX_EDGE = 1280
        const val JPEG_QUALITY = 70
        const val HEARTBEAT_S = 1.0
        const val MIN_GAP_S = 0.10

        fun screenSize(context: Context): Pair<Int, Int> {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            return if (Build.VERSION.SDK_INT >= 30) {
                val b = wm.currentWindowMetrics.bounds
                b.width() to b.height()
            } else {
                val dm = DisplayMetrics()
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getRealMetrics(dm)
                dm.widthPixels to dm.heightPixels
            }
        }
    }

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var lastHash = 0L
    private var lastSent = 0.0
    private var lastProcess = 0L
    @Volatile var running = false
        private set

    var captureW: Int = 0
        private set
    var captureH: Int = 0
        private set
    var screenW: Int = 0
        private set
    var screenH: Int = 0
        private set

    fun start(resultCode: Int, data: Intent, screenW: Int, screenH: Int): Boolean {
        stopInternal(notify = false)
        if (resultCode != Activity.RESULT_OK) {
            listener.onCaptureError("screen capture permission was not granted")
            return false
        }
        val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = try {
            mpm.getMediaProjection(resultCode, data)
        } catch (e: Throwable) {
            listener.onCaptureError("cannot start MediaProjection: ${e.message}")
            return false
        } ?: run {
            listener.onCaptureError("cannot start MediaProjection")
            return false
        }
        this.screenW = screenW
        this.screenH = screenH
        val scale = min(1.0, MAX_EDGE.toDouble() / maxOf(screenW, screenH))
        captureW = ((screenW * scale).roundToInt() and 1.inv()).coerceAtLeast(2)
        captureH = ((screenH * scale).roundToInt() and 1.inv()).coerceAtLeast(2)

        val ht = HandlerThread("freefall-capture").also { it.start() }
        val h = Handler(ht.looper)
        thread = ht
        handler = h
        val imgReader = ImageReader.newInstance(captureW, captureH, PixelFormat.RGBA_8888, 2)
        reader = imgReader
        projection = mp
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                if (running) {
                    running = false
                    listener.onCaptureStopped("screen capture stopped")
                }
            }
        }, h)

        val density = context.resources.displayMetrics.densityDpi
        val scaledDensity = (density * scale).roundToInt().coerceAtLeast(1)
        virtualDisplay = try {
            mp.createVirtualDisplay(
                "freefall-screen",
                captureW,
                captureH,
                scaledDensity,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imgReader.surface,
                null,
                h,
            )
        } catch (e: Throwable) {
            listener.onCaptureError("cannot create virtual display: ${e.message}")
            stopInternal(notify = false)
            return false
        }
        lastHash = 0L
        lastSent = -10.0
        lastProcess = 0L
        running = true
        imgReader.setOnImageAvailableListener({ r -> onImage(r) }, h)
        return true
    }

    fun stop() = stopInternal(notify = true)

    private fun stopInternal(notify: Boolean) {
        val wasRunning = running
        running = false
        try { virtualDisplay?.release() } catch (_: Throwable) {}
        virtualDisplay = null
        try { reader?.setOnImageAvailableListener(null, null) } catch (_: Throwable) {}
        try { reader?.close() } catch (_: Throwable) {}
        reader = null
        try { projection?.stop() } catch (_: Throwable) {}
        projection = null
        try { thread?.quitSafely() } catch (_: Throwable) {}
        thread = null
        handler = null
        if (notify && wasRunning) listener.onCaptureStopped("screen capture stopped")
    }

    private fun onImage(r: ImageReader) {
        if (!running) return
        val image = try { r.acquireLatestImage() } catch (_: Throwable) { null } ?: return
        try {
            val nowMono = SystemClock.uptimeMillis()
            if (nowMono - lastProcess < 80) return
            lastProcess = nowMono
            val captured = clock()
            val bitmap = imageToBitmap(image, captureW, captureH) ?: return
            val hash = pixelHash(bitmap)
            val changed = hash != lastHash
            val due = captured - lastSent >= HEARTBEAT_S
            if (!changed && !due) {
                bitmap.recycle()
                return
            }
            if (changed && captured - lastSent < MIN_GAP_S) {
                bitmap.recycle()
                return
            }
            val out = ByteArrayOutputStream()
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) {
                bitmap.recycle()
                return
            }
            bitmap.recycle()
            lastHash = hash
            lastSent = captured
            val scale = captureW.toDouble() / screenW.coerceAtLeast(1)
            listener.onFrame(out.toByteArray(), captureW, captureH, captured, scale)
        } catch (e: Throwable) {
            listener.onCaptureError("frame conversion failed: ${e.message}")
        } finally {
            try { image.close() } catch (_: Throwable) {}
        }
    }

    private fun imageToBitmap(image: Image, width: Int, height: Int): Bitmap? {
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer ?: return null
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * width
        val paddedWidth = width + rowPadding / pixelStride.coerceAtLeast(1)
        val padded = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
        buffer.rewind()
        padded.copyPixelsFromBuffer(buffer)
        return if (paddedWidth == width) padded else {
            val cropped = Bitmap.createBitmap(padded, 0, 0, width, height)
            padded.recycle()
            cropped
        }
    }

    /** Cheap 24x24 sample hash: enough to notice a changed picture, cheap on CPU. */
    private fun pixelHash(bmp: Bitmap): Long {
        var h = -0x340d631b7bdddcdbL
        val stepX = (bmp.width / 24).coerceAtLeast(1)
        val stepY = (bmp.height / 24).coerceAtLeast(1)
        var y = 0
        while (y < bmp.height) {
            var x = 0
            while (x < bmp.width) {
                val p = bmp.getPixel(x, y)
                h = (h xor (p.toLong() and 0xffffffffL)) * 0x100000001b3L
                x += stepX
            }
            y += stepY
        }
        return h
    }

}
