package app.wingfall

import kotlin.math.abs

// Finding a spot for the answer card that hides as little as possible of what it is about.

internal val InkBox.centerX get() = left + width / 2
internal val InkBox.centerY get() = top + height / 2
private val InkBox.space get() = width.toDouble() * height

/** A box of this size, moved as little as needed to lie inside this one. */
internal fun InkBox.fit(x: Int, y: Int, width: Int, height: Int): InkBox {
    val left = x.coerceIn(this.left, right - width)
    val top = y.coerceIn(this.top, bottom - height)
    return InkBox(left, top, left + width, top + height)
}

/** The size of the area that both share. */
internal fun InkBox.overlap(other: InkBox): Int {
    val wide = minOf(right, other.right) - maxOf(left, other.left)
    val high = minOf(bottom, other.bottom) - maxOf(top, other.top)
    return maxOf(wide, 0) * maxOf(high, 0)
}

/** The largest part next to the keyboard, or null if none is big enough. */
internal fun InkBox.clearOfKeyboard(keyboard: InkBox, minWidth: Int, minHeight: Int): InkBox? {
    if (overlap(keyboard) == 0) return this
    val sides = listOf(copy(bottom = keyboard.top), copy(top = keyboard.bottom), copy(right = keyboard.left), copy(left = keyboard.right))
    return sides.filter { it.height >= minHeight && it.width >= minWidth }.maxByOrNull { it.space }
}

/** Knows where things are on [screen], but not what they are. [anchorId] is the row the answer is about. */
internal class AnswerPlacement(screen: AgentScreen?, anchorId: Int?) {
    /** [weight] says how bad it is to cover this. */
    private class Thing(val box: InkBox, val weight: Int)

    private fun ControlTarget.box() = InkBox(left, top, right, bottom)
    private val targets = screen?.source?.targets.orEmpty()
    private val subject = if (anchorId == null) null else screen?.item(anchorId)?.target?.box()
    private val pictures = targets.filter { it.node.className == "android.widget.ImageView" }.map { it.box() }
    private val things = targets.mapNotNull { target ->
        val weight = when {
            target.editor || target.selected -> 6
            target.clickable || target.checked != null -> 3
            target.scrollable -> 0
            else -> 2
        }
        Thing(target.box(), weight).takeIf { weight > 0 && target.width > 0 && target.height > 0 && it.box != subject }
    }

    /**
     * What to keep clear. A photo often claims the whole window, black borders and all, so then it
     * is the middle third of it.
     */
    private fun keepClear(area: InkBox): InkBox? {
        val photo = pictures.firstOrNull { it.overlap(area) >= 0.8 * area.space }
        if (photo == null || subject != null && subject != photo) return subject
        val high = area.height / 3
        val wide = area.width / 3
        return if (area.height > area.width) area.copy(top = area.top + high, bottom = area.bottom - high)
            else area.copy(left = area.left + wide, right = area.right - wide)
    }

    private fun InkBox.roomBeside(other: InkBox) = maxOf(other.left - left, right - other.right)
    private fun InkBox.roomAboveOrBelow(other: InkBox) = maxOf(other.top - top, bottom - other.bottom)

    /** Narrower if the card has to go beside the subject. */
    fun maxWidth(area: InkBox, minimum: Int, minHeight: Int, gap: Int): Int {
        val clear = keepClear(area)
        if (clear == null || area.roomAboveOrBelow(clear) >= minHeight + gap) return area.width
        val beside = area.roomBeside(clear) - gap
        return if (beside in minimum..area.width) beside else area.width
    }

    /** Lower if it has to go above or below. The text can scroll, so that is better than covering the subject. */
    fun maxHeight(area: InkBox, width: Int, minimum: Int, gap: Int): Int {
        val clear = keepClear(area)
        if (clear == null || area.roomBeside(clear) >= width + gap) return area.height
        return (area.roomAboveOrBelow(clear) - gap).coerceIn(minimum, area.height)
    }

    fun place(area: InkBox, width: Int, height: Int, gap: Int): InkBox {
        val clear = keepClear(area)
        inkPlacement(area, width, height, clear, things.map { it.box }, gap)?.let { return it }

        // Nowhere is free. Of all the places to try, take the one that covers the least.
        val x = (clear?.centerX ?: area.centerX) - width / 2
        val y = if (clear != null) clear.bottom + gap else area.top + (area.height - height) * 3 / 5
        val wished = area.fit(x, y, width, height)
        val tries = ArrayList<InkBox>()
        if (clear != null) {
            tries += wished
            tries += area.fit(x, clear.top - gap - height, width, height)
            tries += area.fit(clear.left - gap - width, clear.centerY - height / 2, width, height)
            tries += area.fit(clear.right + gap, clear.centerY - height / 2, width, height)
        }
        for (column in 0..6) for (row in 0..10) tries += area.fit(
            area.left + (area.width - width) * column / 6, area.top + (area.height - height) * row / 10, width, height)

        fun harm(card: InkBox): Double {
            val distance = abs(card.left - x) + abs(card.top - y)
            return distance * 0.04 / (area.width + area.height) + things.sumOf { thing ->
                thing.weight * card.overlap(thing.box) / minOf(card.space, thing.box.space)
            }
        }
        return tries.distinct().minWithOrNull(compareBy({ clear?.overlap(it) ?: 0 }, ::harm)) ?: wished
    }
}
