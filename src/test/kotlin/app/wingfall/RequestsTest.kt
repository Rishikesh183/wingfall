package app.wingfall

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What Drift understands by itself, without any AI. */
class RequestsTest {
    private fun opens(page: Destination, vararg requests: String) {
        for (request in requests) assertEquals(request, Command.Launch(page), parseCommand(request))
    }

    @Test fun `opens pages in English, Telugu and Hindi, in either alphabet`() {
        opens(Destination.CAMERA, "Open camera", "please open the camera", "camera kholo", "camera open cheyyi",
            "कैमरा खोलो", "కెమెరా తెరువు")
        opens(Destination.WIFI, "Open Wi-Fi settings", "wifi settings kholo", "wifi settings open cheyyi")
    }

    @Test fun `reads timers`() {
        for (request in listOf("Timer 5 minutes", "set a timer for five minutes", "5 minute ka timer lagao"))
            assertEquals(request, Command.Timer(300), parseCommand(request))
        for (request in listOf("Timer 0 minutes", "Timer 25 hours", "Timer"))
            assertTrue(request, parseCommand(request) !is Command.Timer)
    }

    @Test fun `never opens something it was told not to`() {
        for (request in listOf("don't open camera", "open camera or maps", "open camera then delete everything",
            "camera mat kholo", "कैमरा मत खोलो", "కెమెరా తెరవకు"))
            assertTrue(request, parseCommand(request) !is Command.Launch)
    }

    @Test fun `stops in any language, even where it has no commands`() {
        for (word in listOf("stop", "cancel", "रुको", "ఆపు")) assertEquals(word, Command.Stop, parseCommand(word))
        for (text in listOf("cancelar", "annuler", "отмена", "やめて", "취소"))
            assertTrue(text, containsLocalStop(text))
        assertTrue(!containsLocalStop("open camera"))
    }

    @Test fun `ignores text with hidden characters or no end`() {
        assertNull(parseCommand("open\u0000camera"))
        assertNull(parseCommand("open " + "a".repeat(300)))
    }

    @Test fun `leaves other languages to the AI`() {
        for (request in listOf("Affiche mes photographies récentes", "Abre la calculadora", "カメラを開いて"))
            assertNull(request, plannerInputError(request, emptyList()))
    }
}
