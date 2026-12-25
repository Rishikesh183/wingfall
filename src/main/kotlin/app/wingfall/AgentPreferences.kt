package app.wingfall

import android.content.Context
import android.os.Build
import androidx.core.content.edit
import kotlin.reflect.KProperty

/** A switch that is remembered on this phone. */
private class Remembered(private val key: String, private val default: Boolean = false) {
    private fun Context.options() = getSharedPreferences("control_options", Context.MODE_PRIVATE)

    operator fun getValue(context: Context, property: KProperty<*>) = context.options().getBoolean(key, default)
    operator fun setValue(context: Context, property: KProperty<*>, on: Boolean) =
        context.options().edit { putBoolean(key, on) }
}

internal var Context.speakReplies by Remembered("speak_replies", default = true)
internal var Context.speakTypedReplies by Remembered("speak_typed")
internal var Context.followUpVoiceEnabled by Remembered("follow_up_voice")

// --- what a model can do

internal val PlannerConfig.supportsVision: Boolean get() = when {
    // Taking a picture of a single window needs Android 14.
    Build.VERSION.SDK_INT < 34 || phone -> false
    provider == ModelProvider.LAPTOP -> model != "codex"
    else -> provider != ModelProvider.DEEPSEEK
}

internal fun ModelProvider.isRealtime(model: String): Boolean {
    if (this != ModelProvider.OPENAI && this != ModelProvider.CUSTOM) return false
    val routed = model.removePrefix("realtime/")
    return model.startsWith("gpt-realtime") || this == ModelProvider.CUSTOM && routed != model && routed.validModelId()
}

internal val PlannerConfig.isRealtime get() = account == null && provider.isRealtime(model)

/** Realtime models speak a different protocol, so talk needs an ordinary chat model. */
internal val PlannerConfig.supportsTalk get() = isValid && !isRealtime

/** Guessing ahead costs extra requests, so it is only for plans that don't bill each one. */
internal val PlannerConfig.supportsEarlyPlanning get() = isValid &&
    (provider == ModelProvider.LAPTOP || provider == ModelProvider.CHATGPT && account != null)

// --- what the user allowed. Kept with the chosen model and never saved: a new model starts with nothing.

internal enum class ScreenAccess { GOAL, CONTROLS, IMAGES }

private val session get() = ModelSession.current
private val ModelSession.seesScreen get() = access != ScreenAccess.GOAL

internal var Context.agentScreenAccess: Boolean
    get() = session?.seesScreen == true
    set(allowed) {
        val chosen = session ?: return
        chosen.access = if (allowed) ScreenAccess.CONTROLS else ScreenAccess.GOAL
        if (allowed) return
        // Everything below depends on seeing the screen.
        chosen.live = false
        chosen.opensFreely = false
        chosen.earlyPlanning = false
        chosen.cancelRealtime()
    }

internal var Context.agentVision: Boolean
    get() = session?.access == ScreenAccess.IMAGES
    set(allowed) {
        val chosen = session?.takeIf { it.seesScreen } ?: return
        val before = chosen.access
        chosen.access = if (allowed && chosen.config.supportsVision) ScreenAccess.IMAGES else ScreenAccess.CONTROLS
        // An open connection still holds the pictures it was sent.
        if (before == ScreenAccess.IMAGES && !allowed) chosen.cancelRealtime()
    }

/** Ordinary links, cards and rows are opened without asking. Paying, sending and the like never are. */
internal var Context.opensFreely: Boolean
    get() = quickNavigation && session?.let { it.opensFreely && it.seesScreen } == true
    set(allowed) {
        session?.let { it.opensFreely = allowed && it.seesScreen }
    }

/** Opening a chat tells the other person that it was read. */
internal fun chatPackage(pkg: String) = ChatApp.entries.any { it.pkg == pkg } ||
    pkg.contains("messag", true) || pkg.contains("telegram", true) || pkg.contains("signal", true)

internal var Context.agentLive: Boolean
    get() = session?.let { it.live && it.seesScreen && it.config.isRealtime } == true
    set(allowed) {
        val chosen = session ?: return
        if (chosen.live && !allowed) chosen.cancelRealtime()
        chosen.live = allowed && chosen.seesScreen && chosen.config.isRealtime
    }

internal var Context.earlyPlanning: Boolean
    get() = quickNavigation && session?.earlyPlanning == true
    set(allowed) {
        session?.earlyPlanning = allowed && quickNavigation
    }

private var Context.directSteps by Remembered("quick_navigation", default = true)

/** Whether harmless steps, such as opening an app the user named, go ahead without a question. */
internal var Context.quickNavigation: Boolean
    get() = directSteps
    set(on) {
        // A conversation was started under the old rule, so it has to begin again.
        if (on != directSteps) ModelSession.current?.let(VoiceService::revoke)
        if (!on) earlyPlanning = false
        directSteps = on
    }
