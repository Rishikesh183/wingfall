package app.wingfall

import android.accessibilityservice.AccessibilityService as Android
import android.content.Context
import android.content.Intent

/** The buttons and gestures of Android itself that Drift may use. [tool] is what a model calls them, and nothing else can be asked for. */
internal enum class SystemNavigation(val action: Int, val label: Int, val tool: String) {
    // Leaving a page
    BACK(Android.GLOBAL_ACTION_BACK, R.string.agent_back, tool = "back"),
    /** With the keyboard open, "back" closes only that. */
    HIDE_KEYBOARD(Android.GLOBAL_ACTION_BACK, R.string.agent_hide_keyboard, tool = "hideKeyboard"),

    // Finding an app
    HOME(Android.GLOBAL_ACTION_HOME, R.string.agent_home, tool = "home"),
    ALL_APPS(Android.GLOBAL_ACTION_ACCESSIBILITY_ALL_APPS, R.string.agent_all_apps, tool = "allApps"),
    RECENTS(Android.GLOBAL_ACTION_RECENTS, R.string.agent_recents, tool = "recents"),

    // From the top of the screen
    NOTIFICATIONS(Android.GLOBAL_ACTION_NOTIFICATIONS, R.string.agent_notifications, tool = "notifications"),
    QUICK_SETTINGS(Android.GLOBAL_ACTION_QUICK_SETTINGS, R.string.agent_quick_settings, tool = "quick_settings")
}

/** The launcher, or null while Android would ask which one to use. */
internal fun Context.homePackage(): String? {
    val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
    return home.resolveActivity(packageManager)?.packageName
}
