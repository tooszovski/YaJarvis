package local.yajarvis.panel

import local.yajarvis.settings.SettingsRegistry
import org.junit.Assert.*
import org.junit.Test

class PanelBridgeTest {
    private fun badEnvelope(id: Long = 0) = "{\"type\":\"result\",\"id\":$id,\"status\":400,\"body\":{\"error\":\"bad_envelope\"}}"

    @Test
    fun handshakeTextIsFixed() {
        assertEquals("yajarvis-panel-port-v1", PanelBridge.HANDSHAKE)
        assertTrue(PanelAssets.SCRIPT.bytes().toString(Charsets.UTF_8).contains("'${PanelBridge.HANDSHAKE}'"))
    }

    @Test
    fun stateRequestReturnsTheReadModel() {
        val fixture = PanelFixture()
        val reply = fixture.bridge.onMessage("{\"type\":\"state\",\"id\":7}")
        assertEquals("{\"type\":\"result\",\"id\":7,\"status\":200,\"body\":${fixture.api.stateJson()}}", reply)
    }

    @Test
    fun writeRequestAppliesThePatch() {
        val fixture = PanelFixture()
        val reply = fixture.bridge.onMessage("{\"type\":\"write\",\"id\":1,\"revision\":0,\"display.answer_seconds\":\"30\"}")
        assertTrue(reply, reply.startsWith("{\"type\":\"result\",\"id\":1,\"status\":200,\"body\":{\"revision\":1,"))
        assertEquals("30", fixture.repository.current().choice(SettingsRegistry.ANSWER_SECONDS))
        assertEquals(1, fixture.store.writes)
    }

    @Test
    fun envelopeMembersAreNotSettings() {
        val fixture = PanelFixture()
        val reply = fixture.bridge.onMessage("{\"id\":3,\"type\":\"write\",\"revision\":0}")
        assertEquals("{\"type\":\"result\",\"id\":3,\"status\":422,\"body\":{\"error\":\"rejected\",\"rejected\":[{\"reason\":\"empty_patch\"}]}}", reply)
    }

    @Test
    fun staleWriteReturns409WithState() {
        val fixture = PanelFixture()
        fixture.bridge.onMessage("{\"type\":\"write\",\"id\":1,\"revision\":0,\"display.digits_row\":false}")
        val reply = fixture.bridge.onMessage("{\"type\":\"write\",\"id\":2,\"revision\":0,\"display.digits_row\":true}")
        assertTrue(reply, reply.startsWith("{\"type\":\"result\",\"id\":2,\"status\":409,\"body\":{\"error\":\"stale\",\"state\":{\"revision\":1,"))
        assertFalse(fixture.repository.current().flag(SettingsRegistry.DIGITS_ROW))
    }

    @Test
    fun restrictOnlyAndBadPatchAreRejectedAllOrNothing() {
        val fixture = PanelFixture()
        val reply = fixture.bridge.onMessage("{\"type\":\"write\",\"id\":4,\"revision\":0,\"display.digits_row\":false,\"diagnostics.tts\":true}")
        assertEquals(
            "{\"type\":\"result\",\"id\":4,\"status\":422,\"body\":{\"error\":\"rejected\",\"rejected\":[{\"key\":\"diagnostics.tts\",\"reason\":\"restrict_only\"}]}}",
            reply
        )
        val unknown = fixture.bridge.onMessage("{\"type\":\"write\",\"id\":5,\"revision\":0,\"display.digits_row\":false,\"shell\":\"reboot\"}")
        assertEquals("{\"type\":\"result\",\"id\":5,\"status\":422,\"body\":{\"error\":\"rejected\",\"rejected\":[{\"reason\":\"unknown_key\"}]}}", unknown)
        assertEquals(0, fixture.store.writes)
        assertTrue(fixture.repository.current().flag(SettingsRegistry.DIGITS_ROW))
    }

    @Test
    fun badJsonInsideAValidEnvelopeShapeIsABadEnvelope() {
        val bridge = PanelFixture().bridge
        val messages = listOf(
            null, "", "x", "[]", "{\"type\":\"state\"}", "{\"type\":\"state\",\"id\":0}", "{\"type\":\"state\",\"id\":1000000001}",
            "{\"type\":\"state\",\"id\":\"1\"}", "{\"type\":\"state\",\"id\":-1}", "{\"type\":\"state\",\"id\":1.5}",
            "{\"type\":\"state\",\"id\":1,\"id\":2}", "{\"type\":\"state\",\"id\":1,\"x\":{}}", "{\"type\":\"state\",\"id\":1} x",
            "{\"type\":\"st\\u0061te\",\"id\":1}", "{\"type\":\"состояние\",\"id\":1}"
        )
        for (message in messages) assertEquals(message ?: "null", badEnvelope(), bridge.onMessage(message))
    }

    @Test
    fun unknownTypeOrExtraStateMemberKeepsTheId() {
        val bridge = PanelFixture().bridge
        assertEquals(badEnvelope(9), bridge.onMessage("{\"type\":\"say\",\"id\":9}"))
        assertEquals(badEnvelope(9), bridge.onMessage("{\"id\":9}"))
        assertEquals(badEnvelope(9), bridge.onMessage("{\"type\":true,\"id\":9}"))
        assertEquals(badEnvelope(9), bridge.onMessage("{\"type\":\"state\",\"id\":9,\"revision\":0}"))
        assertEquals(badEnvelope(9), bridge.onMessage("{\"type\":\"STATE\",\"id\":9}"))
        assertTrue(bridge.onMessage("{\"type\":\"state\",\"id\":1000000000}").startsWith("{\"type\":\"result\",\"id\":1000000000,\"status\":200,"))
    }

    @Test
    fun oversizedMessageGives413() {
        val bridge = PanelFixture().bridge
        val big = "{\"type\":\"state\",\"id\":1}" + " ".repeat(FlatJson.MAX_BYTES)
        assertEquals("{\"type\":\"result\",\"id\":0,\"status\":413,\"body\":{\"error\":\"too_large\"}}", bridge.onMessage(big))
        val wideChars = "{\"type\":\"state\",\"id\":1,\"a\":\"" + "я".repeat(1100) + "\"}"
        assertEquals("{\"type\":\"result\",\"id\":0,\"status\":413,\"body\":{\"error\":\"too_large\"}}", bridge.onMessage(wideChars))
    }

    @Test
    fun closedBridgeRefusesEveryRequest() {
        val fixture = PanelFixture()
        assertFalse(fixture.bridge.isClosed)
        fixture.bridge.close()
        assertTrue(fixture.bridge.isClosed)
        assertEquals("{\"type\":\"result\",\"id\":2,\"status\":410,\"body\":{\"error\":\"closed\"}}", fixture.bridge.onMessage("{\"type\":\"state\",\"id\":2}"))
        assertEquals(
            "{\"type\":\"result\",\"id\":3,\"status\":410,\"body\":{\"error\":\"closed\"}}",
            fixture.bridge.onMessage("{\"type\":\"write\",\"id\":3,\"revision\":0,\"display.digits_row\":false}")
        )
        assertEquals(badEnvelope(), fixture.bridge.onMessage("garbage"))
        assertEquals(0, fixture.store.writes)
        assertTrue(fixture.repository.current().flag(SettingsRegistry.DIGITS_ROW))
    }

    @Test
    fun repliesAreAsciiOnly() {
        val fixture = PanelFixture()
        val replies = listOf(
            fixture.bridge.onMessage("{\"type\":\"state\",\"id\":1}"),
            fixture.bridge.onMessage("{\"type\":\"write\",\"id\":2,\"revision\":0,\"<b>\":true}"),
            fixture.bridge.onMessage("garbage")
        )
        for (reply in replies) {
            assertTrue(reply.all { it.code in 0x20..0x7E })
            assertFalse(reply.contains('<'))
        }
    }
}
