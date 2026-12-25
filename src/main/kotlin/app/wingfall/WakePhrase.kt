package app.wingfall

import android.content.Context
import androidx.core.content.edit

internal var Context.wakePhraseEnabled: Boolean
    get() = getSharedPreferences("control_options", Context.MODE_PRIVATE).getBoolean("wake_phrase", false)
    set(value) = getSharedPreferences("control_options", Context.MODE_PRIVATE).edit { putBoolean("wake_phrase", value) }

/**
 * Finds "hey rishi" in recognised text. No voice training is involved, so the
 * spellings a speech engine is likely to choose are listed here.
 */
internal object WakePhrase {
    private const val NAME = "(?:rishi|rishie|rishy|reshi|rushi|reeshi|ऋषि|रिशी)"
    private val WAKE = Regex("\\b(?:hey|hay|hi),?\\s+$NAME(?![\\p{L}\\p{N}])", RegexOption.IGNORE_CASE)
    private val BYE = Regex("^(?:good)?bye,?\\s+$NAME[.!]?$", RegexOption.IGNORE_CASE)

    /** Null when absent; otherwise whatever was said after it, maybe blank. */
    fun commandAfter(heard: String): String? =
        WAKE.find(heard)?.let { heard.substring(it.range.last + 1).trimStart(',', '.', '!', '?', ' ').trim() }

    fun isGoodbye(heard: String): Boolean = BYE.matches(heard.trim())
}
