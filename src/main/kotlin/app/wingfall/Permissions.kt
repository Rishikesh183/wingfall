package app.wingfall

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.view.View
import android.view.inputmethod.InputMethodManager

private fun Context.granted(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

/** The user lets Wingfall listen. Android can take this back at any time, so ask right before listening. */
internal val Context.microphoneAllowed get() = granted(Manifest.permission.RECORD_AUDIO)

/** Closes the keyboard that belongs to this view's window. */
internal fun View.putKeyboardAway() {
    context.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(windowToken, 0)
}
