package app.wingfall

import android.text.InputType
import android.text.Spanned

// What must stay on the phone. When in doubt, something counts as private.

private const val LETTER = """[\p{L}\p{M}\p{N}]"""

/** A pattern for any of [words], each a small regular expression of its own. */
internal fun anyOf(words: Iterable<String>, whole: Boolean): Regex {
    val any = words.joinToString("|", "(?:", ")")
    return Regex(if (whole) "(?<!$LETTER)$any(?!$LETTER)" else any, RegexOption.IGNORE_CASE)
}

/** Signs of a secret or a personal detail, wherever they appear, resource names included. */
private val secretMarks = anyOf(whole = false, words = listOf(
        "password", "passcode", "passphrase", "credential",
        """(?:^|[^a-z])pin(?:_?(?:entry|input|field|code|view)|\b)""", "(?:^|[^a-z])otp", "security[ _]?code",
        "card[ _]?number", "cvv", "cvc", "secret", "token", "user[ _]?name", "e[ _-]?mail", "phone[ _]?number",
        "verifi(?:cation|er)[ _]?code", "one[ _-]?time", "credit[ _]?card", "recovery", "security[ _]?answer",
        "seed[ _]?phrase", "backup[ _]?code", "private[ _]?key", "(?:account|routing|passport)[ _-]?number",
        "social[ _-]?security", "date[ _-]?of[ _-]?birth", "(?:first|last|full|family|given)[ _-]?name",
        "(?:street|postal|home)[ _-]?address", "密码", "口令", "验证码", "银行卡", "身份证", "密钥", "暗証番号", "パスワード", "認証コード",
        "비밀번호", "인증 ?(?:번호|코드)", "contraseña", "mot de passe", "passwort", """పాస్\u200C?వర్డ్""", "ఓటీపీ"
))

/** Words that could also be part of a longer, harmless one, so they only count on their own. */
private val secretWords = anyOf(whole = true, words = listOf(
        "código de verificación", "code de vérification", "bestätigungscode", "codice di verifica", "senha",
        "palavra-passe", "código de verificação", "parolă", "cod de verificare", "heslo", "ověřovací kód", "hasło",
        "kod weryfikacyjny", "salasana", "vahvistuskoodi", "lösenord", "verifieringskod", "şifre", "parola",
        "doğrulama kodu", "пароль", "код (?:подтверждения|проверки|підтвердження)",
        "κωδικός (?:πρόσβασης|επαλήθευσης)", "كلمة المرور", "رمز التحقق", "رمز عبور", "کد ت[أا]یید", "پاس ورڈ",
        "تصدیقی کوڈ", "סיסמה", "קוד אימות", "পাসওয়ার্ড", "যাচাই(?:করণ)? কোড", "पासवर्ड", "सत्यापन कोड",
        "संकेतशब्द", "पडताळणी कोड", "கடவுச்சொல்", "சரிபார்ப்பு(?:க்)? குறியீடு", "kontrasenya",
        "code sa pag-verify", "kata sandi", "kode verifikasi", "kata laluan", "kod pengesahan", "nenosiri",
        "msimbo wa uthibitishaji", "mật khẩu", "mã xác minh", "รหัสผ่าน", "รหัสยืนยัน"
))

private fun secretIn(text: String): MatchResult? {
    val found = listOfNotNull(secretMarks.find(text), secretWords.find(text))
    return found.minByOrNull { it.range.first }
}

internal fun privateControl(name: String?) = !name.isNullOrEmpty() && secretIn(name) != null

/** A chip that filters a list is called a token too, as in "smart_filter_token". It is no secret. */
internal fun filterChip(name: String?) = name != null && Regex("""(?:[a-z]+_)*filter_token""").matches(name) &&
    secretIn(name.removeSuffix("_token")) == null

/** A tab with an id like "tab_freemail" isn't about an email address, but its name is kept back all the same. */
internal fun ControlNode.canMaskNavigationId(): Boolean {
    val name = viewId?.substringAfterLast('/') ?: return false
    val mark = secretIn(name) ?: return false
    val before = name.getOrNull(mark.range.first - 1) ?: return false
    return mark.value == "email" && name.endsWith("email") && mark.range.last == name.lastIndex &&
        before in 'a'..'z' && navigationRole()
}

/** True for fields that ask for a password, a phone number, an address or a person's name. */
internal fun privateInput(type: Int): Boolean {
    val kind = type and InputType.TYPE_MASK_VARIATION
    return when (type and InputType.TYPE_MASK_CLASS) {
        InputType.TYPE_CLASS_TEXT -> kind in privateTextInputs
        InputType.TYPE_CLASS_NUMBER -> kind == InputType.TYPE_NUMBER_VARIATION_PASSWORD
        else -> type and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_PHONE
    }
}

private val privateTextInputs = setOf(
    InputType.TYPE_TEXT_VARIATION_PASSWORD, InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
    InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
    InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS, InputType.TYPE_TEXT_VARIATION_POSTAL_ADDRESS,
    InputType.TYPE_TEXT_VARIATION_PERSON_NAME, InputType.TYPE_TEXT_VARIATION_PHONETIC)

private const val FIGURE = """(?<![\p{N}.,])\p{N}{1,3}(?:,\p{N}{2,3}){0,3}(?:\.\p{N}{1,8})?(?![\p{N}])|(?<![\p{N}.,])\p{N}{1,9}(?:\.\p{N}{1,8})?(?![\p{N}])"""
private const val OPERATOR = """\s*(?:\+|×|\*|÷|=|≈|times|plus|minus|(?:divided|multiplied) by|equals)\s*"""
private val sum = Regex("(?:$FIGURE)(?:$OPERATOR(?:$FIGURE))+", RegexOption.IGNORE_CASE)
private val decimal = Regex("""(?<![\p{N}.,\-])\p{N}{1,6}\.\p{N}{1,4}(?![.\-]?\p{N})""")

/** Figures in a sum, such as "145833 divided by 37", are something to work out and no phone number or code. */
internal fun String.withoutSums() = replace(sum, "sum")

/** The same for a result, which may have decimals. */
internal fun String.withoutResults() = withoutSums().replace(decimal, "sum")

// Invisible characters can make a label look like something it is not.
private val hidden = Regex("""[\p{Cc}\p{Cf}\p{Cs}\p{Zl}\p{Zp}]""")
/** Four digits or more may be a code or a number of some kind; "@" and "://" are addresses. */
private val privateValue = Regex("""@|://|\p{N}(?:[ .()\-]*\p{N}){3}""")

/** "₹1388" is as public as "₹1,388", which has always been readable. */
private val price = Regex("""(?:₹|\$|€|£|¥|\bRs\.? ?|\bINR ?) ?\p{N}{1,6}(?:\.\p{N}{1,2})?(?![\p{N}]|[ .()\-]+\p{N})""", RegexOption.IGNORE_CASE)

private fun String.withoutPrices() = replace(price, "price")

internal fun hasHiddenCharacters(text: String) = hidden.containsMatchIn(text)

/** Shops describe a card in several lines: the name, the maker, the price. Written in one line, nothing in it is hidden. */
internal fun CharSequence?.onOneLine(): CharSequence? =
    if (this !is String || '\n' !in this) this else lines().map(String::trim).filter(String::isNotEmpty).joinToString(" · ")

/** The label, trimmed, if it may be shown to a model. */
internal fun controlLabel(value: CharSequence?): String? {
    val plain = value != null && value.length in 1..MAX_LABEL && !(value is Spanned && value.hasAmbiguousFormatting())
    if (!plain) return null
    val text = value.toString()
    val shareable = !hasHiddenCharacters(text) && !privateValue.containsMatchIn(text.withoutPrices()) && !privateControl(text)
    return if (shareable) text.trim().ifEmpty { null } else null
}

/**
 * Like [controlLabel], but a long description, as feeds give their videos and posts, is cut at a
 * word. If the part left out could make tapping it risky, it has no name at all, as before.
 */
internal fun shortenedLabel(value: CharSequence?): String? {
    if (value == null || value.length <= MAX_LABEL) return controlLabel(value)
    val text = value.toString()
    if (value.length > MAX_DESCRIPTION || value is Spanned && value.hasAmbiguousFormatting()) return null
    if (hasHiddenCharacters(text) || privateControl(text) || verificationCue(text)) return null
    val start = text.take(MAX_LABEL - 1)
    val short = start.substringBeforeLast(' ', start).trimEnd(' ', ',', '-', '–', '·') + "…"
    return if (text.riskyControl() && !short.riskyControl()) null else controlLabel(short)
}

/** What is drawn on a key, such as "×" or "C", rather than a word that could disagree with its name. */
private fun CharSequence.isGlyph() = trim().length == 1 || none(Char::isLetterOrDigit)

/**
 * The one name that [names] agree on, or null. A key that shows only a sign goes by the name it has
 * for screen readers. Every name must be shareable, the sign included.
 */
internal fun agreedLabel(shown: CharSequence?, names: List<CharSequence?>): String? {
    val spoken = names.filterNot { it.isNullOrBlank() }.map(::shortenedLabel)
    val drawn = shown?.takeIf { it.isNotBlank() } ?: return spoken.singleName()
    val label = shortenedLabel(drawn) ?: return null
    val sign = drawn.isGlyph() && spoken.isNotEmpty() && spoken.none { it?.isGlyph() == true }
    return if (sign) spoken.singleName() else (spoken + label).singleName()?.let { label }
}

private fun List<String?>.singleName(): String? {
    val first = firstOrNull() ?: return null
    return first.takeIf { all { name -> first.equals(name, ignoreCase = true) } }
}

/** An empty field may report its hint as its text. */
internal fun emptyEditor(text: CharSequence?, hint: CharSequence?, showingHint: Boolean) = when {
    text.isNullOrEmpty() -> true
    hint.isNullOrEmpty() -> false
    else -> showingHint && text.contentEquals(hint)
}

/** Throws if any description of a field says that it is for something private. */
internal fun checkEditorLabels(hint: CharSequence?, description: CharSequence?, associated: CharSequence?) {
    for (label in listOf(hint, description, associated)) require(!privateControl(label?.toString()))
}

/** The one name of a control. Throws if its names disagree or some of them can't be shared. */
internal fun controlName(
    text: CharSequence?, hint: CharSequence?, description: CharSequence?, associated: CharSequence?,
    editor: Boolean = false, empty: Boolean = false
): String? {
    if (editor) checkEditorLabels(hint, description, associated)
    val names = buildList {
        // What was typed is not a name, and a filled field may repeat it in its description.
        if (!editor) add(text)
        add(hint)
        if (!editor || empty) add(description)
        add(associated)
    }.filterNot { it.isNullOrBlank() }
    val shareable = names.map(::controlLabel)
    if (names.size > 1) require(shareable.all { it != null } && shareable.distinctBy { it?.lowercase() }.size == 1)
    return shareable.firstOrNull()
}

/** The single piece of plain text among [children], which names the button around it. */
internal fun controlCaption(children: List<ControlTarget>): ControlTarget? {
    val text = children.singleOrNull() ?: return null
    val plain = !text.actionable && !text.editor && text.checked == null
    return text.takeIf { plain && it.available && it.label.isNotBlank() }
}

/**
 * The name of a card with a title and more text in it: all of its texts, so that a word like "Pay"
 * further down counts as well. Null if there is anything else inside, or a text that can't be shared.
 */
internal fun cardName(children: List<ControlTarget>): String? {
    val (marks, texts) = children.partition { it.checked != null && it.label.isBlank() }
    val plain = marks.size <= 1 && texts.size in 2..6 && marks.none { it.editor || it.scrollable } && texts.all {
        !it.actionable && !it.editor && it.checked == null && it.available && it.label.isNotBlank()
    }
    return if (plain) shortenedLabel(texts.joinToString(" · ") { it.label }) else null
}

// --- apps

private val protectedApps = Regex(
    "(?:^|\\.)(?:" + listOf("settings", "systemui", "permissioncontroller", "packageinstaller", "installer", "keyguard",
        "credentialmanager", "securitycenter", "devicepolicy", "setupwizard").joinToString("|") + ")(?:\\.|$)",
    RegexOption.IGNORE_CASE)

/** Apps that Drift may look at and use at all. */
internal fun controlApp(pkg: String, own: String) = when (pkg) {
    own, "android" -> false
    else -> pkg.isNotBlank() && !protectedApps.containsMatchIn(pkg)
}

private val moneyApps = setOf(
    "com.phonepe.app", "com.google.android.apps.nbu.paisa.user", "com.google.android.apps.walletnfcrel",
    "net.one97.paytm", "in.org.npci.upiapp", "com.dreamplug.androidapp",
    "com.paypal.android.p2pmobile", "com.samsung.android.spay", "com.venmo", "com.squareup.cash")

/** Payment apps can be opened, but are never read or touched. */
internal fun moneyApp(pkg: String) = pkg in moneyApps
