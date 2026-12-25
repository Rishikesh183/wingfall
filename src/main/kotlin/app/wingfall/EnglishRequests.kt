package app.wingfall

/*
 * Everyday English for opening something: "Hey, could you take me to the Wi-Fi part of my phone's settings?"
 *
 * A request is peeled from both ends: a greeting, politeness and the words for opening in front, and
 * small additions at the back. What is left has to be the name of exactly one place. If it is anything
 * else, such as a second request, the answer is null, so nothing is ever ignored.
 */

internal fun englishDestination(request: String): Destination? {
    // "Take me to Photos, I mean the gallery" is fine as long as both are the same.
    val said = request.replace('’', '\'').split(", i mean ")
    val place = placeAskedFor(said.first()) ?: return null
    return place.takeIf { said.drop(1).all { again -> named(withoutArticle(Ending(again).rest)) == place } && said.size <= 2 }
}

// ---- In front

private enum class Lead {
    /** "Open …", "please open …", "could you open …" */
    ORDER,
    /** "I want to see …", "can I check …" */
    WISH,
    /** "Would you mind opening …" */
    FAVOR,
    /** "I want … open" */
    WANT
}

private val greeting = Regex("""(?:(?:hey|hi|hello|ok|okay|alright|all right)(?: wingfall| drift)?|excuse me),? """)
private const val WANTING = """(?:i (?:just )?(?:want|need)|i(?:'d| would) (?:just )?like)"""
private const val ASKING = """(?:(?:can|could|would|will) (?:you|we)|let's|let us)"""
private val leads = listOf(
    Lead.FAVOR to Regex("""(?:would|do) you mind """),
    Lead.WISH to Regex("""(?:(?:can|could|may) i(?: please| just)?|$WANTING to|i'm trying to) """),
    Lead.ORDER to Regex("""(?:(?:$ASKING|$WANTING you to)(?: please,?)?|please,?(?: $ASKING)?)(?: just| quickly)? """),
    Lead.WANT to Regex("""$WANTING """),
    Lead.ORDER to Regex("""(?:(?:just|quickly) )?""")
)

// ---- At the back

/** Takes off what doesn't change a request. Each kind can be there once, and only in this order. */
private class Ending(request: String) {
    /** "Get my calendar on the screen" is only a request because of that. */
    var onScreen = false
        private set
    val rest: String

    init {
        var text = request
        fun peel(form: Regex) = form.find(text)?.also { text = text.substring(0, it.range.first) } != null
        peel(mark)
        peel(thanks)
        peel(moment)
        peel(forMe)
        onScreen = peel(screen)
        if (!onScreen) peel(phone)
        rest = text
    }

    private companion object {
        val mark = Regex("""[.!?]\z""")
        val thanks = Regex(""",? (?:please|thanks|thank you|if you can)\z""")
        val moment = Regex(""" (?:now|real quick|for a (?:sec|second|minute|moment)|so i can (?:have|take) a look)\z""")
        val forMe = Regex(""" for me\z""")
        val screen = Regex(""" on (?:my|the|this) screen\z""")
        val phone = Regex(""" on (?:here|(?:my|this) (?:phone|device))\z""")
    }
}

// ---- The words for opening. {} is the place.

/** How sure it is that the user only wants to look. */
private enum class Meaning {
    LOOK,
    /** "Bring Wi-Fi up" can also mean to turn it on. */
    MAYBE_SWITCH,
    /** Only apps are started. "Start music" can mean to play it, and "start an alarm" to set one. */
    START,
    /** "Show me" can mean to point at something on the screen, unless it is clearly a page. */
    SHOW
}

private const val TO = """(?:(?:(?:straight|directly|back) )?(?:to|into)|over to)"""
private const val LOOKING = """(?:take|have) a look at"""

private class Asking(form: String, val meaning: Meaning, vararg val after: Lead) {
    private val form = Regex(form.replace("{}", "(.+)"))
    fun place(words: String) = form.matchEntire(words)?.groupValues?.get(1)
}

private val ways = listOf(
    Asking("""(?:(?:go|jump|head|hop|(?:take|bring|get) me) $TO|navigate to|(?:bring|pull) up|$LOOKING) {}""", Meaning.LOOK, Lead.ORDER, Lead.WISH),
    Asking("""(?:help me (?:find|open|get $TO)|let me (?:use|see|open|check|view|look at|$LOOKING)) {}""", Meaning.LOOK, Lead.ORDER),
    Asking("""(?:use|see|check|view|look at|get $TO) {}""", Meaning.LOOK, Lead.WISH),
    Asking("""(?:opening|(?:pulling|bringing) up|(?:taking me|going|heading) $TO) (?!up ){}""", Meaning.LOOK, Lead.FAVOR),
    Asking("""(?:opening up|switching (?:over )?to) {}""", Meaning.MAYBE_SWITCH, Lead.FAVOR),
    Asking("""(?:open up|switch (?:over )?to) {}""", Meaning.MAYBE_SWITCH, Lead.ORDER, Lead.WISH),
    Asking("""(?:bring|pull|open|get) {} up""", Meaning.MAYBE_SWITCH, Lead.ORDER, Lead.WISH),
    Asking("""get {} open""", Meaning.MAYBE_SWITCH, Lead.ORDER, Lead.WISH),
    Asking("""{} (?:up|open)""", Meaning.MAYBE_SWITCH, Lead.WANT),
    Asking("""open (?!up ){}""", Meaning.LOOK, Lead.ORDER, Lead.WISH),
    Asking("""(?:start|launch|fire up|pop open) {}""", Meaning.START, Lead.ORDER, Lead.WISH),
    Asking("""show (?:me )?{}""", Meaning.SHOW, Lead.ORDER)
)
private val onScreenOnly = Regex("""get (.+)""")
private const val PAGE = """(?:page|section|menu|screen|panel)"""
private val question = Regex(
    """(?:where (?:are|(?:can|could|do) i (?:find|access))|how (?:do|can) i (?:find|open|get $TO)|""" +
        """which (?:(?:phone|system|android) )?settings $PAGE (?:shows|contains|has)) (.+)"""
)

private fun placeAskedFor(request: String): Destination? {
    val ending = Ending(request)
    val greeted = greeting.matchAt(ending.rest, 0)
    val words = ending.rest.drop(greeted?.value?.length ?: 0)
    question.matchEntire(words)?.let { return page(withoutArticle(it.groupValues[1])) }

    for ((lead, form) in leads) {
        val start = form.matchAt(words, 0) ?: continue
        val asked = words.drop(start.value.length)
        for (way in ways) {
            if (lead !in way.after) continue
            val name = withoutArticle(way.place(asked) ?: continue)
            return when (way.meaning) {
                Meaning.LOOK -> named(name)
                Meaning.MAYBE_SWITCH -> if (name in switches) null else named(name)
                Meaning.START -> app(name).takeIf { withoutA(name) !in playsOrSets }
                Meaning.SHOW -> if (greeted == null && start.value.isEmpty() || endsAsPage.matches(name)) page(name) ?: app(name) else null
            }
        }
        val onScreen = onScreenOnly.matchEntire(asked)
        if (ending.onScreen && onScreen != null) return named(withoutArticle(onScreen.groupValues[1]))
        // The first lead that fits is what was said. "Could you I want to see" isn't a sentence.
        if (start.value.isNotEmpty() && lead != Lead.WANT) return null
    }
    return null
}

// ---- Places

private fun withoutArticle(name: String) = name.removePrefix("the ").removePrefix("my ")

private fun withoutA(name: String) = name.removePrefix("a ").removePrefix("an ")

private fun named(name: String): Destination? = app(name) ?: page(name) ?: topics[name]?.takeIf { name in clearAlone }

private val switches = setOf("wi-fi", "wifi", "bluetooth", "battery saver")
private val playsOrSets = setOf("music", "alarms", "clock", "alarm clock")

private val apps: Map<String, Destination> = mapOf(
    Destination.CAMERA to "camera", Destination.CALCULATOR to "calculator", Destination.MAPS to "maps, map",
    Destination.BROWSER to "browser", Destination.CALENDAR to "calendar", Destination.CONTACTS to "contacts",
    Destination.FILES to "files", Destination.GALLERY to "gallery, photos", Destination.MUSIC to "music",
    Destination.ALARMS to "alarms, alarm, clock, alarm clock"
).flatMap { (place, names) -> names.split(", ").map { "$it app" to place } }.toMap() + mapOf(
    Destination.CAMERA to "camera", Destination.CALCULATOR to "calculator", Destination.MAPS to "maps",
    Destination.BROWSER to "browser, web browser, default browser, usual browser, default web browser, usual web browser",
    Destination.CALENDAR to "calendar", Destination.CONTACTS to "contacts, contact list, address book",
    Destination.FILES to "files, file manager", Destination.GALLERY to "gallery, photos, photo gallery",
    Destination.MUSIC to "music, music player", Destination.ALARMS to "alarms, clock, alarm clock, alarms clock"
).flatMap { (place, names) -> names.split(", ").map { it to place } }

private val alarms = Regex(
    """(?:alarms? (?:tab|list|page)|list of (?:my )?alarms)(?: in (?:the )?clock(?: app)?| i(?:'ve| have)(?: got)? set)?""")
private val ownBrowser = Regex("""(?:whatever )?browser i(?:'ve| have)? (?:set|use) as (?:my|the) default""")

private fun app(name: String): Destination? = apps[withoutA(name)] ?: when {
    alarms.matches(name) -> Destination.ALARMS
    ownBrowser.matches(name) -> Destination.BROWSER
    else -> null
}

/** What a page of Settings can be about. */
private val topics: Map<String, Destination> = mapOf(
    Destination.WIFI to "wi-fi, wifi, wireless network",
    Destination.BLUETOOTH to "bluetooth",
    Destination.NETWORK to "network, wireless, network and internet",
    Destination.DISPLAY to "display, screen",
    Destination.SOUND to "sound, audio, volume, sound and vibration",
    Destination.BATTERY to "battery saver, power saver, power saving",
    Destination.STORAGE to "storage",
    Destination.APPS to "apps, applications, installed apps, app management, manage apps, manage installed apps, list of apps, list of installed apps",
    Destination.LANGUAGE to "language, languages, system language, system languages",
    Destination.DATE_TIME to "date and time, date time",
    Destination.ACCESSIBILITY to "accessibility"
).flatMap { (place, names) -> names.split(", ").flatMap { listOf(it, it.replace(" and ", " & ")) }.map { it to place } }.toMap()

/** Those that can't be anything but a page, even if nobody says "page" or "settings". */
private val clearAlone = setOf("wi-fi", "wifi", "bluetooth", "battery saver", "storage", "languages", "accessibility",
    "app management", "manage apps", "date and time", "date & time")

private const val SETTINGS = """(?:(?:main|android|system|phone|device|(?:phone|device)'s) )?settings"""
private const val WITHIN = """(?:in|inside|under|of) (?:(?:the|my|this) )?$SETTINGS"""
private val settings = Regex(SETTINGS)
private val within = Regex("""(.+?)(?: part)? $WITHIN""")
private val endsAsPage = Regex("""(.+) $PAGE""")
private val endsAsSettings = Regex("""(.+) (?:settings|options|preferences)""")
/** "The page for …", "the part of Settings called …" */
private const val DESCRIBED = """(?:$PAGE|$SETTINGS(?: $PAGE)?|(?:$PAGE|part) $WITHIN)"""
private val pageAbout = Regex("""$DESCRIBED (?:for|called|named|that says) (?:the |my )?(.+)""")
private val pageToManage = Regex("""$DESCRIBED (?:to|where i(?: can)?) (manage (?:my )?(?:installed )?apps)""")

/**
 * The page of Settings that [name] describes. "Camera in settings" is not the camera, so a name that
 * is about Settings in any way never leads to an app.
 */
private fun page(name: String): Destination? {
    pageToManage.matchEntire(name)?.let { return Destination.APPS }
    pageAbout.matchEntire(name)?.let { return topic(it.groupValues[1].removeSuffix(" settings")) }
    val inner = within.matchEntire(name)?.groupValues?.get(1)
    val titled = endsAsPage.matchEntire(inner ?: name)?.groupValues?.get(1)
    val subject = titled ?: inner ?: name
    if (settings.matches(subject)) return Destination.SETTINGS
    val about = endsAsSettings.matchEntire(subject)?.groupValues?.get(1)
    return when {
        about == "app" || about == "application" -> Destination.APPS
        about != null -> topic(about)
        subject != name -> topic(subject)
        else -> null
    }
}

private fun topic(name: String) = topics[name.removePrefix("phone's ").removePrefix("device's ")]
