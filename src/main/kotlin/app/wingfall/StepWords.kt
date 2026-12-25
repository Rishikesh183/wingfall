package app.wingfall

import android.content.Context

/* Steps in the words the user reads before saying yes. */

/** A search as "Google: tide times", or null for anything that is not one. */
internal fun Context.searchWords(task: PhoneTask): String? {
    val (place, words) = when (task) {
        is WebSearch -> task.site.label to task.query
        is MapSearch -> Destination.MAPS.displayName(this) to task.place
        else -> return null
    }
    return getString(R.string.web_search, place, words)
}

internal fun Context.openingWords(step: ControlStep.Open): String =
    searchWords(step.destination) ?: getString(R.string.step_open, step.destination.displayName(this))

/** [screen] gives a name to steps that only have a number or a position. */
internal fun Context.stepWords(step: ControlStep, screen: ControlScreen): String {
    fun found() = screen.resolve(step)?.label
    return when (step) {
        is ControlStep.Tap -> getString(if (step.hold) R.string.step_hold else R.string.step_tap, step.label)
        is ControlStep.Point -> getString(R.string.step_point, step.label)
        is ControlStep.Type -> getString(R.string.step_type, step.text, step.label ?: found().orEmpty())
        is ControlStep.Drag -> getString(R.string.step_drag, step.source, step.destination)
        is ControlStep.Numbered -> {
            val action = if (step.point) R.string.step_point else R.string.step_tap
            getString(R.string.screen_target, getString(action, found().orEmpty()), "#${step.number}")
        }
        is ControlStep.TapAt -> {
            val place = getString(R.string.step_xy, step.x, step.y)
            found()?.let { getString(R.string.screen_target, place, it) } ?: place
        }

        is ControlStep.Scroll -> scrollWords(step.direction)
        is ControlStep.ScrollUntil -> getString(R.string.step_seek, scrollWords(step.direction), step.label)
        is ControlStep.WaitFor -> getString(R.string.step_wait, step.label)
        is ControlStep.Search -> getString(R.string.step_search_app, step.text)
        is ControlStep.ReadRow -> getString(if (step.durationOnly) R.string.step_duration else R.string.step_read_row, step.label)
        is ControlStep.ReadSelection -> getString(R.string.step_read_selection, step.label)

        is ControlStep.Open -> openingWords(step)
        ControlStep.Back -> getString(R.string.step_back)
        ControlStep.Home -> getString(R.string.step_home)
        ControlStep.Recents -> getString(R.string.step_recents)
        ControlStep.Inspect -> getString(R.string.screen_read)
        ControlStep.Stop -> getString(R.string.stop)
    }
}

private fun Context.scrollWords(direction: ScrollDirection) = getString(when (direction) {
    ScrollDirection.UP -> R.string.step_up
    ScrollDirection.DOWN -> R.string.step_down
    ScrollDirection.LEFT -> R.string.step_left
    ScrollDirection.RIGHT -> R.string.step_right
})

/** What the numbered list says about one control. */
internal fun Context.controlWords(number: Int, target: ControlTarget): String {
    val kind = when {
        target.editor -> R.string.screen_role_field
        target.draggable -> R.string.screen_role_drag
        target.checked != null -> R.string.screen_role_toggle
        target.clickable -> R.string.screen_role_button
        target.longClickable -> R.string.screen_role_hold
        target.scrollable -> R.string.screen_role_scroll
        else -> R.string.screen_role_text
    }
    return getString(R.string.screen_entry, number.toString(), getString(kind), target.label)
}
