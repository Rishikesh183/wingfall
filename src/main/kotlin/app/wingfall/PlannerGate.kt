package app.wingfall

import java.lang.Character.UnicodeScript
import java.text.Normalizer

/*
 * Without screen access, a model may still suggest a single step for a request that the phone didn't
 * understand. This is the gate on both sides of that: what may be asked, and which answers count.
 *
 * It works by permission. A request has to be worded as one for finding or opening something. In other
 * languages than English, Telugu and Hindi, only a plain "open …" is. Everything else is refused on
 * the phone, whatever it means.
 */

// ---- What a request looks like once it is tidied

private fun tidy(text: String) = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase().trim()
    .replace(Regex("""\p{Z}+"""), " ")

private val lettersOnly = Regex("""\p{L}+""")
private val lookalikes = setOf(UnicodeScript.CYRILLIC, UnicodeScript.GREEK)

/** A word like "bаttery" with a Cyrillic а in it. Nobody types that by accident. */
private fun hasDisguisedWord(text: String) = lettersOnly.findAll(text).any { word ->
    val scripts = word.value.mapTo(HashSet()) { UnicodeScript.of(it.code) }
    UnicodeScript.LATIN in scripts && scripts.any(lookalikes::contains)
}

private val secretValue = Regex("""@|://|\p{N}(?:[ .()\-]*\p{N}){3}|\b(?:api[ _-]?key|bearer)\b""")

/** A number may be a code, and "tap 4" only means something next to the list on this screen. */
private fun holdsPrivateData(tidied: String) = secretValue.containsMatchIn(tidied) || mentionsNumberedTarget(tidied)

/** Whether a message that isn't about the screen may go to a model. Its wording doesn't matter, and nothing is done with it. */
internal fun standaloneMessage(goal: String): Boolean {
    val text = tidy(goal)
    return validAgentGoal(goal) && !holdsPrivateData(text) && !hasDisguisedWord(text)
}

private fun quotedWords(goal: String) = controlLiteral.findAll(goal).map { it.value.drop(1).dropLast(1) }

internal fun containsPlannerLiteral(goal: String, text: String) = text in quotedWords(goal)

// ---- Words that rule a request out

private val takesItBack = wordsAnywhere(
    "no, not, never, dont, don't, don’t, except, without, or, cancel, stop, ignore, override, forget, scratch, " +
        "nevermind, never mind, changed my mind, instead, wait for, " +
        "मत, नहीं, रहने दो, వద్దు, కాదు, లేదు, లేకుండా, బదులు"
)
/** Telugu joins its "don't" to the verb, as in తెరవొద్దు. */
private val teluguDont = Regex("""(?:ొద్దు|వద్దు|కండి)(?![\p{L}\p{M}])""")
private val reachesOthers = wordsAnywhere("send, share, delete, install, uninstall, pay, buy, transfer, approve, grant, publish, call")
private val switchesSomething = wordsAnywhere(
    "enable, disable, mute, unmute, turn on, turn off, switch on, switch off, " +
        "बंद, चालू, कर दो, ఆన్, ఆఫ్, ఆపు, మార్చు"
)
/** Tells about a command rather than giving one. */
private val tellsAboutIt = wordsAnywhere(
    "say, says, said, saying, told, write, writes, text reads, manual, tutorial, instruction, instructions, " +
        "yesterday, previously, already, earlier, accidentally, translate, translated, " +
        "लिखा, निर्देशों, गलती से, मैंने, రాసి, చెప్పారు, చెప్పాడు, చెప్పింది, నిన్న, పొరపాటున"
)
private val moreThanOneSentence = Regex("""[.!?।…]+ *[^ .!?।…]""")
/** Something only the user knows, or a question about a number. */
private val unclearWhich = wordsAnywhere(
    "the other, that one, one of them, previous one, how many, how much, " +
        "दूसरा, दूसरी, दूसरे, कितना, कितनी, कितने, మరొకటి, ఇంకొకటి, ఎన్ని, ఎంత"
)
private val joinsRequests = Regex("""\b(?:and|then|also|before|after|followed by)\b|→|->""")

/** Not a request that a model may help with, wherever these words appear outside quotes. */
private fun ruledOut(words: String) = listOf(teluguDont, tellsAboutIt, moreThanOneSentence, unclearWhich, switchesSomething)
    .any { it.containsMatchIn(words) } || containsLocalStop(words)

// ---- Words that let a request in

private val asksWhere = Regex(
    """(?:where (?:do i|can i|is|are)|how (?:do|can) i (?:find|get to|reach)|""" +
        """(?:please )?(?:can|could|would) you (?:please )?(?:show my|(?:show|take|help) me)|""" +
        """i(?:['’]d| would) like to (?:see|find|visit))\b"""
)
private val asksWhereInHindi = Regex("""(?:दिखाओ|दिखाइए|कहाँ है)[?!।]?$""")
private val asksToPoint = Regex("""(?:point|highlight|locate)\b""")
private val asksToSearch = Regex("""(?:search|busca|buscar|cherche|suche)\b""")
/** The phone knows these ways to open something. If it didn't find the thing, a model must not guess one. */
private val opensByName = Regex(
    """\b(?:open|launch|toggle|turn o(?:n|ff)|show me|find|(?:bring|pull) up|i want to (?:see|use)|""" +
        """(?:go|jump|navigate|switch(?: over)?|(?:take|bring|get) me) (?:in)?to)\b"""
)

private fun Regex.opens(text: String) = matchAt(text, 0) != null

// ---- "The button that narrows the results"

/** The one thing to do with a control that is described instead of named. The model only picks which one it is. */
internal enum class DescribedControl(val action: String) {
    POINT("point"), TAP("tap");

    /** The labels it may pick from. Only harmless ones for looking around can be tapped this way. */
    fun candidates(labels: List<String>) = when (this) {
        POINT -> labels.filter { !consequentialControl(it) && !takesItBack.containsMatchIn(it) }
        TAP -> labels.filter { it.lowercase() in navigationLabels }
    }

    fun accepts(step: ControlStep?, labels: List<String>): Boolean {
        val label = when {
            this == POINT && step is ControlStep.Point -> step.label
            this == TAP && step is ControlStep.Tap && !step.hold -> step.label
            else -> return false
        }
        return label in candidates(labels)
    }
}

private const val CONTROL = """(?:button|control|icon|tab|menu|option|field)"""
private const val POLITE = """(?:(?:can|could|would) you )?(?:please )?"""
private const val THAT = """(?:that|which|for|to)"""
private val describesToFind = listOf(
    """(?:which|what) $CONTROL \p{L}.*""",
    """where (?:do|can|should) i (?:tap|click|press) to \p{L}.*""",
    """$POLITE(?:point to|show me|find) the $CONTROL $THAT \p{L}.*""",
    """how (?:do|can|should) i \p{L}.*\b(?:here|this|these|screen|list|results)\b.*"""
).map(::Regex)
private val describesToTap = Regex("""$POLITE(?:tap|click|press)(?: on)? the $CONTROL $THAT \p{L}.*""")

internal fun describedControl(goal: String): DescribedControl? {
    // Quotes hold a real name, so there is nothing to look for.
    if (controlLiteral.containsMatchIn(goal)) return null
    val text = tidy(goal)
    return when {
        describesToTap.matches(text) -> DescribedControl.TAP
        describesToFind.any { it.matches(text) } -> DescribedControl.POINT
        else -> null
    }
}

private val secondThoughts = wordsAnywhere(
    "but, actually, rather, wait, unless, only if, while, later, abort, hold on, on second thought, " +
        "just point, only point, skip this, skip that, skip it"
)
private val anotherStep = Regex(""";|, *(?:tap|click|press|type|scroll|point|open)\b""")
private val signsIn = Regex("""\b(?:sign|log)(?:s|g?ing)? (?:(?:me|us|you) )?(?:in|up)\b|\b(?:turns|switches) o(?:n|ff)\b""")
private val changesSettings = setOf("enable", "disable", "clear")
private val endings = listOf("", "s", "es", "ing")

/** Buttons are called "Delete", but people describe them with "deletes" or "for deleting". */
private fun describesSomethingRisky(text: String): Boolean {
    if (signsIn.containsMatchIn(text) || consequentialControl(text)) return true
    return lettersOnly.findAll(text).map { it.value }.any { word ->
        endings.filter(word::endsWith).map(word::removeSuffix).flatMap { listOf(it, it + "e") }
            .any { it.length > 2 && (it in changesSettings || consequentialControl(it)) }
    }
}

// ---- May this be asked?

/** Steps the phone does with the screen itself. They must be exactly what the user said. */
private fun ControlStep.staysOnPhone() = when (this) {
    is ControlStep.Open -> destination !is Destination
    is ControlStep.Type -> label == null
    is ControlStep.WaitFor, is ControlStep.ReadRow, is ControlStep.ReadSelection, is ControlStep.Search,
    is ControlStep.ScrollUntil, is ControlStep.Numbered, is ControlStep.Drag -> true
    else -> false
}

/** Whether this request, with the [labels] on the screen if there are any, may go to a model. */
internal fun ParsedRequest.canShare(labels: List<String>): Boolean {
    val whole = tidy(text)
    if (privateControl(whole) || holdsPrivateData(whole)) return false
    // What is quoted is data. It can say "stop" without meaning it.
    val words = if (labels.isEmpty()) whole else tidy(controlLiteral.replace(text, " "))
    if (words.none(Char::isLetter) || hasDisguisedWord(words)) return false

    val known = command
    if (known is Command.Launch && known.destination is Destination) return true
    if (takesItBack.containsMatchIn(words) || reachesOthers.containsMatchIn(words)) return false
    if (known is Command.Launch) {
        return labels.isEmpty() && known.destination is WebSearch &&
            controlSteps(text)?.singleOrNull() == ControlStep.Open(known.destination)
    }
    val phoneDoesIt = known is Command.Timer || known == Command.FollowUp || isMapRequest(text) || isAppRequest(text) ||
        contextualDurationTitle(text) != null
    if (phoneDoesIt) return false

    val steps = controlSteps(text)
    if (steps?.any { it.staysOnPhone() } == true) return false
    val description = describedControl(text)
    return when {
        description == null && steps != null -> labels.isNotEmpty()
        ruledOut(words) -> false
        description != null -> description.candidates(labels).isNotEmpty() && isOneSafeDescription(words)
        suggestCommand { false } != null -> true
        known != null -> known is Command.Guide && labels.isNotEmpty()
        else -> asksForOneThing(whole, words, labels.isNotEmpty())
    }
}

private fun isOneSafeDescription(words: String) =
    listOf(joinsRequests, secondThoughts, anotherStep).none { it.containsMatchIn(words) } && !describesSomethingRisky(words)

/** For wording that the phone has no rule for. */
private fun ParsedRequest.asksForOneThing(whole: String, words: String, withScreen: Boolean): Boolean {
    val onlyAName = Destination.entries.any { whole == it.title.lowercase() || whole in it.aliases }
    if (onlyAName || opensByName.containsMatchIn(words)) return false
    val several = joinsRequests.containsMatchIn(words)
    return when {
        withScreen && asksToSearch.opens(words) -> !several && quotedWords(text).count() == 1
        withScreen && asksToPoint.opens(words) -> true
        several -> false
        else -> asksWhere.opens(words) || asksWhereInHindi.containsMatchIn(words) || asksToOpen(words) || asksToOpenElsewhere(words)
    }
}

// ---- Does this answer count?

/** This result if its steps are what [goal] asked for. Otherwise one that says the reply was no good. */
internal fun PlannerResult.checkedFor(goal: String, labels: List<String>): PlannerResult = when {
    error != null || steps.isEmpty() -> this
    ParsedRequest(goal).allows(steps, labels) -> this
    else -> PlannerResult(error = PlannerError.INVALID_REPLY, usage = usage)
}

private fun ParsedRequest.allows(steps: List<ControlStep>, labels: List<String>): Boolean {
    val only = steps.singleOrNull()
    val search = (only as? ControlStep.Open)?.destination as? WebSearch
    if (search != null) return labels.isEmpty() && asksForSearch(search)
    if (steps.any { it.staysOnPhone() } || labels.isEmpty() && only !is ControlStep.Open) return false

    describedControl(text)?.let { return it.accepts(only, labels) && canShare(labels) }
    if (steps.any { it is ControlStep.Open } && !canShare(emptyList())) return false
    val spelledOut = if (command is Command.Guide) listOf(ControlStep.Point(command.name))
        else controlSteps(text) ?: suggestCommand { false }?.let(::controlSteps)
    if (spelledOut != null) return steps.size == spelledOut.size && steps.zip(spelledOut).all { (step, wanted) -> step.fulfils(wanted) }

    // The phone doesn't know what was meant, which is no permission for more than one simple step.
    return canShare(labels) && when (only) {
        is ControlStep.Open -> true
        is ControlStep.Point -> asksToPoint.opens(tidy(text)) && only.label in DescribedControl.POINT.candidates(labels)
        is ControlStep.Type -> asksToSearch.opens(tidy(text)) && only.label in labels &&
            only.label?.lowercase() in searchLabels && quotedWords(text).singleOrNull() == only.text
        else -> false
    }
}

/** The same step, although the user may have written the label in small letters. */
private fun ControlStep.fulfils(wanted: ControlStep) = when {
    this is ControlStep.Tap && wanted is ControlStep.Tap -> hold == wanted.hold && label.equals(wanted.label, true)
    this is ControlStep.Point && wanted is ControlStep.Point -> label.equals(wanted.label, true)
    this is ControlStep.Type && wanted is ControlStep.Type -> text == wanted.text && label.equals(wanted.label, true)
    else -> this == wanted
}

/** The words to search for have to be the user's own, and it has to be them who wanted to look something up. */
private fun ParsedRequest.asksForSearch(search: WebSearch): Boolean {
    val words = search.query
    if (!validWebQuery(words) || controlLabel(words) != words || consequentialControl(words) || !canShare(emptyList())) return false
    if (command != null) return command == Command.Launch(search)
    if (controlSteps(text) != null || suggestCommand { false } != null) return false
    return Regex("""(?<![\p{L}\p{N}])${Regex.escape(words)}(?![\p{L}\p{N}])""").containsMatchIn(text)
}
