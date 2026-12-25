package app.wingfall

import java.time.LocalDate
import java.time.format.DateTimeParseException

/* Commands understood on the phone, without a model. */

private const val LONGEST_TIMER = 24 * 60 * 60

sealed interface Command {
    /** Open whatever is called [name], if it is on the screen or installed. */
    data class Open(val name: String) : Command
    /** Point at [name] without touching it. */
    data class Guide(val name: String) : Command
    data class Launch(val destination: PhoneTask) : Command
    data class Timer(val seconds: Int) : Command {
        init {
            require(seconds in 1..LONGEST_TIMER)
        }
    }
    data object FollowUp : Command
    data object Stop : Command
}

/** Keeps the parsed command with its text, so several checks do not parse it again. */
internal class ParsedRequest(val text: String) {
    val command = parseCommand(text)
}

private val stopWords = setOf("stop", "cancel", "never mind")
private val followUps = setOf("open it", "open that")

fun parseCommand(text: String): Command? {
    if (text.length > 256 || text.any(Char::isISOControl)) return null
    val phrase = bareRequest(text)
    val key = phrase.lowercase()
    if (key in stopWords) return Command.Stop
    if (key in followUps) return Command.FollowUp
    timerIn(key)?.let { return it }
    placeToFind(phrase)?.let { place -> return if (validPlace(place)) Command.Launch(MapSearch(place)) else null }
    webSearch(phrase)?.let { return Command.Launch(it) }

    phrase.afterAny("open ", "launch ")?.let { return openRequest(it.trim()) }
    val name = wantedName(phrase)?.trim() ?: return localCommand(text)
    return if (name.lowercase() in settingsLabels) Command.Guide(name) else requestedLabel(name)?.let { Command.Guide(it) }
}

private fun openRequest(target: String): Command? {
    val name = target.lowercase()
    destinationCalled(name)?.let { return Command.Launch(it) }
    val calendar = calendarStart.matchAt(target, 0)
    if (calendar != null) return calendarDay(target.drop(calendar.value.length).trim())
    return requestedLabel(target)?.let { Command.Open(it) }
}

/** The name in "where is …" or "find …". */
private fun wantedName(phrase: String): String? =
    phrase.afterAny("where is ", "where's ", "find ", "show me ")

private fun String.afterAny(vararg starts: String) =
    starts.firstOrNull { startsWith(it, ignoreCase = true) }?.let { drop(it.length) }

private val politeStart = Regex("""(?:please|can you|could you) +""", RegexOption.IGNORE_CASE)

private fun String.withoutPoliteStart() = drop(politeStart.matchAt(this, 0)?.value?.length ?: 0)

private fun bareRequest(text: String) = text.trim().trimEnd('.', '!', '?').trimEnd().withoutPoliteStart()

// ---- Pages and apps

private val destinationByName = Destination.entries
    .flatMap { page -> (page.aliases + page.title.lowercase()).map { it to page } }.toMap()
private val englishSection = Regex("""(.+) (?:page|section) in (?:(?:phone|system|android) )?settings""")

private fun destinationCalled(name: String): Destination? {
    destinationByName[name]?.let { return it }
    val plain = listOf("the ", "my ").firstOrNull(name::startsWith)?.let(name::removePrefix) ?: name
    destinationByName[plain]?.let { return it }

    // "Camera app" is the camera, but "display app" is not a settings page.
    if (plain.endsWith(" app")) {
        return destinationByName[plain.removeSuffix(" app")]?.takeIf { it == Destination.SETTINGS || !it.isSettingsPage }
    }
    val section = englishSection.matchEntire(plain)?.let { it.groupValues[1] + " settings" }
    return destinationByName[section]?.takeIf { it != Destination.SETTINGS && it.isSettingsPage }
}

// ---- Maps

/** Null when this is not a map search. The place itself still has to be checked. */
private fun placeToFind(phrase: String): String? {
    val place = phrase.afterAny("search maps for ")
        ?: phrase.afterAny("search for ")?.takeIf { it.endsWith(" on maps", ignoreCase = true) }?.dropLast(8)
    return place?.takeIf { it.isNotEmpty() }?.trim()
}

internal fun isMapRequest(text: String) =
    text.length <= 256 && placeToFind(text.trim().withoutPoliteStart()) != null

// ---- Calendar

private val calendarStart = Regex("""(?:the )?calendar (?:(?:for|on) )?""", RegexOption.IGNORE_CASE)
private val writtenDay = Regex("""\d{4}-\d{2}-\d{2}""")

private fun calendarDay(text: String): Command? {
    val date = try {
        LocalDate.parse(text.takeIf(writtenDay::matches) ?: return null)
    } catch (_: DateTimeParseException) {
        return null
    }
    return if (date.year > 0) Command.Launch(CalendarDay(date)) else null
}

// ---- Timers

private val englishUnits = mapOf(
    "seconds" to 1, "second" to 1, "secs" to 1, "sec" to 1, "minutes" to 60, "minute" to 60, "mins" to 60, "min" to 60,
    "hours" to 3600, "hour" to 3600, "hrs" to 3600, "hr" to 3600, "s" to 1, "m" to 60, "h" to 3600
)

private fun timerIn(phrase: String): Command.Timer? {
    val seconds = when {
        "timer" in phrase -> englishTimer(phrase)
        else -> null
    } ?: return null
    return if (seconds in 1..LONGEST_TIMER) Command.Timer(seconds) else null
}

private fun englishTimer(phrase: String): Int? {
    val afterVerb = phrase.afterAny("set ", "start ")
    val body = afterVerb?.removePrefix("a ") ?: phrase
    if (body.startsWith("timer ")) {
        val length = body.drop(6).removePrefix("for ")
        return if (length == "half an hour") 1800 else englishSeconds(length)
    }
    if (afterVerb == null || !body.endsWith(" timer")) return null
    val length = body.dropLast(6)
    return if (length == "half hour" || length == "half-hour") 1800 else englishSeconds(length)
}

/** "5m", "5 minutes", "five-minute" or "twenty five minutes". */
private fun englishSeconds(text: String): Int? {
    val (unit, size) = englishUnits.entries.firstOrNull { text.endsWith(it.key) } ?: return null
    val before = text.removeSuffix(unit)
    val amount = if (before.endsWith(' ') || before.endsWith('-')) before.dropLast(1) else before
    if (amount.isNotEmpty() && amount.all { it in '0'..'9' }) return count(amount)?.times(size)
    if (amount == before || amount.any { it !in 'a'..'z' && it !in " -" }) return null
    return numberWords[amount.replace('-', ' ')]?.toInt()?.times(size)
}

private fun count(digits: String) = digits.takeIf { it.length <= 5 && it[0] != '0' }?.toInt()

// ---- The guide

/** Rows in Android Settings whose own names contain a word like "and". */
internal val settingsLabels = setOf(
    "network & internet", "network and internet", "wi‑fi",
    "sound & vibration", "sound and vibration",
    "date & time", "date and time",
    "security & privacy", "security and privacy"
)

internal fun guideCommand(text: CharSequence): Command? =
    text.takeIf { it.length in 1..120 }?.toString()?.takeUnless(::isAppRequest)?.let(::parseCommand)
