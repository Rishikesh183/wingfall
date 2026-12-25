package app.wingfall

// Finding the control a model named, by its exact words and only if there is no other.

private fun ControlTarget.usableAs(name: String) =
    label.equals(name, ignoreCase = true) && (editor || actionable || selected && node.navigationRole())

/** Pointing at or opening [expected], or null if the user didn't name both it and this app. */
internal fun AgentScreen.namedTarget(goal: String, expected: String, point: Boolean = false): AgentAction? {
    val asked = validAgentGoal(goal) && requestedLabel(expected) != null && goal.supplies(expected) &&
        app != "Current app" && goal.supplies(app)
    if (!asked || source.requiresPerson()) return null
    // Look through everything, including what was left out of the list for the model.
    val target = source.targets.singleOrNull { it.usableAs(expected) } ?: return null
    val usable = target.available && !target.editor && target.width > 0 && target.height > 0 &&
        (target.clickable || target.selected)
    val row = items.singleOrNull { it.target == target && it.label == target.label }
    if (!usable || row == null) return null
    if (point) return AgentAction.Point(row.id)
    val direct = !target.clickable || row.tapDecision(goal, screen = source) == Decision.DIRECT
    return if (direct && source.tabGroupContains(target)) AgentAction.Tap(row.id, finishOnSelection = true) else null
}

/** True while some tabs can't be used yet, given that [expected] is one of them. */
internal fun AgentScreen.hasLoadingTabs(expected: String? = null): Boolean {
    val tabs = source.targets.filter { it.node.navigationRole() }
    if (expected != null && tabs.none { it.label.equals(expected, ignoreCase = true) }) return false
    return !tabs.all { it.available }
}

/** The tab called [name] was selected [before] and is the one selected now. */
internal fun AgentScreen.sameNamedSelection(before: AgentScreen, goal: String, name: String): Boolean {
    fun AgentScreen.selected(): ControlNode? {
        val tap = namedTarget(goal, name) as? AgentAction.Tap
        return tap?.let { item(it.id) }?.target?.takeIf { it.selected }?.node
    }
    val old = before.selected()
    return old != null && before.source.canRefresh(source) && old == selected()
}

private val tabClasses = setOf("android.view.View", "android.widget.FrameLayout", "android.widget.LinearLayout")

/**
 * True if [target] sits in a real row of tabs, where one is always selected. A name like "tab_send"
 * is not proof enough. With [requireCollection], Android itself must report the row as a group.
 */
internal fun ControlScreen.tabGroupContains(target: ControlTarget, requireCollection: Boolean = false): Boolean {
    val type = target.node.className
    val parent = target.node.parentPath
    if (type == null || parent.isEmpty() || type !in tabClasses && !type.endsWith("TabView")) return false
    val tabs = targets.filter { it.node.className == type && it.node.parentPath == parent && it.node.navigationRole() }
    if (target !in tabs || tabs.size < 2 || tabs.count { it.selected } != 1) return false
    val justTabs = tabs.all {
        it.available && it.label.isNotBlank() && (it.selected || it.clickable) && it.checked == null &&
            !(it.editor || it.longClickable || it.draggable || it.scrollable)
    }
    if (!justTabs || !requireCollection) return justTabs
    val reported = tabRows.singleOrNull { target.node in it } ?: return false
    // Cells without a class stand for tabs whose names are kept back.
    return reported.filterTo(HashSet()) { it.className != null } == tabs.mapTo(HashSet()) { it.node } &&
        targets.singleOrNull { it.usableAs(target.label) } == target
}
