package app.wingfall

import android.app.KeyguardManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/* Ways in from outside the app: the shortcuts on its icon, the widget and the quick settings tile. */

/** A screen that a shortcut opens. The names are also in the shortcut files, so they can't be changed alone. */
enum class QuickEntry {
    TIMER, CATALOG, PLACE, COMPOSE;

    val action = "app.wingfall.quick.$name"
}

internal const val ASK_DRIFT = "app.wingfall.quick.ASK_DRIFT"

/** Anything that came along with an entry was put there by someone else. Recents replays old entries. */
internal val Intent.isPlainEntry: Boolean get() {
    val carries = listOf(data, type, clipData, selector).any { it != null }
    return !carries && flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0
}

/** Which screen to open, and never what to do there. */
fun quickEntry(intent: Intent): QuickEntry? {
    val target = intent.component
    val forUs = target?.packageName == BuildConfig.APPLICATION_ID && target.className == MainActivity::class.java.name
    return if (forUs && intent.isPlainEntry) QuickEntry.entries.find { it.action == intent.action } else null
}

internal fun quickComposeIntent(context: Context): Intent = Intent(QuickEntry.COMPOSE.action)
    .setClass(context, MainActivity::class.java)
    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)

/** Opens Drift over the app in front. */
internal fun quickTileIntent(context: Context): Intent =
    Intent(ASK_DRIFT).setClass(context, DriftEntry::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

/** Whether the screen is on and someone has unlocked it. */
internal fun Context.awake(): Boolean {
    val keyguard = getSystemService(KeyguardManager::class.java)
    val locked = keyguard.isKeyguardLocked || keyguard.isDeviceLocked
    return !locked && getSystemService(PowerManager::class.java).isInteractive
}

class CommandTile : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        val tile = qsTile ?: return
        tile.label = getString(R.string.quick_tile)
        tile.subtitle = applicationInfo.loadLabel(packageManager)
        tile.contentDescription = getString(R.string.quick_description)
        tile.state = Tile.STATE_INACTIVE
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) unlockAndRun(::askDrift) else askDrift()
    }

    private fun askDrift() {
        // Unlocking can be called off.
        if (isLocked) return
        val entry = quickTileIntent(this)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, entry, PendingIntent.FLAG_IMMUTABLE))
            return
        }
        @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
        startActivityAndCollapse(entry)
    }
}
