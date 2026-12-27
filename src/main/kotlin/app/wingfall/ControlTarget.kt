package app.wingfall

/** Which node something on screen came from. [path] is its place in the tree, like "0.2.1". */
internal data class ControlNode(
    val path: String, val source: Int, val className: String?, val viewId: String?, val uniqueId: String?
) {
    val parentPath get() = path.substringBeforeLast('.', "")
    /** The last part of the resource name as words, so "com.app:id/send_button" reads "send button". */
    val role get() = viewId?.substringAfterLast('/')?.replace('_', ' ').orEmpty()

    fun inside(other: ControlNode) = path.startsWith(other.path + ".")
}

/** One thing on screen that can be read or used, as it was at the moment of reading. */
internal data class ControlTarget(
    val label: String, val node: ControlNode, val left: Int, val top: Int, val right: Int, val bottom: Int,
    /** False if it is cut off, covered or disabled. It still counts when looking for duplicates. */
    val available: Boolean = true,
    val clickable: Boolean = false, val longClickable: Boolean = false,
    /** Any text field, while [editable] is one that is empty and can be filled in. */
    val editor: Boolean = false, val editable: Boolean = false,
    val checked: Boolean? = null, val selected: Boolean = false,
    val scrollActions: Map<ScrollDirection, Int> = emptyMap(),
    /** The text inside a nameless button that gave it its label. */
    val caption: ControlNode? = null,
    /** It has a name, but one that Drift keeps to itself. */
    val withheld: Boolean = false,
    val draggable: Boolean = false, val editorFocused: Boolean = false,
    /** What the app itself says pressing or holding will do. */
    val clickAction: String? = null, val holdAction: String? = null
) {
    val width get() = right - left
    val height get() = bottom - top
    val scrollable get() = scrollActions.isNotEmpty()
    val actionable get() = clickable || longClickable || draggable || editable || scrollable
    val visibleName get() = label.isNotBlank() && available && (editable || !editor)

    fun contains(x: Int, y: Int) = left <= x && x < right && top <= y && y < bottom
    fun sameBounds(other: ControlTarget) =
        left == other.left && top == other.top && right == other.right && bottom == other.bottom
    fun movedTo(other: ControlTarget) = copy(left = other.left, top = other.top, right = other.right, bottom = other.bottom)
    fun touches(other: ControlTarget) =
        left < other.right && other.left < right && top < other.bottom && other.top < bottom
    fun around(other: ControlTarget) =
        left <= other.left && other.right <= right && top <= other.top && other.bottom <= bottom
}

/**
 * Where a finger can press this and nothing else. Null if something lies on top of it everywhere, or
 * if there is a button inside of it wherever one would press.
 */
internal fun ControlTarget.touchPoint(all: List<ControlTarget>): Pair<Int, Int>? {
    if (width < SMALLEST_TOUCH || height < SMALLEST_TOUCH) return null
    val others = all.filter { it.node != node && !node.inside(it.node) && (it.actionable || !it.node.inside(node)) }
    val y = top + height / 2
    return listOf(2, 1, 3).map { left + width * it / 4 }.firstOrNull { x -> others.none { it.contains(x, y) } }?.let { it to y }
}

private const val SMALLEST_TOUCH = 12

/** One window, read in a single pass. */
internal data class ControlScreen(
    val packageName: String, val windowId: Int, val targets: List<ControlTarget>,
    /** Nothing private was found, so a picture may be taken. */
    val visionSafe: Boolean = false,
    /** The length of the text in each field. The text itself is never kept. */
    val editorSizes: List<Int> = emptyList(),
    /** Something only a person should answer, such as a captcha. */
    val needsUser: Boolean = false,
    val searchField: SearchField? = null,
    val tabRows: List<List<ControlNode>> = emptyList(),
    val headerMask: HeaderMask? = null,
    val frame: WindowGeometry? = null,
    /** Tells one text in a field from another of the same length. Only ever compared, on the phone. */
    val editorMarks: List<Int> = emptyList()
) {
    val numberedTargets get() = targets.filter(ControlTarget::visibleName)

    /** The only match in the whole screen, hidden ones included. Two of a kind are never guessed between. */
    private fun only(wanted: (ControlTarget) -> Boolean) = targets.singleOrNull(wanted)

    private fun named(label: String, among: (ControlTarget) -> Boolean = { true }): ControlTarget? {
        if (label.length > MAX_LABEL || label.isBlank()) return null
        return only { among(it) && it.label.equalsLowercase(label) }?.takeIf { it.visibleName }
    }

    private fun ControlTarget.cleanLabel() = controlLabel(label) == label

    private fun dragEnd(label: String) =
        named(label)?.takeIf { !it.editor && it.caption == null && it.checked == null && it.cleanLabel() }

    private fun field(step: ControlStep.Type): ControlTarget? {
        val text = step.text
        if (text.isBlank() || text.length > MAX_ENTRY || hasHiddenCharacters(text)) return null
        val field = if (step.label != null) named(step.label) { it.editor }
            else only { it.editor }?.takeIf { it.visibleName && it.cleanLabel() }
        return field?.takeIf { it.editable }
    }

    /** What [step] is about, or null unless there is exactly one thing it can mean. */
    fun resolve(step: ControlStep): ControlTarget? = when (step) {
        is ControlStep.Point -> named(step.label)
        is ControlStep.Tap -> named(step.label)?.takeIf { if (step.hold) it.longClickable else it.clickable }
        is ControlStep.Type -> field(step)
        is ControlStep.TapAt -> only { it.clickable && it.contains(step.x, step.y) }
            ?.takeIf { it.available && it.label.isNotBlank() }
        is ControlStep.Scroll -> only { step.direction in it.scrollActions }?.takeIf { it.available }
        is ControlStep.Drag -> {
            val from = dragEnd(step.source)
            val to = dragEnd(step.destination)
            from?.takeIf { it.draggable && to != null && it.node != to.node }
        }
        // Numbers are only good for the very screen they were shown on.
        is ControlStep.Numbered -> numberedTargets.getOrNull(step.number - 1)
            ?.takeIf { step.inspection === this && (step.point || it.clickable) && it.cleanLabel() }
        else -> null
    }
}

internal fun String.equalsLowercase(other: String) = lowercase() == other.lowercase()

/** True if [fresh] is still this field after typing into it. A search box may shrink to fit its clear button. */
internal fun ControlTarget.matchesAfterEntry(fresh: ControlTarget): Boolean {
    if (!editor || !fresh.editor || !fresh.available || fresh.node != node) return false
    if (sameBounds(fresh)) return true
    val filledSearch = editable && !fresh.editable && fresh.label == label && searchLabels.any(label::mentions)
    val onlyNarrower = fresh.top == top && fresh.bottom == bottom && around(fresh) &&
        (fresh.left == left || fresh.right == right) && fresh.width >= width / 2
    return filledSearch && onlyNarrower
}
