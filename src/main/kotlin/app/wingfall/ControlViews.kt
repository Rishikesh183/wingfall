package app.wingfall

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.text.InputType
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.TypefaceSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/** Draw behind the bars, and keep the screen out of recordings unless the user allowed it. */
internal fun Activity.prepareDriftWindow(credentials: Boolean = false) {
    window.applyCapturePolicy(credentials)
    // Android 15 already does this.
    @Suppress("DEPRECATION")
    if (Build.VERSION.SDK_INT < 35) window.setDecorFitsSystemWindows(false)
}

/** The drift line: a short stroke of water under every heading. */
private class DriftRule(private val density: Float, from: Int, to: Int) : Drawable() {
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 2.6f * density
        shader = LinearGradient(0f, 0f, 96 * density, 0f, from, to, Shader.TileMode.CLAMP)
    }
    private val wave = Path()

    override fun draw(canvas: Canvas) {
        wave.rewind()
        for (step in 0..32) {
            val x = bounds.left + (2 + step * 2.9f) * density
            val y = bounds.exactCenterY() + 3.2f * density * sin(step / 32.0 * 6 * PI).toFloat() * (1f - step / 44f)
            if (step == 0) wave.moveTo(x, y) else wave.lineTo(x, y)
        }
        canvas.drawPath(wave, stroke)
    }

    override fun setAlpha(alpha: Int) { stroke.alpha = alpha }
    override fun setColorFilter(filter: ColorFilter?) { stroke.colorFilter = filter }
    @Deprecated("Still abstract in Android")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** The parts every Wingfall screen and floating card is made from. */
internal class ControlViews(val context: Context) {
    private val floating = context !is Activity
    val ink = context.getColor(if (floating) R.color.drift_night else R.color.drift_paper)
    val mint = context.getColor(R.color.drift_iris)
    val muted = context.getColor(R.color.drift_subtle)
    val surface = context.getColor(R.color.drift_mist)
    val card = context.getColor(R.color.drift_card)
    val coral = context.getColor(R.color.drift_coral)
    val rose = context.getColor(R.color.drift_night_rose)
    val primaryText = context.getColor(R.color.drift_foam)
    val stroke = context.getColor(R.color.drift_stroke)
    val font: Typeface by lazy { context.resources.getFont(R.font.drift_sans) }
    val strong: Typeface by lazy { Typeface.create(font, 600, false) }
    val config = context.resources.configuration
    val compact = config.screenWidthDp < 350 || config.fontScale > 1.25f
    private val density = context.resources.displayMetrics.density

    fun dp(size: Int) = (size * density).roundToInt()

    /** Centres the content on wide screens. */
    fun pageMargin(width: Int = 540) = dp(((config.screenWidthDp - width) / 2).coerceAtLeast(if (compact) 16 else 20))

    fun shape(color: Int, radius: Int = 16) = GradientDrawable().apply {
        cornerRadius = radius * density
        setColor(color)
    }

    fun ripple(color: Int, radius: Int = 18): RippleDrawable {
        val touch = if (Color.luminance(color) > 0.4f) 0x33052028 else 0x2EFFFFFF
        return RippleDrawable(ColorStateList.valueOf(touch), shape(color, radius), shape(Color.WHITE, radius))
    }

    /** Dark on bright fills, light on dark ones, so no button can become unreadable. */
    fun textOn(color: Int) = when {
        color == surface -> mint
        Color.luminance(color) > 0.3f -> 0xFF04212A.toInt()
        else -> primaryText
    }

    // --- layout

    fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    fun LinearLayout.line(view: View, gap: Int = 8) = addView(view,
        LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(gap) })

    fun LinearLayout.row(vararg cells: View, gap: Int = 8, stack: Boolean = false) {
        val holder = LinearLayout(context).apply {
            orientation = if (stack) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            isBaselineAligned = false
            gravity = Gravity.CENTER_VERTICAL
        }
        for (cell in cells) {
            val space = if (holder.childCount == 0) 0 else dp(8)
            holder.addView(cell, if (stack) LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = space }
                else LinearLayout.LayoutParams(0, if (cell is Button) MATCH_PARENT else WRAP_CONTENT, 1f).apply { marginStart = space })
        }
        line(holder, gap)
    }

    /** A raised card with its own padding. */
    fun panel(body: LinearLayout.() -> Unit) = column().apply {
        val inset = dp(if (compact) 14 else 18)
        setPadding(inset, inset, inset, inset)
        background = shape(card, 26).apply { setStroke(dp(1), stroke) }
        body()
    }

    /** Rows that belong together, on one card with a hairline between them. */
    fun LinearLayout.group(body: LinearLayout.() -> Unit) = line(column().apply {
        background = shape(card, 24).apply { setStroke(dp(1), stroke) }
        clipToOutline = true
        dividerDrawable = shape(stroke, 0).apply { setSize(dp(1), dp(1)) }
        dividerPadding = dp(18)
        showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
        body()
    }, 10)

    fun page(maxWidth: Int = 540, body: LinearLayout.() -> Unit) = ScrollView(context).apply {
        background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(context.getColor(R.color.drift_deep), ink, ink))
        isFillViewport = true
        // Stops the first text field from opening the keyboard by itself.
        isFocusableInTouchMode = true
        keepClearOfBars()
        val side = pageMargin(maxWidth)
        addView(column().apply {
            setPadding(side, dp(14), side, dp(28))
            body()
        }, MATCH_PARENT, WRAP_CONTENT)
    }

    fun View.keepClearOfBars() = setOnApplyWindowInsetsListener { view, insets ->
        val edge = insets.getInsets(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
        view.setPadding(edge.left, edge.top, edge.right, edge.bottom)
        insets
    }

    fun LinearLayout.header(name: Int, back: () -> Unit) {
        line(iconButton(R.drawable.drift_back, R.string.drift_back, card).apply {
            setOnClickListener { back() }
        }.let { arrow ->
            LinearLayout(context).apply { addView(arrow, dp(48), dp(48)) }
        }, 0)
        line(title(name, if (compact) 26 else 32), 16)
        addView(View(context).apply { background = DriftRule(density, mint, coral) },
            LinearLayout.LayoutParams(dp(104), dp(12)).apply { topMargin = dp(4) })
    }

    fun LinearLayout.section(name: Int) = line(title(name, 13).apply {
        setTextColor(coral)
        letterSpacing = 0.06f
    }, 28)

    // --- text

    fun label(id: Int = 0, size: Int = 16, color: Int = muted) = TextView(context).apply {
        if (id != 0) setText(id)
        textSize = size.toFloat()
        typeface = font
        setTextColor(color)
        setLineSpacing(0f, 1.14f)
        isSaveEnabled = false
    }

    fun title(id: Int, size: Int = 22) = label(id, size, primaryText).apply {
        typeface = strong
        setLineSpacing(0f, 1f)
        letterSpacing = -0.012f
        isAccessibilityHeading = true
    }

    /** A name in bold with a quieter explanation below it. */
    fun itemText(name: Int, detail: CharSequence): CharSequence = SpannableStringBuilder().apply {
        append(context.getString(name))
        setSpan(TypefaceSpan(strong), 0, length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        val start = length
        append('\n').append(detail)
        setSpan(ForegroundColorSpan(muted), start, length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        setSpan(RelativeSizeSpan(0.87f), start, length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    // --- controls. None of them accept a touch while another app covers the screen.

    private fun <T : View> T.guarded(id: Int = View.NO_ID) = apply {
        this.id = id
        isSaveEnabled = false
        filterTouchesWhenObscured = true
        stateListAnimator = null
    }

    fun button(title: Int, id: Int = View.NO_ID, color: Int = surface) = Button(context).guarded(id).apply {
        setText(title)
        isAllCaps = false
        typeface = strong
        textSize = 15.5f
        minWidth = dp(48)
        minHeight = dp(50)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        setTextColor(textOn(color))
        background = ripple(color, if (floating) 17 else 25)
    }

    fun icon(icon: Int, tint: Int = primaryText): Drawable =
        checkNotNull(context.getDrawable(icon)).mutate().apply { setTint(tint) }

    fun iconButton(glyph: Int, description: Int, color: Int, tint: Int = primaryText) = ImageButton(context).guarded().apply {
        contentDescription = context.getString(description)
        minimumWidth = dp(48)
        minimumHeight = dp(48)
        setPadding(dp(12), dp(12), dp(12), dp(12))
        setImageDrawable(icon(glyph, if (tint == primaryText) textOn(color) else tint))
        background = ripple(color, 24)
    }

    fun option(name: Int, detail: Int, icon: Int, arrow: Int, id: Int = View.NO_ID) = button(name, id, card).apply {
        typeface = font
        textSize = if (compact) 15f else 16.5f
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setLineSpacing(0f, 1.14f)
        val inset = dp(if (compact) 13 else 17)
        setPadding(inset, dp(15), inset, dp(15))
        text = itemText(name, context.getText(detail))
        compoundDrawablePadding = dp(if (compact) 11 else 15)
        setCompoundDrawablesRelativeWithIntrinsicBounds(icon(icon, mint), null, icon(arrow, muted), null)
        background = ripple(card, 22)
    }

    fun field(hint: Int, id: Int) = EditText(context).guarded(id).apply {
        setHint(hint)
        isSingleLine = true
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        // Requests can be private, so the keyboard should not learn from them.
        imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO
        typeface = font
        textSize = 16.5f
        minHeight = dp(54)
        setTextColor(primaryText)
        setHintTextColor(muted)
        setPadding(dp(16), dp(11), dp(16), dp(11))
        background = shape(surface, 18).apply { setStroke(dp(1), stroke) }
    }

    fun check(title: Int, id: Int) = CheckBox(context).guarded(id).apply {
        setText(title)
        typeface = font
        textSize = 15f
        minHeight = dp(48)
        setTextColor(muted)
        buttonTintList = ColorStateList.valueOf(mint)
    }
}
