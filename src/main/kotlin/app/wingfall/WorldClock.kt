package app.wingfall

import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/* The time in another city, and what a time in one city is in another. No network needed. */

private class City(val zone: ZoneId, val name: String) {
    fun show(time: ZonedDateTime) = "$name · ${time.format(shown)}"
}

private val shown = DateTimeFormatter.ofPattern("HH:mm 'UTC'xxxxx\nEEEE, MMMM d, uuuu", Locale.ENGLISH)

/** Zone: cities, each with its other names. The first city also answers to the name of the zone. */
private const val CITY_TABLE = """
UTC: UTC/UTC/Coordinated Universal Time
Africa/Cairo: Cairo
Africa/Johannesburg: Johannesburg
Africa/Lagos: Lagos
Africa/Nairobi: Nairobi
America/Argentina/Buenos_Aires: Buenos Aires
America/Chicago: Chicago
America/Denver: Denver
America/Edmonton: Edmonton, Calgary
America/Halifax: Halifax
America/Los_Angeles: Los Angeles, San Francisco, Seattle
America/Mexico_City: Mexico City
America/New_York: New York/New York City, Boston
America/Phoenix: Phoenix
America/Sao_Paulo: São Paulo/Sao Paulo
America/Toronto: Toronto, Montreal/Montréal, Ottawa
America/Vancouver: Vancouver
America/Winnipeg: Winnipeg
Asia/Bangkok: Bangkok
Asia/Dubai: Dubai
Asia/Hong_Kong: Hong Kong
Asia/Kathmandu: Kathmandu
Asia/Kolkata: Mumbai/Bombay/मुंबई/ముంబై, New Delhi/Delhi/दिल्ली/ఢిల్లీ, Hyderabad/हैदराबाद/హైదరాబాద్, Bengaluru/Bangalore/बेंगलुरु/బెంగళూరు, Chennai/चेन्नई/చెన్నై, Kolkata/कोलकाता/కోల్‌కతా, Visakhapatnam/Vizag/విశాఖపట్నం, Vijayawada/విజయవాడ, India/भारत/ఇండియా
Asia/Manila: Manila
Asia/Seoul: Seoul
Asia/Shanghai: Shanghai, Beijing, Guangzhou, Shenzhen
Asia/Singapore: Singapore
Asia/Taipei: Taipei
Asia/Tokyo: Tokyo
Australia/Adelaide: Adelaide
Australia/Brisbane: Brisbane
Australia/Melbourne: Melbourne
Australia/Perth: Perth
Australia/Sydney: Sydney
Europe/Amsterdam: Amsterdam
Europe/Berlin: Berlin
Europe/Dublin: Dublin
Europe/Istanbul: Istanbul
Europe/London: London
Europe/Madrid: Madrid
Europe/Moscow: Moscow
Europe/Paris: Paris
Europe/Rome: Rome
Europe/Zurich: Zurich/Zürich
Pacific/Auckland: Auckland
Pacific/Honolulu: Honolulu
"""

private val cities: Map<String, City> by lazy {
    buildMap {
        for (line in CITY_TABLE.trim().lines()) {
            val (zone, places) = line.split(": ")
            for (place in places.split(", ")) {
                val names = place.split('/')
                val city = City(ZoneId.of(zone), names[0])
                for (name in names) put(name.lowercase(), city)
                putIfAbsent(zone.lowercase(), city)
            }
        }
    }
}

private val gaps = Regex("""\p{Zs}+""")

internal fun worldClockAnswer(text: String, instant: Instant, meetingsOnly: Boolean = false): String? {
    if (text.length !in 1..96 || text.any(Char::isISOControl)) return null
    val spaced = gaps.replace(text, " ").trim(' ')
    val question = (if (spaced.lastOrNull() in listOf('?', '.')) spaced.dropLast(1) else spaced)
        .trimEnd(' ').replace('’', '\'').lowercase()
    return try {
        val city = if (meetingsOnly) null else cityAskedAbout(question)
        city?.show(instant.atZone(city.zone)) ?: meetingTime(question, instant)
    } catch (_: DateTimeException) {
        null
    }
}

// ---- "What time is it in Tokyo?"

private val timeIn = Regex("""(?:what time is it(?: now)?|(?:what(?:'s| is) (?:the )?)?(?:current |local )?time) in """)
private val now = Regex(""" (?:right )?now$""")
private val timeAfter = Regex(""" (?:local )?time(?: now)?$""")
/** "दिल्ली में कितने बजे हैं" and "హైదరాబాద్‌లో టైం ఎంత" */
private val askedAfter = Regex("""^(?:अभी |ఇప్పుడు )?(.+?)(?: में|‌?లో) (?:अभी |ఇప్పుడు )?(?:कितने बजे हैं|क्या (?:समय|टाइम) (?:है|हुआ है)|(?:టైం|టైమ్|సమయం) ఎంత)$""")

private fun cityAskedAbout(question: String): City? {
    val opening = timeIn.matchAt(question, 0)
    if (opening != null) return cities[question.drop(opening.value.length).replace(now, "")]
    if (timeAfter.containsMatchIn(question)) cities[question.replace(timeAfter, "")]?.let { return it }
    return askedAfter.matchEntire(question)?.let { cities[it.groupValues[1]] }
}

// ---- "2026-01-05 9:00 am New York to London"

private val day = Regex("""^([0-9]{4}-[0-9]{2}-[0-9]{2}) """)
private val clock = Regex(
    """([0-9]{1,2})(?::([0-9]{2}))?(?: ?(am|pm)(?![a-z]))?(?: utc([+-][0-9]{2}:[0-9]{2}))?"""
)
private class Meeting(val from: City, val to: City, val time: MatchResult)

private fun readMeeting(request: String): Meeting? {
    val time = clock.matchAt(request, 0) ?: return null
    val places = request.drop(time.value.length)
    if (!places.startsWith(' ')) return null
    val cities = places.drop(1).removePrefix("in ").split(" to ").map { cities[it] ?: return null }
    return if (cities.size == 2) Meeting(cities[0], cities[1], time) else null
}

private fun meetingTime(question: String, instant: Instant): String? {
    val dated = day.find(question)
    val meeting = readMeeting(question.drop(dated?.value?.length ?: 0)) ?: return null
    val (from, to) = meeting.from to meeting.to
    val date = dated?.let { LocalDate.parse(it.groupValues[1]) } ?: instant.atZone(from.zone).toLocalDate()
    if (date.year !in 1..9999) return null
    val (hours, minutes, half, givenOffset) = meeting.time.destructured
    val local = date.atTime(timeOfDay(hours.toInt(), minutes.toIntOrNull(), half) ?: return null)

    // When clocks change, an hour is missing or happens twice. Say so rather than guess.
    val offsets = from.zone.rules.getValidOffsets(local)
    if (offsets.isEmpty()) return "${from.name} skips this local time.\nChoose a different time."
    val given = givenOffset.ifEmpty { null }?.let(ZoneOffset::of)
    if (given == null && offsets.size > 1) {
        val choices = offsets.map { "UTC" + if (it == ZoneOffset.UTC) "+00:00" else it.id }
        return "This time occurs twice in ${from.name}.\nAdd ${choices.joinToString(" or ")} after the time."
    }
    val offset = given ?: offsets.single()
    if (offset !in offsets) return null
    val start = ZonedDateTime.ofStrict(local, offset, from.zone)
    val there = start.withZoneSameInstant(to.zone)
    // Very old offsets had seconds, which this format cannot show.
    if (there.second != 0 || there.year !in 1..9999) return null
    return from.show(start) + "\n→ " + to.show(there)
}

/** A 24-hour time needs its minutes, because "New York 9" alone may not be a time. */
private fun timeOfDay(hour: Int, minute: Int?, half: String): LocalTime? {
    if (half.isEmpty()) return LocalTime.of(hour, minute ?: return null)
    if (hour !in 1..12) return null
    val morning = hour % 12
    return LocalTime.of(if (half == "am") morning else morning + 12, minute ?: 0)
}
