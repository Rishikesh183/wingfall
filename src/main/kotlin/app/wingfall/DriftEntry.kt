package app.wingfall

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock.elapsedRealtime
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val OPEN_SETTINGS = "app.wingfall.quick.DRIFT_SETTINGS"
/** How long the notification shade may take to close. */
private const val SHADE_CLOSES_MS = 800L

/**
 * Opens Drift from the tile or a shortcut and is gone again at once. Shortcuts are started in the name
 * of this app, so nobody else needs to reach it, and what comes with the intent is not looked at.
 */
class DriftEntry : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (state == null && awake() && intent.isPlainEntry) when (intent.action) {
            ASK_DRIFT -> if (!askOverApp()) show(ControlActivity::class.java)
            OPEN_SETTINGS -> show(DriftSettings::class.java)
        }
        finish()
    }

    private fun show(page: Class<out Activity>) =
        startActivity(Intent(this, page).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
}

/** False if Drift can't be over other apps yet. Whatever is already open stays: a call, a task or a half-typed question. */
private fun askOverApp(): Boolean {
    if (VoiceService.talking) return true
    val service = ControlService.connected ?: return false
    if (!service.showing && !service.showHandle()) return false
    // It has to outlive the activity, which closes now, and ends by itself soon after.
    @OptIn(DelicateCoroutinesApi::class)
    GlobalScope.launch(Dispatchers.Main) { service.openOverApp() }
    return true
}

/** Opens the panel once an app is in front again. Without one, the handle is all there is. */
private suspend fun ControlService.openOverApp() {
    val end = elapsedRealtime() + SHADE_CLOSES_MS
    fun wanted() = ControlService.connected === this && showing && !VoiceService.talking && awake() && elapsedRealtime() < end
    while (wanted()) {
        val window = reads.result { tree.activeWindowId() }.getOrNull()
        if (!wanted()) return
        if (window != null) {
            if (sameWindow(window)) open()
            return
        }
        delay(50)
    }
}
