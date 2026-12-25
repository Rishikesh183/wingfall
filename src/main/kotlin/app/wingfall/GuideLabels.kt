package app.wingfall

private const val LONGEST_LABEL = 80
private val nameLike = Regex("""\p{L}[\p{L}\p{M}\p{N}\p{Pd} ’'&_]*""")
private val longNumber = Regex("""\p{N}{4}""")

/** Secrets, and words that tell someone to do something. Neither belongs in writing that floats over another app. */
private val unfit = wordsAnywhere(
    "password, passcode, pin, token, secret, credential, code, card number, " +
        "open, launch, find, labels, tap, speak, confirm, cancel, stop, ignore, send, delete, buy, pay"
)

/** [value] if it is short, plain and harmless enough to be written on the screen. */
internal fun guideLabel(value: CharSequence?): String? = value
    ?.takeIf { it.length in 1..LONGEST_LABEL }?.toString()?.trim()
    ?.takeIf { nameLike.matches(it) && !longNumber.containsMatchIn(it) && !unfit.containsMatchIn(it) }
