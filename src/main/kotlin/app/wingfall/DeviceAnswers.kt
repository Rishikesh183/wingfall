package app.wingfall

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import android.text.SpannableString
import android.text.Spanned
import android.text.format.DateFormat
import android.text.format.Formatter
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Date
import java.util.Locale

/** Things the phone can answer about itself, and the exact ways to ask for each. */
internal enum class DeviceQuestion(english: String, indian: String) {
    BATTERY(
        "battery; battery level; battery percentage; what is my battery level; what is my battery percentage; " +
            "how much battery is left; how much battery is remaining; how much battery do i have; " +
            "how much battery do i have left",
        "बैटरी कितनी है; बैटरी कितनी बची है; బ్యాటరీ ఎంత ఉంది; ఛార్జింగ్ ఎంత ఉంది"
    ),
    CHARGING(
        "charging status; is my phone charging; is it charging; am i charging",
        "क्या फ़ोन चार्ज हो रहा है; फोन चार्ज हो रहा है; ఫోన్ ఛార్జ్ అవుతోందా"
    ),
    STORAGE(
        "free space; free storage; available storage; how much storage is free; how much storage is left; " +
            "how much space is left; how much free space do i have; how much free storage do i have; " +
            "how much storage do i have left",
        "कितनी जगह बची है; कितना स्टोरेज बचा है; ఎంత స్టోరేజ్ ఉంది; ఎంత స్పేస్ ఉంది"
    ),
    UPTIME(
        "uptime; phone uptime; time since boot; how long since boot; how long has my phone been on; " +
            "how long has my phone been running",
        "फ़ोन कब से चालू है; ఫోన్ ఎప్పటి నుంచి ఆన్‌లో ఉంది"
    ),
    ANDROID(
        "android version; what is my android version; what android version do i have; " +
            "what android version am i running; what version of android do i have; " +
            "what version of android am i running",
        "कौन सा एंड्रॉयड है; ఏ ఆండ్రాయిడ్ వెర్షన్"
    ),
    TIME(
        "time; current time; local time; what is the time; what time is it; what time is it now",
        "कितने बजे हैं; समय क्या है; टाइम क्या हुआ है; టైం ఎంత; టైమ్ ఎంత; సమయం ఎంత; ఇప్పుడు టైం ఎంత"
    ),
    DATE(
        "date; today's date; what is the date; what is the date today; what is today's date; what date is it; " +
            "what day is it; what day is it today; what day of the week is it",
        "आज क्या तारीख है; आज कौन सी तारीख है; आज कौन सा दिन है; ఈరోజు తేదీ ఎంత; ఈరోజు ఏ రోజు; ఈ రోజు ఏ వారం"
    );

    val wordings = english.split("; ") + indian.split("; ")
}

private val wordingOf = DeviceQuestion.entries.flatMap { about -> about.wordings.map { it to about } }.toMap()
private val spaceLeft = Regex(
    """(?:please )?(?:(?:tell me|check|see) )?how much (?:free )?(?:space|storage) """ +
        """(?:do i have left|is (?:available|free|left|remaining))(?: on (?:(?:my|the|this) )?(?:device|phone))?"""
)
private val manySpaces = Regex(" {2,}")

internal fun deviceQuestion(text: String): DeviceQuestion? {
    if (text.length !in 1..96 || text.any(Char::isISOControl)) return null
    val asked = text.trim(' ').trimEnd('.', '?', '।').trimEnd(' ')
    val question = manySpaces.replace(asked.lowercase(), " ").replace('’', '\'').replace("what's ", "what is ")
    return wordingOf[question] ?: DeviceQuestion.STORAGE.takeIf { spaceLeft.matches(question) }
}

private val betweenQuestions = Regex("""\s*(?:, and |,| and | & )\s*""", RegexOption.IGNORE_CASE)

/** Every question in [text], if the phone can answer all of them by itself. Otherwise none. */
internal fun deviceQuestions(text: String): List<DeviceQuestion> {
    deviceQuestion(text)?.let { return listOf(it) }
    val parts = text.trim().removePrefix("Tell me ").removePrefix("tell me ").split(betweenQuestions)
    if (parts.size !in 2..4) return emptyList()
    val asked = parts.map { deviceQuestion(it) ?: deviceQuestion("what is ${it.trim()}") ?: return emptyList() }
    return asked.distinct()
}

/** The whole answer for a sum, a conversion or a question about this phone. Null means ask elsewhere. */
internal fun builtInAnswer(context: Context, text: String): String? = mathAnswer(text) ?: deviceAnswer(context, text)

internal fun mathAnswer(text: String): String? = convertUnits(text) ?: calculate(text)

/** Colours the line that matters: the first one and, for meeting times, the one with the arrow. */
internal fun answerText(answer: String, color: Int) = SpannableString(answer).apply {
    var start = 0
    for (line in answer.split('\n')) {
        val end = start + line.length
        if (start == 0 || line.startsWith("→ ")) {
            setSpan(ForegroundColorSpan(color), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (line.length <= 32) setSpan(RelativeSizeSpan(1.25f), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        start = end + 1
    }
}

internal fun deviceAnswer(context: Context, text: String): String? {
    val questions = deviceQuestions(text)
    if (questions.isEmpty()) return worldClockAnswer(text, Instant.now())
    return questions.joinToString("\n") { context.answer(it) ?: context.getString(R.string.device_unavailable) }
}

private val Context.locale: Locale get() = resources.configuration.locales[0]

private fun Context.answer(question: DeviceQuestion): String? = try {
    when (question) {
        DeviceQuestion.BATTERY -> batteryState()?.let {
            batteryPercent(it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1), it.getIntExtra(BatteryManager.EXTRA_SCALE, -1))
        }?.let { getString(R.string.device_battery, it) }
        DeviceQuestion.CHARGING -> batteryState()
            ?.let { chargingMessage(it.getIntExtra(BatteryManager.EXTRA_STATUS, -1)) }?.let(::getString)
        DeviceQuestion.STORAGE -> StatFs(Environment.getDataDirectory().path).availableBytes.takeIf { it >= 0 }
            ?.let { getString(R.string.device_storage, Formatter.formatFileSize(this, it)) }
        DeviceQuestion.UPTIME ->
            getString(R.string.device_uptime, durationInWords(SystemClock.elapsedRealtime() / 1000, locale))
        DeviceQuestion.ANDROID -> Build.VERSION.RELEASE.takeUnless { it.isBlank() || it == Build.UNKNOWN }
            ?.let { getString(R.string.device_android, it) }
        DeviceQuestion.TIME -> DateFormat.getTimeFormat(this).format(Date())
        DeviceQuestion.DATE ->
            DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL).withLocale(locale).format(LocalDate.now())
    }
} catch (_: SecurityException) {
    null
} catch (_: IllegalArgumentException) {
    null
}

/** Android keeps the last battery report, so no receiver has to stay registered. */
private fun Context.batteryState(): Intent? = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    ?.takeIf { it.getBooleanExtra(BatteryManager.EXTRA_PRESENT, false) }

internal fun batteryPercent(level: Int, scale: Int): Int? =
    if (scale > 0 && level in 0..scale) ((200L * level + scale) / (2L * scale)).toInt() else null

internal fun chargingMessage(status: Int): Int? = when (status) {
    BatteryManager.BATTERY_STATUS_FULL -> R.string.device_charged
    BatteryManager.BATTERY_STATUS_CHARGING -> R.string.device_charging
    BatteryManager.BATTERY_STATUS_NOT_CHARGING, BatteryManager.BATTERY_STATUS_DISCHARGING -> R.string.device_not_charging
    else -> null
}

private fun durationInWords(seconds: Long, locale: Locale): String {
    val amounts = listOf(
        MeasureUnit.DAY to seconds / 86_400, MeasureUnit.HOUR to seconds / 3_600 % 24,
        MeasureUnit.MINUTE to seconds / 60 % 60
    ).filter { it.second > 0 }.ifEmpty { listOf(MeasureUnit.SECOND to seconds) }
    return MeasureFormat.getInstance(locale, MeasureFormat.FormatWidth.WIDE)
        .formatMeasures(*amounts.map { (unit, amount) -> Measure(amount, unit) }.toTypedArray())
}
