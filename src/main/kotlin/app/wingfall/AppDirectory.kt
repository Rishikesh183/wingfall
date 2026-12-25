package app.wingfall

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Process
import android.os.UserHandle

/** Whether another app may start this screen: it is offered to everyone, by an app of this user that is switched on. */
internal fun ActivityInfo.openToAll(): Boolean {
    val owner = applicationInfo ?: return false
    return exported && permission.isNullOrEmpty() && owner.enabled && owner.packageName == packageName &&
        UserHandle.getUserHandleForUid(owner.uid) == Process.myUserHandle()
}

/** The apps on the launcher that [accepts] lets through, by label and package. */
internal class AppDirectory(context: Context, private val accepts: (String, String) -> Boolean = ::eligibleApp) {
    private val packages = context.packageManager
    private val ownPackage = context.packageName

    /** Empty if anything goes wrong. With only some of the apps, a name could look unique when it isn't. */
    fun entries(): List<LaunchableApp> = quietly {
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        packages.queryIntentActivities(launcher, 0)
            .filter { !it.isInstantAppAvailable && it.activityInfo != null }
            .map { it.activityInfo }
            .distinctBy { ComponentName(it.packageName, it.name) }
            .mapNotNull(::describe)
            .sortedBy { it.label.lowercase() }
    }.orEmpty()

    private fun describe(screen: ActivityInfo): LaunchableApp? {
        if (screen.packageName == ownPackage || !screen.openToAll()) return null
        val state = screen.applicationInfo.flags
        if (state and ApplicationInfo.FLAG_INSTALLED == 0 || state and ApplicationInfo.FLAG_SUSPENDED != 0) return null
        val label = screen.loadLabel(packages).toString()
        if (!accepts(label, screen.packageName)) return null
        val installed = packages.getPackageInfo(screen.packageName, 0)
        val uid = screen.applicationInfo.uid
        if (installed.applicationInfo?.uid != uid) return null
        return LaunchableApp(label, screen.packageName, screen.name, installed.longVersionCode, installed.lastUpdateTime, uid)
    }

    /** Opens [app], if it is still exactly what was chosen and no other app has its name by now. */
    fun checkedIntent(app: LaunchableApp): Intent? = quietly {
        val place = ComponentName(app.packageName, app.className)
        val unchanged = entries().uniqueApp(app.label) == app && describe(packages.getActivityInfo(place, 0)) == app
        if (unchanged) Intent.makeMainActivity(place).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) else null
    }

    /** An app can be removed at any time, also between two of these questions. */
    private fun <T> quietly(ask: () -> T?): T? = try {
        ask()
    } catch (_: PackageManager.NameNotFoundException) {
        null
    } catch (_: RuntimeException) {
        null
    }
}
