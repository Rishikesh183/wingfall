package app.wingfall

// Answering "is Dark selected?" for a group of choices, without looking at the other names.

internal data class SelectionSource(val windowId: Int, val packageName: String)

/** A group from which one thing can be chosen. */
internal data class SelectionCollection(val node: ControlNode, val rows: Int, val columns: Int)

internal data class SelectionEvidence(
    val node: ControlNode, val collection: SelectionCollection, val row: Int, val column: Int,
    val bounds: List<Int>, val selected: Boolean
)

internal data class SelectionAnswer(val target: SelectionEvidence, val peers: List<SelectionEvidence>)

internal fun selectableLabel(label: String) =
    label == controlLabel(label) && label.any { it.isLetter() } && !consequentialControl(label)

/** All choices in order, if every place is filled exactly once and one of them is selected. */
internal fun SelectionCollection.complete(members: List<SelectionEvidence?>): List<SelectionEvidence>? {
    val all = members.map { it ?: return null }
    val places = all.mapTo(HashSet()) { it.row to it.column }
    val full = all.size.toLong() == rows.toLong() * columns && places.size == all.size
    if (!full || all.count { it.selected } != 1) return null
    return all.sortedWith(compareBy({ it.row }, { it.column }))
}

/** Looks for one choice called [label] while the screen is read. The names of the others are not kept. */
internal class SelectionProbe(private val label: String) {
    private val groups = HashMap<SelectionCollection, ArrayList<SelectionEvidence?>>()
    private var matches = 0
    private var found: SelectionEvidence? = null

    fun record(names: List<CharSequence?>, group: SelectionCollection?, evidence: SelectionEvidence?) {
        if (group != null) groups.getOrPut(group, ::ArrayList) += evidence
        val same = names.filterNot { it.isNullOrBlank() }.map { controlLabel(it)?.equalsLowercase(label) == true }
        if (true !in same) return
        matches++
        // Something that is also called something else might not be what was meant.
        found = evidence.takeIf { false !in same }
    }

    fun answer(): SelectionAnswer? {
        val choice = found?.takeIf { matches == 1 } ?: return null
        val peers = groups[choice.collection]?.let(choice.collection::complete) ?: return null
        return SelectionAnswer(choice, peers)
    }
}
