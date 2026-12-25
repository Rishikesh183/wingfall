package app.wingfall

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.Telephony
import android.telecom.TelecomManager
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import androidx.core.content.edit

internal val Context.contactAccess get() =
    checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

internal val Context.canPlaceCalls get() =
    checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED

internal var Context.quickGreetings: Boolean
    get() = getSharedPreferences("control_options", Context.MODE_PRIVATE).getBoolean("quick_greetings", false)
    set(value) {
        getSharedPreferences("control_options", Context.MODE_PRIVATE).edit { putBoolean("quick_greetings", value) }
    }

internal data class MessageDestination(val pkg: String, val number: String, val name: String?) {
    fun matches(title: String) = name?.equals(title, ignoreCase = true) == true || phoneDigits(title) == number
}

private fun Context.international(number: String): String? {
    val digits = phoneDigits(number) ?: return null
    if (digits.startsWith("+")) return digits.takeUnless { it.startsWith("+0") }
    val region = getSystemService(TelephonyManager::class.java)?.networkCountryIso.orEmpty().uppercase()
    if (region.length != 2) return null
    return PhoneNumberUtils.formatNumberToE164(digits, region)
}

// Query only matching display names. Multiple contacts or numbers require an explicit number.
internal fun Context.messageDestination(command: ContactCommand): MessageDestination? {
    val app = when (command) {
        is MessageCommand -> command.app ?: return null
        is ChatLookup -> command.app
        is PhoneCall -> null
    }
    val recipient = command.recipient ?: return null
    val pkg = when (app) {
        null -> getSystemService(TelecomManager::class.java)?.defaultDialerPackage
        ChatApp.SMS -> Telephony.Sms.getDefaultSmsPackage(this)
        else -> app.pkg
    } ?: return null
    fun normalize(number: String): String? =
        international(number) ?: if (app?.pkg == null) phoneDigits(number) else null
    if (!command.named) return normalize(recipient)?.let { MessageDestination(pkg, it, null) }
    if (!contactAccess) return null
    val columns = arrayOf(Phone.CONTACT_ID, Phone.DISPLAY_NAME, Phone.NUMBER, Phone.NORMALIZED_NUMBER)
    return contentResolver.query(Phone.CONTENT_URI, columns, Phone.DISPLAY_NAME + " LIKE ?", arrayOf(recipient), null)
        ?.use { rows ->
            val matches = mutableSetOf<Pair<Long, String>>()
            while (rows.moveToNext()) {
                if (!recipient.equals(rows.getString(1), true)) continue
                val raw = rows.getString(2) ?: return null
                if (phoneDigits(raw) == null) return null
                val number = rows.getString(3)?.let(::phoneDigits) ?: normalize(raw) ?: return null
                matches.add(rows.getLong(0) to number)
                if (matches.size > 1) return null
            }
            matches.singleOrNull()?.let { MessageDestination(pkg, it.second, recipient) }
        }
}

// Never fall back to a browser or an arbitrary share handler.
internal fun Context.messageIntent(destination: MessageDestination, command: ContactCommand): Intent? {
    val intent = if (command is PhoneCall) {
        if (getSystemService(TelecomManager::class.java)?.defaultDialerPackage != destination.pkg) return null
        Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", destination.number, null))
    } else if (command is MessageCommand && command.app == ChatApp.SMS) {
        if (Telephony.Sms.getDefaultSmsPackage(this) != destination.pkg) return null
        Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", destination.number, null))
            .putExtra("sms_body", command.body)
    } else {
        val app = if (command is ChatLookup) command.app else (command as MessageCommand).app
        if (destination.pkg != app?.pkg) return null
        val uri = Uri.Builder().scheme("whatsapp").authority("send")
            .appendQueryParameter("phone", destination.number.removePrefix("+"))
            .apply { if (command is MessageCommand) appendQueryParameter("text", command.body) }.build()
        Intent(Intent.ACTION_VIEW, uri)
    }
    intent.setPackage(destination.pkg)
    val handler = packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo ?: return null
    if (!componentEnabled(handler) || !handler.exported || handler.packageName != destination.pkg ||
        !handler.permission.isNullOrEmpty()) return null
    return intent.setClassName(handler.packageName, handler.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}

// Display names only, read on the phone for matching. Numbers are looked up later for the one chosen name.
internal fun Context.savedContactNames(): List<String> {
    if (!contactAccess) return emptyList()
    val names = LinkedHashSet<String>()
    contentResolver.query(Phone.CONTENT_URI, arrayOf(Phone.DISPLAY_NAME), null, null, null)?.use { rows ->
        while (rows.moveToNext() && names.size < 20_000) rows.getString(0)?.trim()?.takeIf { it.isNotEmpty() }?.let(names::add)
    }
    return names.toList()
}

private fun ContactCommand.renamed(name: String): ContactCommand = when (this) {
    is MessageCommand -> copy(recipient = name)
    is PhoneCall -> copy(recipient = name)
    is ChatLookup -> copy(recipient = name)
}

// Read the request against the user's own saved names instead of guessing where a name ends.
// "send a message to vishal vardhan kmt that hey" becomes a message to the saved "Vishal Vardhan Kmit"
// with the text "hey". The result still goes through the usual preview and exact number lookup.
internal fun Context.withSavedNames(goal: String, parsed: ContactCommand?, pkg: String?): ContactCommand? {
    if (!contactAccess) return parsed
    val names by lazy { savedContactNames() }
    val spoken = parsed?.recipient?.takeIf { parsed.named }
    if (spoken != null) savedName(spoken, names)?.let { return parsed.renamed(it) }
    if (parsed is MessageCommand && parsed.body.isNotBlank() && spoken == null) return parsed
    val tail = messageTail(goal) ?: return parsed
    val split = splitAtSavedName(tail.text, names) ?: return parsed
    val app = tail.app ?: ChatApp.entries.firstOrNull { it.pkg != null && it.pkg == pkg }
        ?: if (packageManager.getLaunchIntentForPackage(ChatApp.WHATSAPP.pkg!!) != null) ChatApp.WHATSAPP else ChatApp.SMS
    if (split.rest.isBlank()) return ChatLookup(app, split.name)
    return MessageCommand(app, split.name, messageBody(split.rest) ?: return parsed)
}
