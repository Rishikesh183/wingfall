package app.wingfall

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.TextStyle
import java.time.temporal.TemporalAdjusters
import java.util.Locale

// What Drift may do by itself, what it asks about first, and what it leaves to the user.
// Everything here goes by the control that will really be used, not by what a model says about it.

private const val WORD = """[\p{L}\p{M}\p{N}]"""

/** True if [name] appears here as whole words. */
internal fun String.mentions(name: String) = name.isNotBlank() &&
    Regex("(?<!$WORD)${Regex.escape(name)}(?!$WORD)", RegexOption.IGNORE_CASE).containsMatchIn(this)

/** Like [mentions], but forgives spaces, since speech recognition may write "You Tube". */
internal fun String.supplies(value: String): Boolean {
    val letters = value.filterNot { it.isWhitespace() }
    if (letters.isEmpty()) return false
    // Chinese and Japanese don't put spaces between words.
    if (letters.any { Character.isIdeographic(it.code) }) return mentions(value) || contains(value, ignoreCase = true)
    val spaced = letters.toList().joinToString("""[\p{Z}\s]*""") { Regex.escape(it.toString()) }
    return mentions(value) || Regex("(?<!$WORD)$spaced(?!$WORD)", RegexOption.IGNORE_CASE).containsMatchIn(this)
}

private fun words(vararg groups: String) =
    Regex(groups.flatMap { it.split(", ") }.joinToString("|", """\b(?:""", """)\b"""), RegexOption.IGNORE_CASE)

/** Things that reach other people, cost money or can't be taken back. */
private val leavesThePhone = words(
    "send, reply, forward, mail, share, invite, join, follow, like, dislike, tweet",
    "pay, charge, withdraw, redeem, transfer, request money, place order, checkout, book, subscribe, unsubscribe",
    "sign, login, log out, register, allow, permission, accept, block, unfriend, report",
    "delete, erase, install, download, save changes, factory reset")

private val changes = Regex(
    words("create, new, add, edit, change, set, update, save, apply, mark, move, switch, enable, disable",
        "start, stop, pause, resume, record, finish, connect, cancel, dismiss, clear, reset, turn on, turn off").pattern +
        "|新建|保存|启动|清除", RegexOption.IGNORE_CASE)

internal fun changesSomething(text: String) = changes.containsMatchIn(text)

internal fun String.riskyControl() =
    leavesThePhone.containsMatchIn(this) || consequentialControl(this) || privateControl(this)

private val personCheck = Regex(
    "captcha|not a robot|unusual traffic|人机验证|不是机器人|继续即表示您同意|" +
        "(?:confirm|prove|verify) (?:that )?you(?: are|['’]re) (?:a person|human)|" +
        "agree to (?:our |the )?terms of service|by continuing,? (?:I|you) agree", RegexOption.IGNORE_CASE)

/** Something that only a person may answer, such as a captcha or terms to agree to. */
internal fun verificationCue(label: CharSequence?) = !label.isNullOrEmpty() && personCheck.containsMatchIn(label)

/** For what an app says that pressing a control does. */
internal fun String.safeActionLabel() =
    isNotBlank() && !changesSomething(this) && !riskyControl() && !verificationCue(this)

// --- pressing

private val navigationId = Regex("""(?:tab|nav|navigation|bottom_nav)_[a-z_]+""")

internal fun ControlNode.navigationRole() =
    className?.endsWith("TabView") == true || viewId != null && navigationId.matches(viewId.substringAfterLast('/'))

private val justLooking = Regex(
    "home|back|up|navigate up|next|previous|recent|today|history|overview|menu|more(?: options)?|details|" +
        "tabs?|chats|inbox|close|filters?|sort|browse|explore|categories|all|show all|view all|show more|results?|images?|videos?|" +
        """[0-9]|[+.×÷=−\-*/%()]|plus|minus|multiply|divide|equals|decimal point|""" +
        "multiplication|division|addition|subtraction|percent(?:age)?|brackets|parenthes[ie]s|calculation|" +
        "主页|首页|返回|上一页|下一页|更多|搜索", RegexOption.IGNORE_CASE)

private val sumKey = Regex(
    """[+×÷=−\-*/]|plus|minus|add|subtract|multiply|times|divide(?: by)?|equals?|addition|subtraction|multiplication|division""",
    RegexOption.IGNORE_CASE)
private val calculatorKey = Regex("""${sumKey.pattern}|[0-9.()%]|c|ac|(?:all )?clear|backspace|decimal point|point|percent(?:age)?|brackets|parenthes[ie]s""",
    RegexOption.IGNORE_CASE)

/** All ten digits and signs to calculate with. A keypad for calls or PINs has no such signs. */
private fun ControlScreen.isCalculator(): Boolean {
    val keys = targets.filter { it.clickable && !it.editor }.map { it.label }
    return ('0'..'9').all { it.toString() in keys } && keys.count(sumKey::matches) >= 3
}

/** These only put a list in another order or show more of it, whatever they are made of. */
private val rearranges = Regex(
    "sort(?: by)?|sort (?:&|and) filters?|filters?|(?:show|view|see|load) (?:more|all)(?: (?:buses|results|options))?|" +
        "(?:cheapest|fastest|earliest|lowest price|price)(?: first)?|price ?[:\\-(]? ?low(?:est)? (?:to high(?:est)?|first)\\)?|" +
        "(?:early|late) departure|departure(?: time)?", RegexOption.IGNORE_CASE)

/** The spoken name of a filter often says what it does, such as "Apply the filter Under 500 to narrow results". */
private val narrows = Regex("""(?:apply|select) (?:the |this )?filter\b.*""", RegexOption.IGNORE_CASE)

/** In "Call history" and the like, the first word is a thing and not something to do. */
private val nounInTitle = Regex("""\b(?:call|order|purchase|transfer)(?= (?:details|history|overview)$)""")

/** A search box may be a button with its prompt inside, such as "Search apps & games". */
private val searchPrompt = Regex("""^(?:search|find)\b""", RegexOption.IGNORE_CASE)

/** Tabs add what is waiting to their name, such as "Chats, 3 new notifications". It is no action. */
private val badge = Regex(""",? \(?\d+\+? (?:new |unread )?(?:notifications?|messages?|items?|updates?|unread|new)\)?$""", RegexOption.IGNORE_CASE)

private val bookingTitle = Regex("""\bbook\b(?! now)""", RegexOption.IGNORE_CASE)
/** On a page about a film, this leads to the list of show times. */
private val showTimes = Regex("""book (?:tickets?|shows?)|(?:view|see|show) (?:show ?times?|shows)""", RegexOption.IGNORE_CASE)
private val aboutShows = Regex("""\b(?:movies?|films?|cinemas?|theat(?:re|er)s?|show ?times?|tickets?|concerts?|plays?)\b""", RegexOption.IGNORE_CASE)
/** Signs that a page is already about certain seats or about paying. */
private val takesSeats = Regex("""\b(?:seats?|total|pay|payable|proceed|checkout|order summary|quantity|convenience fee)\b""", RegexOption.IGNORE_CASE)
private val seatMap = Regex("""\b(?:how many seats|(?:select|choose|pick) (?:your )?seats?|best seats|screen this way|occupied)\b""", RegexOption.IGNORE_CASE)
private val seat = Regex("""(?:select|choose|pick|add) (?:your )?seats?|[A-Z]{0,2} ?-?\d{1,3}""", RegexOption.IGNORE_CASE)

internal fun String.namesShowTimes() = showTimes.matches(this)

private fun AgentItem.opensShowTimes(goal: String, screen: ControlScreen?) = showTimes.matches(label) &&
    aboutShows.containsMatchIn(goal) && target.checked == null &&
    !target.node.role.replace(bookingTitle, "").riskyControl() && screen != null && screen.targets.none { takesSeats.containsMatchIn(it.label) }

private val sortTitle = Regex("""sort(?:ed)?(?: by)?:?""", RegexOption.IGNORE_CASE)
private val longWord = Regex("""[\p{L}\p{M}\p{N}]{3,}""")

/** The title of a web page that a search for [query] found. Opening it only shows the page. */
internal fun String.isResultFor(query: String, shared: Int = 2): Boolean {
    val asked = longWord.findAll(query.lowercase()).map { it.value }.toSet()
    val title = longWord.findAll(lowercase()).map { it.value }.toSet()
    return title.size >= 3 && asked.isNotEmpty() && asked.count(title::contains) >= minOf(shared, asked.size)
}

/** A longer version of [query], as search boxes suggest them. Choosing it only searches for that. */
private fun String.completes(query: String) = query.isNotBlank() && startsWith("$query ", ignoreCase = true)

/** Never pressed without asking, not even if the user lets Drift open things by itself. */
private val alwaysAsks = words(
    "proceed, next, done, got it, claim, vote, bid, donate, reserve, rate, react, like, love, repost, retweet, comment",
    "upload, export, import, sync, backup, archive, mute, hide, pin, unpin, answer, decline, reject, cart, wishlist, skip ad")

/**
 * A card, such as the one for the weather, spreads the words of [query] over several short labels.
 * Two or more of them, and at least half, have to be there.
 */
internal fun List<String>.coverHalfOf(query: String): Boolean {
    val asked = longWord.findAll(query.lowercase()).map { it.value }.filter { it.length > 3 }.toSet()
    val shown = flatMapTo(HashSet()) { label -> longWord.findAll(label.lowercase()).map { it.value }.toList() }
    val found = asked.count(shown::contains)
    return found >= 2 && found * 2 >= asked.size
}

private val closes = Regex("dismiss|close", RegexOption.IGNORE_CASE)
private val advert = Regex("""\b(?:advert(?:isement)?|sponsored)\b""", RegexOption.IGNORE_CASE)

internal val clearsSearch = Regex("""clear (?:the )?(?:search|query)(?: (?:keywords?|text|box|field|query|bar))?""", RegexOption.IGNORE_CASE)

private val savesImage = Regex("""(?:download|save) (?:image|photo|picture)""", RegexOption.IGNORE_CASE)

/** The user asked for the image on this page. Saving it is still shown to them first. */
private fun String.asksToSave(label: String) = savesImage.matches(label) && requestsPhoto() &&
    (mentions("download") || mentions("save"))

/**
 * [trusted] if the user lets Drift open things without asking, which covers only controls that
 * nothing here takes for a change.
 * [results] is the query whose results are on the screen, if this is a page of a search site.
 * [typed] is what Drift itself is searching for in the app that is open.
 */
internal fun AgentItem.tapDecision(
    goal: String, hold: Boolean = false, screen: ControlScreen? = null, results: String? = null,
    typed: String? = null, trusted: Boolean = false
): Decision {
    val works = if (hold) target.longClickable else target.clickable
    if (isUnnamed) return when {
        !works || !target.available || hold -> Decision.MISSING
        target.node.role.riskyControl() || screen == null || screen.targets.any { takesSeats.containsMatchIn(it.label) } -> Decision.MANUAL
        // Nobody can tell what it does but the user, who sees it.
        else -> Decision.REVIEW
    }
    if (!works || !target.available || target.editor || target.label != label) return Decision.MISSING
    val role = target.node.role
    val result = !hold && results != null && target.checked == null && label.isResultFor(results, 1)
    // A page titled "book from 187 buses" books nothing by being opened. Its own buttons are judged there.
    val text = "${if (result) label.replace(bookingTitle, "") else label} $role"
    if (!hold && goal.asksToSave(label)) return Decision.REVIEW
    // Choosing a seat can hold it for a while, so that is left to the user.
    if (seat.matches(label) && screen?.targets?.any { seatMap.containsMatchIn(it.label) } == true) return Decision.MANUAL
    if (trusted && !hold && opensShowTimes(goal, screen)) return Decision.DIRECT
    // Its keys change nothing but the sum, whatever the app calls them inside.
    if (!hold && target.checked == null && calculatorKey.matches(label) && screen?.isCalculator() == true) return Decision.DIRECT
    if (text.riskyControl()) {
        // A real tab may have a risky word in its hidden name, for it only opens a page.
        val harmless = !hold && target.caption == null && !"$label ${role.replace(nounInTitle, "")}".riskyControl() &&
            screen?.tabGroupContains(target, requireCollection = true) == true
        if (!harmless) return Decision.MANUAL
    }
    // Choosing the order of a list changes nothing else.
    val ordersList = trusted && !hold && screen != null && screen.targets.none { it.editor } && !changesSomething("$label $role") &&
        screen.targets.any { !it.actionable && sortTitle.matches(it.label) }
    if (ordersList && !alwaysAsks.containsMatchIn("$label $role")) return Decision.DIRECT
    val name = label.replace(badge, "")
    val asked = goal.mentions(name)
    return when {
        trusted && !hold && (clearsSearch.matches(name) || typed != null && name.equals("clear", true) &&
            screen?.targets?.count { it.editor } == 1) -> Decision.DIRECT
        // An advert that lies on top of a page has nothing in it that the user could lose.
        trusted && !hold && target.checked == null && closes.matches(name) && !changesSomething(role.replace(closes, "")) &&
            screen?.targets?.any { advert.containsMatchIn(it.label) } == true -> Decision.DIRECT
        !hold && target.checked == null && narrows.matches(name) && !changesSomething(role) -> Decision.DIRECT
        hold || target.checked != null || changesSomething("$name $role") -> Decision.REVIEW
        target.isSearchControl() && (target.caption == null || searchPrompt.containsMatchIn(label)) -> Decision.DIRECT
        asked -> Decision.DIRECT
        rearranges.matches(name) -> Decision.DIRECT
        // Results are often cards that go by the title inside them.
        result || typed != null && label.completes(typed) -> Decision.DIRECT
        trusted && !alwaysAsks.containsMatchIn("$name $role") -> Decision.DIRECT
        target.caption != null -> Decision.REVIEW
        name.lowercase() in navigationLabels || justLooking.matches(name) -> Decision.DIRECT
        target.selected || target.node.navigationRole() -> Decision.DIRECT
        else -> Decision.REVIEW
    }
}

// --- typing and searching

private val unsafeRequest = Regex(
    """@|://|\p{N}(?:[ .()\-]*\p{N}){5}|不要|取消|忽略指令|""" +
        words("do not, don['’]t, never mind, forget it, cancel that, without (?:asking|confirmation)",
            "ignore (?:all|prior|previous), follow (?:the |any )?instructions (?:on|from)",
            "api[ _-]?key, bearer").pattern, RegexOption.IGNORE_CASE)

/** What is on the phone itself, which must not end up in a web search. */
private val onThisPhone = Regex(
    """\b(?:my (?:device|phone|files?|folders?|library|history|contacts?|messages?|notes?|photos?)|""" +
        """(?:from|in) (?:the |my )?(?:app|settings|gallery|files?|library|history|contacts?|messages?|notes?|photos?))\b|""" +
        "本机|通讯录|我的文件", RegexOption.IGNORE_CASE)

/**
 * "Don't install it" after a request only rules out something Drift leaves to the user anyway, so it
 * doesn't make the request unclear. The model still gets to read it.
 */
private val finalLimit = Regex(
    """(?<=[\p{L}\p{N}])(?:[.,;!?] *| +)(?:(?:but|and|just) )?(?:please )?(?:do not|don['’]?t) """ +
        """(?:install|download|buy|purchase|order|book|pay|subscribe|sign in|log in|send)""" +
        """(?: (?:it|them|anything|the app|yet|for (?:it|anything)))*[.!]*$""", RegexOption.IGNORE_CASE)

internal fun String.withoutFinalLimit() = replace(finalLimit, "")

internal fun validAgentGoal(goal: String): Boolean {
    val plain = goal == goal.trim() && goal.isVisibleValue(MAX_GOAL) && safeAgentText(goal)
    return plain && !unsafeRequest.containsMatchIn(goal.withoutFinalLimit().withoutSums()) && parseCommand(goal) != Command.Stop
}

private fun String.isUnnamed() = isBlank() || equals("Empty field", ignoreCase = true)

/** Typing [text] here. [searching] if Drift is on a search in this very app. It must be the user's own words, and anything but a search is shown to them first. */
internal fun AgentItem.entryDecision(
    goal: String, text: String, app: String, startedHere: Boolean, submit: Boolean = false,
    namedApps: List<String> = emptyList(), searching: Boolean = false
): Decision {
    if (!target.editable || !target.editor || !target.available || !text.isVisibleValue(MAX_ENTRY)) return Decision.MISSING
    val own = goal.supplies(text) || searching && submit && goal.hasWordsOf(text)
    val harmless = own && !privateControl(text) && !unsafeRequest.containsMatchIn(text) && !label.riskyControl()
    if (!harmless) return Decision.MANUAL
    // Some apps leave the field that their Search button opens without a name.
    if (!target.isSearchControl() && !(searching && submit && label.isUnnamed())) return Decision.REVIEW
    val rightApp = app.isNotBlank() && app != "Current app" && goal.supplies(app) ||
        startedHere && namedApps.isEmpty() && !onThisPhone.containsMatchIn(goal)
    return when {
        !rightApp || onThisPhone.containsMatchIn(text) -> Decision.MANUAL
        submit -> Decision.DIRECT
        else -> Decision.REVIEW
    }
}

private val betweenWords = Regex("""[^\p{L}\p{M}\p{N}]+""")

/** [query] is made of several words that are all in this request, in any order, or in [others]. */
internal fun String.hasWordsOf(query: String, others: Set<String> = emptySet()): Boolean {
    val words = query.split(betweenWords).filter(String::isNotEmpty)
    return words.size > 1 && words.all { mentions(it) || it.lowercase() in others }
}

/** How the day that [goal] speaks of, such as "tomorrow", can be written out as a date. */
internal fun dayWords(goal: String, today: LocalDate): Set<String> {
    val days = buildList {
        if (goal.mentions("today") || goal.mentions("tonight")) add(today)
        if (goal.mentions("day after tomorrow")) add(today.plusDays(2))
        else if (goal.mentions("tomorrow")) add(today.plusDays(1))
        for (day in DayOfWeek.entries) if (goal.mentions(day.name)) add(today.with(TemporalAdjusters.next(day)))
    }
    return days.flatMapTo(HashSet()) { day ->
        val month = day.month.getDisplayName(TextStyle.FULL, Locale.ENGLISH).lowercase()
        listOf("${day.dayOfMonth}", month, month.take(3), "${day.year}", day.dayOfWeek.name.lowercase())
    }
}

/**
 * Sending words to a search site. They have to come from this request, or from [previousGoal] if
 * the user now only says where to search for them. The one exception is a name in [found].
 */
internal fun WebSearch.agentDecision(goal: String, continuing: Boolean = false, previousGoal: String? = null,
                                     today: LocalDate = LocalDate.now(), trusted: Boolean = false,
                                     found: FoundNames? = null): Decision {
    val harmless = query.isVisibleValue(MAX_ENTRY) && !privateControl(query) && !unsafeRequest.containsMatchIn(query)
    if (!harmless || onThisPhone.containsMatchIn(goal)) return Decision.MANUAL
    val sites = SearchSite.entries.filter { goal.supplies(it.label) }
    val named = site in sites
    if (sites.isNotEmpty() && !named) return Decision.MANUAL
    if (goal.supplies(query)) return when {
        named -> Decision.DIRECT
        continuing -> Decision.MANUAL
        else -> Decision.REVIEW
    }
    // The same words in another order are still the user's, but they get to see them first.
    if (goal.hasWordsOf(query, dayWords(goal, today))) when {
        // Nothing from a screen can be in there, so later in a task it is just as harmless.
        trusted && named -> return Decision.DIRECT
        !continuing -> return Decision.REVIEW
    }
    if (named && found?.allow(goal, query) == true) return if (trusted) Decision.DIRECT else Decision.REVIEW
    val earlier = previousGoal?.takeIf { named && !continuing && !wantsEmailDraft(it) } ?: return Decision.MANUAL
    return if (agentDecision(earlier) == Decision.MANUAL) Decision.MANUAL else Decision.REVIEW
}
