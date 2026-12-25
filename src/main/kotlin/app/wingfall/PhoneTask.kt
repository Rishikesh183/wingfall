package app.wingfall

import java.time.LocalDate

/** A screen Android can open directly, without tapping through an app. */
sealed interface PhoneTask {
    val title: String
}

/** The names are saved with personal phrases, so an entry must not be renamed. */
enum class Destination(override val title: String, otherNames: String = "") : PhoneTask {
    WIFI("Wi-Fi settings", "wifi; wi-fi; wifi settings"),
    BLUETOOTH("Bluetooth settings", "bluetooth"),
    DISPLAY("Display settings"),
    SOUND("Sound settings"),
    BATTERY("Battery saver settings", "battery settings"),
    SETTINGS("Settings", "phone settings; system settings; android settings"),
    CAMERA("Camera"),
    CALCULATOR("Calculator"),
    MAPS("Maps"),
    BROWSER("Browser", "web browser"),
    ALARMS("Alarms", "clock; alarm clock"),
    CALENDAR("Calendar"),
    CONTACTS("Contacts", "address book"),
    FILES("Files", "file manager"),
    GALLERY("Gallery", "photos; photo gallery"),
    MUSIC("Music", "music player"),
    APPS("App settings", "apps settings; manage apps"),
    NETWORK("Network settings", "wireless settings; network and internet settings"),
    STORAGE("Storage settings", "storage"),
    LANGUAGE("Language settings", "languages; system language settings"),
    DATE_TIME("Date and time settings", "date & time settings"),
    ACCESSIBILITY("Accessibility settings", "accessibility");

    internal val aliases = otherNames.split("; ").filter { it.isNotEmpty() }
}

/** Settings itself or one of its pages, as opposed to an app. */
internal val Destination.isSettingsPage get() = title.endsWith("settings", ignoreCase = true)

data class MapSearch(val place: String) : PhoneTask {
    init {
        require(validPlace(place))
    }

    override val title get() = "Maps search for ‘$place’"
}

data class CalendarDay(val date: LocalDate) : PhoneTask {
    init {
        require(date.year in 1..9999)
    }

    override val title get() = "Calendar on $date"
}
