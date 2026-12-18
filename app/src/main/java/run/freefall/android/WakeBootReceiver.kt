package run.freefall.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/** Restores wake-word standby after boot/unlock/app update when Shizuku can capture the screen. */
class WakeBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != Intent.ACTION_USER_PRESENT &&
            action != "android.intent.action.QUICKBOOT_POWERON"
        ) return
        val prefs = Prefs(context)
        if (!prefs.wakeWord) return
        PrivilegedShell.init(context.applicationContext)
        val a11yEnabled = try {
            val cn = android.content.ComponentName(context, FreefallAccessibilityService::class.java)
            val setting = android.provider.Settings.Secure.getString(
                context.contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ).orEmpty()
            setting.split(':').any { it.equals(cn.flattenToString(), true) || it.equals(cn.flattenToShortString(), true) }
        } catch (_: Throwable) {
            false
        }
        if (!a11yEnabled && !PrivilegedShell.shizukuGranted()) {
            AgentBus.log("Auto-resume: Accessibility and Shizuku unavailable. Open the app to start.")
            return
        }
        if (FreefallService.instance != null) return
        val i = Intent(context, FreefallService::class.java)
            .setAction(FreefallService.ACTION_START)
            .putExtra(FreefallService.EXTRA_URL, prefs.brainUrl)
            .putExtra(FreefallService.EXTRA_MODE, prefs.mode.wire)
            .putExtra(FreefallService.EXTRA_CONSENT, prefs.driveConsent)
            .putExtra(FreefallService.EXTRA_SPEAK, prefs.speakReplies)
        try {
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i) else context.startService(i)
            AgentBus.log("Auto-resume: Starting wake-word detection in background（$action）")
        } catch (t: Throwable) {
            AgentBus.log("Auto-resume failed: ${t.message ?: t.javaClass.simpleName}")
        }
    }
}
