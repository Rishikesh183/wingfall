package app.wingfall

import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.MediaStore
import android.provider.Settings
import androidx.core.net.toUri
import java.time.LocalDate
import java.time.ZoneId

/* How each thing that Android can open by itself is asked for. */

/** With a [context], it is made to fit what is installed. Throws [ActivityNotFoundException] if nothing can open it. */
fun PhoneTask.intent(context: Context? = null): Intent = when (this) {
    is Destination -> if (this == Destination.ALARMS) alarmList(context) else ways.getValue(this)()
    is MapSearch -> Intent(Intent.ACTION_VIEW, "geo:0,0?q=${Uri.encode(place)}".toUri())
    is CalendarDay -> Intent(Intent.ACTION_VIEW, dayInCalendar(date))
    is WebSearch -> appSearch().takeIf { context == null || it.resolveActivity(context.packageManager) != null } ?: browserIntent()
}

private fun page(action: String) = { Intent(action) }
private fun usualApp(category: String) = { Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, category) }

private val ways: Map<Destination, () -> Intent> = mapOf(
    // Apps
    Destination.CAMERA to page(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA),
    Destination.BROWSER to usualApp(Intent.CATEGORY_APP_BROWSER),
    Destination.CALCULATOR to usualApp(Intent.CATEGORY_APP_CALCULATOR),
    Destination.CALENDAR to usualApp(Intent.CATEGORY_APP_CALENDAR),
    Destination.CONTACTS to usualApp(Intent.CATEGORY_APP_CONTACTS),
    Destination.FILES to usualApp(Intent.CATEGORY_APP_FILES),
    Destination.GALLERY to usualApp(Intent.CATEGORY_APP_GALLERY),
    Destination.MAPS to usualApp(Intent.CATEGORY_APP_MAPS),
    Destination.MUSIC to usualApp(Intent.CATEGORY_APP_MUSIC),
    // Pages of the settings
    Destination.SETTINGS to page(Settings.ACTION_SETTINGS),
    Destination.ACCESSIBILITY to page(Settings.ACTION_ACCESSIBILITY_SETTINGS),
    Destination.APPS to page(Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS),
    Destination.BATTERY to page(Settings.ACTION_BATTERY_SAVER_SETTINGS),
    Destination.BLUETOOTH to page(Settings.ACTION_BLUETOOTH_SETTINGS),
    Destination.DATE_TIME to page(Settings.ACTION_DATE_SETTINGS),
    Destination.DISPLAY to page(Settings.ACTION_DISPLAY_SETTINGS),
    Destination.LANGUAGE to page(Settings.ACTION_LOCALE_SETTINGS),
    Destination.NETWORK to page(Settings.ACTION_WIRELESS_SETTINGS),
    Destination.SOUND to page(Settings.ACTION_SOUND_SETTINGS),
    Destination.STORAGE to page(Settings.ACTION_INTERNAL_STORAGE_SETTINGS),
    Destination.WIFI to page(Settings.ACTION_WIFI_SETTINGS)
)

/** A few clocks let only apps that may set alarms see the list. Then the clock itself is opened. */
private fun alarmList(context: Context?): Intent {
    val list = Intent(AlarmClock.ACTION_SHOW_ALARMS)
    val clock = context?.let { list.resolveActivityInfo(it.packageManager, PackageManager.MATCH_DEFAULT_ONLY) } ?: return list
    val needed = clock.permission
    if (needed == null || context.checkSelfPermission(needed) == PackageManager.PERMISSION_GRANTED) return list
    val app = context.packageManager.getLaunchIntentForPackage(clock.packageName)
    return app?.takeIf { it.component?.packageName == clock.packageName } ?: throw ActivityNotFoundException()
}

private fun dayInCalendar(date: LocalDate): Uri {
    // Midnight doesn't exist on days when some countries change their clocks.
    val midday = date.atTime(12, 0).atZone(ZoneId.systemDefault())
    if (midday.toLocalDate() != date) throw ActivityNotFoundException()
    val times = CalendarContract.CONTENT_URI.buildUpon().appendPath("time")
    return ContentUris.appendId(times, midday.toInstant().toEpochMilli()).build()
}

/** In the Google or YouTube app. */
private fun WebSearch.appSearch(): Intent {
    val (action, app) = when (site) {
        SearchSite.GOOGLE -> Intent.ACTION_WEB_SEARCH to "com.google.android.googlequicksearchbox"
        SearchSite.YOUTUBE -> Intent.ACTION_SEARCH to "com.google.android.youtube"
    }
    return Intent(action).setPackage(app).putExtra(SearchManager.QUERY, query)
}

internal fun WebSearch.browserIntent(): Intent {
    val results = when (site) {
        SearchSite.GOOGLE -> "https://www.google.com/search?q="
        SearchSite.YOUTUBE -> "https://www.youtube.com/results?search_query="
    }
    return Intent(Intent.ACTION_VIEW, (results + Uri.encode(query)).toUri()).addCategory(Intent.CATEGORY_BROWSABLE)
}
