package app.wingfall

import android.os.Build
import android.provider.Settings

/**
 * The pages of Android's settings that a model can ask for, by a [tool] name from this list. They only
 * show something. A model can't bring in a page of its own, or anything to go with it.
 */
internal enum class SettingsPage(val label: Int, val action: String) {
    SETTINGS(R.string.page_general, Settings.ACTION_SETTINGS),

    // Connections
    WIFI(R.string.page_wifi, Settings.ACTION_WIFI_SETTINGS),
    BLUETOOTH(R.string.page_bluetooth, Settings.ACTION_BLUETOOTH_SETTINGS),
    NETWORK(R.string.page_network, Settings.ACTION_WIRELESS_SETTINGS),
    NFC(R.string.page_nfc, Settings.ACTION_NFC_SETTINGS),
    CAST(R.string.page_cast, Settings.ACTION_CAST_SETTINGS),
    PRINT(R.string.page_print, Settings.ACTION_PRINT_SETTINGS),

    // What the phone looks and sounds like
    DISPLAY(R.string.page_display, Settings.ACTION_DISPLAY_SETTINGS),
    SOUND(R.string.page_sound, Settings.ACTION_SOUND_SETTINGS),
    ACCESSIBILITY(R.string.page_accessibility, Settings.ACTION_ACCESSIBILITY_SETTINGS),
    LANGUAGE(R.string.page_language, Settings.ACTION_LOCALE_SETTINGS),
    KEYBOARD(R.string.page_keyboard, Settings.ACTION_INPUT_METHOD_SETTINGS),
    DATE_TIME(R.string.page_date_time, Settings.ACTION_DATE_SETTINGS),

    // Apps and the phone itself
    APPS(R.string.page_apps, Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS),
    /** Android 12 has no page for all apps. */
    NOTIFICATIONS(R.string.page_notifications,
        if (Build.VERSION.SDK_INT < 33) "" else Settings.ACTION_ALL_APPS_NOTIFICATION_SETTINGS),
    LOCATION(R.string.page_location, Settings.ACTION_LOCATION_SOURCE_SETTINGS),
    BATTERY(R.string.page_battery, Settings.ACTION_BATTERY_SAVER_SETTINGS),
    STORAGE(R.string.page_storage, Settings.ACTION_INTERNAL_STORAGE_SETTINGS),
    ABOUT(R.string.page_about, Settings.ACTION_DEVICE_INFO_SETTINGS);

    val tool = name.lowercase()

    companion object {
        /** The first page of the settings. */
        val GENERAL = SETTINGS
    }
}

internal val settingsPageTools = SettingsPage.entries.filter { it.action.isNotEmpty() }.joinToString(",") { it.tool }
