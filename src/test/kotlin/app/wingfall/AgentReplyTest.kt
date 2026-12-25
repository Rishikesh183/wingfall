package app.wingfall

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The AI's reply is one step in strict JSON. Anything else is thrown away. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class AgentReplyTest {
    @Test fun `reads one step`() {
        assertEquals(AgentAction.Tap(3), parseAgentAction("""{"tap":3}"""))
        assertEquals(AgentAction.Type(2, "biryani", submit = true), parseAgentAction("""{"type":2,"text":"biryani","submit":true}"""))
        assertEquals(AgentAction.Scroll(ScrollDirection.DOWN, null), parseAgentAction("""{"scroll":"down"}"""))
        assertEquals(AgentAction.Open("Clock"), parseAgentAction("""{"open":"Clock"}"""))
        assertEquals(AgentAction.Blocked, parseAgentAction("""{"blocked":true}"""))
    }

    @Test fun `refuses anything else`() {
        for (reply in listOf("tap 3", "{}", """{"tap":0}""", """{"tap":3,"open":"Clock"}""",
            """{"tap":3,"tap":4}""", """{"tap":3} {"tap":4}""", """{"drag":2,"to":2}""", """{"type":2}""",
            """{"blocked":false}""", """{"format":true}"""))
            assertThrows(reply, Exception::class.java) { parseAgentAction(reply) }
    }
}
