package app.wingfall

private val opening = Regex("""\s*\{\s*"draw"\s*:\s*\[""")
private val firstRow = Regex("""\s*\[([^\[\]]*)]""")
private val nextRow = Regex("""\s*,\s*\[([^\[\]]*)]""")
private val number = Regex("""\s*(0|[1-9]\d{0,2})\s*""")

/**
 * Picks the finished strokes out of a reply that is still arriving, so that Drift can begin to draw.
 * It stops at the first thing that isn't a proper stroke. The complete reply is checked again later.
 */
internal class InkStream(private val emit: (List<InkStroke>) -> Unit) {
    private val text = StringBuilder()
    /** Everything before this was dealt with. */
    private var at = 0
    private val drawing = InkDrawing.Builder()
    private var begun = false
    private var strokes = 0
    private var ended = false

    fun feed(delta: String) {
        if (ended) return
        text.append(delta, 0, minOf(delta.length, AGENT_REPLY_LIMIT - text.length))
        // The regular expressions only have to run when a row may have ended.
        if (']' !in delta) return
        val ready = generateSequence(::next).toList()
        if (ready.isNotEmpty()) emit(ready)
    }

    private fun next(): InkStroke? {
        if (!begun) {
            at = opening.matchAt(text, 0)?.range?.last?.plus(1) ?: return end()
            begun = true
        }
        val row = (if (strokes == 0) firstRow else nextRow).matchAt(text, at)
        // Without another bracket the row is just not complete yet.
        if (row == null) return if (text.indexOf("]", at) >= 0) end() else null
        val numbers = row.groupValues[1].split(',').map { number.matchEntire(it)?.groupValues?.get(1)?.toInt() ?: return end() }
        val stroke = drawing.add(numbers) ?: return end()
        at = row.range.last + 1
        strokes++
        return stroke
    }

    private fun end(): InkStroke? {
        ended = true
        return null
    }
}
