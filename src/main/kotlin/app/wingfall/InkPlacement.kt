package app.wingfall

/** A rectangle in whole pixels that can be compared and tested without Android. */
internal data class InkBox(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width get() = right - left
    val height get() = bottom - top
    private val empty get() = width <= 0 || height <= 0

    fun holds(other: InkBox) =
        !other.empty && other.left >= left && other.top >= top && other.right <= right && other.bottom <= bottom

    fun touches(other: InkBox) = left < other.right && other.left < right && top < other.bottom && other.top < bottom

    fun grown(by: Int) = if (empty) this else InkBox(left - by, top - by, right + by, bottom + by)
}

/**
 * The free spot of [width] by [height] in [safe] that is closest to [anchor], or to the middle without
 * one. It keeps [gap] away from the anchor and everything in [occupied]. Null if there is no such spot.
 *
 * The best spot either has the wanted position on an axis, or is right next to something there. Those
 * few positions are all that has to be tried.
 */
internal fun inkPlacement(
    safe: InkBox, width: Int, height: Int, anchor: InkBox?, occupied: List<InkBox>, gap: Int
): InkBox? {
    val around = anchor ?: safe
    if (width <= 0 || height <= 0 || gap < 0 || !safe.holds(around)) return null
    val walls = (occupied + listOfNotNull(anchor)).map { it.grown(gap) }.filter { it.width > 0 && it.height > 0 }
    val wantedLeft = around.left + (around.width - width) / 2
    val wantedTop = around.top + (around.height - height) / 2

    fun choices(wanted: Int, first: Int, last: Int, edges: List<Int>): List<Int> =
        if (last < first) emptyList() else (edges.filter { it in first..last } + wanted.coerceIn(first, last)).distinct()

    val lefts = choices(wantedLeft, safe.left, safe.right - width, walls.flatMap { listOf(it.left - width, it.right) })
    val tops = choices(wantedTop, safe.top, safe.bottom - height, walls.flatMap { listOf(it.top - height, it.bottom) })
    fun distance(spot: InkBox): Long {
        val x = (spot.left - wantedLeft).toLong()
        val y = (spot.top - wantedTop).toLong()
        return x * x + y * y
    }
    return lefts.flatMap { x -> tops.map { y -> InkBox(x, y, x + width, y + height) } }
        .filter { spot -> walls.none(spot::touches) }
        .minByOrNull(::distance)
}
