package app.wingfall

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/** The rounded glass shape that every floating bar shares. [slim] shows less of it than can be touched. */
internal fun Context.pillGlass(slim: Boolean = false): Drawable {
    val dp = resources.displayMetrics.density
    val glass = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
        intArrayOf(getColor(R.color.drift_night_surface), getColor(R.color.drift_night))).apply {
        cornerRadius = 40 * dp
        setStroke(dp.roundToInt().coerceAtLeast(1), 0x664FE3CF)
    }
    val side = if (slim) (10 * dp).roundToInt() else 0
    val edge = ((if (slim) 8 else 2) * dp).roundToInt()
    return InsetDrawable(glass, side, edge, side, edge)
}

internal fun TextView.pillText() {
    val dp = resources.displayMetrics.density
    typeface = Typeface.create(resources.getFont(R.font.drift_sans), 520, false)
    textSize = 14f
    isSingleLine = true
    minHeight = (48 * dp).roundToInt()
    gravity = Gravity.START or Gravity.CENTER_VERTICAL
    background = null
    setTextColor(Color.WHITE)
    setHintTextColor(context.getColor(R.color.drift_night_muted))
    val pad = (10 * dp).roundToInt()
    setPaddingRelative((15 * dp).roundToInt(), pad, 0, pad)
}

/** One line to type a command into, with the microphone and send sharing the last place. */
internal class CommandPill(context: Context) : LinearLayout(context) {
    private val touch = (48 * resources.displayMetrics.density).roundToInt()
    var options: () -> Unit = {}

    val input = EditText(context).apply {
        pillText()
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        // Commands may be private. Nothing here should be learned, filled in or saved.
        imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        importantForContentCapture = IMPORTANT_FOR_CONTENT_CAPTURE_NO
        importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO
        isSaveEnabled = false
        filterTouchesWhenObscured = true
    }
    val more = glyph(R.id.screen_options, R.drawable.pill_options, R.string.pill_options)
    val speak = glyph(R.id.screen_voice, R.drawable.drift_mic, R.string.speak)
    val submit = glyph(R.id.screen_submit, R.drawable.drift_send, R.string.find)

    init {
        gravity = Gravity.CENTER_VERTICAL
        isBaselineAligned = false
        background = context.pillGlass()
        elevation = 3 * resources.displayMetrics.density
        addView(more, touch, touch)
        addView(input, LayoutParams(0, WRAP_CONTENT, 1f))
        addView(speak, touch, touch)
        addView(submit, touch, touch)
        more.visibility = GONE
        more.setOnClickListener { options() }
        speak.opensOptionsWhenHeld()
        submit.opensOptionsWhenHeld()
        refresh()
    }

    private fun glyph(viewId: Int, picture: Int, name: Int) = ImageButton(context).apply {
        id = viewId
        setImageResource(picture)
        contentDescription = context.getString(name)
        val circle = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.WHITE)
        }
        background = RippleDrawable(ColorStateList.valueOf(0x554FE3CF), null, InsetDrawable(circle, touch / 12))
        setPadding(0, 0, 0, 0)
        filterTouchesWhenObscured = true
    }

    private fun View.opensOptionsWhenHeld() {
        setOnLongClickListener {
            options()
            true
        }
        accessibilityDelegate = object : AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_LONG_CLICK,
                    host.context.getString(R.string.pill_options)))
            }
        }
    }

    fun refresh(showActions: Boolean = true) {
        val typed = !input.text.isNullOrBlank()
        submit.visibility = if (showActions && typed) VISIBLE else GONE
        speak.visibility = if (showActions && !typed) VISIBLE else GONE
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // The options button already leaves space at the start.
        val start = if (more.visibility == VISIBLE) 0 else touch / 3
        with(input) { if (paddingStart != start) setPaddingRelative(start, paddingTop, paddingEnd, paddingBottom) }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
