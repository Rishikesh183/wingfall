package app.wingfall

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

/*
 * Unit conversions such as "5 miles in km" or "5 ft 8 in to cm".
 * Units that differ between countries, like a plain gallon, must be named in full.
 */

private enum class Kind { LENGTH, AREA, TIME, HEAT, VOLUME, WEIGHT, SPEED, DATA }

/** One [symbol] is [size] base units of its [kind], counted from [zero]. */
private class MeasureUnit(val kind: Kind, val symbol: String, val size: BigDecimal, val zero: BigDecimal)

/**
 * Each row is: symbol = size, other names. A name ending in ~ also has a plural with s,
 * and a name with "meter" or "liter" is also understood with the British spelling.
 */
private val unitTable = mapOf(
    Kind.LENGTH to """
        mm = 0.001, millimeter~
        cm = 0.01, centimeter~
        m = 1, meter~
        km = 1000, kilometer~
        in = 0.0254, inch, inches, ", ″
        ft = 0.3048, foot, feet, ', ′
        yd = 0.9144, yard~
        mi = 1609.344, mile~""",
    Kind.AREA to """
        mm² = 0.000001, square millimeter~
        cm² = 0.0001, square centimeter~
        m² = 1, square meter~, ㎡
        km² = 1000000, square kilometer~
        in² = 0.00064516, square inch, square inches
        ft² = 0.09290304, square foot, square feet
        yd² = 0.83612736, square yard~
        mi² = 2589988.110336, square mile~
        acre = 4046.8564224, ac, acres
        ha = 10000, hectare~""",
    Kind.TIME to """
        ms = 0.001, millisecond~
        s = 1, second~, sec~
        min = 60, minute~, mins
        h = 3600, hour~, hr~
        d = 86400, day~
        wk = 604800, week~, wks""",
    Kind.VOLUME to """
        mL = 1, ml, milliliter~
        L = 1000, l, liter~
        cm³ = 1, cm3, cc, cubic centimeter, cubic centimeters
        m³ = 1000000, m3, cubic meter~
        US gal = 3785.411784, us gal, us gallon~
        US qt = 946.352946, us qt, us quart~
        US pt = 473.176473, us pt, us pint~
        US cup = 236.5882365, us cup~
        US fl oz = 29.5735295625, us fl oz, us fluid ounce~
        imp gal = 4546.09, imperial gallon~, uk gallon~
        imp qt = 1136.5225, imperial quart~, uk quart~
        imp pt = 568.26125, imperial pint~, uk pint~
        imp fl oz = 28.4130625, imperial fluid ounce~""",
    Kind.WEIGHT to """
        mg = 0.001, milligram~
        g = 1, gram~
        kg = 1000, kilogram~, kilo~
        t = 1000000, tonne~, metric ton~
        oz = 28.349523125, ounce~
        lb = 453.59237, pound~, lbs
        st = 6350.29318, stone~""",
    Kind.SPEED to """
        km/h = 1, kmh, kph, kilometers per hour
        m/s = 3.6, meters per second
        mph = 1.609344, mi/h, miles per hour""",
    Kind.DATA to """
        bit = 0.125, bits
        B = 1, byte~
        kB = 1000, KB, kilobyte~
        MB = 1000000, megabyte~
        GB = 1000000000, gigabyte~
        TB = 1000000000000, terabyte~
        kbit = 125, kilobit~
        Mb = 125000, Mbit, megabit~
        Gb = 125000000, Gbit, gigabit~
        Tb = 125000000000, Tbit, terabit~
        KiB = 1024, kibibyte~
        MiB = 1048576, mebibyte~
        GiB = 1073741824, gibibyte~
        TiB = 1099511627776, tebibyte~"""
)

private val units: Map<String, MeasureUnit> by lazy {
    buildMap {
        for ((kind, rows) in unitTable) for (row in rows.trim().lines()) {
            val (symbol, details) = row.trim().split(" = ")
            val names = details.split(", ")
            val unit = MeasureUnit(kind, symbol, names[0].toBigDecimal(), BigDecimal.ZERO)
            for (name in names.drop(1).flatMap(::spellings) + symbol) put(name, unit)
            if (kind == Kind.AREA && symbol.endsWith('²')) {
                val side = symbol.dropLast(1)
                for (name in listOf("${side}2", "$side^2", "sq $side", "sq$side", "sq. $side", "sq. $side.")) put(name, unit)
            }
        }
        // Ninths of a kelvin keep every scale exact until the last division.
        fun heat(symbol: String, size: String, zero: String, vararg names: String) {
            val unit = MeasureUnit(Kind.HEAT, symbol, size.toBigDecimal(), zero.toBigDecimal())
            for (name in names) put(name, unit)
            put(symbol, unit)
        }
        heat("°C", "9", "273.15", "C", "c", "°c", "℃", "celsius", "degrees celsius")
        heat("°F", "5", "459.67", "F", "f", "°f", "℉", "fahrenheit", "degrees fahrenheit")
        heat("K", "9", "0", "k", "kelvin")
    }
}

private fun spellings(name: String): List<String> {
    val forms = if (name.endsWith('~')) listOf(name.dropLast(1), name.dropLast(1) + "s") else listOf(name)
    return forms.flatMap { listOf(it, it.replace("meter", "metre").replace("liter", "litre")) }.distinct()
}

private val caseMatters = Regex("""(?:sq\.? ?)?[cmk]?m(?:\^?2|\.)?""", RegexOption.IGNORE_CASE)

/** Mb is not MB, so only longer names may be written in any case. */
private fun unitNamed(name: String): MeasureUnit? = units[name] ?: name.lowercase()
    .takeUnless { name.length < 3 || name.any { it > '\u007f' } || caseMatters.matches(name) }?.let(units::get)

// ---- Reading the request

private val gaps = Regex("""\p{Zs}+""")
private val startOfRequest = Regex("""convert |what is """, RegexOption.IGNORE_CASE)
private val feetFirst = Regex("""([0-9]{1,8}) ?(?:ft|feet|foot|['′]) ?(?=[0-9.+-])""", RegexOption.IGNORE_CASE)
private val quantity = Regex("""[+-]?(?:[0-9]{1,15}(?:\.[0-9]{1,9})?|\.[0-9]{1,9})(?![0-9])""")
private val into = Regex(""" (?:to|in) """, RegexOption.IGNORE_CASE)
private val feetAndInches = setOf("ft in", "feet and inches")
private val twelve = BigDecimal(12)

private fun tidy(text: String) = gaps.replace(text, " ").trim(' ').replace('−', '-')

private fun String.withoutStart(pattern: Regex) = substring(pattern.matchAt(this, 0)?.value?.length ?: 0)

/** Matches may share a space, as "in" and "to" do in "1 sq in to sq cm". */
private fun Regex.everyMatch(text: String) = generateSequence(find(text)) { last ->
    (last.range.first + 1).takeIf { it <= text.length }?.let { find(text, it) }
}

internal fun convertUnits(text: String): String? {
    if (text.length !in 3..120 || text.none(Char::isDigit) || text.any(Char::isISOControl)) return null
    val request = tidy(text).withoutStart(startOfRequest)
    // "1ft2" starts like "1 ft 2 in" but is an area.
    return feetFirst.matchAt(request, 0)?.let { conversionIn(request.drop(it.value.length), it.groupValues[1].toBigDecimal()) }
        ?: conversionIn(request, null)
}

private fun conversionIn(measured: String, feet: BigDecimal?): String? {
    val number = quantity.matchAt(measured, 0)?.value ?: return null
    val rest = measured.drop(number.length).removePrefix(" ")
    val wanted = if (rest.isNotEmpty() && rest.last() in "?.") listOf(rest, rest.dropLast(1)) else listOf(rest)

    // "1 sq in in sq cm" says "in" twice. Only one way to split it names two units.
    for (words in wanted) for (link in into.everyMatch(words)) {
        val from = unitNamed(words.take(link.range.first)) ?: continue
        val target = words.drop(link.range.last + 1)
        val split = target.lowercase() in feetAndInches
        val to = unitNamed(if (split) "in" else target) ?: continue
        if (from.kind != to.kind) return null
        return convert(feet, number, from, to, split)
    }
    return null
}

private fun convert(feet: BigDecimal?, number: String, from: MeasureUnit, to: MeasureUnit, split: Boolean): String? {
    val written = number.toBigDecimal()
    var amount = written
    var asked = "${written.short()} ${from.symbol}"
    if (feet != null) {
        // Only 0 to under 12 inches can follow whole feet.
        if (from.symbol != "in" || !number[0].isDigit() || written >= twelve) return null
        amount += feet * twelve
        asked = "${feet.short()} ft $asked"
    }
    val base = (amount + from.zero) * from.size
    if (base.signum() < 0) return null // Below absolute zero, or less than nothing.

    val left = base - to.zero * to.size
    val result = if (split && left >= to.size) left.divide(to.size, 2, RoundingMode.HALF_UP) else readable(left, to.size)
    val sign = if (left.compareTo(result * to.size) == 0) "=" else "≈"
    if (!split) return "$asked $sign ${result.short()} ${to.symbol}"
    return "$asked $sign ${result.divideToIntegralValue(twelve).short()} ft ${result.remainder(twelve).short()} in"
}

private fun BigDecimal.short() = stripTrailingZeros().toPlainString()

/** Short exact results stay whole. Others get six significant digits, and never fewer than two decimals. */
private fun readable(top: BigDecimal, bottom: BigDecimal): BigDecimal {
    val exact = top.divide(bottom, MathContext.DECIMAL128).stripTrailingZeros()
    if (exact.scale() <= 0 || exact.precision() <= 12) return exact
    val beforePoint = exact.precision() - exact.scale()
    return exact.setScale((6 - beforePoint).coerceAtLeast(2), RoundingMode.HALF_UP)
}

// ---- Text selected in another app

private val counterparts = listOf("°F" to "°C", "mi" to "km", "ft" to "m", "in" to "cm", "lb" to "kg", "mph" to "km/h")
    .flatMap { (one, other) -> listOf(one to other, other to one) }.toMap()

/** A selection may be only "5 miles", so choose the unit the reader probably wants. */
internal fun convertSelectedUnits(text: String): String? {
    convertUnits(text)?.let { return it }
    if (text.length !in 2..120 || text.any(Char::isISOControl)) return null
    val selected = tidy(text)
    val number = quantity.matchAt(selected, 0)?.value ?: return null
    val unit = unitNamed(selected.drop(number.length).removePrefix(" ")) ?: return null
    return convertUnits("$selected to ${counterparts[unit.symbol] ?: return null}")
}
