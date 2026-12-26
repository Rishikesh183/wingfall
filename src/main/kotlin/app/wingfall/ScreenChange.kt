package app.wingfall

// Screens move while a model is thinking. These decide whether what it chose can still be trusted.

/** Nothing at all has changed. */
internal fun ControlScreen.stillMatches(fresh: ControlScreen?) = fresh == this && !requiresPerson()

/** It is the same app with the same fields, so looking again gives the user no surprises. */
internal fun ControlScreen.canRefresh(fresh: ControlScreen): Boolean {
    if (requiresPerson() || fresh.requiresPerson() || !sameApp(fresh)) return false
    return editorSizes == fresh.editorSizes && targets.filter { it.editor } == fresh.targets.filter { it.editor }
}

/**
 * No text in any field is different, even if an empty field came, went or got the focus. An app that is
 * still building its page does that, while a person who types leaves text behind.
 */
internal fun ControlScreen.keepsText(fresh: ControlScreen): Boolean {
    if (requiresPerson() || fresh.requiresPerson() || !sameApp(fresh)) return false
    fun ControlScreen.written() = editorSizes.zip(editorMarks).filter { (size, _) -> size > 0 }
    val complete = listOf(this, fresh).all { it.editorSizes.size == it.editorMarks.size }
    return complete && written() == fresh.written()
}

/** Opening an app by name doesn't depend on what else is on screen. */
internal fun ControlScreen.matchesReview(fresh: ControlScreen, namedLaunch: Boolean) =
    if (namedLaunch) canRefresh(fresh) else stillMatches(fresh)

internal fun AgentScreen.canShareImage(fresh: ControlScreen?) = source.visionSafe && source.stillMatches(fresh)

/** The model saw the same rows, even if some of them have moved since. */
internal fun AgentScreen.sameRows(fresh: AgentScreen) =
    items.map { it.label to it.flags() } == fresh.items.map { it.label to it.flags() }

/** [target], if nothing else that works the same way has its name. */
private fun ControlScreen.peerOf(target: ControlTarget) =
    targets.singleOrNull { it.available && it.clickable == target.clickable && it.label.equals(target.label, true) }

internal fun AgentScreen.stableTarget(fresh: ControlScreen?, target: ControlTarget): Boolean {
    if (fresh == null || target.editor || target.label.isBlank() || !source.canRefresh(fresh)) return false
    return source.peerOf(target) == target && fresh.peerOf(target) == target
}

/**
 * A feed can move on while a tap waits for the user's yes. The tap may still go ahead if the very
 * same control is in the very same place and is still the only one of its name.
 */
internal fun ControlScreen.keepsTarget(fresh: ControlScreen?, target: ControlTarget): Boolean {
    if (fresh == null || target.editor || !target.available || !target.clickable) return false
    if (target.label.isBlank()) return keepsUnnamed(fresh, target)
    return canRefresh(fresh) && peerOf(target) == target && fresh.peerOf(target) == target &&
        fresh.targets.count { it.node == target.node } == 1
}

private const val ROWS_TO_KNOW_A_PAGE = 5

/**
 * Without a name only the page tells what a button is for. It has to be the very same control in the same
 * place, on a page that can be recognised and that is still nearly the same: an advert may change, not more.
 */
private fun ControlScreen.keepsUnnamed(fresh: ControlScreen, target: ControlTarget): Boolean {
    if (!canRefresh(fresh) || listOf(this, fresh).any { screen -> screen.targets.singleOrNull { it.node == target.node } != target }) return false
    fun names(screen: ControlScreen) = screen.targets.mapNotNullTo(HashSet()) { it.label.ifBlank { null } }
    val before = names(this)
    val now = names(fresh)
    val kept = before.count { it in now }
    return kept >= ROWS_TO_KNOW_A_PAGE && kept * 10 >= before.size * 7 && kept * 10 >= now.size * 7
}

/** The same for a Search button that stays put while things move around it, on a screen without any fields. */
internal fun ControlScreen.sameSearchButton(fresh: ControlScreen?, target: ControlTarget): Boolean {
    val plain = target.available && target.clickable && !target.editor && !target.selected && target.checked == null
    if (fresh == null || !plain || target.label.lowercase() !in searchLabels) return false
    if (editorSizes.isNotEmpty() || !canRefresh(fresh)) return false
    return listOf(this, fresh).all { screen ->
        screen.targets.none { it.editor } && screen.targets.count { it.node == target.node } == 1 &&
            screen.targets.singleOrNull { it.clickable && it.isSearchControl() } == target
    }
}

/** Scrolling needs only the list itself, not the rows in it, which a feed keeps replacing. */
internal fun ControlScreen.keepsList(fresh: ControlScreen?, target: ControlTarget, direction: ScrollDirection): Boolean {
    if (fresh == null || target.editor || !target.available || direction !in target.scrollActions) return false
    return canRefresh(fresh) && targets.singleOrNull { it.node == target.node } == target &&
        fresh.targets.singleOrNull { it.node == target.node } == target
}

// --- things that move

/**
 * The screen after an opening animation, if only positions changed and [row] can still be tapped.
 * Fields rule this out, except untouched ones above a confirmed row of tabs.
 */
internal fun AgentScreen.afterLayout(fresh: ControlScreen?, row: AgentItem): AgentScreen? {
    if (fresh == null || source.requiresPerson() || fresh.requiresPerson()) return null
    val target = row.target
    val tappable = target.clickable && !target.editor && item(row.id) == row &&
        items.singleOrNull { it.target.clickable && it.label.equals(row.label, true) } == row
    if (!tappable || source.targets.size != fresh.targets.size || source.copy(targets = fresh.targets) != fresh) return null

    val onlyMoved = source.targets.zip(fresh.targets).all { (old, new) -> old.movedTo(new) == new }
    if (!onlyMoved) return null
    val fields = source.targets.filter { it.editor }
    val untouched = fields.all { it.editable && it.available && !it.editorFocused }
    val fieldsAllowed = source.editorSizes.isNotEmpty() && source.editorSizes.all { it == 0 } && untouched &&
        source.tabGroupContains(target, requireCollection = true)
    return if (fields.isEmpty() || fieldsAllowed) fresh.forAgent(app) else null
}

/** Other tabs are still sliding in, so it is worth looking once more. It never allows a tap by itself. */
internal fun AgentScreen.awaitingTabLayout(fresh: ControlScreen, row: AgentItem): Boolean {
    if (!row.target.node.navigationRole() || source.targets.size != fresh.targets.size) return false
    var arriving = 0
    val arrived = source.targets.zip(fresh.targets) { old, new ->
        if (new.available || !old.available) new
        else {
            if (old == row.target) return false
            if (old.node.navigationRole()) arriving++
            new.copy(available = true)
        }
    }
    if (arriving == 0 || !source.tabRows.containsAll(fresh.tabRows)) return false
    return afterLayout(fresh.copy(targets = arrived, tabRows = source.tabRows), row) != null
}

/** Pointing can follow a row that moved, as long as nothing else about it or the other rows is different. */
internal fun AgentScreen.beforePoint(fresh: ControlScreen?, row: AgentItem): AgentScreen? {
    val target = row.target
    if (fresh == null || target.editor || target.label.isBlank() || item(row.id) != row) return null
    if (!source.canRefresh(fresh) || source.peerOf(target) != target) return null
    val now = fresh.peerOf(target) ?: return null
    if (now == target) return this
    if (target.movedTo(now) != now) return null
    val moved = fresh.forAgent(app)
    return moved.takeIf { it.item(row.id)?.target == now && sameRows(it) }
}

// --- more to see

/** The rows around [target] are still the same menu, even if the app built them all anew. */
private fun ControlScreen.sameMenu(fresh: ControlScreen, target: ControlTarget): Boolean {
    fun ControlScreen.menu() =
        targets.filter { (it.clickable || it.selected) && it.available && !it.editor && it.label.isNotBlank() }
            .groupBy { it.label.lowercase() }
    val now = fresh.menu()
    val kept = menu().values.flatMap { rows ->
        val old = rows.singleOrNull() ?: return@flatMap emptyList()
        val new = now[old.label.lowercase()]?.singleOrNull()
        val same = new != null && new.node.viewId == old.node.viewId && new.node.className == old.node.className &&
            new.clickable == old.clickable && new.selected == old.selected && new.checked == old.checked
        if (same) listOf(old) else emptyList()
    }
    val selected = menu().values.flatten().filter { it.selected }
    return target in kept && kept.containsAll(selected) && kept.size > 2
}

/** More rows appeared, which is a reason to ask the model again but never to tap. */
internal fun AgentScreen.loadedMore(fresh: ControlScreen?, target: ControlTarget): Boolean {
    if (fresh == null || !target.clickable || fresh.targets.size <= source.targets.size || !source.canRefresh(fresh)) return false
    val others = source.targets.filter { it != target && it.actionable }
    val added = stableTarget(fresh, target) &&
        (others.isNotEmpty() && fresh.targets.containsAll(others) || fresh.targets.containsAll(source.targets))
    return (added || source.sameMenu(fresh, target)) && looksDifferent(fresh)
}

internal fun AgentScreen.canReplan(fresh: ControlScreen?, target: ControlTarget) =
    fresh != null && (loadedMore(fresh, target) || stableTarget(fresh, target) && looksDifferent(fresh))

private fun AgentScreen.looksDifferent(fresh: ControlScreen) = fresh.forAgent(app).fingerprint() != fingerprint()

/** The tab tapped [before] is selected now, which completes a task that ends with opening it. */
internal fun AgentScreen.confirmsSelection(before: AgentScreen, target: ControlTarget, goal: String): Boolean {
    val asked = target.label.isNotBlank() && goal.supplies(target.label) && !changesSomething(goal)
    if (!asked || !target.clickable || target.selected || target.editor || !before.source.canRefresh(source)) return false
    fun AgentScreen.tab() = items.singleOrNull {
        (it.target.selected || it.target.clickable) && it.label.equals(target.label, true)
    }?.target
    val now = tab()
    if (before.tab() != target || now == null || now.editor || !now.selected) return false
    val old = target.node
    if (old == now.node) return true
    // Apps may build their tabs anew for each page. Then a unique resource name has to match.
    val id = old.viewId
    return !id.isNullOrBlank() && old.copy(path = "", source = 0) == now.node.copy(path = "", source = 0) &&
        listOf(before, this).all { screen -> screen.source.targets.count { it.node.viewId == id } == 1 }
}
