package app.wingfall

import app.wingfall.ControlStep.*
import app.wingfall.ScrollDirection.*

/*
 * Direct instructions for the current screen, such as: tap "Send feedback", then scroll down.
 * They run without a model. A request that is only partly understood does nothing at all.
 */

/** Text in any kind of quotes. It is a name or something to type, never an instruction. */
internal val controlLiteral = Regex(
    """"[^"]*"|“[^”]*”|„[^“]*“|‘[^’]*’|«[^»]*»|「[^」]*」|『[^』]*』|(?<![\p{L}\p{N}])'[^']*'"""
)
private val looseQuote = Regex("""["“”„«»「」『』]""")
/** Invisible or unusual characters, which could make a request read differently from what it does. */
private val hidden = Regex("""(?! )[\u034F\u115F\u1160\u3164\uFFA0\uFFFE\uFFFF\p{Z}\p{Cc}\p{Cf}\p{Co}\p{Cs}]""")

/** Quoted text is swapped for its number between two marks while the request is read. */
private const val MARK = '\u0001'
private val slot = Regex("$MARK([0-9]+)$MARK")

internal fun controlSteps(text: String, inspection: ControlScreen? = null): List<ControlStep>? {
    if (text.length !in 1..MAX_GOAL || hidden.containsMatchIn(text)) return null
    val step = when (val command = parseCommand(text)) {
        Command.Stop -> Stop
        is Command.Launch -> when (val target = command.destination) {
            is Destination -> Open(target)
            is MapSearch -> Open(target).takeIf { safeToSearch(target.place) }
            is WebSearch -> Open(target).takeIf { safeToSearch(target.query) }
            is CalendarDay -> null
        } ?: return null
        else -> return ScreenRequest(inspection).read(text.trim(' '))
    }
    return listOf(step)
}

private fun safeToSearch(words: String) = !containsLocalStop(words) && words == controlLabel(words)

// ---- Phrases
//
// Phrases are written as people say them, with a few marks:
//   *      the name or text the step is about
//   #      the same, but only if it was in quotes
//   [x]    can be left out
//   {a|b}  either one
// Where a phrase has a space, any number will do. Around * without one, spaces are optional.

private fun phrase(text: String, question: Boolean = false): Regex {
    val pattern = StringBuilder()
    for ((at, char) in text.withIndex()) {
        when (char) {
            '*', '#' -> {
                val before = text.getOrNull(at - 1)
                val after = text.getOrNull(at + 1)
                if (before != null && before != ' ') pattern.append(" *")
                pattern.append(if (char == '#') "($MARK[0-9]+$MARK)" else if (after == null && !question) "(.+)" else "(.+?)")
                if (after != null && after != ' ') pattern.append(" *")
            }
            ' ' -> pattern.append(" +")
            '[', '{' -> pattern.append("(?:")
            ']' -> pattern.append(")?")
            '}' -> pattern.append(')')
            '|' -> pattern.append('|')
            else -> pattern.append(Regex.escape(char.toString()))
        }
    }
    if (question) pattern.append(" *[?]?")
    return Regex(pattern.toString(), RegexOption.IGNORE_CASE)
}

/** One kind of step and the ways to ask for it. The first phrase that fits decides. */
private class Way(val phrases: List<Regex>, val step: ScreenRequest.(first: String, second: String) -> ControlStep?)

private fun say(vararg phrases: String, step: ScreenRequest.(String, String) -> ControlStep?) =
    Way(phrases.map { phrase(it) }, step)

private fun ask(vararg phrases: String, step: ScreenRequest.(String, String) -> ControlStep?) =
    Way(phrases.map { phrase(it, question = true) }, step)

private val fixedSteps: Map<String, ControlStep> = buildMap {
    fun step(step: ControlStep, phrases: String) = phrases.split('|').forEach { put(it, step) }
    step(Back, "back|go back|वापस जाओ|पीछे जाओ|వెనక్కి వెళ్ళు|వెనక్కి వెళ్లు")
    step(Home, "home|go home|होम पर जाओ|హోమ్‌కి వెళ్ళు|హోమ్‌కి వెళ్లు")
    step(Recents, "recents|recent apps|show recent apps")
    step(Inspect, "inspect|inspect screen|inspect the screen|read screen|show labels|what's on screen|what's on screen?|" +
        "what's on my screen?|what is on the screen?")
    for (direction in ScrollDirection.entries) step(Scroll(direction), "scroll ${direction.name.lowercase()}")
}

private val coordinate = Regex("[0-9]{1,5}")
private val clockTime = Regex("""[0-9]{1,2}:[0-5][0-9]""")
private val secondDrop = Regex("""\b(?:on)?to\b""", RegexOption.IGNORE_CASE)

private val ways = listOf(
    Way(listOf(Regex("""(?:tap|click)(?: +at)? +([0-9]{1,5}) *, *([0-9]{1,5})""", RegexOption.IGNORE_CASE))) { x, y ->
        TapAt(x.toInt(), y.toInt())
    },
    say("drag * {to|onto} *") { from, to -> drag(from, to) },
    say("{tap|click} on *", "{tap|click} *") { target, _ -> choose(target, point = false) },
    say("{long press|long-press|press and hold} *") { target, _ -> label(target)?.let { Tap(it, hold = true) } },
    say("point to *") { target, _ -> choose(target, point = true) },
    say("* until *") { action, target -> scrollUntil(action, target) },

    // Questions about what is on the screen
    ask("is * selected") { target, _ -> label(target)?.takeIf(::selectableLabel)?.let(::ReadSelection) },
    say("read [the ]row {for|with} *") { target, _ -> label(target)?.let { ReadRow(it) } },
    ask("how long is *", "what{'s|’s| is} the {duration|length} of *", "tell me how long * is") { title, _ -> length(title) },

    say("{search this app for|search here for} *") { words, _ -> value(words, MAX_ENTRY)?.let(::Search) },
    say("wait for *") { target, _ -> (target.takeIf(clockTime::matches) ?: label(target))?.let(::WaitFor) },
    say("type here *", "type #") { words, _ -> value(words, MAX_ENTRY)?.let { Type(null, it) } },
    say("{type|enter} * {into|in} *") { words, field -> type(field, words) }
)

// ---- Several steps, politeness and counting

private val nextStep = Regex(
    """->|→|(?:, *| )(?:and )?then +| +and +(?=read its row\??$)|(?:, *| )(?:फिर|तब|తర్వాత|ఆ తర్వాత) +""", RegexOption.IGNORE_CASE
)
private val politeStart = Regex("""(?:please|can you|could you) +""", RegexOption.IGNORE_CASE)
private val lookUp = phrase("[please ]look up * {in this app|here}[ for me][?]")
private val readFound = phrase("{read {its|the matching} row|show me {its|the matching} row|read [the ]result}[?]")

private val countWords = listOf("one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten")

private fun countFrom(word: String): Int =
    if (word == "twice") 2 else word.toIntOrNull() ?: (countWords.indexOf(word) + 1)

private val repeats = listOf(
    """ +(twice)$""", """ +(one|two|three|four|five|six|[1-6])(?: times?)?$""", """ *[×x] *([1-6])$"""
).map { Regex(it, RegexOption.IGNORE_CASE) }

/** Drift numbers the controls it shows, so "tap number 3" means a mark and not a label. */
private val numbered = Regex("""# *([0-9]+)|number +([0-9]+|${countWords.joinToString("|")})""", RegexOption.IGNORE_CASE)

internal fun mentionsNumberedTarget(text: String) = numbered.containsMatchIn(controlLiteral.replace(text, " "))

// ---- Words that need quotes

private val plainWords = Regex("""[\p{L}\p{N}][\p{L}\p{M}\p{N}]*(?:[ '’_-][\p{L}\p{N}][\p{L}\p{M}\p{N}]*)*""")
private val couldBeInstruction = wordsAnywhere(
    "and, or, also, then, before, after, afterwards, later, while, instead, rather, except, without, unless, but, " +
        "not, no, never, don't, don’t, dont, nevermind, forget, scratch, ignore, cancel, stop, abort, actually, " +
        "well, plus, versus, along, together, followed, into, in, on, at, tap, click, press, type, scroll, wait, " +
        "और, या, फिर, पहले, बाद, नहीं, मत, रद्द, दबाओ, लिखो, మరియు, లేదా, తర్వాత, ముందు, వద్దు, కాదు, రద్దు, నొక్కు, రాయి"
)

// ---- Reading one request

private class ScreenRequest(private val inspection: ControlScreen?) {
    private val quoted = mutableListOf<String>()

    fun read(text: String): List<ControlStep>? {
        val masked = controlLiteral.replace(text) {
            quoted += it.value.substring(1, it.value.length - 1)
            "$MARK${quoted.size - 1}$MARK"
        }
        if (masked.isEmpty() || looseQuote.containsMatchIn(masked)) return null
        val request = if (masked.last() in "!.") masked.dropLast(1) else masked
        val parts = request.split(nextStep)
        if (parts.size > MAX_STEPS) return null
        val steps = (if (parts.size == 1) lookUp(request) else null) ?: buildList {
            for (part in parts) {
                val search = singleOrNull() as? Search
                addAll(stepsIn(part.trim(' ').polished(), search) ?: return null)
                if (size > MAX_STEPS) return null
            }
        }
        return steps.takeIf { it.validSequence(model = false) }
    }

    private fun String.polished() = drop(politeStart.matchAt(this, 0)?.value?.length ?: 0)

    /** "Look up Ana here" searches this app and reads the matching row. An empty list means it cannot be done. */
    private fun lookUp(request: String): List<ControlStep>? {
        val words = lookUp.matchEntire(request.polished())?.groupValues?.get(1) ?: return null
        val name = words.takeUnless { it.endsWith(" for me", ignoreCase = true) }?.let(::label) ?: return emptyList()
        return listOf(Search(name), ReadRow(name))
    }

    private fun stepsIn(part: String, search: Search?): List<ControlStep>? {
        if (search != null && readFound.matches(part)) return listOf(ReadRow(search.text))
        stepIn(part)?.let { return listOf(it) }
        val repeat = repeats.firstNotNullOfOrNull { it.find(part) } ?: return null
        val scroll = stepIn(part.take(repeat.range.first)) as? Scroll ?: return null
        return List(countFrom(repeat.groupValues[1].lowercase())) { scroll }
    }

    private fun stepIn(part: String): ControlStep? {
        fixedSteps[part.lowercase()]?.let { return it }
        for (way in ways) {
            val found = way.phrases.firstNotNullOfOrNull { it.matchEntire(part) } ?: continue
            return way.step(this, found.groupValues[1], found.groupValues.getOrElse(2) { "" })
        }
        return localScreenStep(part, slot, ::label, ::type)
    }

    /** Quoted text as it was written, or plain words that cannot be mistaken for another instruction. */
    fun value(words: String, limit: Int): String? {
        val quote = slot.matchEntire(words)?.let { quoted[it.groupValues[1].toInt()] }
        val clear = quote != null || plainWords.matches(words) && !couldBeInstruction.containsMatchIn(words) &&
            !containsLocalStop(words)
        return (quote ?: words).takeIf { clear && it.isNotBlank() && it.length <= limit }
    }

    fun label(words: String): String? =
        if (numbered.containsMatchIn(words)) null else value(words, MAX_LABEL)?.takeIf { it.trim() == it }

    fun choose(words: String, point: Boolean): ControlStep? {
        val number = numbered.matchEntire(words) ?: return label(words)?.let { if (point) Point(it) else Tap(it) }
        val written = number.groupValues.drop(1).first(String::isNotEmpty).lowercase()
        if (written.startsWith('0')) return null
        return countFrom(written).takeIf { it > 0 }?.let { Numbered(it, point, inspection) }
    }

    fun type(field: String, words: String): Type? {
        val name = label(field) ?: return null
        return value(words, MAX_ENTRY)?.let { Type(name, it) }
    }

    fun drag(from: String, to: String): ControlStep? {
        if (secondDrop.containsMatchIn(to)) return null
        val item = label(from) ?: return null
        val place = label(to)?.takeUnless { it.equals(item, ignoreCase = true) } ?: return null
        return Drag(item, place)
    }

    fun scrollUntil(action: String, words: String): ControlStep? {
        val scroll = if (action.equals("scroll", ignoreCase = true)) Scroll(DOWN) else fixedSteps[action.lowercase()]
        val direction = (scroll as? Scroll ?: return null).direction
        return label(words)?.let { ScrollUntil(direction, it) }
    }

    fun length(words: String): ControlStep? {
        val title = label(words)?.takeIf { it.any(Char::isLetter) && controlLabel(it) == it } ?: return null
        return ReadRow(title, durationOnly = true)
    }
}
