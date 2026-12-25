package app.wingfall

private val opensSearch = setOf("search", "buscar", "rechercher", "suchen", "搜索", "検索")
private val startsSearch = opensSearch + "find" + "查找"

/** The only button for searching, with [opening] for one that brings up the search field first. */
internal fun ControlScreen.searchButton(opening: Boolean): ControlTarget? {
    val words = if (opening) opensSearch else startsSearch
    val button = targets.singleOrNull { it.clickable && it.label.lowercase() in words }
    return button?.takeIf { it.caption == null && it.checked == null && it == resolve(ControlStep.Tap(it.label)) }
}

/** The steps that search this screen for [request], or null if it isn't clear how. */
internal fun ControlScreen.searchSteps(request: ControlStep.Search, canOpen: Boolean): List<ControlStep>? {
    val text = request.text
    if (text.length > MAX_ENTRY || text != controlLabel(text)) return null
    val fields = targets.filter(ControlTarget::editor)
    val press = searchButton(opening = fields.isEmpty())?.let { ControlStep.Tap(it.label) } ?: return null
    // With no field yet, open it and look again.
    if (fields.isEmpty()) return listOf(press, request).takeIf { canOpen }
    val field = fields.singleOrNull()?.takeIf { it.checked == null && controlLabel(it.label) != null } ?: return null
    val type = ControlStep.Type(field.label, text)
    return listOf(type, press).takeIf { resolve(type) == field }
}
