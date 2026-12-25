package app.wingfall

import app.wingfall.Destination.*
import java.text.Normalizer

/*
 * Telugu and Hindi, in their own scripts and in English letters ("camera kholo"), understood without a model.
 * {} marks where a name goes. Every list is written plainly and compared after [plain] has tidied both sides.
 */

private class Tongue(
    open: String, ask: String, stop: String, private val please: String,
    tap: String, point: String, type: String, read: String, up: String, down: String,
    val timer: Regex?, val units: Map<String, Int>, names: Map<Destination, List<String>>
) {
    val opening = open.split('|')
    val opens = opening.map(::Frame)
    val asks = ask.split('|').filter { it.isNotEmpty() }.map(::Frame)
    val stops = stop.split('|').map(::plain).toSet()
    val places = names.flatMap { (page, called) -> called.map { plain(it) to page } }.toMap()
    val called = names
    val steps = mapOf(StepKind.TAP to tap, StepKind.POINT to point, StepKind.TYPE to type, StepKind.READ to read,
        StepKind.UP to up, StepKind.DOWN to down)
        .flatMap { (kind, ways) -> ways.split('|').filter { it.isNotEmpty() }.map { plain(it) to kind } }.toMap()

    /** The page called [name], with or without the word "app" after it. */
    fun place(name: String) = places[name] ?: appWords.firstOrNull(name::endsWith)?.let { places[name.removeSuffix(it)] }

    fun polite(key: String) = if (please.isEmpty()) key else key.removePrefix("$please ")
}

private val appWords = listOf(" ఆప్", " యాప్", " ऐप", " app")

private enum class StepKind { TAP, POINT, TYPE, READ, UP, DOWN }

/** Words before and after one name. */
private class Frame(pattern: String) {
    private val before = plain(pattern.substringBefore("{}")).let { if (it.isEmpty()) it else "$it " }
    private val after = plain(pattern.substringAfter("{}")).let { if (it.isEmpty()) it else " $it" }

    fun name(key: String): String? =
        if (key.length > before.length + after.length && key.startsWith(before) && key.endsWith(after))
            key.substring(before.length, key.length - after.length).trim() else null
}

private val joiners = Regex("[\u200B-\u200D\u2060\uFE0F\u093C]")
private val hyphens = Regex("[-\u2010\u2011]")
private val gaps = Regex("[ \u00A0\u202F]+")

/** The same words typed on different keyboards end up the same: joiners, dots under letters, hyphens and digits. */
private fun plain(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFD)
    .replace(joiners, "").replace(hyphens, "").replace('\u0901', '\u0902').replace(gaps, " ")
    .let { Normalizer.normalize(it, Normalizer.Form.NFC) }
    .map { if (it.isDigit()) '0' + Character.digit(it, 10) else it }.joinToString("").trim().lowercase().replace("i\u0307", "i")

private fun pages(kinds: String, bases: Map<Destination, String>, apps: Map<Destination, String>) =
    bases.mapValues { (_, words) -> words.split('|').flatMap { base -> kinds.split('|').map { "$base $it" } } } +
        apps.mapValues { it.value.split('|') }

private val telugu = Tongue(
    open = "{} తెరువు|{} తెరవండి|{} ఓపెన్ చెయ్|{} ఓపెన్ చెయ్యి|{} ఓపెన్ చేయి|{} ఓపెన్ చేయండి",
    ask = "{} చూపించు|{} చూపించండి|{} ఎక్కడ|{} ఎక్కడ ఉంది|{} ఎక్కడ ఉన్నాయి|నాకు {} చూపించు|నాకు {} చూపించండి|{} తెరవగలవా|{} తెరవగలరా|{} కి వెళ్ళాలి",
    stop = "ఆపు|ఆపండి|ఆగు|వద్దు|రద్దు చెయ్|రద్దు చేయి|రద్దు చేయండి", please = "దయచేసి",
    tap = "{} నొక్కు|{} నొక్కండి|{} మీద నొక్కు|{} మీద నొక్కండి|{} ట్యాప్ చెయ్|{} ట్యాప్ చేయండి",
    point = "{} చూపించు|{} చూపించండి|{} ఎక్కడ ఉందో చూపించు",
    type = "{} లో {} రాయి|{} లో {} రాయండి|{} లో {} టైప్ చెయ్|{} లో {} టైప్ చేయండి|{}లో {} రాయి|{}లో {} రాయండి|{}లో {} టైప్ చేయండి",
    read = "స్క్రీన్ చదువు|స్క్రీన్ చదవండి",
    up = "పైకి స్క్రోల్ చెయ్|పైకి స్క్రోల్ చేయి|పైకి స్క్రోల్ చేయండి",
    down = "కిందకి స్క్రోల్ చెయ్|కిందికి స్క్రోల్ చెయ్|కిందకి స్క్రోల్ చేయండి|కిందికి స్క్రోల్ చేయండి",
    timer = Regex("([0-9]{1,5}) *([^0-9 ]+) (?:టైమర్|టైమరు) (?:పెట్టు|పెట్టండి|సెట్ చెయ్|సెట్ చేయండి)"),
    units = mapOf("సెకన్ల" to 1, "సెకండ్ల" to 1, "సెకను" to 1, "నిమిషాల" to 60, "నిమిషం" to 60, "నిమిషాలు" to 60,
        "గంటల" to 3600, "గంట" to 3600, "గంటలు" to 3600),
    names = pages("సెట్టింగ్స్|సెట్టింగ్‌లు|సెట్టింగులు", mapOf(
        WIFI to "వైఫై|వై-ఫై|wifi", BLUETOOTH to "బ్లూటూత్", DISPLAY to "డిస్‌ప్లే|స్క్రీన్", SOUND to "సౌండ్|ధ్వని",
        BATTERY to "బ్యాటరీ|బ్యాటరీ సేవర్", APPS to "యాప్|యాప్స్", NETWORK to "నెట్‌వర్క్", STORAGE to "స్టోరేజ్",
        LANGUAGE to "భాష|భాషా", DATE_TIME to "తేదీ మరియు సమయం", ACCESSIBILITY to "యాక్సెసిబిలిటీ"
    ), mapOf(
        SETTINGS to "సెట్టింగ్స్|సెట్టింగ్‌లు|సెట్టింగులు|ఫోన్ సెట్టింగ్స్", CAMERA to "కెమెరా|కెమేరా", CALCULATOR to "కాలిక్యులేటర్|క్యాలిక్యులేటర్",
        MAPS to "మ్యాప్స్|మ్యాప్", BROWSER to "బ్రౌజర్", ALARMS to "అలారం|గడియారం", CALENDAR to "క్యాలెండర్",
        CONTACTS to "కాంటాక్ట్స్|పరిచయాలు", FILES to "ఫైల్స్|ఫైళ్లు", GALLERY to "గ్యాలరీ|ఫోటోలు", MUSIC to "మ్యూజిక్|సంగీతం"
    ))
)

private val hindi = Tongue(
    open = "{} खोलो|{} खोलें|{} खोलिए|{} खोल दो|{} खोल दीजिए|{} चालू करो|{} ओपन करो|{} ओपन करें",
    ask = "{} दिखाओ|{} दिखाइए|{} कहां है|{} कहां हैं|{} कहां मिलेगा|{} कहां मिलेगी|मुझे {} दिखाओ|मुझे {} दिखाइए|मुझे {} देखना है|मुझे {} देखनी हैं|" +
        "मुझे {} देखना है|क्या तुम {} खोल सकते हो|क्या आप {} खोल सकते हैं",
    stop = "रुको|रुकें|रुकिए|रहने दो|रद्द करो|रद्द करें", please = "कृपया",
    tap = "{} दबाओ|{} दबाएं|{} पर टैप करो|{} पर टैप करें|{} पर क्लिक करो|{} पर क्लिक करें",
    point = "{} दिखाओ|{} दिखाएं|{} कहां है दिखाओ",
    type = "{} में {} लिखो|{} में {} लिखें|{} में {} टाइप करो|{} में {} टाइप करें",
    read = "स्क्रीन पढ़ो|स्क्रीन पढ़ें", up = "ऊपर स्क्रॉल करो|ऊपर स्क्रॉल करें", down = "नीचे स्क्रॉल करो|नीचे स्क्रॉल करें",
    timer = Regex("([0-9]{1,5}) *([^0-9 ]+) का टाइमर (?:लगाओ|लगाएं|लगा दो|सेट करो|सेट करें)"),
    units = mapOf("सेकंड" to 1, "सेकेंड" to 1, "मिनट" to 60, "घंटे" to 3600, "घंटा" to 3600),
    names = pages("सेटिंग|सेटिंग्स|की सेटिंग|की सेटिंग्स", mapOf(
        WIFI to "वाई-फाई|wifi", BLUETOOTH to "ब्लूटूथ", DISPLAY to "डिस्प्ले|स्क्रीन", SOUND to "साउंड|आवाज",
        BATTERY to "बैटरी|बैटरी सेवर", APPS to "ऐप|ऐप्स", NETWORK to "नेटवर्क|नेटवर्क और इंटरनेट", STORAGE to "स्टोरेज",
        LANGUAGE to "भाषा", DATE_TIME to "तारीख और समय", ACCESSIBILITY to "एक्सेसिबिलिटी|सुलभता"
    ), mapOf(
        SETTINGS to "सेटिंग|सेटिंग्स|फोन की सेटिंग|फोन की सेटिंग्स", CAMERA to "कैमरा", CALCULATOR to "कैलकुलेटर|कैल्कुलेटर",
        MAPS to "मैप्स|मैप|नक्शा", BROWSER to "ब्राउजर", ALARMS to "अलार्म|घड़ी", CALENDAR to "कैलेंडर",
        CONTACTS to "कॉन्टैक्ट्स|संपर्क", FILES to "फाइलें|फाइल्स|फाइल मैनेजर", GALLERY to "गैलरी|फोटो", MUSIC to "म्यूजिक|संगीत"
    ))
)

/** Telugu and Hindi verbs around the English names people mix in: "wifi settings open cheyyi". */
private val englishLetters = Tongue(
    open = "{} kholo|{} khol do|{} open karo|{} open kar do|{} open chey|{} open cheyyi|{} open cheyi|{} teruvu|{} teravandi",
    ask = "{} kahan hai|{} kidhar hai|{} ekkada undi|{} ekkada", stop = "ruko|rehne do|aapu|aagu|vaddu", please = "",
    tap = "{} dabao|{} nokku|{} nokkandi", point = "{} dikhao|{} chupinchu", type = "{} mein {} likho|{} lo {} raayi",
    read = "", up = "upar scroll karo|paiki scroll chey|paiki scroll cheyyi",
    down = "neeche scroll karo|kindaki scroll chey|kindaki scroll cheyyi",
    timer = Regex("([0-9]{1,5}) *([a-z]+) (?:ka timer (?:lagao|laga do|set karo)|timer (?:pettu|pettandi|set chey|set cheyyi))"),
    units = mapOf("second" to 1, "seconds" to 1, "minute" to 60, "minutes" to 60, "minat" to 60, "nimishala" to 60,
        "ghante" to 3600, "ghanta" to 3600, "gantala" to 3600, "hour" to 3600, "hours" to 3600),
    names = Destination.entries.associateWith { page ->
        (page.aliases + page.title).filter { name -> name.all { it.code < 128 } }
    }
)

private val tongues = listOf(telugu, hindi, englishLetters)
private val timerLimit = 1..24 * 60 * 60

/** Drift takes orders in three languages, but calling it off has to work in whatever language comes out first. */
private val stopsElsewhere = (
    // Other Indian languages: Tamil, Kannada, Malayalam, Bengali, Marathi, Gujarati, Punjabi, Urdu
    "நிறுத்து|நிறுத்துங்கள்|ரத்து செய்|ನಿಲ್ಲಿಸು|ನಿಲ್ಲಿಸಿ|ರದ್ದುಮಾಡು|നിർത്തൂ|നിർത്തുക|റദ്ദാക്കുക|থামো|থামুন|বাতিল করো|বাতিল করুন|" +
        "थांबा|थांब|रद्द करा|રોકો|અટકો|રદ કરો|ਰੁਕੋ|ਰੱਦ ਕਰੋ|رکو|رکیں|منسوخ کرو|منسوخ کریں|" +
        // Spanish, Portuguese, French, Italian, German, Dutch, Polish, Czech, Romanian, Swedish, Finnish, Turkish
        "cancelar|cancela|cancele|cancélalo|detente|detener|alto|pare|parar|annuler|annule|annulez|arrête|arrêtez|annulla|annullare|fermati|" +
        "abbrechen|abbruch|stopp|halt|annuleren|annuleer|anuluj|zatrzymaj|zrušit|zastav|anulează|oprește|avbryt|stanna|peruuta|pysäytä|" +
        "iptal|iptal et|durdur|" +
        // Russian, Ukrainian, Greek, Arabic, Persian, Hebrew
        "стоп|отмена|отмени|остановись|скасуй|скасувати|зупинись|ακύρωση|σταμάτα|توقف|إلغاء|الغاء|ألغ|لغو کن|בטל|עצור|" +
        // Indonesian, Malay, Filipino, Swahili, Vietnamese, Korean, Japanese, Chinese, Thai
        "batal|batalkan|berhenti|kanselahin|itigil|ghairi|simama|hủy|hủy bỏ|dừng lại|취소|취소해|멈춰|중지|" +
        "キャンセル|やめて|止めて|中止|停止|取消|ยกเลิก|หยุด"
).split('|').map(::plain).toSet()

private val withoutSpaces = Regex("""[\p{IsHan}\p{IsHiragana}\p{IsKatakana}\p{IsThai}]""")

/** Every way to call it off, tidied the same way as the text it is looked for in. */
internal val localStops: Set<String> = tongues.flatMap { it.stops }.toSet() + stopsElsewhere

private fun ended(text: String, marks: String) =
    text.trim(' ', '\u00A0', '\u202F').let { if (it.isNotEmpty() && it.last() in marks) it.dropLast(1) else it }

internal fun localCommand(text: String): Command? {
    if (text.length !in 2..96) return null
    val key = plain(ended(text, ".!।"))
    if (key in localStops) return Command.Stop
    for (tongue in tongues) {
        val request = tongue.polite(key)
        tongue.timer?.matchEntire(request)?.destructured?.let { (amount, unit) ->
            val length = tongue.units.entries.firstOrNull { plain(it.key) == unit }?.let { it.value.toLong() * amount.toLong() }
            if (length != null && length in timerLimit) return Command.Timer(length.toInt())
        }
        tongue.opens.firstNotNullOfOrNull { frame -> frame.name(request)?.let(tongue::place) }
            ?.let { return Command.Launch(it) }
    }
    return null
}

/** A question may suggest a page. It never opens one by itself. */
internal fun localSuggestion(text: String): Destination? {
    if (text.length !in 2..80) return null
    val key = plain(ended(text, "?!.।"))
    return tongues.firstNotNullOfOrNull { tongue ->
        tongue.asks.firstNotNullOfOrNull { frame -> frame.name(tongue.polite(key))?.let(tongue::place) }
    }
}

/** "I want …", "can you …" and "to me …" in Hindi and Telugu, whatever comes after them. */
private val asksPolitely = Regex("""(?:क्या (?:तुम|आप)|मुझे|నాకు|నువ్వు|మీరు)(?=[ ,]|$)""")

/**
 * "Open", "show" and "start" in languages Drift has no commands for. They decide nothing by themselves:
 * they only let the request through to the AI, which knows the language.
 */
private val openElsewhere = Regex(
    // The verb comes first
    """^(?:¿?(?:abre|abrir|abra|muestra|muéstrame|inicia|puedes abrir|quiero (?:abrir|ver)|necesito (?:abrir|ver|encontrar)|me llevas|llévame|me gustaría|podrías|puedes|dónde)|""" +
        """(?:pode|poderia|quero|queria|gostaria|me leva|inicie|mostre)|(?:ouvre|ouvrir|affiche|lance|montre|tu peux|pourrais-tu|pouvez-vous|je veux|je voudrais|j['’]aimerais|emmène-moi)|""" +
        """(?:öffne|starte|zeig(?:e)?|kannst du|könntest du|ich möchte|ich will|bring mich)|(?:apri|avvia|mostra(?:mi)?|puoi|mi puoi|potresti|mi porti|portami|voglio|vorrei)|""" +
        """(?:open de|toon|otevři|spusť|otwórz|pokaż|uruchom|deschide|öppna|visa|avaa|näytä|άνοιξε|δείξε)|""" +
        """(?:открой|запусти|покажи|открыть|хочу|можно|можешь|нужно|мне нужн[аоы]?|відкрий|запусти|покажи)|""" +
        """(?:افتح|شغّل|اعرض|أريد|أود|هل يمكنك|أين|باز کن)|(?:פתח|הצג)|""" +
        """(?:tolong )?(?:buka|jalankan|tampilkan|bisa|saya ingin|saya mau|antar saya)|(?:buksan|fungua|mở|hiển thị)|เปิด)(?=[ \p{IsThai}]|$)|""" +
        // The verb comes last
        """(?:を?(?:開いて|起動して|見せて|表示して)(?:ください|くれる|もらえる)?|を?(?:見たい|開きたい|出して(?:くれる|もらえる)?)な?|に行きたい|열어 ?(?:줘|주세요)?|실행해 ?(?:줘|주세요)?|보여 ?(?:줘|주세요|줄래)?|(?:보고|열고|가고) 싶어|""" +
        """ (?:aç|başlat|göster|görmek istiyorum)|திற(?:க்கவும்)?|ತೆರೆ(?:ಯಿರಿ)?|തുറക്കുക|തുറക്കൂ|খোলো|খুলুন|उघडा|ખોલો|ਖੋਲ੍ਹੋ|کھولو|کھولیں)$"""
)

/** "Not", "the other one" and the like in those languages. Drift can't tell what they do to a request, so it isn't passed on. */
private val unclearElsewhere = Regex(
    """(?<![\p{L}\p{M}])(?:no|ni|nunca|otr[ao]s?|es[ae]s?|aquell?[aeo]s?|não|nem|outr[ao]s?|pas|ne|non|jamais|autres?|celle|celui|nicht|kein\p{L}*|nie|""" +
        """andere\p{L}*|quell[aeo]|altr[aeio]|niet|geen|ne|nie|inte|älä|μην|не|нет|т[уо]|тот|другую|другой|لا|لن|الآخر|الأخرى|jangan|tidak|satunya|lainnya|""" +
        """değil|đừng|không)(?![\p{L}\p{M}])|ない|もう一つ|もうひとつ|지 ?마|다른|ไม่|อย่า"""
)
private val severalClauses = Regex("""[,،、;:«»„“”"「」]|[.!?。？！؟]\s*\S""")

/** One plain "open …" in a language Drift has no commands for, which the AI may understand. */
internal fun asksToOpenElsewhere(text: String): Boolean {
    val request = text.trimEnd { !it.isLetterOrDigit() && it.category !in marks }.lowercase()
    return openElsewhere.containsMatchIn(request) && !unclearElsewhere.containsMatchIn(request) && !severalClauses.containsMatchIn(request)
}

/** Whether this is worded as a request to open or find something, whatever the thing is. */
internal fun asksToOpen(text: String): Boolean {
    val request = text.trimEnd { !it.isLetterOrDigit() && it.category !in marks }
    val key = plain(request)
    return asksPolitely.matchAt(request, 0) != null ||
        tongues.any { tongue -> (tongue.opens + tongue.asks).any { it.name(tongue.polite(key)) != null } }
}

private val marks = setOf(CharCategory.NON_SPACING_MARK, CharCategory.COMBINING_SPACING_MARK)

/** How to ask for [page] in the language [query] is typed in, for the list of things to say. */
internal fun localExample(page: Destination, query: String): String? {
    val wanted = plain(query)
    if (wanted.length !in 2..96) return null
    return listOf(telugu, hindi).firstNotNullOfOrNull { tongue ->
        tongue.called[page].orEmpty().map { tongue.opening.first().replace("{}", it) }.firstOrNull { wanted in plain(it) }
    }
}

/** One screen step. Names must be in quotes, which [quote] finds, so loose words can never become a button's name. */
internal fun localScreenStep(
    request: String, quote: Regex, label: (String) -> String?, type: (String, String) -> ControlStep?
): ControlStep? {
    val names = quote.findAll(request).map { it.value }.toList()
    val key = plain(quote.replace(request, "{}"))
    return when (tongues.firstNotNullOfOrNull { it.steps[key] } ?: return null) {
        StepKind.TAP -> label(names[0])?.let { ControlStep.Tap(it) }
        StepKind.POINT -> label(names[0])?.let { ControlStep.Point(it) }
        StepKind.TYPE -> type(names[0], names[1])
        StepKind.READ -> ControlStep.Inspect
        StepKind.UP -> ControlStep.Scroll(ScrollDirection.UP)
        StepKind.DOWN -> ControlStep.Scroll(ScrollDirection.DOWN)
    }
}

private val stopAnywhere by lazy {
    // Some scripts run their words together, so there a stop counts wherever it appears.
    val (joined, spaced) = localStops.partition(withoutSpaces::containsMatchIn)
    fun List<String>.any() = joinToString("|", transform = Regex::escape)
    Regex("""(?<![\p{L}\p{M}\p{N}])(?:${spaced.any()})(?![\p{L}\p{M}\p{N}])|${joined.any()}""")
}

/** A change of mind inside a longer request, so that request is not acted on. */
internal fun containsLocalStop(text: String) = stopAnywhere.containsMatchIn(plain(text))
