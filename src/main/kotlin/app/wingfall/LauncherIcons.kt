package app.wingfall

/* Finding an app's icon among all apps. Anything on a home screen can have an app's name, so its place tells it apart. */

private val ControlTarget.folder get() = node.path.substringBeforeLast('.', "")

/** Something to tap or drag away, and nothing else. */
private fun ControlTarget.looksLikeIcon(): Boolean {
    val visible = available && left < right && top < bottom
    val otherUse = editor || scrollable || checked != null
    return visible && !otherUse && clickable && (draggable || longClickable)
}

private fun ControlScreen.isPrivate() = requiresPerson() || editorSizes.any { it > 0 }

/** The icon of the app called [label], if it is in one group with another app's. [labels] are the apps on this phone. */
internal fun ControlScreen.launcherIcon(label: String, labels: Set<String>): ControlTarget? {
    if (isPrivate()) return null
    val found = targets.filter { it.clickable && it.label.equals(label, ignoreCase = true) }.singleOrNull() ?: return null
    fun isApp(target: ControlTarget) = target.label in labels && target.looksLikeIcon()
    val hasNeighbour = found.folder.isNotEmpty() && targets.any { it !== found && it.folder == found.folder && isApp(it) }
    return found.takeIf { isApp(it) && hasNeighbour }
}

/** The one list that holds apps and goes on further down. Widgets can have lists as well, but not of apps. */
internal fun ControlScreen.launcherList(labels: Set<String>): ControlTarget? {
    if (isPrivate()) return null
    val icons = targets.filter { it.label in labels && it.looksLikeIcon() }
    return targets.filter { list ->
        val inside = icons.filter { it.node.path.startsWith("${list.node.path}.") }
        list.available && !list.editor && ScrollDirection.DOWN in list.scrollActions && inside.distinctBy { it.label }.size > 1
    }.singleOrNull()
}
