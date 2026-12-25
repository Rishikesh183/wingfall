package app.wingfall

// Reading one row of a list, such as a song with its artist and length.

private val clock = Regex("""\d{1,2}:[0-5]\d(?::[0-5]\d)?""")
private val trackNumber = Regex("""\d\d""")
private val lengthNames = setOf(
    "duration", "track duration", "runtime", "duración", "durée", "dauer", "时长", "時長", "演奏時間")

private fun String.isLengthName() = trim().lowercase() in lengthNames
private fun String.isClock() = all { it == ':' || it in '0'..'9' } && clock.matches(this)

/** The value of a cell like "Duration: 3:45". */
private fun String.namedLength(): String? {
    val (name, value) = split(':', '：', limit = 2).takeIf { it.size == 2 } ?: return null
    return value.trim().takeIf { name.isLengthName() }
}

internal fun ControlScreen.rowAnswer(step: ControlStep.ReadRow): String? {
    val cells = readRow(step.label) ?: return null
    return if (step.durationOnly) lengthIn(cells, step.label) else cells.joinToString(" · ")
}

/**
 * The length of what [title] names. 3:45 could just as well be a position or a time of day, so
 * the row itself has to call it a length, right after the title and only once.
 */
private fun lengthIn(cells: List<String>, title: String): String? {
    val place = cells.indexOfFirst { it.equals(title, ignoreCase = true) }
    val leads = place == 0 || place == 1 && cells[0].all { it in '0'..'9' } && trackNumber.matches(cells[0])
    if (!leads) return null
    val rest = cells.drop(place + 1)
    if (rest.count { it.isLengthName() || it.namedLength() != null } != 1) return null
    val together = rest[0].namedLength()
    return when {
        together != null -> together.takeIf { it.isClock() && rest.none(String::isClock) }
        rest.size == 2 && rest[0].isLengthName() -> rest[1].takeIf(String::isClock)
        else -> null
    }
}

private fun ControlTarget.isPlainText() = node.className == "android.widget.TextView" && available &&
    !actionable && !editor && checked == null && caption == null && width > 0 && height > 0 && controlLabel(label) == label

/** The texts beside [label] from left to right, or null if they don't clearly form one row. */
internal fun ControlScreen.readRow(label: String): List<String>? {
    val named = resolve(ControlStep.Point(label))?.takeIf { it.isPlainText() } ?: return null
    val list = named.node.parentPath.ifEmpty { return null }
    // Several rows may be children of the same list, so go by height as well.
    val cells = targets.filter { it.node.parentPath == list && it.top < named.bottom && named.top < it.bottom }
    if (cells.size < 2 || !cells.all { it.isPlainText() }) return null

    val start = cells[0].node.path.substringAfterLast('.').toIntOrNull() ?: return null
    val adjacent = cells.withIndex().all { (index, cell) -> cell.node.path == "$list.${start + index}" }
    val shared = cells.maxOf { it.top } until cells.minOf { it.bottom }
    val level = cells.all { (it.top + it.bottom) / 2 in shared }
    if (!adjacent || !level) return null

    val row = cells.sortedBy { it.left }
    val close = row.zipWithNext().all { (one, next) -> next.left - one.right in 0..maxOf(one.height, next.height) }
    // Harmless parts can add up to something private, such as a phone number.
    val texts = row.map { it.label }
    return texts.takeIf { close && controlLabel(texts.joinToString(" ")) != null }
}
