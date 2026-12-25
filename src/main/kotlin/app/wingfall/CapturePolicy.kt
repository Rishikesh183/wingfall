package app.wingfall

import android.content.Context
import android.view.Window
import android.view.WindowManager.LayoutParams.FLAG_SECURE

// Local Android capture is independent of the model's screen access and live sessions.
internal var Context.allowLocalCapture: Boolean
    get() = getSharedPreferences("control_options", Context.MODE_PRIVATE).getBoolean("local_capture", BuildConfig.DEBUG)
    set(value) {
        getSharedPreferences("control_options", Context.MODE_PRIVATE).edit()
            .putBoolean("local_capture", value)
            .apply()
    }

internal fun Window.applyCapturePolicy(credentials: Boolean = false) {
    if (credentials || !context.allowLocalCapture) addFlags(FLAG_SECURE) else clearFlags(FLAG_SECURE)
}
