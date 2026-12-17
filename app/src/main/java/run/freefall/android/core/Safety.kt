package run.freefall.android.core

/**
 * Client-side mode gate, same rule as clients/core/src/safety.rs `check_mode`:
 * - dry-run: plan, post nothing (the executor handles it before this check)
 * - guide: never acts, whatever the brain sends
 * - background: acts through the Accessibility service (Android's
 *   pointer-free automation: node actions, text insertion, global actions
 *   and accessibility gestures); refused when the service is off
 * - drive: needs the user's explicit "Allow Drive mode" consent
 */
object Safety {
    fun checkMode(sessionMode: Mode, cmdMode: Mode?, driveConsent: Boolean, accessibilityReady: Boolean): String? {
        if (cmdMode != null && cmdMode != sessionMode) {
            return "bad_command: mode ${cmdMode.wire} in a ${sessionMode.wire} session"
        }
        return when (sessionMode) {
            Mode.DRY_RUN -> null
            Mode.GUIDE -> "bad_command: guide mode never acts"
            Mode.BACKGROUND -> if (!accessibilityReady) "no_target_app" else null
            Mode.DRIVE -> when {
                !driveConsent -> "bad_command: drive needs consent"
                !accessibilityReady -> "no_target_app"
                else -> null
            }
        }
    }
}

/** Esc twice within one second stops everything (clients/core/src/safety.rs KillSwitch). */
class KillSwitch(private val windowS: Double = 1.0) {
    private var lastEscape: Double? = null
    var reason: String? = null
        private set

    fun onEscape(t: Double): Boolean {
        val last = lastEscape
        if (last != null && t - last >= 0.0 && t - last <= windowS) {
            trigger("stop pressed twice")
            lastEscape = null
            return true
        }
        lastEscape = t
        return false
    }

    fun trigger(why: String) {
        if (reason == null) reason = why
    }

    fun reset() {
        reason = null
        lastEscape = null
    }
}
