package app.wingfall

import java.util.IllformedLocaleException
import java.util.Locale

/** The language to listen in. Without a [tag] it is the phone's own. */
@JvmInline
value class SpeechLanguage private constructor(val tag: String?) {
    companion object {
        val DEVICE = SpeechLanguage(null)
        val ENGLISH = SpeechLanguage("en-US")
        val TELUGU = SpeechLanguage("te-IN")
        val HINDI = SpeechLanguage("hi-IN")

        /** Codes for "unknown", "no language" and "several". */
        private val noLanguage = setOf("und", "zxx", "mul", "mis")

        /** Reads a code such as "te-IN". The strict builder is used, since others drop the parts that are wrong. */
        fun parse(value: String): SpeechLanguage? {
            val code = value.trim().takeIf { it.length < 64 && '_' !in it } ?: return null
            val locale = try {
                Locale.Builder().setLanguageTag(code).build()
            } catch (_: IllformedLocaleException) {
                return null
            }
            val known = locale.language.length in 2..3 && locale.language !in noLanguage && !locale.hasExtensions()
            return if (known) SpeechLanguage(locale.toLanguageTag()) else null
        }
    }
}

/** A language in the list, by the name its speakers use and by the one the user knows it under. */
internal data class SpeechChoice(val language: SpeechLanguage, val nativeName: String, val localName: String) {
    fun matches(query: String) = listOfNotNull(localName, nativeName, language.tag).any { it.contains(query, ignoreCase = true) }
}

internal fun speechChoices(tags: List<String>, displayLocale: Locale): List<SpeechChoice> {
    val languages = tags.mapNotNullTo(LinkedHashSet(), SpeechLanguage::parse)
    return languages.map { language ->
        val locale = Locale.forLanguageTag(language.tag.orEmpty())
        SpeechChoice(language, nativeName = locale.getDisplayName(locale), localName = locale.getDisplayName(displayLocale))
    }.sortedBy(SpeechChoice::localName)
}
