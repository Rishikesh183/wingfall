package app.wingfall

import android.content.Context
import android.graphics.Canvas
import android.graphics.Rect
import android.view.Gravity
import android.widget.FrameLayout
import androidx.core.graphics.withSave
import androidx.core.text.buildSpannedString
import androidx.core.text.color
import androidx.core.view.isVisible

/** Shows a mark or a short note over the open app. It only covers free space and takes no touches. */
internal class ScreenArtwork(context: Context) : FrameLayout(context) {
    private val ui = ControlViews(context)
    private val ink = GuideInk(context)
    private val note = ui.label(size = 15, color = ui.primaryText).apply {
        setPadding(ui.dp(13), ui.dp(9), ui.dp(13), ui.dp(9))
        background = ui.shape(context.getColor(R.color.drift_night), 14).apply {
            setStroke(ui.dp(1), context.getColor(R.color.drift_night_stroke))
        }
    }
    /** The stop button. Even a long arrow must not reach into it. */
    private val controls = Rect()

    init {
        contentDescription = context.getString(R.string.guide_annotation)
        importantForContentCapture = IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        addView(ink, LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        addView(note)
        clear()
    }

    /** All positions are within this layer. False if there is no room, and then nothing is shown. */
    fun render(request: GuideAnnotation, target: Rect?, safe: Rect, occupied: List<Rect>, controls: Rect): Boolean {
        clear()
        avoid(controls)
        val named = request.label != null
        if (safe.isEmpty || controls.isEmpty || named != (target != null)) return false
        if (target != null && (!safe.contains(target) || Rect.intersects(target, controls))) return false
        val room = Room(safe, target, occupied + controls)
        isVisible = when (request) {
            is GuideMark -> ink.drawMark(request.shape, target,
                if (target != null) safe else room.forSketch(request.shape) ?: return false)
            is GuideNote -> write(request.text, room)
        }
        if (request is GuideNote && target != null) ink.drawMark(InkShape.UNDERLINE, target, safe)
        return isVisible
    }

    private inner class Room(val safe: Rect, val target: Rect?, taken: List<Rect>) {
        private fun Rect.box() = InkBox(left, top, right, bottom)
        private val walls = taken.map { it.box() }

        fun spot(width: Int, height: Int): Rect? =
            inkPlacement(safe.box(), width, height, target?.box(), walls, ui.dp(6))
                ?.let { Rect(it.left, it.top, it.right, it.bottom) }

        /** As large as the page allows. */
        fun forSketch(shape: InkShape): Rect? = (280 downTo 80 step 40).firstNotNullOfOrNull { size ->
            val width = if (shape == InkShape.WAVE) size else size * 3 / 4
            val height = if (shape == InkShape.WAVE) size / 2 else width
            spot(ui.dp(width), ui.dp(height))
        }
    }

    private fun write(words: String, room: Room): Boolean {
        note.text = buildSpannedString {
            color(ui.mint) { append(context.getString(R.string.guide_brand)) }
            append(" · ").append(words)
        }
        // A narrow note takes more lines, but fits into more gaps.
        for (width in listOf(270, 200, 140)) {
            note.measure(MeasureSpec.makeMeasureSpec(ui.dp(width).coerceAtMost(room.safe.width()), MeasureSpec.AT_MOST),
                MeasureSpec.UNSPECIFIED)
            if (note.lineCount > 4) return false
            val spot = room.spot(note.measuredWidth, note.measuredHeight) ?: continue
            note.layoutParams = LayoutParams(spot.width(), spot.height(), Gravity.TOP or Gravity.LEFT).apply {
                setMargins(spot.left, spot.top, 0, 0)
            }
            note.isVisible = true
            return true
        }
        return false
    }

    fun avoid(controls: Rect) {
        this.controls.set(controls)
        invalidate()
    }

    override fun dispatchDraw(canvas: Canvas) = canvas.withSave {
        clipOutRect(controls)
        super.dispatchDraw(canvas)
    }

    fun clear() {
        ink.clear()
        note.isVisible = false
        isVisible = false
    }
}
