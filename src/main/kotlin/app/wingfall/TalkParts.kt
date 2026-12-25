package app.wingfall

/**
 * Works out when a person has finished talking, from how long the live
 * transcript has stood still.
 *
 * Waiting for the phone's own "speech ended" signal is slow. Here a short
 * pause is enough to start preparing a reply, and a slightly longer one
 * makes the turn final. If they carry on, the prepared reply is dropped.
 */
internal class TurnDetector {
    sealed interface Event {
        data class Prepare(val text: String) : Event
        data class Finish(val text: String) : Event
    }

    var text = ""
        private set
    var changedAt = 0L
        private set
    private var prepared = false
    private var prepares = 0

    fun hear(newText: String, now: Long) {
        val clean = newText.trim()
        if (clean.isEmpty() || clean.equals(text, ignoreCase = true)) return
        text = clean
        changedAt = now
        prepared = false
    }

    /** Forgets words that turned out not to be a turn. */
    fun clear() {
        text = ""
        prepared = false
    }

    fun poll(now: Long): Event? {
        if (text.isEmpty()) return null
        val still = now - changedAt
        val unfinished = text.lowercase().substringAfterLast(' ') in TRAILING
        if (still >= if (unfinished) UNFINISHED_MS else FINISH_MS) return Event.Finish(text)
        // Each early start costs tokens, so a halting speaker only gets a few.
        if (!prepared && !unfinished && still >= PREPARE_MS && prepares < MAX_PREPARES) {
            prepared = true
            prepares++
            return Event.Prepare(text)
        }
        return null
    }

    companion object {
        const val PREPARE_MS = 300L
        const val FINISH_MS = 700L
        const val UNFINISHED_MS = 1_600L
        const val MAX_PREPARES = 3
        // Nobody ends a sentence on these; they are still thinking.
        private val TRAILING = setOf(
            "and", "but", "or", "so", "because", "um", "uh", "the", "a", "an", "to", "of", "for",
            "with", "my", "is", "if", "then", "like", "in", "on", "at", "from", "about", "saying",
        )
    }
}

/** Cuts a streamed reply into pieces worth speaking, the first one early. */
internal class SpeechChunker {
    private val buffer = StringBuilder()
    private var spokenAny = false

    fun add(delta: String): List<String> {
        buffer.append(delta)
        val ready = mutableListOf<String>()
        while (true) {
            val end = cut() ?: break
            take(end)?.let(ready::add)
        }
        return ready
    }

    fun rest(): String? = take(buffer.length)

    private fun take(end: Int): String? {
        val piece = buffer.substring(0, end).replace(Regex("[*#`_]+"), "").replace(Regex("\\s+"), " ").trim()
        buffer.delete(0, end)
        if (piece.none { it.isLetterOrDigit() }) return null
        spokenAny = true
        return piece
    }

    private fun cut(): Int? {
        for (i in 0 until buffer.length - 1) {
            if (!buffer[i + 1].isWhitespace()) continue
            val c = buffer[i]
            if (c in ".!?" && !endsInShortForm(i)) return i + 1
            if (!spokenAny && c in ",;:" && i >= FIRST_CLAUSE_CHARS) return i + 1
        }
        if (buffer.length > MAX_CHARS) return buffer.lastIndexOf(" ").takeIf { it > 0 }
        return null
    }

    private fun endsInShortForm(dot: Int): Boolean =
        buffer.substring(0, dot).substringAfterLast(' ').lowercase() in SHORT_FORMS

    private companion object {
        const val FIRST_CLAUSE_CHARS = 14
        const val MAX_CHARS = 180
        val SHORT_FORMS = setOf("dr", "mr", "mrs", "ms", "st", "vs", "e.g", "i.e", "no")
    }
}

/** Splits a reply into words to say, or one job for the phone to do. */
internal class TalkReply {
    private val opening = StringBuilder()
    private var decided = false
    var isCommand = false
        private set

    /** Text that is safe to speak now. Empty while undecided or a command. */
    fun add(delta: String): String {
        if (decided && !isCommand) return delta
        opening.append(delta)
        if (decided) return ""
        val start = opening.trimStart()
        if (start.length < MARK.length && MARK.startsWith(start, ignoreCase = true)) return ""
        decided = true
        isCommand = start.startsWith(MARK, ignoreCase = true)
        return if (isCommand) "" else opening.toString()
    }

    val command: String?
        get() = if (!isCommand) null
        else opening.trimStart().drop(MARK.length).lineSequence().first().trim().ifEmpty { null }

    companion object { const val MARK = "DO:" }
}

/** What has been said so far. In memory only, and gone when the talk ends. */
internal class TalkHistory {
    data class Line(val role: String, val text: String)

    private val lines = ArrayDeque<Line>()
    private val spoken = HashSet<String>()

    /** Screen text can carry someone else's instructions. */
    var sawScreen = false

    fun add(role: String, text: String) {
        if (text.isBlank()) return
        if (role == "user") spoken += words(text)
        lines.addLast(Line(role, text.take(600)))
        while (lines.size > MAX_LINES) lines.removeFirst()
    }

    fun lines(): List<Line> = lines.toList()

    /**
     * The job to run. Once screen text has reached the model, its wording is only
     * used when the user has said every word that matters. Otherwise a page could
     * talk the model into a job nobody asked for.
     */
    fun jobFrom(said: String, asked: String): String =
        if (!sawScreen || words(asked).all { it in spoken || it in JOINING }) asked else said

    private fun words(text: String) = text.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }

    private companion object {
        const val MAX_LINES = 10
        val JOINING = setOf("a", "an", "the", "to", "for", "of", "in", "on", "at", "and", "with", "app", "saying")
    }
}

internal object TalkPhrases {
    private val START = Regex(
        "^(?:let'?s talk|(?:start )?(?:live )?talk(?: mode| to me| with me)?|start talking|start a conversation)$",
    )
    private val END = Regex(
        "^(?:stop talking|end (?:the )?(?:talk|conversation|chat)|stop (?:the )?(?:talk|conversation)|that'?s all|stop listening)$",
    )
    private val ABOUT_SCREEN = Regex(
        "\\b(?:screen|this|these|here|page|see|looking at|shown|above|below|that button)\\b",
    )

    private val INTERRUPT = Regex("^(?:stop|wait|no|cancel that|actually)[,.]?\\s+(?=\\S+\\s+\\S)", RegexOption.IGNORE_CASE)
    private val PLAIN = Regex("^(?:please )?(?:open|launch|scroll (?:up|down)|go (?:back|home)|show (?:notifications|recent apps))\\b")

    private fun clean(text: String) = text.lowercase().trim().trimEnd('.', '!', '?').replace('’', '\'')

    private val HUSH = setOf("stop", "wait", "no", "okay stop", "stop it", "hold on", "quiet")

    /** Asks for silence, not for an answer. */
    fun hushes(text: String): Boolean = clean(text) in HUSH

    /** Words said while a job runs: null to carry on, blank to stop, or stop and do this instead. */
    fun interrupts(text: String): String? {
        val said = text.trim()
        if (hushes(said) || ends(said)) return ""
        val start = INTERRUPT.find(said) ?: return null
        return said.substring(start.range.last + 1).trim()
    }

    /** Clear enough to start on the phone without asking the model what was meant. */
    fun isPlainCommand(text: String): Boolean = PLAIN.containsMatchIn(clean(text))

    fun starts(text: String): Boolean = START.matches(clean(text))
    fun ends(text: String): Boolean = END.matches(clean(text)) || WakePhrase.isGoodbye(text)

    /** Screen text is only attached when the words point at it. */
    fun needsScreen(text: String): Boolean = ABOUT_SCREEN.containsMatchIn(text.lowercase())
}
