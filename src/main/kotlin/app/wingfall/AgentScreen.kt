package app.wingfall

internal const val AGENT_MAX_ITEMS = 64
private const val UNKNOWN_APP = "Current app"

private val canvasName =
    Regex("""(?:(?:blank|drawing|empty|paint|sketch) )?canvas|drawing area|sketch pad|画布""", RegexOption.IGNORE_CASE)

/** One numbered row of what a model gets to see. */
internal data class AgentItem(val id: Int, val label: String, val target: ControlTarget) {
    /** A large, empty surface to draw on. */
    val canvas get() = target.run {
        available && !editor && !actionable && checked == null && width >= 160 && height >= 160
    } && canvasName.matches(label)

    /** What can be done with it and what state it is in, as words for the model. */
    fun flags(): String {
        val words = ArrayList<String>()
        with(target) {
            if (clickable) words += "tap"
            if (clickable && node.navigationRole()) words += "select"
            if (!editor && longClickable) words += "hold"
            if (!editor && draggable) words += "drag"
            if (editable) words += "type"
            if (selected) words += "selected"
            if (checked != null) words += if (checked) "on" else "off"
            if (scrollable) words += "scroll " + scrollActions.keys.joinToString("/") { it.name.lowercase() }
        }
        if (canvas) words += "canvas"
        return if (words.isEmpty()) "read" else words.joinToString(" ")
    }
}

/** A screen as a model sees it: the app, and up to [AGENT_MAX_ITEMS] rows without anything private. */
internal data class AgentScreen(val source: ControlScreen, val app: String, val items: List<AgentItem>) {
    fun item(id: Int): AgentItem? = items.getOrNull(id - 1)?.takeIf { it.id == id }

    /** True if [quote] is really there to be read, rather than being the name of a button. */
    fun evidence(quote: String): Boolean {
        val found = items.filter { it.label.equals(quote, true) && it.target.label.isNotEmpty() && !it.target.editor }
        // Tabs can appear twice, as a tab and as its text.
        return found.any { it.target.selected } ||
            found.none { it.target.clickable } && found.any { it.target.caption == null }
    }

    /** The task can end here because it is about this app, or about something shown in it. */
    fun canFinishHere(goal: String, applications: List<String>): Boolean {
        val elsewhere = applications.isNotEmpty() && applications.none { it.equals(app, true) }
        return !elsewhere && (goal.supplies(app) || items.any { goal.supplies(it.label) && evidence(it.label) })
    }

    /** What to report as the outcome when a model gives [quote] as its proof, or null if that proves nothing. */
    fun result(goal: String, quote: String): String? {
        if (!evidence(quote)) return null
        val named = items.filter {
            (it.target.clickable || it.target.selected) && it.label.any(Char::isLetter) &&
                !it.label.equals(app, true) && goal.mentions(it.label)
        }
        // The last thing the user named is where they wanted to end up.
        val end = named.maxByOrNull { goal.lastIndexOf(it.label, ignoreCase = true) }
        if (end != null && !goal.equals(end.label, true) && !evidence(end.label) && items.any { it.target.selected }) return null
        val tabs = named.filter { it.target.selected && (it.label.equals(quote, true) || quote.none(Char::isLetter)) }
        return when {
            tabs.isEmpty() -> quote
            // Being on the right tab doesn't mean that anything was changed there.
            changesSomething(goal) -> null
            else -> tabs.mapTo(LinkedHashSet()) { it.label }.singleOrNull() ?: quote
        }
    }

    /** Changes whenever something visible does. The contents of fields are never part of it, only their lengths. */
    fun fingerprint() = listOf(source.packageName, source.editorSizes, items.map { it.label to it.flags() }).hashCode()
}

/** Numbers everything that may be shown to a model. */
internal fun ControlScreen.forAgent(app: String): AgentScreen {
    fun name(target: ControlTarget) = when {
        !target.available || target.editor && !target.editable -> null
        target.label.isNotEmpty() -> controlLabel(target.label)
        target.scrollable -> "List"
        target.editable -> "Empty field"
        else -> null
    }
    val rows = targets.asSequence().mapNotNull { target -> name(target)?.let { it to target } }.take(AGENT_MAX_ITEMS)
        .mapIndexed { index, (label, target) -> AgentItem(index + 1, label, target) }.toList()
    return AgentScreen(this, controlLabel(app) ?: UNKNOWN_APP, rows)
}

internal fun ControlScreen.requiresPerson() = needsUser || targets.any { verificationCue(it.label) }

/** Nothing on [canvas] could take a stroke that was meant for it. */
internal fun ControlScreen.clearCanvas(canvas: ControlTarget) =
    canvas == targets.singleOrNull { it.node == canvas.node } && targets.none {
        it.node != canvas.node && (it.editor || it.actionable || it.checked != null) && it.touches(canvas)
    }

// --- results that an app shows in a field, as calculators do

private val resultName = Regex("""(?:(?:empty|no) )?(?:answer|output|result)|结果|答案""", RegexOption.IGNORE_CASE)
private val resultNumber = Regex("""[-−]?\d{1,12}(?:[.,]\d{1,10})?""")

/** The result field that was empty [before] and has been filled in. Its contents are not looked at here. */
internal fun AgentScreen.newOutput(before: AgentScreen, previous: ControlTarget? = null): ControlTarget? {
    val old = before.source
    if (old.packageName != source.packageName || old.windowId != source.windowId) return null
    val waiting = before.items.mapNotNull { row -> row.target.node.takeIf { row.target.editable && resultName.matches(row.label) } }
    return source.targets.singleOrNull {
        it.editor && !it.editable && it.available &&
            (it.node in waiting || it == previous && previous in old.targets)
    }
}

/** For checking on the phone that the field says exactly what the model answered. */
internal fun ControlTarget.outputCheck(quote: String) = if (resultNumber.matches(quote)) VerifiedEntry(this, quote) else null
