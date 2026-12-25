package app.wingfall

import android.util.JsonReader
import android.util.JsonToken
import java.io.IOException
import kotlin.math.hypot

/*
 * A drawing as the model sends it: a list of pen strokes on a square page of 100 by 100, each one
 * written as [color, width, x, y, x, y, ...] in whole numbers.
 */

internal data class InkPoint(val x: Int, val y: Int) {
    fun distanceTo(other: InkPoint) = hypot((other.x - x).toFloat(), (other.y - y).toFloat())
}

internal data class InkStroke(val colorIndex: Int, val width: Int, val points: List<InkPoint>) {
    /** Ends where it began, so that it needs no visible start. */
    val closed = points.size >= 4 && points.first() == points.last()

    /** Calls [cubic] with two control points and an end for every curve that makes up the stroke. */
    fun trace(cubic: (Float, Float, Float, Float, Float, Float) -> Unit) {
        val stops = points.zipWithNext().filter { (from, to) -> from != to }
        for ((i, leg) in stops.withIndex()) {
            val (from, to) = leg
            val before = stops.getOrNull(i - 1)?.first ?: if (closed) stops.last().first else from
            val after = stops.getOrNull(i + 1)?.second ?: if (closed) stops.first().second else to
            val reach = from.distanceTo(to) / 3
            val (outX, outY) = heading(before, from, to)
            val (inX, inY) = heading(from, to, after)
            cubic(onPage(from.x + outX * reach), onPage(from.y + outY * reach),
                onPage(to.x - inX * reach), onPage(to.y - inY * reach), to.x.toFloat(), to.y.toFloat())
        }
    }

    /** Where the pen is going at [at]: halfway between the way it came and the way it leaves. */
    private fun heading(before: InkPoint, at: InkPoint, after: InkPoint): Pair<Float, Float> {
        val came = before.distanceTo(at).coerceAtLeast(1f)
        val leaves = at.distanceTo(after).coerceAtLeast(1f)
        val x = (at.x - before.x) / came + (after.x - at.x) / leaves
        val y = (at.y - before.y) / came + (after.y - at.y) / leaves
        val size = hypot(x, y)
        // It turns right around, so there is no direction to speak of.
        return if (size < 0.01f) 0f to 0f else x / size to y / size
    }

    private fun onPage(value: Float) = value.coerceIn(0f, PAGE.toFloat())

    companion object {
        const val PAGE = 100
        private const val MOST_POINTS = 64
        const val LONGEST_ROW = 2 + 2 * MOST_POINTS

        fun from(row: List<Int>): InkStroke? {
            val numbers = row.drop(2)
            if (row.size > LONGEST_ROW || numbers.size < 4 || numbers.size % 2 != 0) return null
            val valid = row[0] in inkColors.indices && row[1] in 1..8 && numbers.all { it in 0..PAGE }
            return if (valid) InkStroke(row[0], row[1], numbers.chunked(2) { (x, y) -> InkPoint(x, y) }) else null
        }
    }
}

internal class InkDrawing private constructor(val strokes: List<InkStroke>) {
    val strokeCount get() = strokes.size

    /** Takes strokes one by one, with the same limits for a drawing that is still arriving and a complete one. */
    class Builder {
        private val strokes = mutableListOf<InkStroke>()

        fun add(row: List<Int>): InkStroke? {
            val stroke = InkStroke.from(row) ?: return null
            val points = strokes.sumOf { it.points.size } + stroke.points.size
            if (strokes.size == MAX_STROKES || points > MAX_POINTS) return null
            strokes += stroke
            return stroke
        }

        fun finish() = InkDrawing(strokes.toList()).takeIf { strokes.isNotEmpty() }
    }

    companion object {
        const val MAX_STROKES = 64
        private const val MAX_POINTS = 768

        /** One bad row makes the whole drawing invalid. */
        fun from(rows: List<List<Int>>): InkDrawing? {
            val drawing = Builder()
            return if (rows.all { drawing.add(it) != null }) drawing.finish() else null
        }

        fun read(reader: JsonReader): InkDrawing? = try {
            reader.list(MAX_STROKES) { reader.list(InkStroke.LONGEST_ROW) { reader.wholeNumber() } }?.let(::from)
        } catch (_: IOException) {
            null
        }

        private fun JsonReader.wholeNumber() = if (peek() == JsonToken.NUMBER) nextString().toIntOrNull() else null

        /** A whole JSON list, or null as soon as there is anything in it that [item] can't read. */
        private fun <T : Any> JsonReader.list(limit: Int, item: () -> T?): List<T>? {
            if (peek() != JsonToken.BEGIN_ARRAY) return null
            beginArray()
            val items = mutableListOf<T>()
            while (hasNext()) {
                if (items.size == limit) return null
                items += item() ?: return null
            }
            endArray()
            return items
        }
    }
}
