package local.yajarvis.nativeintegration

import local.yajarvis.session.CommandResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

private const val TIME = "Повтори команду целиком и укажи, когда или через сколько."

class NativeClarifierTest {
    @Test fun realBridge() {
        val reply = CommandResult.Reply(TIME)
        assertEquals(reply, NativeClarifier.clarify("Джарвис, поставь таймер!"))
        assertEquals(CommandResult.Reply("Что включить?"), NativeClarifier.clarify("🎵 включи"))
        assertEquals(CommandResult.Reply("Какой плейлист включить? Назови его название."), NativeClarifier.clarify("включи мой плейлист"))
        assertEquals(CommandResult.Unsupported, NativeClarifier.clarify("таймер на 5 минут"))
        assertEquals(reply, NativeClarifier.clarify("таймер" + " ".repeat(250)))
        assertEquals(reply, NativeClarifier.clarify("таймер\u0000"))
        assertEquals(CommandResult.Unsupported, NativeClarifier.clarify("🕰"))
    }

    @Test fun malformedInputDoesNotReachTheCore() {
        for (text in listOf("", "   ", "таймер" + " ".repeat(251), "\uD800", "\uDC00", "таймер\uD800")) {
            assertEquals(text, CommandResult.Malformed, NativeClarifier.clarify(text))
        }
    }

    @Test fun bridgeCodes() {
        val time = TIME.length
        val output = CharArray(256)
        assertEquals(time, NativeClarifier.call("поставь таймер", output))
        assertEquals(TIME, String(output, 0, time))
        assertEquals(time, NativeClarifier.call("поставь таймер", CharArray(time)))
        assertEquals(NativeClarifier.CAPACITY, NativeClarifier.call("поставь таймер", CharArray(time - 1)))
        // A larger array does not raise the limit of the bridge buffer.
        assertEquals(time, NativeClarifier.call("поставь таймер", CharArray(1024)))
        assertEquals(0, NativeClarifier.call("погода", CharArray(0)))
        assertEquals(0, NativeClarifier.call("", output))
        assertEquals(NativeClarifier.UTF16, NativeClarifier.call("\uD800", output))
        assertEquals(NativeClarifier.UTF16, NativeClarifier.call("а\uDC00", output))
        assertEquals(NativeClarifier.ARGUMENT, NativeClarifier.call("x".repeat(257), output))
    }
}

class MissingLibraryTest {
    @Test fun missingNativeLibrary() {
        assertNull(NativeClarifier.call("таймер", CharArray(256)))
        assertEquals(CommandResult.Unavailable, NativeClarifier.clarify("таймер"))
        assertEquals(CommandResult.Malformed, NativeClarifier.clarify("\uD800"))
    }
}
