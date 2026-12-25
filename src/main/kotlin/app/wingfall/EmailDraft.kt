package app.wingfall

import android.content.ClipData
import android.content.ClipDescription
import android.content.Intent
import android.os.PersistableBundle
import androidx.core.net.toUri
import java.text.Normalizer

/* Emails that Drift writes but never sends, and which words about email may leave the phone. */

/** The same text whatever kind of colon, @ or hyphen was pasted. Only for checking, never for showing. */
private fun String.forChecking() = Normalizer.normalize(this, Normalizer.Form.NFKC).replace('\u2010', '-')

private const val WRITES = """(?:write|draft|compose|prepare|create|put together)"""
private const val EMAIL = """e-?mail"""
private const val EMAIL_IN_INDIA = """(?:ई-?मेल|ఈ-?మెయిల్)"""
private const val WRITES_IN_INDIA = """(?:लिखो|लिखिए|लिख दो|ड्राफ्ट|రాయి|రాయండి|రాసి ?పెట్టు|డ్రాఫ్ట్)"""

private fun anyCase(form: String) = Regex(form, RegexOption.IGNORE_CASE)

/** "Could you write a short thank-you email …": it starts with that, and a few words may describe the email. */
private val asksForDraft = listOf(
    anyCase("""^(?:please +)?(?:(?:can|could|will|would) you +)?(?:please +)?(?:help me +)?$WRITES +(?:[\p{L}-]+,? +){0,6}$EMAIL\b"""),
    anyCase("""^[^.!?।]{0,60}$EMAIL_IN_INDIA[^.!?।]{0,60}$WRITES_IN_INDIA(?![\p{L}\p{M}])""")
)
/** Writing an email somewhere inside a longer request, such as "open Notes and compose an email". */
private val writesEmail = anyCase("""\b$WRITES\b.*\b${EMAIL}s?\b""")
private val aboutEmail = anyCase("""\b${EMAIL}s?\b""")
private val theAddress = anyCase("""\b$EMAIL[ -]+address\b""")
private val alsoSends = anyCase(
    """(?:[,.!?]|\b(?:and|then|also|next)\b)\s*(?:please\s+)?(?:send|submit|deliver|forward|post|share)\b"""
)
/** Drift can't tell what exactly is asked for in these languages, so emails to write or send are left to the user. */
private val emailElsewhere = Regex("邮件|郵件|电邮|電郵|メール|correo|courriel", RegexOption.IGNORE_CASE)
private val sharesElsewhere = Regex("写|寫|起草|发|發|送|書|地址|アドレス|escrib|redact|env[ií]|direcci[oó]n|écri|rédig|envoy|adresse", RegexOption.IGNORE_CASE)
private val writesAndSendsInIndia = Regex("$EMAIL_IN_INDIA.*(?:लिख|ड्राफ्ट|రాసి|రాయి|డ్రాఫ్ట్).*(?:भेज|పంపు|పంపిం|పంపండి)")
private val headerLine = Regex(
    """^\s*(?:to|from|cc|bcc|reply-to|subject|attachment|content-type)\s*:""", setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE)
)

private fun String.isDraftRequest() = asksForDraft.any { it.containsMatchIn(this) }

internal fun wantsEmailDraft(goal: String) = goal.forChecking().isDraftRequest()

/**
 * "Email" by itself counts as private, because fields are called that. In a sentence it can be harmless,
 * so it is left out here and everything that could be an address is looked for instead.
 */
private fun String.sharesNothing(values: String = this) =
    !privateControl(aboutEmail.replace(this, "letter")) && !theAddress.containsMatchIn(this) && !privateAnswer.containsMatchIn(values)

/** For what a model wrote, and for names on the screen. */
internal fun safeReplyText(line: String): Boolean = line.forChecking().let { it.sharesNothing(values = it.withoutResults()) }

/** Whether a request may go to a model, as far as email and secrets are concerned. */
internal fun safeAgentText(goal: String): Boolean {
    val text = goal.forChecking()
    if (writesAndSendsInIndia.containsMatchIn(text)) return false
    if (emailElsewhere.containsMatchIn(text) && sharesElsewhere.containsMatchIn(text)) return false
    val draft = text.isDraftRequest()
    if (!draft && !aboutEmail.containsMatchIn(text)) return !privateControl(text)
    if (headerLine.containsMatchIn(text) || alsoSends.containsMatchIn(text)) return false
    // The word is excused once, as the thing to write. After that it is about someone's email.
    if (draft) return text.sharesNothing() && !privateControl(aboutEmail.replaceFirst(text, "letter"))
    return !writesEmail.containsMatchIn(text) && safeReplyText(goal)
}

// ---- A finished draft

internal const val DRAFT_SUBJECT_LIMIT = 96
internal const val DRAFT_BODY_LIMIT = 1200
private const val DRAFT_LINES = 15

internal fun validDraftPart(value: String, subject: Boolean): Boolean {
    val (longest, lines) = if (subject) DRAFT_SUBJECT_LIMIT to 1 else DRAFT_BODY_LIMIT to DRAFT_LINES
    val tidy = value.isNotEmpty() && value.length <= longest && value.trim() == value
    if (!tidy || value.count { it == '\n' } >= lines) return false
    val text = value.forChecking()
    // Mail apps could take a line like "Bcc: …" for an instruction.
    if (headerLine.containsMatchIn(text)) return false
    val flat = text.replace('\n', ' ')
    return flat.isVisibleValue(longest) && safeReplyText(flat)
}

/** Android then hides the words in its preview of the clipboard. */
internal fun sensitiveClip(words: String): ClipData {
    // The name is only public from Android 13 on, but older versions know it too.
    val private = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
    val description = ClipDescription(null, arrayOf(ClipDescription.MIMETYPE_TEXT_PLAIN)).apply { extras = private }
    return ClipData(description, ClipData.Item(words))
}

internal fun AgentAction.Draft.clip(): ClipData = sensitiveClip("$subject\n\n$body")

/** Opens a mail app with the draft in it. The user picks who gets it. */
internal fun AgentAction.Draft.mailIntent(): Intent = Intent(Intent.ACTION_SENDTO).apply {
    data = "mailto:".toUri()
    flags = Intent.FLAG_ACTIVITY_NEW_TASK
    putExtra(Intent.EXTRA_SUBJECT, subject)
    putExtra(Intent.EXTRA_TEXT, body)
}

// ---- Other words to use elsewhere

private val asksForWords = wordsAnywhere("write, rewrite, draft, compose, reword, translate, लिखो, రాయి")

/** The user asked for words to use elsewhere, and not only for an answer to read. */
internal fun wantsWords(goal: String) = asksForWords.containsMatchIn(goal)

/** Looking for a message to reply to may find none, and then there is no draft to copy. */
internal fun String.holdsDraft(goal: String) = !isReadingGoal(goal) || draftedWords() != this

/** A draft without a first line such as "Reply to Alex:" and without a last remark in brackets. */
internal fun String.draftedWords(): String {
    val lines = lines().dropWhile(String::isBlank).dropLastWhile(String::isBlank)
    if (lines.size < 2 || !lines.first().trimEnd().endsWith(':')) return this
    val last = lines.last().trim()
    val remark = lines.size > 2 && last.startsWith('(') && last.endsWith(')')
    return lines.drop(1).dropLast(if (remark) 1 else 0).joinToString("\n").trim()
}
