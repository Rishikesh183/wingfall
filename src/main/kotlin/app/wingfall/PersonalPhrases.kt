package app.wingfall

import android.content.Context
import java.text.Normalizer

private val phraseShape = Regex("""[\p{L}\p{M}\p{N} '’.,!?¿¡؟。，！？।-]*\p{L}[\p{L}\p{M}\p{N} '’.,!?¿¡؟。，！？।-]*""")

/** Accents can be stored in two ways. Saving and looking up must use the same one. */
private fun stored(phrase: String): String? =
    phrase.takeIf { it.length in 1..96 }?.let { Normalizer.normalize(it.trim(' '), Normalizer.Form.NFC) }

/** [value] as it would be saved, or null if Drift already understands it or it cannot be a phrase. */
internal fun phraseName(value: String): String? = stored(value)?.takeIf { phrase ->
    phraseShape.matches(phrase) && !isAppRequest(phrase) && !isMapRequest(phrase) &&
        parseCommand(phrase) == null && suggestCommand(phrase) { false } == null
}

/** The user's own words for opening a page, kept on this phone. */
internal class PersonalPhrases(context: Context) {
    private val saved = context.getSharedPreferences("personal_phrases", Context.MODE_PRIVATE)

    val entries: List<Pair<String, Destination?>> get() = saved.all.keys.sorted().map { it to get(it) }

    operator fun get(value: String): Destination? {
        val phrase = stored(value) ?: return null
        val page = Destination.entries.find { it.name == saved.getString(phrase, null) }
        // An update may have taught Drift a new command with the same words. That one wins.
        return page?.takeIf { phraseName(phrase) != null }
    }

    /** False if the phrase cannot be used or is already taken. */
    fun add(value: String, destination: Destination): Boolean {
        val phrase = phraseName(value)?.takeUnless(saved::contains) ?: return false
        saved.edit().putString(phrase, destination.name).apply()
        return true
    }

    fun forget(name: String) = saved.edit().remove(name).apply()
}
