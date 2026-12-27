package app.wingfall

import android.app.SearchManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.net.Uri
import androidx.core.net.toUri
import java.util.UUID

/* Finding what an "open" step of the model means on this phone, and checking it again just before it opens. */

// ---- Apps by name

/** The apps Drift can open. Unlike the app list for typed commands, their names can contain words such as "and". */
internal fun Context.agentDirectory() = AppDirectory(this) { label, owner ->
    controlApp(owner, packageName) && label.trim() == label && label.isVisibleValue(80) && safeReplyText(label)
}

internal fun List<LaunchableApp>.uniqueApp(label: String) = filter { it.label.equals(label, ignoreCase = true) }.singleOrNull()

private val makers = mapOf("google " to "com.google.android.", "samsung " to "com.samsung.android.")

/** The app meant by [name] if that only adds who made it. The real name always comes first. */
internal fun List<LaunchableApp>.makerApp(name: String): LaunchableApp? {
    if (any { it.label.equals(name, true) }) return null
    val (maker, home) = makers.entries.firstOrNull { name.startsWith(it.key, true) } ?: return null
    return uniqueApp(name.drop(maker.length))?.takeIf { it.packageName.startsWith(home) }
}

// ---- A launch that is ready

/** How a launch was found, which is also how it has to be found again before it opens. */
internal sealed interface LaunchSource {
    /** A search that belongs to no installed entry, such as one in the browser. */
    data object Web : LaunchSource
    data object SettingsPage : LaunchSource
    data class Installed(val app: LaunchableApp) : LaunchSource
    /** The app this phone uses for [handler]. [certain] is false if Android names two different ones. */
    data class Default(val app: LaunchableApp, val handler: AndroidHandler, val certain: Boolean) : LaunchSource
}

private val searches = setOf(Intent.ACTION_SEARCH, Intent.ACTION_WEB_SEARCH)

internal class AgentLaunch(
    val label: String, val packageName: String, val decision: Decision,
    private val intent: Intent, private val source: LaunchSource
) {
    val app: LaunchableApp? = when (source) {
        is LaunchSource.Installed -> source.app
        is LaunchSource.Default -> source.app
        else -> null
    }
    val systemPage = source == LaunchSource.SettingsPage
    val nativeSearch = intent.action in searches || intent.action == Intent.ACTION_VIEW && intent.scheme == "geo"

    /** What to start now, or null if the phone has changed since this was approved. */
    fun checkedIntent(context: Context): Intent? = try {
        if (unchanged(context)) ready() else renamedEntry(context)
    } catch (_: RuntimeException) {
        // The app disappeared between two questions.
        null
    }

    private fun ready() = Intent(intent).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        // Otherwise Android brings back an earlier search, because it doesn't compare the words.
        if (nativeSearch) identifier = UUID.randomUUID().toString()
    }

    private fun unchanged(context: Context): Boolean {
        val target = context.packageManager.resolveActivity(intent, 0)?.activityInfo ?: return false
        if (target.packageName != packageName || target.place != intent.component || !context.canStart(target)) return false
        if (source == LaunchSource.Web) return true
        if (source == LaunchSource.SettingsPage) return intent.action?.let(context::settingsIntent)?.filterEquals(intent) == true

        val apps = context.agentDirectory().entries()
        if (app == null || apps.uniqueApp(app.label) != app) return false
        if (source !is LaunchSource.Default) return true
        val now = context.defaultLaunch(source.handler, apps, "") ?: return false
        return now.intent.filterEquals(intent) && (!source.certain || (now.source as LaunchSource.Default).certain)
    }

    /**
     * Some apps swap their launcher entry, for example to change the icon. It is still the approved app
     * if the name and package are the same, so Android is asked for its entry of now.
     */
    private fun renamedEntry(context: Context): Intent? {
        if (source !is LaunchSource.Installed || intent.action != Intent.ACTION_MAIN) return null
        if (context.agentDirectory().entries().uniqueApp(source.app.label)?.packageName != packageName) return null
        val packages = context.packageManager
        val launch = packages.getLaunchIntentForPackage(packageName) ?: return null
        val entry = packages.resolveActivity(launch, 0)?.activityInfo ?: return null
        if (entry.packageName != packageName || !entry.exported || !entry.permission.isNullOrEmpty()) return null
        return launch.setComponent(entry.place).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

internal val ActivityInfo.place get() = ComponentName(packageName, name)

private fun Context.canStart(screen: ActivityInfo) =
    screen.exported && screen.permission.isNullOrEmpty() && componentEnabled(screen)

// ---- Settings

/** Opens a page of the phone's own settings app, never of an app that only claims to have that page. */
internal fun Context.settingsIntent(action: String): Intent? {
    if (action.isBlank()) return null
    val onlySystem = PackageManager.MATCH_SYSTEM_ONLY or PackageManager.MATCH_DEFAULT_ONLY
    val page = packageManager.resolveActivity(Intent(action), onlySystem)?.activityInfo ?: return null
    // "android" is the list that asks which app to use.
    if (page.packageName == "android" || !page.enabled || !page.exported || !page.permission.isNullOrEmpty()) return null
    // Without the flag, Settings can come back with the page it showed last.
    return Intent(action).setComponent(page.place).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
}

internal fun Context.isSettingsName(label: String): Boolean {
    val general = SettingsPage.GENERAL
    return listOf(general.tool, getString(general.label)).any { it.equals(label, ignoreCase = true) }
}

// ---- From a step of the model to a launch

private const val MAPS = "com.google.android.apps.maps"

/**
 * [goal] is the whole task and [said] what the user themselves said. Something they named opens at once,
 * and anything else asks first. A [trusted] search may put the user's words in another order. Null if the step doesn't fit this phone or the request.
 */
internal fun Context.agentLaunch(
    goal: String, action: AgentAction.Launch, apps: List<LaunchableApp>, searchDecision: Decision?,
    quickHandoff: Boolean = false, said: String = goal, trusted: Boolean = false
): AgentLaunch? = when (action) {
    is AgentAction.Settings -> settingsLaunch(goal, action.page, quickHandoff)
    is AgentAction.DefaultApp -> defaultLaunch(action.handler, apps, goal, action.launchOnly && quickHandoff)
    is AgentAction.Open ->
        if (isSettingsName(action.app)) settingsLaunch(goal, SettingsPage.GENERAL, false)
        else apps.uniqueApp(action.app)?.let { app -> appLaunch(app, app.entry(), directIf(said.supplies(app.label))) }
    is AgentAction.AppSearch -> apps.uniqueApp(action.app)?.let { app ->
        val own = said.supplies(action.query) || trusted && said.hasWordsOf(action.query)
        val asked = said.supplies(app.label) && own && !privateControl(action.query)
        if (asked) appLaunch(app, searchInside(app, action.query) ?: app.entry(), Decision.DIRECT) else null
    }
    is AgentAction.Search -> searchDecision?.takeIf { it == Decision.DIRECT || it == Decision.REVIEW }?.let { decision ->
        webIntent(action)?.let { launch(action.request.site.label, it, decision, LaunchSource.Web) }
    }
}

private fun directIf(named: Boolean) = if (named) Decision.DIRECT else Decision.REVIEW

internal fun LaunchableApp.entry(): Intent = Intent.makeMainActivity(ComponentName(packageName, className))

private fun Context.appLaunch(app: LaunchableApp, intent: Intent, decision: Decision) =
    launch(app.label, intent, decision, LaunchSource.Installed(app))?.takeIf { it.packageName == app.packageName }

private fun Context.launch(label: String, intent: Intent, decision: Decision, source: LaunchSource): AgentLaunch? {
    val target = intent.resolveActivity(packageManager)?.takeIf { controlApp(it.packageName, packageName) } ?: return null
    return AgentLaunch(label, target.packageName, decision, intent.setComponent(target), source)
}

private fun Context.settingsLaunch(goal: String, page: SettingsPage, quickHandoff: Boolean): AgentLaunch? {
    val intent = settingsIntent(page.action) ?: return null
    val name = getString(page.label)
    val decision = directIf(quickHandoff || goal.supplies(name) || goal.supplies(page.tool.replace('_', ' ')))
    return AgentLaunch(name, checkNotNull(intent.component).packageName, decision, intent, LaunchSource.SettingsPage)
}

/** The app's own search for [words], if it offers one to other apps. */
private fun Context.searchInside(app: LaunchableApp, words: String): Intent? {
    // Maps has no search of this kind, and its search box shows a hint that looks like typed text.
    val search = if (app.packageName == MAPS) Intent(Intent.ACTION_VIEW, "geo:0,0?q=${Uri.encode(words)}".toUri())
    else Intent(Intent.ACTION_SEARCH).putExtra(SearchManager.QUERY, words)
    search.setPackage(app.packageName)
    val screen = packageManager.resolveActivity(search, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo ?: return null
    return if (screen.packageName == app.packageName && canStart(screen)) search.setComponent(screen.place) else null
}

private fun Context.webIntent(search: AgentAction.Search): Intent? {
    if (!search.browser) return search.request.intent(this)
    val browser = anyWebPage().resolveActivity(packageManager)?.packageName ?: return null
    return if (controlApp(browser, packageName)) search.request.browserIntent().setPackage(browser) else null
}

/** Only for asking Android which browser it would use. It is never started. */
internal fun anyWebPage(): Intent = Intent(Intent.ACTION_VIEW, "https://".toUri()).addCategory(Intent.CATEGORY_BROWSABLE)
