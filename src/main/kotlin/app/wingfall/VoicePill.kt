package app.wingfall

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.doOnPreDraw
import kotlin.properties.Delegates
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/** Shown while the microphone is on: the orb, what is being heard, and a way to stop at once. */
internal class VoicePill(context: Context) : LinearLayout(context), LocalVoice.Feedback {
    /** What each step shows. [slim] is the small resting shape used once the user knows it is listening. */
    private enum class Step(val orb: Boolean, val meter: Boolean, val slim: Boolean) {
        OPENING(false, true, false), SPEAK(true, true, false), RESTING(true, false, true), WORKING_OUT(false, false, false)
    }

    /** The user would rather type. */
    var type = {}
    var cancel = {}
    var resized = {}
    var options: (() -> Unit)? = null

    private val dp = resources.displayMetrics.density
    private fun dp(size: Int) = (size * dp).roundToInt()
    private val touch = dp(48)
    /** What a live call shows instead of the usual messages. */
    private var liveLabel: String? = null

    private fun <T : View> T.part(name: Int, says: Int? = null, pressed: () -> Unit): T {
        id = name
        if (says != null) contentDescription = context.getString(says)
        setOnClickListener { pressed() }
        // Nothing heard is kept, and no other app can lie over a button.
        isSaveEnabled = false
        filterTouchesWhenObscured = true
        return this
    }

    private val words = TextView(context).part(R.id.pill_message) { type() }.apply {
        pillText()
        ellipsize = TextUtils.TruncateAt.END
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val meter = WaveMeter(context).apply { id = R.id.pill_meter }
    private val stop = StopNow(context).part(R.id.pill_stop, R.string.pill_stop) { cancel() }
    private val orb = DriftButton(context).part(R.id.pill_logo, R.string.pill_type) { type() }.apply { mood = DriftMood.LISTENING }
    private val more = ImageButton(context).part(R.id.pill_options, R.string.pill_options) { options?.invoke() }.apply {
        val dot = GradientDrawable().apply {
            setColor(context.getColor(R.color.drift_night_surface))
            shape = GradientDrawable.OVAL
        }
        // A small dot, but as easy to hit as any other button.
        background = InsetDrawable(dot, touch / 4)
        setPadding(0, 0, 0, 0)
        setImageResource(R.drawable.pill_options)
    }

    private val above = FrameLayout(context).apply {
        addView(orb, FrameLayout.LayoutParams(touch, touch, Gravity.CENTER))
        addView(more, FrameLayout.LayoutParams(touch, touch, Gravity.END))
    }
    private val bar = LinearLayout(context).apply {
        isBaselineAligned = false
        gravity = Gravity.CENTER_VERTICAL
        elevation = 3 * dp
        addView(words, LayoutParams(0, WRAP_CONTENT, 1f))
        addView(meter, dp(20), touch / 2)
        addView(stop, touch, touch)
    }

    // Wide enough for every message, so Stop stays under the finger as they change.
    private val fullWidth = run {
        fun needs(text: Int, withMeter: Boolean) =
            words.paint.measureText(context.getString(text)).roundToInt() + if (withMeter) dp(20) else 0
        maxOf(dp(240), words.paddingStart + dp(53) + maxOf(needs(R.string.pill_starting, true),
            needs(R.string.pill_talk, true), needs(R.string.pill_finishing, false)))
    }
    var preferredWidth = fullWidth
        private set

    private val rest = Runnable {
        // Not while a finger or a screen reader is on it.
        if (words.isPressed || stop.isPressed || words.isAccessibilityFocused) return@Runnable
        say(R.string.pill_listening)
        show(Step.RESTING)
    }

    init {
        importantForContentCapture = IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        addView(above, 3 * touch, touch)
        addView(bar, MATCH_PARENT, WRAP_CONTENT)
        visibility = GONE
    }

    private fun say(text: Int) {
        words.text = liveLabel ?: context.getString(text)
    }

    fun begin(live: String? = null) {
        reset()
        liveLabel = live
        say(R.string.pill_starting)
        visibility = VISIBLE
        show(Step.OPENING)
    }

    override fun ready() {
        say(R.string.pill_talk)
        show(Step.SPEAK)
        postDelayed(rest, 1_100)
    }

    fun partial(text: String) {
        removeCallbacks(rest)
        words.text = text
        if (meter.visibility != VISIBLE) show(Step.SPEAK)
    }

    override fun processing() {
        removeCallbacks(rest)
        say(R.string.pill_finishing)
        show(Step.WORKING_OUT)
    }

    override fun level(rmsDb: Float) {
        // Speech recognisers report about -2 to 10 dB.
        val loud = if (rmsDb.isFinite()) ((rmsDb + 2) / 12).coerceIn(0f, 1f) else 0f
        orb.level = loud
        meter.loudness = loud
    }

    fun endLive() {
        liveLabel = null
    }

    fun reset() {
        removeCallbacks(rest)
        liveLabel = null
        words.text = ""
        orb.level = 0f
        meter.loudness = 0f
        above.animate().cancel()
        above.alpha = 1f
        visibility = GONE
    }

    private fun show(step: Step) {
        val surfacing = step.orb && above.visibility != VISIBLE
        above.visibility = if (step.orb) VISIBLE else GONE
        more.visibility = if (options == null) GONE else VISIBLE
        meter.opening = step == Step.OPENING
        meter.visibility = if (step.meter) VISIBLE else GONE

        bar.background = context.pillGlass(step.slim)
        // Android adds the empty edge of the shape as padding, and the small pill would grow by it.
        bar.setPadding(0, 0, 0, 0)
        words.textSize = if (step.slim) 12f else 14f
        words.setPaddingRelative(dp(if (step.slim) 22 else 15), dp(10), 0, dp(10))
        val inset = dp(if (step.slim) 15 else 12)
        stop.setPadding(inset, inset, inset, inset)

        val width = if (step.slim) words.paint.measureText(words.text.toString()).roundToInt() + dp(72) else MATCH_PARENT
        bar.layoutParams = LayoutParams(width, WRAP_CONTENT)
        preferredWidth = if (step.slim) maxOf(width, dp(144)) else fullWidth
        if (surfacing && ValueAnimator.areAnimatorsEnabled()) {
            above.alpha = 0.5f
            above.animate().alpha(1f).setDuration(160).start()
        }
        resized()
    }

    /** Runs [start] only after the stop button has been drawn, or [unavailable] if it can't be. */
    fun afterStopIsVisible(start: () -> Unit, unavailable: () -> Unit) {
        doOnPreDraw {
            post { if (isShown && stop.isShown && stop.width > 0) start() else unavailable() }
        }
    }

    override fun onDetachedFromWindow() {
        reset()
        super.onDetachedFromWindow()
    }
}

/** Stops on touch and not on release, because whatever is said next must not be heard. */
@SuppressLint("AppCompatCustomView")
private class StopNow(context: Context) : ImageButton(context) {
    init {
        background = null
        scaleType = ImageView.ScaleType.FIT_CENTER
        setImageResource(R.drawable.drift_stop)
        setColorFilter(context.getColor(R.color.drift_night_rose))
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) performClick()
        return true
    }
}

/** A line of water that rises with the voice. While the microphone opens, a drop runs along it. */
private class WaveMeter(context: Context) : View(context) {
    private val dp = resources.displayMetrics.density
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 2 * dp
        color = context.getColor(R.color.drift_night_accent)
    }
    private val drop = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() }
    private val path = Path()
    var opening by Delegates.observable(false) { _, _, _ -> invalidate() }
    var loudness by Delegates.observable(0f) { _, _, _ -> invalidate() }

    override fun onDraw(canvas: Canvas) {
        val moving = ValueAnimator.areAnimatorsEnabled()
        val now = if (moving) SystemClock.uptimeMillis() % 60_000 else 0L
        val rise = (if (opening) 2f else 1f + 8f * loudness) * dp
        val left = 2 * dp
        val span = width - 4 * dp
        fun height(part: Float) = height / 2f + rise * sin(part * 3 * PI - now / 130.0).toFloat() * sin(part * PI).toFloat()
        path.rewind()
        for (step in 0..14) {
            val part = step / 14f
            if (step == 0) path.moveTo(left, height(part)) else path.lineTo(left + span * part, height(part))
        }
        canvas.drawPath(path, stroke)
        if (!opening) return
        val part = now % 900 / 900f
        canvas.drawCircle(left + span * part, height(part), 2.6f * dp, drop)
        if (moving) postInvalidateDelayed(33)
    }
}
