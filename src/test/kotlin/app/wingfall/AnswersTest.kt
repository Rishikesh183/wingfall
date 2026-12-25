package app.wingfall

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Answers worked out on the phone. */
class AnswersTest {
    @Test fun sums() {
        assertEquals("18 × 4 = 72", calculate("What is 18 times 4?"))
        assertEquals("15% × 80 = 12", calculate("15% of 80"))
        for (text in listOf("1 / 0", "2026/12/16", "555-0100", "1 + 1 then open camera")) assertNull(text, mathAnswer(text))
    }

    @Test fun units() {
        assertEquals("5 mi = 8.04672 km", convertUnits("5 miles to km"))
        assertEquals("72 °F ≈ 22.2222 °C", convertUnits("72 °F to °C"))
        assertNull(convertUnits("5 kg to km"))
    }

    @Test fun `time in another city`() {
        val answer = worldClockAnswer("What time is it in Tokyo?", Instant.parse("2027-01-10T00:00:00Z"))
        assertTrue("$answer", answer!!.contains("9:00") && answer.contains("UTC+09:00"))
    }

    @Test fun `Hindi and Telugu questions`() {
        assertEquals("15% × 80 = 12", calculate("80 का 15 प्रतिशत कितना है?"))
        assertEquals("80 + 5 = 85", calculate("80 + 5 ఎంత"))
        assertEquals(DeviceQuestion.BATTERY, deviceQuestion("बैटरी कितनी बची है?"))
        assertEquals(DeviceQuestion.TIME, deviceQuestion("టైం ఎంత"))
        val now = Instant.parse("2027-01-10T00:00:00Z")
        for (text in listOf("दिल्ली में कितने बजे हैं?", "ఢిల్లీలో టైం ఎంత")) {
            assertTrue(text, worldClockAnswer(text, now).orEmpty().startsWith("New Delhi · 05:30"))
        }
    }

    @Test fun `a paused timer keeps its time`() {
        val timer = Countdown(60, now = 0)
        timer.toggle(20_000)
        assertEquals(40_000L, timer.milliseconds(500_000))
        timer.toggle(500_000)
        assertEquals(30_000L, timer.milliseconds(510_000))
        assertEquals(0L, timer.milliseconds(900_000))
        assertEquals("1:00:05", durationLabel(3605))
    }
}
