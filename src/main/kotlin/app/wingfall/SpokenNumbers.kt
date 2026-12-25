package app.wingfall

private val small = ("zero one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen " +
    "sixteen seventeen eighteen nineteen").split(' ')
private val tens = "twenty thirty forty fifty sixty seventy eighty ninety".split(' ')

/** The words for 0 to 100, and the digits they stand for. */
internal val numberWords: Map<String, String> by lazy {
    val words = small + tens.flatMap { ten -> listOf(ten) + small.subList(1, 10).map { "$ten $it" } } + "one hundred"
    words.withIndex().associate { (number, word) -> word to "$number" }
}
