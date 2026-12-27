package app.wingfall

import android.accessibilityservice.AccessibilityService
import android.appwidget.AppWidgetHostView
import android.content.res.Resources
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.text.Spanned
import android.view.accessibility.AccessibilityNodeInfo as Node
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction as Action
import java.text.DateFormatSymbols
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

private const val MAX_NODES = 512
private const val MAX_TARGETS = 160
private const val MAX_PATH = 192
private const val COMPOSE_HOLDER = "androidx.compose.ui.viewinterop.ViewFactoryHolder"
private const val WEB_VIEW = "android.webkit.WebView"
/** How many boxes in each other are looked through for something that sticks out of all of them. */
private const val MOST_BOXES = 2
/** A warm phone with a busy page needs this long. What is pressed is checked once more right before. */
private const val TIME_LIMIT_MS = 3_000

/**
 * One walk through a window. It throws as soon as it meets something private or can't be sure to
 * have seen everything, since what is missing could be a second button with the same name.
 *
 * The native nodes in [nodes] are only good for as long as this read lasts.
 */
internal class ControlScan(
    private val pkg: String, private val windowId: Int, private val nodes: MutableList<Node>, private val fresh: Boolean,
    private val selection: SelectionProbe? = null, private val running: () -> Boolean = { true },
    private val agent: Boolean = false, private val service: AccessibilityService? = null, isHome: () -> Boolean
) {
    var windowBounds: Rect? = null
    private val home by lazy(LazyThreadSafetyMode.NONE, isHome)
    private val deadline = SystemClock.elapsedRealtime() + TIME_LIMIT_MS

    private val targets = ArrayList<ControlTarget>()
    private val natives = HashMap<ControlNode, Node>()
    private val editorSizes = ArrayList<Int>()
    private val editorMarks = ArrayList<Int>()
    private var needsUser = false
    private var visionSafe = agent
    private var fieldOnScreen = false

    /** Parts of the screen that are left out as a whole, such as widgets. */
    private val sealed = ArrayList<ControlTarget>()
    /** Nodes that give another one its name. They must be visible too, or the name can't be trusted. */
    private val nameGivers = HashSet<Node>()
    private var readable: Set<Node>? = null

    private val tabRows = LinkedHashMap<SelectionCollection, MutableList<SelectionEvidence?>>()
    private val rowsWithSecrets = HashSet<SelectionCollection>()
    private val secretTabs = ArrayList<Node>()

    /** The visible part of the web page that is being walked through, and everything found in one. */
    private var web: Rect? = null
    private val inWeb = HashSet<ControlNode>()
    private val flatClosers = HashSet<ControlNode>()

    // --- the walk

    fun visit(node: Node, path: String, clip: Rect, enabled: Boolean, collection: SelectionCollection? = null) {
        require(running() && nodes.size <= MAX_NODES && path.length <= MAX_PATH)
        if (SystemClock.elapsedRealtime() >= deadline) throw StaleRead()
        // Android 16 may call a row hidden that isn't, until it is asked again.
        val doubtful = !fresh || !node.isVisibleToUser
        if (doubtful && !node.refresh()) throw StaleRead()
        if (!node.isVisibleToUser) {
            if (agent && node.className == COMPOSE_HOLDER) lookInside(node, path, clip, enabled)
            else if (web != null && node.spillsInto(clip)) {
                checkPrivacy(node)
                visitChildren(node, path, clip, enabled && node.isEnabled, null)
            } else if (agent && enabled && node.closesDialog()) {
                checkPrivacy(node)
                val id = node.key(path)
                val line = Rect().also(node::getBoundsInScreen)
                inWeb += id
                flatClosers += id
                collect(node, id, path, line, true, describe(node, id, line, true), widened = false)
            }
            return
        }

        val id = node.key(path)
        val widget = agent && isAgentWidget(pkg, node.packageName?.toString(), node.className) { home }
        val tabRow = collection?.takeIf { agent && selection == null && it.rows == 1 && it.columns > 1 }
        val tab = tabRow != null && !widget && id.navigationRole()
        val secret = checkPrivacy(node, widget, id.takeIf { tab })
        if (secret || widget) visionSafe = false

        val bounds = Rect().also(node::getBoundsInScreen)
        val shown = Rect(bounds)
        if (!shown.intersect(clip)) {
            if (secret && !widget) throw StaleRead()
            return
        }
        val active = enabled && node.isEnabled
        // Web pages and the views they are in are rounded to whole pixels in different ways.
        val area = if (web == null) clip else Rect(clip).apply { inset(-1, -1) }
        val available = active && area.contains(bounds)
        val seal = if (secret || widget) id.opaqueRegion(shown.left, shown.top, shown.right, shown.bottom) else null

        if (tabRow != null) {
            if (secret && !widget) keepSecretTab(node, tabRow)
            val usable = tab && node.actionLabel(Node.ACTION_CLICK)?.safeActionLabel() != false
            val cell = if (usable) selectionCell(node, seal?.node ?: id, bounds, available, tabRow) else null
            tabRows.getOrPut(tabRow, ::ArrayList) += cell
        }
        when {
            seal != null -> {
                add(seal)
                sealed += seal
            }
            selection != null -> probe(node, id, path, shown, active, available, collection, selection)
            else -> {
                val widened = agent && active && !available && node.isClickable && !node.isEditor() &&
                    widenedForTouch(bounds.edges(), clip.edges(), smallestTouch)
                val outer = web
                if (agent && outer == null && node.className == WEB_VIEW) web = Rect(shown)
                if (web != null) inWeb += id
                collect(node, id, path, web ?: shown, active || enabled && node.onlyHolds(),
                    describe(node, id, bounds, available || widened), widened)
                web = outer
            }
        }
    }

    /**
     * True for a plain container. Being disabled says nothing about what is inside: a pull-to-refresh
     * layout is switched off as soon as its page is scrolled, while the page itself still works.
     */
    private fun Node.onlyHolds() = agent && childCount > 0 && !isClickable && !isLongClickable && !isCheckable &&
        !isEditor() && names().all { it.isNullOrBlank() }

    private fun visitChildren(node: Node, path: String, clip: Rect, active: Boolean, collection: SelectionCollection?) {
        repeat(node.childCount) { index ->
            require(running())
            val child = node.getChild(index) ?: throw StaleRead()
            nodes += child
            visit(child, "$path.$index", clip, active, collection)
        }
    }

    /**
     * The boxes of a web page don't cut off what is in them: a heading's box can hold a whole list that lies below it.
     * Once such a box has scrolled out at the top, its last part may still be on screen.
     */
    private fun Node.spillsInto(clip: Rect, depth: Int = 0): Boolean {
        val box = Rect().also(::getBoundsInScreen)
        if (box.bottom > clip.top + 1 || childCount == 0) return false
        val last = getChild(childCount - 1) ?: return false
        nodes += last
        return last.isVisibleToUser || depth < MOST_BOXES && last.spillsInto(clip, depth + 1)
    }

    /** The button that closes the dialog it is in. A web page may call it hidden and as flat as a line, though it is there. */
    private fun Node.closesDialog(): Boolean {
        val page = web ?: return false
        val line = Rect().also(::getBoundsInScreen)
        if (!isEnabled || !isClickable || !flattened(line.edges(), page.edges()) || names().none(::closesPanel)) return false
        val dialog = parent ?: return false
        nodes += dialog
        return dialog.isVisibleToUser && dialog.className?.endsWith("Dialog") == true
    }

    /** Compose calls the frame around an ordinary view hidden, even if the view in it can be seen. The view knows better. */
    private fun lookInside(holder: Node, path: String, clip: Rect, enabled: Boolean) {
        checkPrivacy(holder)
        val shown = Rect().also(holder::getBoundsInScreen)
        if (shown.intersect(clip)) visitChildren(holder, path, shown, enabled && holder.isEnabled, null)
    }

    private fun add(target: ControlTarget) {
        require(targets.size < MAX_TARGETS)
        targets += target
    }

    private val smallestTouch = (48 * Resources.getSystem().displayMetrics.density).roundToInt()

    private fun Rect.edges() = listOf(left, top, right, bottom)

    /** A [widened] button is only worth offering if it has a name. */
    private fun collect(
        node: Node, id: ControlNode, path: String, shown: Rect, active: Boolean, described: ControlTarget, widened: Boolean
    ) {
        val row = if (widened && described.label.isEmpty()) described.copy(available = false) else described
        natives[id] = node
        val place = targets.size
        // Something with a name that can't be shared is kept too, as a nameless row that counts.
        val nameless = !row.editor && row.label.isEmpty() &&
            listOf(node.text, node.contentDescription, node.hintText).all { it.isNullOrBlank() }
        if (!nameless || row.actionable || row.checked != null) add(if (nameless || row.editor || row.label.isNotEmpty()) row else row.copy(withheld = true))
        // The insides of a field are its contents.
        if (row.editor) return
        visitChildren(node, path, shown, active, if (agent) node.singleChoice(id) else null)

        if (nameless && (row.clickable || row.longClickable)) {
            // A button without a name takes the one text inside it.
            val inside = targets.subList(place + 1, targets.size)
            val caption = controlCaption(inside)
            if (caption == null) {
                // A card goes by everything it says. Its texts also stay rows of their own, to be read.
                val name = if (agent) cardName(inside) else null
                // A round mark in it says whether the card is chosen, so pressing the card changes that.
                val mark = inside.firstOrNull { it.checked != null }?.checked
                if (name != null) targets[place] = row.copy(label = name, caption = inside.first { it.label.isNotBlank() }.node, checked = row.checked ?: mark,
                    available = described.available)
                return
            }
            inside.clear()
            targets[place] = row.copy(label = caption.label, caption = caption.node, available = described.available)
        }
    }

    /** Looks for one choice only, without collecting anything that could be acted on. */
    private fun probe(
        node: Node, id: ControlNode, path: String, shown: Rect, active: Boolean, available: Boolean,
        collection: SelectionCollection?, selection: SelectionProbe
    ) {
        if (node.isEditor()) return checkEditorLabels(node.hintText, node.contentDescription, givenName(node))
        if (node.collectionItemInfo != null) {
            val bounds = Rect().also(node::getBoundsInScreen)
            selection.record(listOf(node.text, node.contentDescription, node.hintText, givenName(node)), collection,
                selectionCell(node, id, bounds, available, collection))
        }
        visitChildren(node, path, shown, active, if (node.collectionInfo == null) collection else node.singleChoice(id))
    }

    /** Remembers that there was a tab, to notice others with its name, but nothing else about it. */
    private fun keepSecretTab(node: Node, row: SelectionCollection) {
        rowsWithSecrets += row
        secretTabs += node
        if (node.names().any(::verificationCue)) needsUser = true
    }

    private fun selectionCell(
        node: Node, id: ControlNode, bounds: Rect, available: Boolean, collection: SelectionCollection?
    ): SelectionEvidence? {
        val info = node.collectionItemInfo ?: return null
        if (collection == null || !available || node.isHeading) return null
        val oneCell = info.rowSpan == 1 && info.columnSpan == 1 &&
            info.rowIndex in 0 until collection.rows && info.columnIndex in 0 until collection.columns
        // The two ways to say that something is selected have to agree.
        if (!oneCell || info.isSelected != node.isSelected) return null
        return SelectionEvidence(id, collection, info.rowIndex, info.columnIndex,
            bounds.run { listOf(left, top, right, bottom) }, node.isSelected)
    }

    // --- one node

    /**
     * Throws if [node] is private, or belongs to another app. True if it is a [tab] with a private
     * resource name, which can be left out without losing the rest of the screen.
     */
    private fun checkPrivacy(node: Node, widget: Boolean = false, tab: ControlNode? = null): Boolean {
        require(node.windowId == windowId && (widget || node.packageName?.toString() == pkg))
        require(!node.isPassword && !privateInput(node.inputType) && !privateControl(node.className?.toString()))
        require(Build.VERSION.SDK_INT < 34 || !node.isAccessibilityDataSensitive)
        val name = node.viewIdResourceName?.substringAfterLast('/')
        if (!privateControl(name) || filterChip(name) && !node.isEditor()) return false
        require(tab != null && tab.canMaskNavigationId() && node.collectionItemInfo != null && !node.isEditor())
        return true
    }

    /** The text of another node that this one is labelled by. */
    private fun givenName(node: Node): CharSequence? {
        val giver = node.labeledBy ?: return null
        nodes += giver
        if (!giver.refresh()) throw StaleRead()
        checkPrivacy(giver)
        require(giver.isVisibleToUser && !giver.isEditor())
        if (agent) {
            require(!isWidgetHost(giver.className) && readable?.contains(giver) != false)
            nameGivers += giver
        }
        return requireNotNull(controlName(giver.text, giver.hintText, giver.contentDescription, null))
    }

    /** The name if all of them agree and can be shared. Otherwise the control stays, but without one. */
    private fun agreedName(node: Node, given: CharSequence?): String? {
        val spoken = node.contentDescription.onOneLine()
        val names = (node.names() - node.contentDescription + spoken + given).filterNotNull().filter { it.isNotBlank() }
        // A picture shows the whole text, so a name that had to be cut doesn't make one safe.
        if (names.any { controlLabel(it) == null } && !node.hasOnlyImageTimestamp(names)) visionSafe = false
        return agreedLabel(node.text, listOf(spoken, node.hintText, given))
    }

    private fun describe(node: Node, id: ControlNode, bounds: Rect, available: Boolean): ControlTarget {
        val actions = node.actionList.map { it.id }
        val editor = node.isEditor(actions)
        val empty = editor && emptyEditor(node.text, node.hintText, node.isShowingHintText)
        val given = givenName(node)
        if (agent) {
            // Look before anything is filtered out. What the user typed is not a question to them.
            val cues = listOf(node.text.takeUnless { editor }, node.contentDescription, node.hintText, given)
            if (cues.any(::verificationCue)) needsUser = true
        }
        val label = if (agent && !editor) agreedName(node, given) else node.controlName(editor, empty, given)
        if (needsUser) visionSafe = false
        if (editor) {
            if (!empty || label == null) fieldOnScreen = true
            if (agent) {
                editorSizes += if (empty) 0 else node.text?.length ?: 0
                editorMarks += if (empty) 0 else editorMark(node.text)
            }
        }

        val click = node.actionLabel(Node.ACTION_CLICK)
        val hold = node.actionLabel(Node.ACTION_LONG_CLICK)
        // A button may repeat its own name as what it does. That name is judged before anything is pressed.
        val sameName = agent && click != null && click.equals(label, ignoreCase = true) && click.namesShowTimes()
        val harmlessClick = click == null || click.safeActionLabel() || sameName
        val harmlessHold = hold == null || hold.safeActionLabel()
        val canType = Node.ACTION_SET_TEXT in actions || agent && Build.VERSION.SDK_INT >= 33
        return ControlTarget(label.orEmpty(), id, bounds.left, bounds.top, bounds.right, bounds.bottom,
            available = available && harmlessClick,
            clickable = !editor && Node.ACTION_CLICK in actions && node.isClickable,
            longClickable = !editor && Node.ACTION_LONG_CLICK in actions && node.isLongClickable && harmlessHold,
            editor = editor,
            editable = empty && canType && node.isEditable && (node.isFocused || Node.ACTION_FOCUS in actions),
            checked = if (node.isCheckable) node.isChecked else null,
            selected = node.isSelected,
            scrollActions = if (node.isScrollable && !editor) scrollActions(actions, node.className) else emptyMap(),
            draggable = !editor && Build.VERSION.SDK_INT >= 32 &&
                listOf(Action.ACTION_DRAG_START, Action.ACTION_DRAG_CANCEL).any { it.id in actions },
            editorFocused = editor && node.isFocused,
            clickAction = click.takeIf { harmlessClick },
            holdAction = hold.takeIf { harmlessHold })
    }

    // --- the result

    /** Hides anything that shares its name with a tab that was left out, since a tap could mean either. */
    private fun List<ControlTarget>.withoutSecretNames(): List<ControlTarget> {
        val names = secretTabs.flatMap { it.names() }.mapNotNullTo(HashSet()) { controlLabel(it)?.lowercase() }
        return if (names.isEmpty()) this else map { if (it.label.lowercase() in names) it.copy(available = false) else it }
    }

    fun screen(): ControlScreen {
        val rows = targets.outsideRegions(sealed).withoutSecretNames()
        if (agent) {
            val seen = rows.filter { it.available }.mapNotNullTo(HashSet()) { natives[it.node] }
            require(seen.containsAll(nameGivers))
            readable = seen
        }
        val tabs = tabRows.mapNotNull { (group, cells) ->
            val row = group.complete(cells)
            if (row == null && group in rowsWithSecrets) throw StaleRead()
            row?.map { it.node }
        }
        val area = windowBounds
        val screen = ControlScreen(pkg, windowId, rows, visionSafe && !fieldOnScreen, editorSizes.toList(), needsUser,
            focusedSearch(rows), tabs, frame = area?.run { WindowGeometry(left, top, width(), height()) },
            editorMarks = editorMarks.toList())
        val onlyFields = visionSafe && fieldOnScreen
        return if (area == null || !onlyFields) screen
            else screen.copy(headerMask = screen.searchHeader(area.width(), area.height(), area.top))
    }

    /** The search the user has typed and could start now. */
    private fun focusedSearch(rows: List<ControlTarget>): SearchField? {
        if (!agent || needsUser || service == null || Build.VERSION.SDK_INT < 33) return null
        val field = rows.singleOrNull {
            it.available && it.editor && !it.editable && natives[it.node]?.isFocused == true
        } ?: return null
        return service.searchField(natives.getValue(field.node), field.node)
    }

    // --- acting on what was read

    private fun refreshed(id: ControlNode): Node = natives.getValue(id).also {
        require(it.refresh() && it.key(id.path) == id && (it.isVisibleToUser || id in flatClosers) && it.isEnabled)
        checkPrivacy(it)
    }

    /** The native node behind [target], if at this moment it is still exactly the same. */
    fun ready(target: ControlTarget, running: () -> Boolean): Node? {
        if (!target.available) return null
        val node = refreshed(target.node)
        val bounds = Rect().also(node::getBoundsInScreen)
        val now = if (target.caption == null) describe(node, target.node, bounds, true) else {
            // Its name came from inside, where something may have been added.
            val part = ControlScan(pkg, windowId, nodes, fresh = false, running = running, agent = agent) { home }
            val page = windowBounds?.takeIf { target.node in inWeb }
            part.web = page
            part.visit(node, target.node.path, page ?: bounds, true)
            part.targets.firstOrNull()
        }
        val inTime = SystemClock.elapsedRealtime() < deadline
        return if (now == target && inTime && running()) node else null
    }

    /** [focused] is asked at the very last moment. */
    fun perform(
        target: ControlTarget, step: ControlStep, running: () -> Boolean, focused: () -> Boolean = running,
        finger: ((x: Int, y: Int) -> Boolean?)? = null
    ): Boolean {
        val node = ready(target, running)
        if (node == null || needsUser || !focused()) return false
        // Some web pages take Android's own click and do nothing. It is one or the other, never both.
        if (finger != null && step is ControlStep.Tap && !step.hold && target.node in inWeb) {
            target.touchPoint(targets)?.let { (x, y) -> finger(x, y) }?.let { return it }
        }
        val action = when (step) {
            is ControlStep.Type -> return type(node, target, step.text, focused)
            is ControlStep.Tap -> if (step.hold) Node.ACTION_LONG_CLICK else Node.ACTION_CLICK
            is ControlStep.TapAt -> Node.ACTION_CLICK
            is ControlStep.Numbered -> if (step.point) return false else Node.ACTION_CLICK
            is ControlStep.Scroll -> target.scrollActions.getValue(step.direction)
            else -> return false
        }
        return node.performAction(action)
    }

    private fun Node.holds(text: String) = maxTextLength < 0 || text.length <= maxTextLength

    private fun type(node: Node, target: ControlTarget, text: String, focused: () -> Boolean): Boolean {
        val harmless = target.editable && text.isVisibleValue(MAX_ENTRY) && !privateControl(text)
        if (service == null || !harmless || !node.holds(text)) return false
        return service.enterText(node, text, allowIme = agent, focused) {
            // Getting the focus can turn a field into a different one.
            val now = refreshed(target.node)
            val empty = emptyEditor(now.text, now.hintText, now.isShowingHintText)
            val name = now.controlName(true, empty, givenName(now))
            val sameName = if (name == null) !empty || target.label.isEmpty() else name == target.label
            val named = name != null || now.hintText.isNullOrBlank()
            sameName && named && now.isEditable && now.holds(text) && !needsUser && running()
        }
    }

    /** Presses the search key of the keyboard. */
    fun submit(field: SearchField, focused: () -> Boolean): Boolean {
        if (Build.VERSION.SDK_INT < 33 || service == null || !focused()) return false
        return service.submitSearch(natives.getValue(field.node), field, focused) {
            val node = refreshed(field.node)
            checkEditorLabels(node.hintText, node.contentDescription, givenName(node))
        }
    }

    /** The field [target] now says [expected], word for word. [search] allows for a search box that has moved. */
    fun matches(target: ControlTarget, expected: String, search: SearchField? = null): Boolean {
        val now = targets.singleOrNull { it.node == target.node } ?: return false
        val searching = search?.node == target.node && target.editor && now.editor && now.available
        if (!searching && !target.matchesAfterEntry(now)) return false
        val node = refreshed(target.node)
        val bounds = Rect().also(node::getBoundsInScreen)
        val inPlace = bounds.run { left == now.left && top == now.top && right == now.right && bottom == now.bottom }
        val sameHint = node.hintText.isNullOrBlank() || controlLabel(node.hintText) == target.label
        return inPlace && sameHint && node.isEditable && !node.isShowingHintText && node.text?.toString() == expected
    }
}

// --- facts about a node

/** Different each time the app starts, so a mark says nothing about the text it was made from. */
private val markSeed = java.security.SecureRandom().nextInt()

private fun editorMark(text: CharSequence?) = 31 * markSeed + text.toString().hashCode()

internal fun Node.key(path: String) = ControlNode(path, hashCode(), className?.toString(), viewIdResourceName,
    uniqueId = if (Build.VERSION.SDK_INT < 33) null else uniqueId)

private fun Node.names(): List<CharSequence?> = listOf(text, contentDescription, hintText)

private fun Node.isEditor(actions: List<Int> = actionList.map { it.id }) =
    isControlEditor(isEditable, inputType, className?.toString(), actions)

internal fun isControlEditor(editable: Boolean, inputType: Int, className: String?, actions: List<Int>) =
    editable || Node.ACTION_SET_TEXT in actions || inputType != 0 || className.orEmpty().contains("EditText")

internal fun Node.controlName(editor: Boolean, empty: Boolean, associated: CharSequence?): String? =
    controlName(if (editor) null else text, hintText, contentDescription, associated, editor, empty)

/** What the app says [action] does. Empty if it says something that can't be shared, null if it says nothing. */
private fun Node.actionLabel(action: Int): String? {
    val label = actionList.firstOrNull { it.id == action }?.label
    return if (label.isNullOrBlank()) null else controlLabel(label).orEmpty()
}

/**
 * Android makes the area of a small button up to [smallest] pixels wide and high, so that a finger can hit it. That area
 * may stick out of the row the button is in ([within]) although all of the button is on screen. Edges go from left to bottom.
 */
internal fun widenedForTouch(button: List<Int>, within: List<Int>, smallest: Int): Boolean = (0..1).all { side ->
    val start = button[side]
    val end = button[side + 2]
    val fits = start >= within[side] && end <= within[side + 2]
    fits || abs(end - start - smallest) <= 1 && (start + end) / 2 in within[side] until within[side + 2]
}

/** Some web pages report the button that closes a panel as a line, although it can be seen and works. */
internal fun flattened(button: List<Int>, page: List<Int>): Boolean {
    val (left, top, right, bottom) = button
    return bottom == top && right > left && left >= page[0] && right <= page[2] && top in page[1] until page[3]
}

private val closing = setOf("close", "close panel", "close filters", "close dialog", "close menu")

internal fun closesPanel(name: CharSequence?) = name?.trim()?.toString()?.lowercase() in closing

private fun Node.singleChoice(id: ControlNode): SelectionCollection? = collectionInfo?.let {
    val single = it.selectionMode == Node.CollectionInfo.SELECTION_MODE_SINGLE
    if (single && it.rowCount > 0 && it.columnCount > 0) SelectionCollection(id, it.rowCount, it.columnCount) else null
}

private val directions = mapOf(
    ScrollDirection.UP to Action.ACTION_SCROLL_UP, ScrollDirection.DOWN to Action.ACTION_SCROLL_DOWN,
    ScrollDirection.LEFT to Action.ACTION_SCROLL_LEFT, ScrollDirection.RIGHT to Action.ACTION_SCROLL_RIGHT)

/** Older lists only know forwards and backwards. */
private val oldDirections = mapOf(
    ScrollDirection.DOWN to Node.ACTION_SCROLL_FORWARD, ScrollDirection.UP to Node.ACTION_SCROLL_BACKWARD)

/** Pages that lie side by side. "Down" would leave the page for the next one. */
private val sidewaysDirections = mapOf(
    ScrollDirection.RIGHT to Node.ACTION_SCROLL_FORWARD, ScrollDirection.LEFT to Node.ACTION_SCROLL_BACKWARD)

internal fun movesSideways(className: CharSequence?) = className != null &&
    listOf("ViewPager", "ViewPager2", "HorizontalScrollView").any { className.endsWith(it) }

private fun scrollActions(actions: List<Int>, className: CharSequence?): Map<ScrollDirection, Int> =
    directions.mapValues { it.value.id }.filterValues(actions::contains).ifEmpty {
        (if (movesSideways(className)) sidewaysDirections else oldDirections).filterValues(actions::contains)
    }

// --- parts that are left out

/** The Pixel launcher has a class of its own around widgets. */
private val widgetHosts = setOf(AppWidgetHostView::class.java.name, "com.android.launcher3.widget.LauncherAppWidgetHostView")

internal fun isWidgetHost(className: CharSequence?) = className != null && className.toString() in widgetHosts

/** Another app's contents inside this one are only expected on the home screen, where they are widgets. */
internal inline fun isAgentWidget(pkg: String, owner: String?, className: CharSequence?, home: () -> Boolean) = when {
    owner.isNullOrBlank() -> false
    owner == pkg -> isWidgetHost(className)
    else -> home()
}

/** Stands in for a part that is left out. It takes up its space, but says nothing about what is there. */
internal fun ControlNode.opaqueRegion(left: Int, top: Int, right: Int, bottom: Int) = ControlTarget(
    "", copy(className = null, viewId = null, uniqueId = null), left, top, right, bottom, available = false, clickable = true)

/** Makes everything unavailable that a left-out part could cover. */
internal fun List<ControlTarget>.outsideRegions(regions: List<ControlTarget>): List<ControlTarget> =
    map { row -> if (row.available && regions.any(row::touches)) row.copy(available = false) else row }

// --- photos

private val photoTime = Regex(
    """\b(?:[0-3]?\d \p{L}{3,12}|\p{L}{3,12} [0-3]?\d,?) (?:19|20)\d{2},? """ +
        """(?:2[0-3]|[01]?\d):[0-5]\d:[0-5]\d(?: [AP]M)?$""", RegexOption.IGNORE_CASE)

/**
 * True for a picture whose only name is something like "Photo taken on Dec 19, 2026 4:37:44 AM". All
 * those digits look private, but the date alone is no reason not to look at the photo.
 */
internal fun Node.hasOnlyImageTimestamp(names: List<CharSequence>): Boolean {
    val name = contentDescription
    val alone = className?.toString() == "android.widget.ImageView" && names.size == 1 && text.isNullOrBlank()
    if (!alone || name == null || name is Spanned && name.hasAmbiguousFormatting() || privateControl(name.toString())) return false
    val time = photoTime.find(name) ?: return false
    val month = time.value.dropWhile { !it.isLetter() }.takeWhile { it.isLetter() }
    val real = listOf(Locale.getDefault(), Locale.ENGLISH).map(DateFormatSymbols::getInstance)
        .flatMap { it.months.asList() + it.shortMonths }.any { it.equals(month, ignoreCase = true) }
    return real && controlLabel(name.substring(0, time.range.first) + "image") != null
}
