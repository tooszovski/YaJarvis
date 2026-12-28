package local.yajarvis.nativeintegration

import local.yajarvis.session.CommandResult
import org.junit.Assert.assertEquals
import org.junit.Test

class NativeClarifierTest {
    @Test fun realBridge() {
        val reply = CommandResult.Reply("Повтори команду целиком и укажи, когда или через сколько.")
        assertEquals(reply, NativeClarifier.clarify("Джарвис, поставь таймер!"))
        assertEquals(CommandResult.Reply("Что включить?"), NativeClarifier.clarify("🎵 включи"))
        assertEquals(CommandResult.Reply("Какой плейлист включить? Назови его название."), NativeClarifier.clarify("включи мой плейлист"))
        assertEquals(CommandResult.Unsupported, NativeClarifier.clarify("таймер на 5 минут"))
        assertEquals(CommandResult.Unsupported, NativeClarifier.clarify(""))
        assertEquals(reply, NativeClarifier.clarify("таймер" + " ".repeat(250)))
        assertEquals(CommandResult.Unsupported, NativeClarifier.clarify("таймер" + " ".repeat(251)))
        assertEquals(reply, NativeClarifier.clarify("таймер\u0000"))
        assertEquals(CommandResult.Unavailable, NativeClarifier.clarify("\uD800"))
        assertEquals(CommandResult.Unavailable, NativeClarifier.clarify("\uDC00"))
        assertEquals(CommandResult.Unsupported, NativeClarifier.clarify("🕰"))
    }
}

class MissingLibraryTest {
    @Test fun missingNativeLibrary() {
        assertEquals(CommandResult.Unavailable, NativeClarifier.clarify("таймер"))
    }
}
