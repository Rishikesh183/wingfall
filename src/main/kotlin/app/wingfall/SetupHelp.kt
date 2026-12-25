package app.wingfall

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast

/** Opens a settings screen, or says [otherwise] on phones that lack it or keep it closed. */
private fun Activity.openSystem(page: Intent, otherwise: Int) = try {
    startActivity(page)
} catch (problem: RuntimeException) {
    if (problem !is ActivityNotFoundException && problem !is SecurityException) throw problem
    Toast.makeText(this, otherwise, Toast.LENGTH_LONG).show()
}

/** This app's own page, where every permission can be changed. */
internal fun Activity.microphoneSettings() = openSystem(
    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)), R.string.drift_mic_off)

/**
 * True when Android still lists our service as on although it has died. Android never starts it
 * again by itself, so the user has to switch it off and on, which needs its own explanation.
 */
internal fun Context.controlStalled(): Boolean {
    if (ControlService.connected != null) return false
    val ours = ComponentName(this, ControlService::class.java)
    return Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        .split(':').any { ours == ComponentName.unflattenFromString(it) }
}

/** Says what Accessibility access allows before sending the user to turn it on. */
internal fun Activity.accessSettings() {
    val page = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
    if (ControlService.connected != null) return openSystem(page, R.string.control_settings_error)
    val dialog = AlertDialog.Builder(this).create()
    val ui = ControlViews(this)
    val body = with(ui) {
        page {
            line(title(R.string.control_heading, 25), 8)
            line(label(R.string.control_disclosure, 15), 14)
            line(label(R.string.control_privacy, 15), 12)
            line(label(if (controlStalled()) R.string.drift_restart_step else R.string.drift_setup_step, 15, primaryText), 16)
            line(button(R.string.control_open_settings, R.id.control_access, mint).apply {
                setOnClickListener {
                    dialog.dismiss()
                    openSystem(page, R.string.control_settings_error)
                }
            }, 20)
            line(button(android.R.string.cancel).apply { setOnClickListener { dialog.dismiss() } })
        }
    }
    body.background = null
    dialog.setView(body)
    dialog.window?.apply {
        applyCapturePolicy()
        setBackgroundDrawable(ui.shape(ui.card, 28))
    }
    dialog.show()
}
