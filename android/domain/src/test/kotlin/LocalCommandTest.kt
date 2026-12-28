package local.yajarvis.session

import org.junit.Assert.assertEquals
import org.junit.Test

class LocalCommandTest {
    @Test fun contractSupportsImplementations() {
        val clarifier = Clarifier { CommandResult.Reply(it) }
        assertEquals(CommandResult.Reply("test"), clarifier.clarify("test"))
        assertEquals(256, Clarifier.LIMIT)
    }
}
