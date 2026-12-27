package app.wingfall

// Searching inside an app that has no search link of its own, and telling when the results are there.

/** The part of a picture that is painted over, because the words in a search box are the user's own. */
internal data class HeaderMask(val width: Int, val height: Int, val through: Int)

/** A mask for the top of the window, if one search box there is the only reason not to take a picture. */
internal fun ControlScreen.searchHeader(width: Int, height: Int, top: Int): HeaderMask? {
    if (width <= 0 || height <= 0 || editorSizes.size != 1 || requiresPerson()) return null
    val box = targets.singleOrNull { it.editor }?.takeIf { it.available && it.height > 0 } ?: return null
    val atTheTop = box.top >= top && box.bottom - top <= height / 5
    val nameless = box.label.isEmpty() && box.node.viewId.isNullOrBlank() && box.node.className == EDIT_TEXT
    return if (atTheTop && (nameless || box.isSearchControl())) HeaderMask(width, height, height / 4) else null
}

internal fun AgentScreen.searchMask(search: PendingSearch?, goal: String): HeaderMask? {
    if (source.requiresPerson() || source.visionSafe) return null
    val searching = search?.packageName == source.packageName && search.web == null &&
        (search.input == PendingSearch.Input.TYPED || search.openedSearch)
    val onSearchPage = inAppFollowUp(goal) && source.targets.any { it.isSearchControl() && it.selected }
    // The user asked for something from this app. Some show names only as pictures, and then the rows are not enough.
    val asked = goal.mentions(app) && !chatPackage(source.packageName)
    return if (searching || onSearchPage || asked) source.headerMask else null
}

/** A search that was started and whose results haven't been seen yet. */
internal data class PendingSearch(
    val packageName: String, val query: String, val web: WebSearch? = null, val input: Input = Input.INTENT,
    val resultsOnly: Boolean = false, private val loadingWindow: Int? = null, val openedSearch: Boolean = false
) {
    /** How the words got there: through a link, not yet, or typed by Drift. */
    enum class Input { INTENT, MISSING, TYPED }

    /** Remembers having seen the query without a list, so that a list appearing later counts for something. */
    fun observe(screen: AgentScreen): PendingSearch {
        val here = screen.source
        val stillLoading = input == Input.INTENT && here.packageName == packageName && !here.requiresPerson() &&
            screen.showsQuery(query) && here.targets.none { it.scrollable }
        return if (stillLoading) copy(loadingWindow = here.windowId) else this
    }

    /** What was looked for stood on the page already, and [label] was opened there. Nothing has to be typed any more. */
    fun foundWithout(label: String, app: String) = input == Input.MISSING && web == null && !resultsOnly &&
        app == packageName && label.substringBefore(" · ").trim().equals(query.trim(), ignoreCase = true)

    fun verifiedOn(screen: AgentScreen?): Boolean {
        if (screen == null || input == Input.MISSING || screen.source.packageName != packageName) return false
        if (screen.hasSearchResult(query, entered = input == Input.TYPED, listAppeared = screen.source.windowId == loadingWindow)) return true
        // A site rarely repeats the words exactly. Drift sent them there itself, so two titles about them are enough.
        if (web == null || screen.source.requiresPerson()) return false
        val rows = screen.items.filter { it.target.available && !it.target.editor }
        return rows.filter { it.label.isResultFor(query) }.distinctBy { it.label.lowercase() }.size > 1 ||
            rows.map { it.label }.coverHalfOf(query)
    }
}

/** The search that is still to be done can be started here, so there is no reason to guess at other buttons. */
internal fun AgentScreen.offersSearch(search: PendingSearch?) = search?.input == PendingSearch.Input.MISSING &&
    search.packageName == source.packageName && canSearch()

internal fun AgentScreen.canSearch() =
    items.any { it.target.available && (it.target.clickable || it.target.editable) && it.target.isSearchControl() }

/** A just-opened app may need a moment before its search can be seen. */
internal fun AgentScreen.awaitingSearchControls(elapsed: Long): Boolean = when {
    source.requiresPerson() -> false
    items.isEmpty() -> elapsed < 4500
    elapsed >= 2200 -> false
    else -> items.none { row ->
        val target = row.target
        target.available && (target.editable || target.clickable && target.isSearchControl())
    }
}

/**
 * The next step towards searching this app for what the user asked: fill in the one search field,
 * or press the one button that brings it up. Null as soon as there is any choice to make.
 */
internal fun AgentScreen.searchStep(goal: String, search: PendingSearch, trusted: Boolean = false): AgentAction? {
    // The words of the user in another order.
    val rearranged = trusted && !goal.supplies(search.query) && goal.hasWordsOf(search.query)
    val meantHere = search.input == PendingSearch.Input.MISSING && search.packageName == source.packageName &&
        (goal.supplies(app) || goal.mentions("this app")) && (rearranged || goal.supplies(search.query))
    val untouched = source.searchField == null && source.editorSizes.all { it == 0 }
    // The words of an earlier search are still in the box. A box as long as the new words may already hold them.
    val leftover = source.editorSizes.singleOrNull()?.takeIf { it > 0 && it != search.query.length }
    if (trusted && meantHere && leftover != null && !source.requiresPerson()) {
        val clear = items.singleOrNull { it.target.available && it.target.clickable && clearsSearch.matches(it.label) }
        return clear?.let { AgentAction.Tap(it.id) }
    }
    if (!meantHere || !untouched || source.requiresPerson()) return null

    val controls = source.targets.filter { it.available && it.isSearchControl() }
    val named = controls.filter { it.editor }
    fun fill(field: ControlTarget, startedHere: Boolean, needed: Decision): AgentAction? {
        val row = items.singleOrNull { it.target == field } ?: return null
        val decision = row.entryDecision(goal, search.query, app, startedHere, submit = true, searching = rearranged)
        return if (decision == needed) AgentAction.Type(row.id, search.query, submit = true) else null
    }
    if (named.isNotEmpty()) {
        return named.singleOrNull()?.takeIf { it.editable }?.let { fill(it, startedHere = false, Decision.DIRECT) }
    }
    if (source.targets.any { it.editor }) {
        // A field without a name is only accepted next to clear signs of a search, and then the user is asked.
        val field = source.targets.singleOrNull { it.editor } ?: return null
        val nameless = field.label.isBlank() && field.node.viewId.isNullOrBlank() && field.node.className == EDIT_TEXT
        val signs = search.openedSearch || controls.any { it.selected && it.isSearchLabel() } ||
            controls.any { !it.actionable && !it.editor && field.around(it) } ||
            source.headerMask != null && controls.singleOrNull { it.clickable }?.let { it.isSearchLabel() && it.top > field.bottom } == true
        val usable = nameless && signs && field.editable && source.editorSizes == listOf(0)
        return if (usable) fill(field, startedHere = true, Decision.REVIEW) else null
    }
    val button = controls.singleOrNull { it.clickable && !it.selected && it.checked == null && it.isSearchLabel() }
    val row = items.singleOrNull { button != null && it.target == button } ?: return null
    return if (row.tapDecision(goal, screen = source) == Decision.DIRECT) AgentAction.Tap(row.id) else null
}

private const val EDIT_TEXT = "android.widget.EditText"

private fun ControlTarget.isSearchLabel() = label.lowercase() in searchLabels

internal fun ControlTarget.isSearchControl() = node.className?.endsWith("SearchView") == true ||
    searchLabels.any { label.mentions(it) || node.role.mentions(it) }

/** Its name says so, and not only an id inside the app: everything on a page of results may have "search" in that. */
internal fun ControlTarget.opensSearch() =
    isSearchControl() && (label.isBlank() || node.className?.endsWith("SearchView") == true || searchLabels.any { label.mentions(it) })

// --- are these the results?

private val headingFor = Regex("""(?:search results|no (?:search )?results(?: found)?) for (.+)""", RegexOption.IGNORE_CASE)
private val resultsHeading = Regex("""search results|搜索结果""", RegexOption.IGNORE_CASE)
private val placeAction = Regex("""directions(?: to .+)?|路线""", RegexOption.IGNORE_CASE)
private val nothingFound = Regex("""no (?:search )?results(?: found)?|未找到结果""", RegexOption.IGNORE_CASE)

/** The query is shown on a search control, as many apps do above their results. */
internal fun AgentScreen.showsQuery(query: String) = items.any {
    val target = it.target
    target.available && !target.selected && !target.editor && it.label.equals(query, true) && target.isSearchControl()
}

/**
 * True once this shows what a search for [query] found. A filled-in box, a page title or a link to
 * search with isn't enough, since those are there before any result is.
 */
internal fun AgentScreen.hasSearchResult(query: String, entered: Boolean = false, listAppeared: Boolean = false): Boolean {
    if (source.requiresPerson()) return false
    val rows = items.filter { it.target.available && !it.target.selected && !it.target.editor }
    val texts = rows.filter { it.target.caption == null && !it.target.actionable }.map { it.label }

    val headings = texts.mapNotNull(headingFor::matchEntire)
    val aboutOther = headings.any { !it.groupValues[1].trim('"', '“', '”', ' ').equals(query, true) }
    if (aboutOther) return false
    if (headings.any { it.value.startsWith("no ", true) }) return true
    val queryAsText = texts.any { it.equals(query, true) }
    if (queryAsText && texts.any(nothingFound::matches)) return true
    // A map goes straight to the page of a place. Its title may say more than was asked for.
    if ((queryAsText || texts.any { it.hasAllWordsOf(query) }) && rows.any { it.target.clickable && placeAction.matches(it.label) }) return true
    // It may also know the place by another name. Then the box still holds the query.
    val asked = source.targets.any { it.editor && it.label.equals(query, true) }
    if (asked && rows.any { row -> row.target.clickable && texts.any { it.length > 2 && row.label.startsWith("Directions to $it", true) } }) {
        return true
    }

    if (showsQuery(query) && rows.any { it.target.scrollable && listsResults(it.target, query, listAppeared) }) return true
    val headed = headings.isNotEmpty() || queryAsText && texts.any(resultsHeading::matches)
    return rows.any { row ->
        val about = row.label.supplies(query) && !row.label.equals(query, true) && !headingFor.matches(row.label)
        when {
            !about -> false
            // A page's title says what was searched, so the page has to have contents too.
            row.target.node.className == "android.webkit.WebView" -> {
                val inside = rows.filter { it.target.node.inside(row.target.node) }
                inside.any { it.target.clickable } && inside.any {
                    !it.target.actionable && it.target.label.isNotBlank() && !it.label.equals(query, true)
                }
            }
            else -> row.target.caption == null && (entered || headed)
        }
    }
}

private val word = Regex("""[\p{L}\p{M}\p{N}]+""")

/** "Birla Mandir (Birla Temple), Hyderabad" is what "Birla Mandir Hyderabad" asks for. */
private fun String.hasAllWordsOf(query: String): Boolean {
    val asked = word.findAll(query.lowercase()).map { it.value }.toSet()
    return asked.size > 1 && length <= 120 && word.findAll(lowercase()).map { it.value }.toSet().containsAll(asked)
}

/** Looks at all rows in [list], also at those with names that can't be shared. */
private fun AgentScreen.listsResults(list: ControlTarget, query: String, listAppeared: Boolean): Boolean {
    val entries = source.targets.filter {
        it.clickable && it.available && !it.editor && !it.selected && it.node.inside(list.node) && !it.label.equals(query, true)
    }
    if (entries.any { it.label.supplies(query) }) return true
    val separate = entries.mapTo(HashSet()) { it.node.path.removePrefix(list.node.path + ".").substringBefore('.') }
    return listAppeared && separate.size > 1 && list.node.role.mentions("results")
}
