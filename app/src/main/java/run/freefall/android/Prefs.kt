package run.freefall.android

import android.content.Context
import android.content.SharedPreferences
import run.freefall.android.core.Mode

class Prefs(context: Context) {
    private val sp: SharedPreferences = context.applicationContext.getSharedPreferences("freefall", Context.MODE_PRIVATE)

    var brainUrl: String
        get() = sp.getString("brain_url", DEFAULT_URL) ?: DEFAULT_URL
        set(v) = sp.edit().putString("brain_url", v.trim()).apply()

    var mode: Mode
        get() = Mode.parse(sp.getString("mode", "dry-run") ?: "dry-run") ?: Mode.DRY_RUN
        set(v) = sp.edit().putString("mode", v.wire).apply()

    var driveConsent: Boolean
        get() = sp.getBoolean("drive_consent", false)
        set(v) = sp.edit().putBoolean("drive_consent", v).apply()

    var speakReplies: Boolean
        get() = sp.getBoolean("speak_replies", true)
        set(v) = sp.edit().putBoolean("speak_replies", v).apply()

    var acceptedDisclosure: Boolean
        get() = sp.getBoolean("accepted_disclosure", false)
        set(v) = sp.edit().putBoolean("accepted_disclosure", v).apply()

    var overlayX: Int
        get() = sp.getInt("overlay_x", -1)
        set(v) = sp.edit().putInt("overlay_x", v).apply()

    var overlayY: Int
        get() = sp.getInt("overlay_y", -1)
        set(v) = sp.edit().putInt("overlay_y", v).apply()

    // Embedded brain (the stock Python server bundled in the APK).
    var embeddedBrain: Boolean
        get() = sp.getBoolean("embedded_brain", true)
        set(v) = sp.edit().putBoolean("embedded_brain", v).apply()

    var provider: String
        get() = sp.getString("provider", DEFAULT_PROVIDER) ?: DEFAULT_PROVIDER
        set(v) = sp.edit().putString("provider", v.trim()).apply()

    var decider: String
        get() = sp.getString("decider", DEFAULT_DECIDER) ?: DEFAULT_DECIDER
        set(v) = sp.edit().putString("decider", v.trim()).apply()

    var stt: String
        get() = sp.getString("stt", DEFAULT_STT) ?: DEFAULT_STT
        set(v) = sp.edit().putString("stt", v.trim()).apply()

    var openrouterKey: String
        get() = sp.getString("openrouter_key", "") ?: ""
        set(v) = sp.edit().putString("openrouter_key", v.trim()).apply()

    var openaiKey: String
        get() = sp.getString("openai_key", "") ?: ""
        set(v) = sp.edit().putString("openai_key", v.trim()).apply()

    var deepseekKey: String
        get() = sp.getString("deepseek_key", "") ?: ""
        set(v) = sp.edit().putString("deepseek_key", v.trim()).apply()

    var extraEnv: String
        get() = sp.getString("extra_env", "") ?: ""
        set(v) = sp.edit().putString("extra_env", v.trim()).apply()

    /** Ask the user before commands the brain flags as high risk (session.create confirmations). */
    var confirmations: Boolean
        get() = sp.getBoolean("confirmations", true)
        set(v) = sp.edit().putBoolean("confirmations", v).apply()

    /** Remember the wake-word toggle so it resumes when the agent is started again. */
    var wakeWord: Boolean
        get() = sp.getBoolean("wake_word", true)
        set(v) = sp.edit().putBoolean("wake_word", v).apply()

    /** Show the draggable status chip on top of other apps (off by default: no desktop button). */
    var showOverlayChip: Boolean
        get() = sp.getBoolean("show_overlay_chip", false)
        set(v) = sp.edit().putBoolean("show_overlay_chip", v).apply()

    /** Apps whose screen is never captured and commands never run while they are in front. */
    var blockedApps: Set<String>
        get() = sp.getStringSet("blocked_apps", emptySet())?.toSet() ?: emptySet()
        set(v) = sp.edit().putStringSet("blocked_apps", v).apply()

    companion object {
        const val DEFAULT_URL = "ws://127.0.0.1:8765/v1/session"
        const val DEFAULT_PROVIDER = "openrouter:anthropic/claude-haiku-5.5"
        const val DEFAULT_DECIDER = "openai:gpt-6-luna"
        const val DEFAULT_STT = "openai:gpt-4o-mini-transcribe"
    }
}
