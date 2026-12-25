package app.wingfall

import java.text.Normalizer

// People rarely say a saved name exactly. Speech drops a letter ("kmt" for "Kmit") and people say part
// of a name or run the message straight on after it. Match spoken words against names already saved on
// the phone. Nothing here leaves the device, and every match is still shown in a preview before use.

internal fun nameWords(value: String): List<String> =
    Normalizer.normalize(value.lowercase(), Normalizer.Form.NFD)
        .replace(Regex("""\p{M}+"""), "")
        .split(Regex("""[^\p{L}\p{N}]+""")).filter { it.isNotEmpty() }

private fun editDistance(a: String, b: String): Int {
    var previous = IntArray(b.length + 1) { it }
    for (i in 1..a.length) {
        val current = IntArray(b.length + 1)
        current[0] = i
        for (j in 1..b.length) {
            val cost = if (a[i - 1] == b[j - 1]) 0 else 1
            current[j] = minOf(previous[j] + 1, current[j - 1] + 1, previous[j - 1] + cost)
        }
        previous = current
    }
    return previous[b.length]
}

// Same first letter, and one slip for a short word or two for a long one.
private fun sameWord(spoken: String, saved: String): Boolean {
    if (spoken == saved) return true
    if (spoken.length < 3 || saved.length < 3 || spoken[0] != saved[0]) return false
    return editDistance(spoken, saved) <= if (minOf(spoken.length, saved.length) >= 6) 2 else 1
}

// The spoken words start with the saved first name and each matches a later saved word, in order.
internal fun spokenMatches(spoken: List<String>, saved: List<String>): Boolean {
    if (spoken.isEmpty() || spoken.size > saved.size || !sameWord(spoken[0], saved[0])) return false
    var next = 1
    for (word in spoken.drop(1)) {
        while (next < saved.size && !sameWord(word, saved[next])) next++
        if (next == saved.size) return false
        next++
    }
    return true
}

private sealed interface NameMatch {
    data object None : NameMatch
    data object Ambiguous : NameMatch
    data class One(val name: String) : NameMatch
}

private fun match(spoken: List<String>, saved: Collection<String>): NameMatch {
    if (spoken.isEmpty()) return NameMatch.None
    val byWords = saved.groupBy(::nameWords).filterKeys { it.isNotEmpty() }
    byWords[spoken]?.let { return if (it.distinct().size == 1) NameMatch.One(it[0]) else NameMatch.Ambiguous }
    val close = byWords.filterKeys { spokenMatches(spoken, it) }.values
    return when {
        close.isEmpty() -> NameMatch.None
        close.size == 1 && close.first().distinct().size == 1 -> NameMatch.One(close.first()[0])
        else -> NameMatch.Ambiguous
    }
}

// The one saved name these words mean, or null when there is none or more than one.
internal fun savedName(spoken: String, saved: Collection<String>): String? =
    (match(nameWords(spoken), saved) as? NameMatch.One)?.name

internal data class NameSplit(val name: String, val rest: String)

// "vishal vardhan kmt hello vishal": the longest opening run of words that means one saved name, and
// the words after it. A run that could mean two contacts stops the split, so nothing is guessed.
internal fun splitAtSavedName(text: String, saved: Collection<String>): NameSplit? {
    val tokens = Regex("""\S+""").findAll(text).toList()
    for (count in minOf(tokens.size, 6) downTo 1) {
        val words = nameWords(tokens.take(count).joinToString(" ") { it.value })
        when (val found = match(words, saved)) {
            NameMatch.None -> continue
            NameMatch.Ambiguous -> return null
            is NameMatch.One -> return NameSplit(found.name, text.substring(tokens[count - 1].range.last + 1).trim())
        }
    }
    return null
}
