package app.wingfall

import org.json.JSONArray
import org.json.JSONObject

/**
 * Reads JSON that came from a server or a model, and accepts nothing doubtful.
 *
 * Android's own parser lets through repeated keys, made-up escapes, comments and unquoted words.
 * A reply that can be read in two ways must never turn into a tap, so all of those fail here.
 */
internal class StrictJson private constructor(private val text: String) {
    private var at = 0

    private fun fail(): Nothing = throw IllegalArgumentException("Not plain JSON at $at")
    private fun peek() = if (at < text.length) text[at] else fail()

    private fun space() {
        while (at < text.length && text[at] in " \t\r\n") at++
    }

    private fun take(expected: Char) {
        if (peek() != expected) fail()
        at++
    }

    private fun word(word: String, value: Any): Any {
        if (!text.startsWith(word, at)) fail()
        at += word.length
        return value
    }

    private fun value(depth: Int): Any {
        if (depth > MAX_DEPTH) fail()
        space()
        val found = when (peek()) {
            '{' -> record(depth)
            '[' -> list(depth)
            '"' -> string()
            't' -> word("true", true)
            'f' -> word("false", false)
            'n' -> word("null", JSONObject.NULL)
            else -> number()
        }
        space()
        return found
    }

    /** Runs [entry] for each comma-separated part up to [end]. */
    private inline fun parts(end: Char, entry: () -> Unit) {
        at++
        space()
        if (peek() == end) {
            at++
            return
        }
        while (true) {
            entry()
            if (peek() == end) break
            take(',')
            space()
        }
        at++
    }

    private fun record(depth: Int) = JSONObject().also { result ->
        parts('}') {
            if (peek() != '"') fail()
            val name = string()
            if (result.has(name)) fail()
            space()
            take(':')
            result.put(name, value(depth + 1))
        }
    }

    private fun list(depth: Int) = JSONArray().also { result -> parts(']') { result.put(value(depth + 1)) } }

    private fun string(): String {
        take('"')
        val result = StringBuilder()
        while (true) {
            val char = peek()
            at++
            when {
                char == '"' -> return result.toString()
                char < ' ' -> fail()
                char != '\\' -> result.append(char)
                else -> result.append(escaped())
            }
        }
    }

    private fun escaped(): Char {
        val kind = peek()
        at++
        if (kind == 'u') {
            var code = 0
            repeat(4) {
                val digit = Character.digit(peek(), 16)
                if (digit < 0 || peek() > 'f') fail()
                code = code * 16 + digit
                at++
            }
            return code.toChar()
        }
        val index = "\"\\/bfnrt".indexOf(kind)
        return if (index < 0) fail() else "\"\\/\b\u000C\n\r\t"[index]
    }

    private fun number(): Any {
        val match = NUMBER.matchAt(text, at) ?: fail()
        at = match.range.last + 1
        return match.value.toIntOrNull() ?: match.value.toLongOrNull() ?: match.value.toDouble()
    }

    companion object {
        private const val MAX_DEPTH = 33
        private val NUMBER = Regex("""-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?""")

        fun parse(text: String): Any = StrictJson(text).run {
            value(0).also { if (at != text.length) fail() }
        }
    }
}

internal fun checkedObject(input: String) = requireNotNull(StrictJson.parse(input) as? JSONObject) { "Not an object" }

internal fun JSONArray.objects() = List(length()) { getJSONObject(it) }

/** The text under [name], or null when it is missing or null. Any other kind of value is an error. */
internal fun JSONObject.textOrNull(name: String): String? = if (isNull(name)) null else get(name) as String

/** How much was used, from a "usage" object whose two counts go by different names in each API. */
internal fun JSONObject.usageCounts(input: String, output: String): PlannerUsage {
    fun count(name: String) = (get(name) as Int).also { require(it >= 0) }
    return PlannerUsage(count(input), count(output))
}
