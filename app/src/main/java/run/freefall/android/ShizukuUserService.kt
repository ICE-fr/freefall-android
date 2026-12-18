package run.freefall.android

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.os.IBinder
import rikka.shizuku.Shizuku

/**
 * Binds the Shizuku user service once permission is granted. The user service
 * runs with shell uid (2000) and exposes only DeviceControlService's fixed
 * input primitives (tap/swipe/key/text).
 */
object ShizukuUserService {
    @Volatile private var service: IDeviceControl? = null
    @Volatile private var binding = false
    @Volatile private var boundContext: Context? = null
    private var connection: ServiceConnection? = null
    private var args: Shizuku.UserServiceArgs? = null

    val ready: Boolean get() = service != null

    fun ensureBound(context: Context) {
        val app = context.applicationContext
        if (boundContext == null) boundContext = app
        if (!PrivilegedShell.shizukuGranted()) return
        synchronized(this) {
            if (service != null || binding) return
            binding = true
            val a = args ?: Shizuku.UserServiceArgs(
                ComponentName(app.packageName, DeviceControlService::class.java.name),
            ).daemon(false).processNameSuffix("device_control").tag("freehand-device-control").version(1).also { args = it }
            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                    if (binder == null) return
                    service = IDeviceControl.Stub.asInterface(binder)
                    binding = false
                    AgentBus.log("Shizuku UserService connected")
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    service = null
                    binding = false
                    AgentBus.log("Shizuku UserService disconnected")
                }
            }
            connection = conn
            try {
                Shizuku.bindUserService(a, conn)
            } catch (t: Throwable) {
                binding = false
                AgentBus.log("Shizuku UserService binding failed: ${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    fun unbind() {
        synchronized(this) {
            val conn = connection ?: return
            connection = null
            service = null
            binding = false
            runCatching { Shizuku.unbindUserService(args ?: return, conn, true) }
        }
    }

    private fun svc(): IDeviceControl? {
        service?.let { return it }
        boundContext?.let { ensureBound(it) }
        return service
    }

    fun tap(x: Int, y: Int, durationMs: Int = 45): Boolean {
        val s = svc() ?: return false
        return try { s.tap(x, y, durationMs) } catch (t: Throwable) {
            AgentBus.log("Shizuku tap failed:${t.message ?: t.javaClass.simpleName}"); false
        }
    }

    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean {
        val s = svc() ?: return false
        return try { s.swipe(x1, y1, x2, y2, durationMs.toInt()) } catch (t: Throwable) {
            AgentBus.log("Shizuku swipe failed:${t.message ?: t.javaClass.simpleName}"); false
        }
    }

    fun key(keyCode: Int): Boolean {
        val s = svc() ?: return false
        return try { s.key(keyCode) } catch (_: Throwable) { false }
    }

    fun inputText(text: String, clear: Boolean = false): Boolean {
        val s = svc() ?: return false
        return try { s.inputText(text, clear) } catch (t: Throwable) {
            AgentBus.log("Shizuku inputText failed:${t.message ?: t.javaClass.simpleName}"); false
        }
    }

    fun hasFocusedText(): Boolean {
        val s = svc() ?: return false
        return try { s.hasFocusedText() } catch (_: Throwable) { false }
    }

    fun clickAt(x: Int, y: Int): Boolean {
        val s = svc() ?: return false
        return try { s.clickAt(x, y) } catch (_: Throwable) { false }
    }

    fun clickText(text: String): Boolean {
        val s = svc() ?: return false
        return try { s.clickText(text) } catch (_: Throwable) { false }
    }

    fun screenshot(): Bitmap? {
        val s = svc() ?: return null
        return try { s.screenshot() } catch (_: Throwable) { null }
    }
}
