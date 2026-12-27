package app.wingfall

import android.content.Context
import android.content.Intent
import android.net.Uri

// "Then search YouTube for a review of that exact mouse": the only time when words from a screen may be searched for.

private const val MOST_NAMES = 120
private const val LONGEST_NAME = 200
private const val LONGEST_QUERY = 100

private val pointsBack = Regex(
    """\b(?:that|this|it|its|them|each|(?:the )?(?:same|exact|top|first|best|cheapest) (?:one|result|\p{L}+))\b""", RegexOption.IGNORE_CASE)
private val keepsPrivateThings = Regex("mail|note|keep|docs|drive|gallery|photo|contact|calendar|file|sms|dialer", RegexOption.IGNORE_CASE)
private val aboutTheUser = Regex("""\b(?:my|your|you|deliver(?:ing)? to|hello|hi|account|address|orders?)\b""", RegexOption.IGNORE_CASE)
private val nameWord = Regex("""[\p{L}\p{M}\p{N}]+""")

private fun String.nameWords() = nameWord.findAll(lowercase()).map { it.value }.toList()

/** Titles that a search for the user's own words brought up in an app that isn't private. Forgotten when the task ends. */
internal class FoundNames {
    private val titles = LinkedHashSet<String>()

    /** [query] is what was searched for on the page that shows [labels]. */
    fun remember(goal: String, query: String, labels: List<String>) {
        if (!goal.supplies(query) && !goal.hasWordsOf(query)) return
        for (label in labels) {
            val fits = label.length <= LONGEST_NAME && label.isResultFor(query, 1) &&
                !privateControl(label) && !aboutTheUser.containsMatchIn(label)
            if (fits && titles.size < MOST_NAMES) titles += label
        }
    }

    /**
     * Whether [query] is made of the goal's words and those of a single title. The goal has to point back at
     * something that was found, for otherwise a page could choose what Drift looks for.
     */
    fun allow(goal: String, query: String): Boolean {
        if (query.length > LONGEST_QUERY || !pointsBack.containsMatchIn(goal)) return false
        val added = query.nameWords().filterNot { goal.mentions(it) }
        return added.isNotEmpty() && titles.any { it.nameWords().containsAll(added) }
    }
}

/** Mail, chats, contacts, notes, photos and the like. Nothing that is read there may end up in a search. */
internal fun Context.keepsPrivateThings(pkg: String): Boolean {
    if (chatPackage(pkg) || moneyApp(pkg) || keepsPrivateThings.containsMatchIn(pkg)) return true
    val uses = listOf("mailto:", "smsto:").map { Intent(Intent.ACTION_SENDTO, Uri.parse(it)) } + Intent(Intent.ACTION_DIAL, Uri.parse("tel:")) +
        listOf(Intent.CATEGORY_APP_EMAIL, Intent.CATEGORY_APP_MESSAGING, Intent.CATEGORY_APP_CONTACTS, Intent.CATEGORY_APP_CALENDAR,
            Intent.CATEGORY_APP_GALLERY).map { Intent(Intent.ACTION_MAIN).addCategory(it) }
    return uses.any { packageManager.resolveActivity(it.setPackage(pkg), 0) != null }
}
