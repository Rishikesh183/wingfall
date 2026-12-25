package app.wingfall

internal enum class ChatApp(val label: String, val pkg: String?) {
    WHATSAPP("WhatsApp", "com.whatsapp"),
    BUSINESS("WhatsApp Business", "com.whatsapp.w4b"),
    SMS("SMS", null)
}

// A message is only ever constructed from a direct user command, never a planner action.
internal sealed interface ContactCommand {
    val recipient: String?
    val named get() = recipient?.any(Char::isLetter) == true
}

internal data class PhoneCall(override val recipient: String) : ContactCommand
internal data class ChatLookup(val app: ChatApp, override val recipient: String) : ContactCommand
internal data class MessageCommand(val app: ChatApp?, override val recipient: String?, val body: String) : ContactCommand {
    fun quickSend(enabled: Boolean) = enabled && named && greeting.matches(body)
}

private const val GREETING = """(?:hi|hello|hey|thanks|thank you|good morning|good night|good evening)[.!]?"""
private val greeting = Regex(GREETING,
    RegexOption.IGNORE_CASE)
private const val CHANNEL = """(?:whatsapp(?: business)?|sms|text)"""
private const val VIA = """(?:on|via|using|in)"""
private const val INTRO = """(?:send +)?(?:an? +)?"""
private val politeMessage = Regex("""^(?:(?:can|could|would) you +)?(?:please +)?""", RegexOption.IGNORE_CASE)
private val messageStart = Regex("""^(?:$INTRO$CHANNEL|reply|message|send here|send (?:an? )?message)\b|^(?:send|say) .+ $VIA $CHANNEL\b""",
    RegexOption.IGNORE_CASE)
private val recipientFirst = Regex("""$INTRO($CHANNEL)(?: +message)? +(?:to +)?(.+)""", RegexOption.IGNORE_CASE)
private val channelMiddle = Regex("""$INTRO(?:message +(?:to +)?)?(.+?) +$VIA +($CHANNEL)(.+)""", RegexOption.IGNORE_CASE)
private val bodyFirst = Regex("""(?:send|say) +(.+?) +to +(.+?) +$VIA +($CHANNEL)[.]?""", RegexOption.IGNORE_CASE)
private val channelLast = Regex("""$INTRO(?:message +(?:to +)?)(.+?) +$VIA +($CHANNEL)[.]?""", RegexOption.IGNORE_CASE)
private val here = Regex("""(?:reply(?: here)?|send here|message here)(?: *: *| +(?:saying +)?)(?!to\b)(.+)""", RegexOption.IGNORE_CASE)
private val splitBody = Regex("""(.+?)(?: *: *| +(?:saying|that says|say) +| +(?=["“]))(.+)""", RegexOption.IGNORE_CASE)
private val recipientName = Regex("""[\p{L}][\p{L}\p{M} .’'_-]{0,79}""")
private val multipleRecipients = Regex("""\b(?:and|or|then|also|instead|except|cancel|stop|not|don't|don’t)\b""",
    RegexOption.IGNORE_CASE)
private val numberShape = Regex("""\+?[0-9 ()-]+""")
internal fun phoneDigits(value: String): String? {
    if (!numberShape.matches(value)) return null
    val digits = value.filter(Char::isDigit)
    if (digits.length !in 7..15) return null
    return if (value.startsWith("+")) "+$digits" else digits
}

internal fun isMessageGoal(goal: String) =
    messageStart.containsMatchIn(goal.trimStart().replaceFirst(politeMessage, ""))

private val phoneCall = Regex("""(?:open +(?:the +)?(?:phone|dialer)(?: +app)?(?:,? +(?:and |then |and then )?)?)?(?:call|dial)\b(.*)""", RegexOption.IGNORE_CASE)
private val launchChat = Regex("""(?:open|launch) +(whatsapp(?: business)?)(?:,? +(?:and |then |and then )?)(send|say|message|search|find) +(.+)""", RegexOption.IGNORE_CASE)
private val messageIntro = Regex("""^(?:send +)?(?:a +)?message +(?:to +)?""", RegexOption.IGNORE_CASE)
private val lookup = Regex("""(?:search(?: +for)?|find) +(.+?)(?: +(?:on|in) +(whatsapp(?: business)?))?""", RegexOption.IGNORE_CASE)
private val contextualSend = Regex("""(?:send|say) +(.+?) +to +(.+)""", RegexOption.IGNORE_CASE)
private val greetingAfterName = Regex("""(.+?) +($GREETING)""", RegexOption.IGNORE_CASE)
// "Send the photo to Alex" names an attachment or a transfer, never literal message text.
private val attachment = Regex("""(?:(?:the|a|an|my|this|that|these|those|some) +)?(?:money|cash|it|them|this|that|""" +
    """a message|messages?|files?|photos?|pictures?|pics?|images?|videos?|(?:live )?location|documents?|docs?|pdfs?|""" +
    """stickers?|gifs?|voice (?:notes?|messages?)|audio|contacts?|links?|screenshots?|payments?|requests?)""",
    RegexOption.IGNORE_CASE)
private val articleGreeting = Regex("""an? +($GREETING)""", RegexOption.IGNORE_CASE)
private val recipientThenGreeting = Regex("""(?:send|say|text) +(.+?) +($GREETING)""", RegexOption.IGNORE_CASE)
private val recipientThenMessage = Regex("""(?:send|text) +(.+?) +an? +message""", RegexOption.IGNORE_CASE)
private val anotherRoute = Regex("""\b(?:in|on|via|using|for|to|youtube|google|whatsapp|sms|business|call|dial|send|search)\b""", RegexOption.IGNORE_CASE)

private fun String.recipientOrNull(): String? {
    val name = trim().removeSuffix(".").trimEnd()
    return name.takeIf { phoneDigits(it) != null || recipientName.matches(it) && !multipleRecipients.containsMatchIn(it) }
}

private fun whatsappPackage(pkg: String?) = ChatApp.entries.firstOrNull { it.pkg != null && it.pkg == pkg }

private val bareMessage = Regex("""(?:send +)?(?:a +)?message""", RegexOption.IGNORE_CASE)
private val namedMessage = Regex("""(?:send +)?(?:a +)?($CHANNEL) +message|(?:send +)?(?:a +)?message +$VIA +($CHANNEL)""",
    RegexOption.IGNORE_CASE)

// Never infer the recipient from the visible conversation.
internal fun messageNeedsRecipient(goal: String, pkg: String?): ChatApp? {
    val phrase = goal.trim().replaceFirst(politeMessage, "").removeSuffix(".")
    if (bareMessage.matches(phrase)) return whatsappPackage(pkg)
    launchChat.matchEntire(phrase)?.destructured?.let { (channel, verb, rest) ->
        if (bareMessage.matches("$verb $rest")) return ChatApp.entries.singleOrNull { it.label.equals(channel, true) }
    }
    val match = namedMessage.matchEntire(phrase) ?: return null
    val name = match.groupValues[1].ifEmpty { match.groupValues[2] }
    return if (name.equals("text", true)) ChatApp.SMS else ChatApp.entries.singleOrNull { it.label.equals(name, true) }
}

private val reading = Regex("""\b(?:unread|latest|newest|recent|last|new)\b.{0,40}\b(?:messages?|chats?|texts?)\b""", RegexOption.IGNORE_CASE)
private val delivering = Regex("""^(?:send|message|text|reply|say|call|dial)\b|\b(?:and|then) (?:send|reply|text|message|say)\b""",
    RegexOption.IGNORE_CASE)

/** "Find my latest unread message" is about reading chats, and "my latest unread message" is nobody's name. */
internal fun isReadingGoal(goal: String) = reading.containsMatchIn(goal) &&
    !delivering.containsMatchIn(goal.trim().replaceFirst(politeMessage, ""))

internal fun isContactGoal(goal: String, pkg: String? = null): Boolean {
    if (isReadingGoal(goal)) return false
    val phrase = goal.trim().replaceFirst(politeMessage, "")
    return isMessageGoal(goal) || phoneCall.matches(phrase) || launchChat.matches(phrase) ||
        contextualSend.matches(phrase) || lookup.matchEntire(phrase.removeSuffix("."))?.let {
            it.groupValues[2].isNotEmpty() || whatsappPackage(pkg) != null && !anotherRoute.containsMatchIn(it.groupValues[1])
        } == true
}

internal fun contactCommand(goal: String, pkg: String? = null): ContactCommand? {
    if (!goal.isVisibleValue(MAX_GOAL)) return null
    val phrase = goal.trim().replaceFirst(politeMessage, "")
    phoneCall.matchEntire(phrase)?.let {
        val name = it.groupValues[1].trim().replaceFirst(Regex("^to +", RegexOption.IGNORE_CASE), "")
            .recipientOrNull() ?: return null
        return if (anotherRoute.containsMatchIn(name)) null else PhoneCall(name)
    }
    launchChat.matchEntire(phrase)?.destructured?.let { (app, verb, rest) ->
        // Parse only the user's literal second clause, with the explicitly named app.
        return chatFollowUp("$verb $rest", ChatApp.entries.first { it.label.equals(app, true) })
    }
    messageCommand(phrase)?.let { return it }
    lookup.matchEntire(phrase.removeSuffix("."))?.destructured?.let { (raw, channel) ->
        val app = ChatApp.entries.firstOrNull { it.label.equals(channel, true) } ?: whatsappPackage(pkg) ?: return null
        return lookupChat(raw, app)
    }
    return chatFollowUp(phrase, whatsappPackage(pkg) ?: return null)
}

// An incomplete request is never itself a send command.
internal fun missingBody(goal: String, pkg: String?): ChatLookup? {
    if (contactCommand(goal, pkg) != null || !goal.isVisibleValue(MAX_GOAL)) return null
    var phrase = goal.trim().replaceFirst(politeMessage, "")
    var app = whatsappPackage(pkg)
    launchChat.matchEntire(phrase)?.destructured?.let { (channel, verb, rest) ->
        app = ChatApp.entries.firstOrNull { it.label.equals(channel, true) }
        phrase = "$verb $rest"
    }
    recipientThenMessage.matchEntire(phrase.removeSuffix("."))?.let { return lookupChat(it.groupValues[1], app ?: return null) }
    val intro = messageIntro.find(phrase) ?: return null
    val raw = phrase.substring(intro.range.last + 1)
    if (Regex("""\b(say|saying|that says|here)\b""", RegexOption.IGNORE_CASE).containsMatchIn(raw)) return null
    return lookupChat(raw, app ?: return null)
}

internal fun ContactCommand.withRecipient(words: String): ContactCommand? {
    val name = words.recipientOrNull() ?: return null
    if (anotherRoute.containsMatchIn(name)) return null
    return when (this) {
        is MessageCommand -> copy(recipient = name)
        is PhoneCall -> copy(recipient = name)
        is ChatLookup -> copy(recipient = name)
    }
}

internal fun lookupChat(raw: String, app: ChatApp): ChatLookup? {
    val name = raw.recipientOrNull() ?: return null
    return if (anotherRoute.containsMatchIn(name)) null else ChatLookup(app, name)
}

private fun chatFollowUp(phrase: String, app: ChatApp): ContactCommand? {
    messageIntro.find(phrase)?.let {
        return messageCommand("${app.label} " + phrase.substring(it.range.last + 1))
    }
    lookup.matchEntire(phrase.removeSuffix("."))?.let {
        return if (it.groupValues[2].isEmpty()) lookupChat(it.groupValues[1], app) else null
    }
    contextualSend.matchEntire(phrase)?.destructured?.let { (body, raw) ->
        val name = raw.recipientOrNull() ?: return null
        if (anotherRoute.containsMatchIn(name) || attachment.matches(body)) return null
        return messageCommand("${app.label} $name: $body")
    }
    // "Send Alex hi": a saved name followed by one simple greeting.
    recipientThenGreeting.matchEntire(phrase.removeSuffix("."))?.destructured?.let { (raw, text) ->
        val name = raw.recipientOrNull() ?: return null
        if (anotherRoute.containsMatchIn(name)) return null
        return messageCommand("${app.label} $name: $text")
    }
    return null
}

internal fun messageCommand(goal: String): MessageCommand? {
    if (!goal.isVisibleValue(MAX_GOAL)) return null
    val phrase = goal.trim().replaceFirst(politeMessage, "")
    fun message(channel: String?, target: String?, literal: String): MessageCommand? {
        val app = when (channel?.lowercase()) {
            "whatsapp" -> ChatApp.WHATSAPP
            "whatsapp business" -> ChatApp.BUSINESS
            "text", "sms" -> ChatApp.SMS
            else -> null
        }
        val recipient = if (target == null) null else target.recipientOrNull() ?: return null
        val text = literal.trim()
        val quoted = text.removeSurrounding("\"").removeSurrounding("“", "”").removeSurrounding("'")
        val body = articleGreeting.matchEntire(quoted)?.groupValues?.get(1) ?: quoted
        if (body.isBlank() || body != body.trim() || body.any { it in "\"“”" } || attachment.matches(body)) return null
        return MessageCommand(app, recipient, body)
    }
    here.matchEntire(phrase)?.let { return message(null, null, it.groupValues[1]) }
    fun split(channel: String, rest: String): MessageCommand? {
        splitBody.matchEntire(rest)?.destructured?.let { (name, text) -> return message(channel, name, text) }
        val (name, text) = greetingAfterName.matchEntire(rest)?.destructured ?: return null
        return message(channel, name, text)
    }
    recipientFirst.matchEntire(phrase)?.destructured?.let { (channel, rest) -> return split(channel, rest) }
    channelLast.matchEntire(phrase)?.destructured?.let { (rest, channel) -> return split(channel, rest) }
    bodyFirst.matchEntire(phrase)?.destructured?.let { (body, name, channel) -> return message(channel, name, body) }
    channelMiddle.matchEntire(phrase)?.destructured?.let { (name, channel, text) ->
        if (phrase.startsWith("message ", true) || phrase.startsWith("send ", true)) return split(channel, name + text)
    }
    return null
}

// The words after a send verb: "open WhatsApp and send a message to Alex Lee that I'm late on WhatsApp"
// reads as app WhatsApp, text "Alex Lee that I'm late". The recipient is found later against saved names.
internal data class MessageTail(val app: ChatApp?, val text: String)

private val tailStart = Regex(
    """^(?:(?:open|launch|go to) +(whatsapp(?: business)?)(?: *,? *(?:and(?: then)?|then))? +)?""" +
        """(send|text|message|msg|whatsapp|tell|ping)(?: +(?:an?|the))?(?: +(whatsapp(?: business)?|sms|text))?""" +
        """(?: +(?:message|msg|text))?(?: +to)? +(.+)$""",
    RegexOption.IGNORE_CASE
)
private val tailChannel = Regex(
    """(.+?)(?: +(?:on|via|in|using|through|over|by) +(whatsapp(?: business)?|sms|text(?: message)?))?[.!]?""",
    RegexOption.IGNORE_CASE
)
private val bodyLead = Regex(
    """^(?:[:,;\-–—]+\s*|(?:that|saying|say|says|to say|and say|and tell (?:him|her|them)|telling (?:him|her|them)|""" +
        """tell (?:him|her|them)|with (?:the )?(?:message|text)|the message|message|text)(?=[\s:,;]|$)[\s:,;]*)+""",
    RegexOption.IGNORE_CASE
)

private fun chatApp(name: String?): ChatApp? = when (name?.lowercase()) {
    null, "" -> null
    "whatsapp" -> ChatApp.WHATSAPP
    "whatsapp business" -> ChatApp.BUSINESS
    else -> ChatApp.SMS
}

internal fun messageTail(goal: String): MessageTail? {
    if (!goal.isVisibleValue(MAX_GOAL)) return null
    val phrase = goal.trim().replaceFirst(politeMessage, "")
    val start = tailStart.matchEntire(phrase) ?: return null
    val (opened, verb, named, rest) = start.destructured
    val end = tailChannel.matchEntire(rest.trim()) ?: return null
    val text = end.groupValues[1].trim()
    if (text.isEmpty()) return null
    val byVerb = if (verb.equals("whatsapp", true) || verb.equals("text", true)) chatApp(verb) else null
    return MessageTail(chatApp(opened) ?: chatApp(named) ?: chatApp(end.groupValues[2]) ?: byVerb, text)
}

// The literal message after the name, without the joining word: "that hey Alex" sends "hey Alex".
internal fun messageBody(rest: String): String? {
    val text = rest.replaceFirst(bodyLead, "").trim()
    val quoted = text.removeSurrounding("\"").removeSurrounding("“", "”").removeSurrounding("'").trim()
    val body = articleGreeting.matchEntire(quoted)?.groupValues?.get(1) ?: quoted
    if (body.isBlank() || body.any { it in "\"“”" } || attachment.matches(body)) return null
    return body
}
