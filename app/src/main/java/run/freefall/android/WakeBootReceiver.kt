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
        if (!PrivilegedShell.shizukuGranted()) {
            AgentBus.log("自动恢复：Shizuku 未授权，无法后台启动（请打开应用）")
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
            AgentBus.log("自动恢复：正在后台启动语音唤醒（$action）")
        } catch (t: Throwable) {
            AgentBus.log("自动恢复失败：${t.message ?: t.javaClass.simpleName}")
        }
    }
}
