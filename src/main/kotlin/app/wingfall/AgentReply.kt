package app.wingfall

import android.util.JsonReader
import android.util.JsonToken
import java.io.StringReader

/*
 * Reads the model's reply. It has to be one JSON object with one action and only the fields that
 * belong to it. Whatever is left over makes the whole reply invalid, so nothing is ever guessed.
 */

private const val MOST_FIELDS = 5
private const val MOST_DIGITS = 6

internal fun parseAgentAction(content: String): AgentAction = parseAgentReply(content).action

internal fun parseAgentReply(content: String): AgentReply {
    require(content.length in 2..AGENT_REPLY_LIMIT)
    val fields = strictReader(content).use { reader ->
        ReplyFields.read(reader).also { require(reader.peek() == JsonToken.END_DOCUMENT) }
    }
    // A note that can't be used is dropped. It must not cost the step it came with.
    val note = if ("note" in fields) fields.string("note").noteOrNull() else null
    return AgentReply(fields.action(), note).also { fields.requireEmpty() }
}

private fun ReplyFields.action(): AgentAction {
    val name = names.singleOrNull(actions::containsKey)
    // "submit" is an action when it stands alone, and part of "type" otherwise.
    if (name == null) {
        require(flag("submit"))
        return AgentAction.Submit
    }
    return actions.getValue(name)(name)
}

private val actions: Map<String, ReplyFields.(String) -> AgentAction> = buildMap {
    put("open") { name ->
        val shows = "pointAt" in this
        val target = if (shows) label("pointAt") else if ("target" in this) label("target") else null
        // Going on to a target and stopping after the launch exclude each other.
        val only = target == null && flag("only")
        AgentAction.Open(label(name), target, shows, only)
    }
    put("appSearch") { AgentAction.AppSearch(label(it), entry("query"), flag("only")) }
    put("search") { name ->
        val site = SearchSite.valueOf(label(name).uppercase())
        AgentAction.Search(WebSearch(site, entry("query")), flag("browser"), flag("only"))
    }
    put("defaultApp") { name ->
        val role = label(name)
        AgentAction.DefaultApp(AndroidHandler.entries.single { it.tool == role }, flag("only"))
    }
    put("settings") { name ->
        val page = label(name)
        AgentAction.Settings(SettingsPage.entries.single { it.tool == page })
    }
    put("locateApp") { AgentAction.LocateApp(label(it)) }

    put("tap") {
        flag("continue")
        AgentAction.Tap(id(it))
    }
    put("select") { AgentAction.Tap(id(it), finishOnSelection = !flag("continue")) }
    put("hold") { AgentAction.Hold(id(it)) }
    put("point") { AgentAction.Point(id(it)) }
    put("type") { AgentAction.Type(id(it), entry("text"), flag("submit")) }
    put("scroll") { AgentAction.Scroll(direction(it), optionalId("id")) }
    put("swipe") { AgentAction.Swipe(direction(it), optionalId("id")) }
    put("drag") { name ->
        val from = id(name)
        val to = id("to")
        require(from != to)
        AgentAction.Drag(from, to)
    }

    put("answer") { name ->
        val text = string(name)
        require(validAnswerText(text))
        AgentAction.Answer(text, optionalId("anchor"))
    }
    put("subject") { name ->
        val subject = string(name)
        val body = string("body")
        require(validDraftPart(subject, subject = true) && validDraftPart(body, subject = false))
        AgentAction.Draft(subject, body)
    }
    put("draw") { AgentAction.Draw(drawing(it), optionalId("canvas")) }
    put("done") { AgentAction.Done(label(it)) }

    val signs = mapOf("inspect" to AgentAction.Inspect, "apps" to AgentAction.Apps, "wait" to AgentAction.Wait,
        "blocked" to AgentAction.Blocked)
    for ((name, action) in signs) put(name) {
        flag(it)
        action
    }
    for (key in SystemNavigation.entries) put(key.tool) {
        flag(it)
        AgentAction.Navigate(key, follow = key in goesOn && flag("continue"))
    }
}

/** The fields of a reply. Taking one removes it, so what nobody asked for is still there at the end. */
private class ReplyFields private constructor(private val values: MutableMap<String, Any>) {
    /** A number as it was written. */
    private class Digits(val text: String)

    val names: Set<String> get() = values.keys

    operator fun contains(name: String) = name in values

    fun requireEmpty() = require(values.isEmpty())

    private inline fun <reified T> take(name: String): T = requireNotNull(values.remove(name) as? T)

    /** True or absent. Nothing ever has a reason to say false. */
    fun flag(name: String) = name in values && take<Boolean>(name).also { require(it) }

    fun string(name: String): String = take(name)

    private fun words(name: String, limit: Int) = string(name).also { require(it == it.trim() && it.isVisibleValue(limit)) }

    fun label(name: String) = words(name, MAX_LABEL)

    fun entry(name: String) = words(name, MAX_ENTRY)

    fun direction(name: String) = ScrollDirection.valueOf(label(name).uppercase())

    /** Some models put a number in quotes. That is fine as long as it is nothing but a plain number. */
    fun id(name: String): Int {
        val written = requireNotNull(values.remove(name))
        val text = if (written is Digits) written.text else written as? String
        require(!text.isNullOrEmpty() && text.length <= MOST_DIGITS && text.all { it in '0'..'9' } && text[0] != '0')
        return text.toInt().also { require(it <= AGENT_MAX_ITEMS) }
    }

    fun optionalId(name: String) = if (name in values) id(name) else null

    /** The same goes for a drawing, which some models put in quotes as a whole. */
    fun drawing(name: String): InkDrawing {
        val value = requireNotNull(values.remove(name))
        if (value is InkDrawing) return value
        val text = value as String
        require(text.startsWith("[") && text.endsWith("]"))
        return strictReader(text).use { reader ->
            requireNotNull(InkDrawing.read(reader)).also { require(reader.peek() == JsonToken.END_DOCUMENT) }
        }
    }

    companion object {
        fun read(reader: JsonReader): ReplyFields {
            val values = mutableMapOf<String, Any>()
            reader.beginObject()
            while (reader.hasNext()) {
                val name = reader.nextName()
                require(values.size < MOST_FIELDS && name !in values)
                values[name] = when (reader.peek()) {
                    JsonToken.STRING -> reader.nextString()
                    JsonToken.NUMBER -> Digits(reader.nextString())
                    JsonToken.BOOLEAN -> reader.nextBoolean()
                    JsonToken.BEGIN_ARRAY -> requireNotNull(InkDrawing.read(reader))
                    else -> throw IllegalArgumentException(name)
                }
            }
            reader.endObject()
            return ReplyFields(values)
        }
    }
}

private val stringBody = Regex("""[^"\\\u0000-\u001f]*+(?:\\(?:["\\/bfnrt]|u[0-9a-fA-F]{4})[^"\\\u0000-\u001f]*+)*+""")

/** Android's reader lets unknown escapes and raw line breaks through even when it is strict, so those are checked here. */
private fun strictReader(json: String): JsonReader {
    var at = json.indexOf('"')
    while (at >= 0) {
        val end = requireNotNull(stringBody.matchAt(json, at + 1)).range.last + 1
        val close = if (end > at) end else at + 1
        require(json.getOrNull(close) == '"')
        at = json.indexOf('"', close + 1)
    }
    return JsonReader(StringReader(json))
}

/** These lead to a page that the task can go on from. The others hand over to the user. */
private val goesOn = setOf(SystemNavigation.HOME, SystemNavigation.BACK, SystemNavigation.HIDE_KEYBOARD)

/** A task that has [collected] facts still owes the user an answer, so going back can't be its end. */
internal fun AgentAction.unfinished(collected: Boolean): AgentAction =
    if (collected && this is AgentAction.Navigate && key in goesOn) copy(follow = true) else this
