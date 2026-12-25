package app.wingfall

internal const val MAX_GOAL = 512
internal const val MAX_STEPS = 6
internal const val MAX_ENTRY = 200
internal const val MAX_LABEL = 96
/** Longer descriptions than this are left out instead of being cut to [MAX_LABEL]. */
internal const val MAX_DESCRIPTION = 600

internal enum class ScrollDirection { UP, DOWN, LEFT, RIGHT }

/** Something that can be done without a model, or that a model may propose. */
internal sealed interface ControlStep {
    // On one control
    data class Tap(val label: String, val hold: Boolean = false) : ControlStep
    data class TapAt(val x: Int, val y: Int) : ControlStep
    data class Point(val label: String) : ControlStep
    data class Numbered(val number: Int, val point: Boolean, val inspection: ControlScreen?) : ControlStep
    data class Type(val label: String?, val text: String) : ControlStep
    data class Drag(val source: String, val destination: String) : ControlStep

    // Moving around in a list
    data class Scroll(val direction: ScrollDirection) : ControlStep
    data class ScrollUntil(val direction: ScrollDirection, val label: String) : ControlStep

    // Finding and reading
    data class Search(val text: String) : ControlStep
    data class ReadRow(val label: String, val durationOnly: Boolean = false) : ControlStep
    data class ReadSelection(val label: String) : ControlStep
    data class WaitFor(val label: String) : ControlStep
    data object Inspect : ControlStep

    // Between apps
    data class Open(val destination: PhoneTask) : ControlStep
    data object Home : ControlStep
    data object Back : ControlStep
    data object Recents : ControlStep
    data object Stop : ControlStep
}

internal val ControlStep.isPoint get() = when (this) {
    is ControlStep.Point -> true
    is ControlStep.Numbered -> point
    else -> false
}

/** Which steps may follow each other. A plan written by a model has fewer kinds to choose from. */
internal fun List<ControlStep>.validSequence(model: Boolean): Boolean {
    if (size !in 1..MAX_STEPS) return false
    fun String.clean() = controlLabel(this) == this
    val first = first()
    if (first is ControlStep.Search && size == 2) {
        // A search the user asked for may end by reading out exactly what was searched.
        return !model && first.text.clean() && last() == ControlStep.ReadRow(first.text)
    }
    val alone = size == 1
    return withIndex().all { (place, step) ->
        when (step) {
            is ControlStep.Tap, is ControlStep.TapAt, is ControlStep.Scroll -> true
            is ControlStep.Type -> step.label != null || alone && !model
            is ControlStep.WaitFor -> !model && place == lastIndex && step.label.clean()
            is ControlStep.ScrollUntil -> !model && alone && step.label.clean()
            is ControlStep.Numbered, is ControlStep.Drag, is ControlStep.Search,
            is ControlStep.ReadRow, is ControlStep.ReadSelection -> !model && alone
            else -> alone
        }
    }
}
