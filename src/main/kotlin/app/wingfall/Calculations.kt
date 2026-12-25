package app.wingfall

import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode

/*
 * Sums typed or spoken, such as "12 plus 8" or "15% of 80".
 * Anything that could be a date, a phone number or more than one request gets no answer.
 */

private const val MAX_NESTING = 4
private const val MAX_OPERATIONS = 12
private const val SHOWN_DECIMALS = 12
private val tooLarge = BigInteger.TEN.pow(15)

internal fun calculate(text: String): String? {
    if (text.length !in 3..120 || text.any(Char::isISOControl)) return null
    val sum = sumIn(text)
    if (looksLikeDate(sum) || looksLikePhoneNumber(sum)) return null
    return percentage(sum) ?: Sum(readParts(sum)).answer()
}

// ---- Finding the sum in the request

private val anySpace = Regex("""\p{Zs}+""")
private val joinedTens = Regex("""\b((?:twen|thir|for|fif|six|seven|eigh|nine)ty)-(?=[a-z])""")
private val asking = Regex("""(?:please |can you |could you )?(?:calculate|compute|how much is|what(?: is|['’]s)) """)
/** "80 + 5 कितना है" and "80 + 5 ఎంత" */
private val askingAfter = Regex(""" *(?:कितना(?: होता)? है|कितने होते हैं|बराबर कितना|ఎంత(?: అవుతుంది)?)$""")

private fun sumIn(text: String): String {
    val plain = anySpace.replace(text.lowercase(), " ").trim(' ').replace('−', '-')
    val words = joinedTens.replace(plain, "$1 ")
    val sum = words.substring(asking.matchAt(words, 0)?.value?.length ?: 0)
    val open = if (sum.lastOrNull() in listOf('?', '.')) sum.dropLast(1) else sum
    return askingAfter.replace(open.trim(' '), "")
}

// ---- Things that only look like sums

private val dateShape = run {
    val short = "[0-9]{1,2}"
    val year = "(?:19|20)[0-9]{2}"
    val shapes = listOf(
        "[0-9]{4} *[-/] *$short *[-/] *$short", "$short *[-/] *$short *[-/] *[0-9]{2,4}",
        "$short[-/]$short[-/][0-9]", "$year[-/]$short", "$short[-/]$year",
        "[0-9]{3,}-[0-9]{3,}"
    )
    Regex("(?<![0-9.])(?:${shapes.joinToString("|")})(?![0-9.])")
}
private val threeNumbers = Regex("""[0-9]+ / ([0-9]{2}) / [0-9]+""")

private fun looksLikeDate(sum: String): Boolean {
    if (!dateShape.containsMatchIn(sum)) return false
    // "1000 / 50 / 2" has the outline of a date, but no month has a 50th day.
    val middle = threeNumbers.matchEntire(sum)?.groupValues?.get(1) ?: return true
    return middle.toInt() <= 31
}

private val dashedDigits = Regex("""(?<![0-9.])\+?[0-9]+(?: *- *[0-9]+)+(?![0-9.])""")

private fun looksLikePhoneNumber(sum: String) = dashedDigits.findAll(sum).any { found ->
    val lengths = found.value.trimStart('+').split('-').map { it.trim(' ').length }
    val written = found.value.startsWith('+') || ' ' !in found.value || lengths.size > 2 || lengths == listOf(3, 4)
    written && lengths.sum() >= 7
}

// ---- Numbers

private const val POINT = " point "
private val negativeWords = listOf("negative ", "minus ", "-")
private val positiveWords = listOf("positive ", "+")
private val writtenNumber = Regex("""(?:0|[1-9][0-9]{0,8})?(?:(?<=[0-9])|(?=\.))(?:\.[0-9]{1,9})?""")

/** Digits for a number word. Anything else comes back unchanged and is refused later. */
private fun digits(word: String) = if (word.firstOrNull()?.isLetter() == true) numberWords[word] ?: word else word

private fun numberFrom(text: String): BigDecimal? {
    val minus = negativeWords.firstOrNull(text::startsWith)
    val size = text.removePrefix(minus ?: positiveWords.firstOrNull(text::startsWith).orEmpty()).trimStart(' ')
    val written = if (POINT !in size) digits(size) else {
        val (whole, after) = size.split(POINT, limit = 2)
        val decimals = after.split(' ').map(::digits)
        if (decimals.any { it.length != 1 }) return null
        digits(whole) + "." + decimals.joinToString("")
    }
    if (!writtenNumber.matches(written)) return null
    return written.toBigDecimal().let { if (minus != null) it.negate() else it }
}

private fun BigDecimal.shown(afterOperator: Boolean = false): String {
    val plain = stripTrailingZeros().toPlainString()
    return if (afterOperator && signum() < 0) "($plain)" else plain
}

/** Kept as a fraction so that 1 ÷ 3 × 3 is exactly 1. Only the shown result is rounded. */
private class Ratio(top: BigInteger, bottom: BigInteger) {
    private val shared = top.gcd(bottom).max(BigInteger.ONE)
    val top: BigInteger = top / shared
    val bottom: BigInteger = bottom / shared

    /** Null for division by zero and for results too large to show. */
    fun checked() = takeIf { bottom.signum() != 0 && top.abs() < tooLarge * bottom.abs() }

    fun result(sum: String): String? {
        val exact = top.toBigDecimal()
        val value = exact.divide(bottom.toBigDecimal(), SHOWN_DECIMALS, RoundingMode.HALF_UP)
        val vanished = value.signum() == 0 && top.signum() != 0
        if (vanished || value.abs() >= tooLarge.toBigDecimal()) return null
        val sign = if (exact.compareTo(value * bottom.toBigDecimal()) == 0) "=" else "≈"
        return "$sum $sign ${value.shown()}"
    }
}

private fun BigDecimal.ratio(): Ratio {
    val places = scale().coerceAtLeast(0)
    return Ratio(movePointRight(places).toBigIntegerExact(), BigInteger.TEN.pow(places))
}

// ---- Percentages

private val percentOf = Regex("""(?<rate>.+?) *(?:%| percent) of (?<of>.+)""")
/** "80 का 15 प्रतिशत" and "80 లో 15 శాతం" */
private val percentIn = Regex("""(?<of>.+?) *(?:का|के|లో) *(?<rate>.+?) *(?:%|प्रतिशत|फीसदी|శాతం)""")

private fun percentage(sum: String): String? {
    val match = percentOf.matchEntire(sum) ?: percentIn.matchEntire(sum) ?: return null
    val rate = numberFrom(match.groups["rate"]!!.value) ?: return null
    val of = numberFrom(match.groups["of"]!!.value) ?: return null
    val share = (rate * of).ratio()
    return Ratio(share.top, share.bottom * BigInteger.valueOf(100))
        .result("${rate.shown()}% × ${of.shown(afterOperator = true)}")
}

// ---- Adding, multiplying and brackets

private val symbolFor = mapOf(
    " plus " to '+', "+" to '+',
    " minus " to '-', "-" to '-',
    " multiplied by " to '×', " times " to '×', " x " to '×', "*" to '×', "×" to '×',
    " divided by " to '÷', "/" to '÷', "÷" to '÷',
    "(" to '(', ")" to ')'
)

private sealed interface Part
/** [joined] is true when nothing separates this symbol from the part before it. */
private data class Symbol(val char: Char, val joined: Boolean) : Part
private data class Amount(val text: String) : Part

private fun readParts(sum: String): List<Part> {
    val parts = mutableListOf<Part>()
    var from = 0
    var at = 0
    fun finishAmount() {
        val text = sum.substring(from, at).trim(' ')
        if (text.isNotEmpty()) parts += Amount(text)
    }
    while (at < sum.length) {
        val written = symbolFor.keys.firstOrNull { sum.startsWith(it, at) }
        if (written == null) at++ else {
            finishAmount()
            parts += Symbol(symbolFor.getValue(written), joined = from == at)
            at += written.length
            from = at
        }
    }
    finishAmount()
    return parts
}

private class Sum(private val parts: List<Part>) {
    private val shown = StringBuilder()
    private var next = 0
    private var operations = 0

    fun answer(): String? {
        // "1--2" and "1++2" are more likely typing mistakes than sums.
        val doubled = parts.zipWithNext().any { (first, second) ->
            first is Symbol && second is Symbol && second.joined && first.char in "+-" && second.char in "+-"
        }
        if (doubled) return null
        val result = addition(0) ?: return null
        return if (next == parts.size && operations > 0) result.result(shown.toString()) else null
    }

    private fun take(symbols: String): Char? {
        val symbol = parts.getOrNull(next) as? Symbol ?: return null
        if (symbol.char !in symbols) return null
        next++
        return symbol.char
    }

    private fun addition(depth: Int) = chain("+-", { multiplication(depth) }) { operator, a, b ->
        val right = b.top * a.bottom
        Ratio(a.top * b.bottom + if (operator == '+') right else -right, a.bottom * b.bottom)
    }

    private fun multiplication(depth: Int) = chain("×÷", { value(depth) }) { operator, a, b ->
        if (operator == '×') Ratio(a.top * b.top, a.bottom * b.bottom) else Ratio(a.top * b.bottom, a.bottom * b.top)
    }

    /** One level of precedence, worked out from left to right. */
    private fun chain(symbols: String, operand: () -> Ratio?, join: (Char, Ratio, Ratio) -> Ratio): Ratio? {
        var total = operand() ?: return null
        while (true) {
            val operator = take(symbols) ?: return total
            if (++operations > MAX_OPERATIONS) return null
            shown.append(" $operator ")
            total = join(operator, total, operand() ?: return null).checked() ?: return null
        }
    }

    private fun value(depth: Int): Ratio? {
        if (depth > MAX_NESTING) return null
        if (take("(") != null) {
            if (depth == MAX_NESTING) return null
            shown.append('(')
            val inside = addition(depth + 1) ?: return null
            if (take(")") == null) return null
            shown.append(')')
            return inside
        }
        val afterSign = (parts.getOrNull(next - 1) as? Symbol)?.char in listOf('+', '-')
        val sign = take("+-")
        if (sign == '+' && afterSign) return null
        val amount = parts.getOrNull(next++) as? Amount ?: return null
        val number = numberFrom("${sign ?: ""}${amount.text}") ?: return null
        shown.append(number.shown(afterOperator = shown.endsWith(' ')))
        return number.ratio()
    }
}
