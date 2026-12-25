package app.wingfall

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.provider.Telephony

/** Kinds of app that a phone has one usual choice for, so the model can ask for "the browser" without a name. */
internal enum class AndroidHandler(val destination: Destination? = null, private val category: String? = null) {
    CAMERA(Destination.CAMERA),
    BROWSER(Destination.BROWSER),
    CALCULATOR(Destination.CALCULATOR),
    CALENDAR(Destination.CALENDAR),
    CONTACTS(Destination.CONTACTS),
    EMAIL(category = Intent.CATEGORY_APP_EMAIL),
    FILES(Destination.FILES),
    GALLERY(Destination.GALLERY),
    MAPS(Destination.MAPS),
    MESSAGING(category = Intent.CATEGORY_APP_MESSAGING),
    MUSIC(Destination.MUSIC);

    val tool = name.lowercase()

    fun intent(): Intent = destination?.intent() ?: Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, checkNotNull(category))
}

internal val androidHandlerTools = AndroidHandler.entries.joinToString(",") { it.tool }

/** Whether the user themselves said this kind of app. It only checks the model's choice and never makes one. */
internal fun AndroidHandler.isNamedIn(goal: String): Boolean {
    val names = listOf(tool) + destination?.let { it.aliases + it.title }.orEmpty()
    return names.any(goal::supplies)
}

/** Whether this screen is switched on now. Apps can change that, and [ActivityInfo.enabled] only says how they were installed. */
internal fun Context.componentEnabled(info: ActivityInfo): Boolean {
    if (info.applicationInfo?.enabled == false) return false
    val setting = runCatching { packageManager.getComponentEnabledSetting(info.place) }
        .getOrDefault(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
    return setting == PackageManager.COMPONENT_ENABLED_STATE_ENABLED ||
        setting == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT && info.enabled
}

/** The app's screen that Android would open for [intent], or null if it would ask the user which one. */
private fun Context.screenFor(intent: Intent): ActivityInfo? {
    val exact = intent.component != null
    val flags = if (exact) 0 else PackageManager.MATCH_DEFAULT_ONLY
    val screen = packageManager.resolveActivity(intent, flags)?.activityInfo ?: return null
    if (!screen.openToAll() || !componentEnabled(screen) || !controlApp(screen.packageName, packageName)) return null
    // The question "which app?" is a screen as well, but not one of the apps that match.
    val real = exact || packageManager.queryIntentActivities(intent, flags).any { it.activityInfo?.place == screen.place }
    return screen.takeIf { real }
}

/** The package the user chose for this. The browser and the messages app have a setting of their own. */
private fun Context.chosenPackage(handler: AndroidHandler): String? = when (handler) {
    AndroidHandler.BROWSER -> screenFor(anyWebPage())?.packageName
    AndroidHandler.MESSAGING -> Telephony.Sms.getDefaultSmsPackage(this)
    else -> null
}

/**
 * The launch for this phone's usual app of this kind. It opens at once if [goal] names the app or, with
 * [verifyRoleName], the kind of app without also naming a different one.
 */
internal fun Context.defaultLaunch(
    handler: AndroidHandler, apps: List<LaunchableApp>, goal: String, verifyRoleName: Boolean = false
): AgentLaunch? {
    val usual = handler.intent().let { it.selector ?: it }
    val screen = screenFor(usual)
    val chosen = chosenPackage(handler)
    val app = apps.filter { it.packageName == (chosen ?: screen?.packageName) }.singleOrNull() ?: return null
    if (apps.uniqueApp(app.label) != app) return null

    val intent = if (chosen != null) app.entry() else usual.setComponent(screen?.place)
    if (screenFor(intent)?.applicationInfo?.uid != app.uid) return null

    val hasSetting = handler == AndroidHandler.BROWSER || handler == AndroidHandler.MESSAGING
    val certain = !hasSetting || chosen != null && (screen == null || screen.packageName == chosen)
    val kindNamed = verifyRoleName && handler.isNamedIn(goal) && apps.none { it != app && goal.supplies(it.label) }
    val direct = certain && (kindNamed || goal.supplies(app.label))
    val decision = if (direct) Decision.DIRECT else Decision.REVIEW
    return AgentLaunch(app.label, app.packageName, decision, intent, LaunchSource.Default(app, handler, certain))
}
