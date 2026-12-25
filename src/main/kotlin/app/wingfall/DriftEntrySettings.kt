package app.wingfall

import android.app.Activity
import android.app.StatusBarManager
import android.app.role.RoleManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.core.view.isVisible

/** The three ways to call the assistant without opening the app first. */
class DriftEntrySettings : Activity() {
    private lateinit var access: Button
    private var assistant: Button? = null
    private val roles by lazy { getSystemService(RoleManager::class.java) }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        prepareDriftWindow()
        val ui = ControlViews(this)
        setContentView(with(ui) {
            access = button(R.string.drift_setup, R.id.control_access, mint)
            access.setOnClickListener { accessSettings() }
            page {
                header(R.string.drift_entries) { finish() }
                line(label(R.string.drift_entries_intro), 16)
                line(access, 14)
                way(ui, R.string.drift_tile, R.string.drift_tile_help, if (Build.VERSION.SDK_INT < 33) null else
                    button(R.string.drift_tile_add, R.id.drift_tile_add).apply { setOnClickListener { addTile(this) } })
                if (roles.isRoleAvailable(RoleManager.ROLE_ASSISTANT)) {
                    assistant = button(R.string.drift_choose_assistant, R.id.drift_choose_assistant)
                        .apply { setOnClickListener { chooseAssistant() } }
                    way(ui, R.string.drift_gesture, R.string.drift_gesture_help, assistant)
                }
                way(ui, R.string.drift_shortcuts, R.string.drift_shortcuts_help, null)
            }
        })
    }

    private fun LinearLayout.way(ui: ControlViews, name: Int, help: Int, vararg actions: Button?) = with(ui) {
        line(panel {
            line(title(name, 19), 0)
            line(label(help, 15), 6)
            for (action in actions) if (action != null) line(action, 14)
        }, 14)
    }

    override fun onResume() {
        super.onResume()
        access.isVisible = ControlService.connected == null
        val ours = roles.isRoleHeld(RoleManager.ROLE_ASSISTANT)
        assistant?.setText(if (ours) R.string.drift_change_assistant else R.string.drift_choose_assistant)
    }

    /** Apps may not ask for this role directly, so open the closest page this phone has. */
    private fun chooseAssistant() {
        val pages = listOf(Settings.ACTION_VOICE_INPUT_SETTINGS, Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)
        val opened = pages.any { page ->
            try {
                startActivity(Intent(page))
                true
            } catch (_: ActivityNotFoundException) {
                false
            } catch (_: SecurityException) {
                false
            }
        }
        if (!opened) Toast.makeText(this, R.string.assistant_unavailable, Toast.LENGTH_LONG).show()
    }

    @RequiresApi(33)
    private fun addTile(button: Button) {
        fun explain() = Toast.makeText(this, R.string.drift_tile_help, Toast.LENGTH_LONG).show()
        val tile = ComponentName(this, CommandTile::class.java)
        val icon = Icon.createWithResource(this, R.drawable.quick_tile)
        try {
            getSystemService(StatusBarManager::class.java)
                .requestAddTileService(tile, getString(R.string.quick_tile), icon, mainExecutor) { answer ->
                    if (isDestroyed || isFinishing) return@requestAddTileService
                    if (answer == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED) return@requestAddTileService
                    val there = answer == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ||
                        answer == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED
                    if (!there) return@requestAddTileService explain()
                    button.setText(R.string.drift_tile_added)
                    button.isEnabled = false
                }
        } catch (_: SecurityException) {
            explain()
        }
    }
}
