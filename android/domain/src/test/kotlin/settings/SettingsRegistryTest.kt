package local.yajarvis.settings

import org.junit.Assert.*
import org.junit.Test

class SettingsRegistryTest {
    @Test
    fun registryHasExactlyTheNineReviewedKeysInOrder() {
        assertEquals(
            listOf(
                "display.text_scale", "display.digits_row", "display.answer_seconds",
                "commands.clarify_time", "commands.clarify_youtube", "commands.clarify_playlist",
                "diagnostics.audio_screen", "diagnostics.tts", "diagnostics.background_probe"
            ),
            SettingsRegistry.all.map { it.id }
        )
    }

    @Test
    fun onlyTheThreeDiagnosticFlagsAreRestrictOnly() {
        val restrictOnly = SettingsRegistry.all.filter { it.webAccess == WebAccess.RESTRICT_ONLY }
        assertEquals(listOf("diagnostics.audio_screen", "diagnostics.tts", "diagnostics.background_probe"), restrictOnly.map { it.id })
        assertTrue(restrictOnly.all { it is FlagKey && it.group == SettingGroup.DIAGNOSTICS })
        assertTrue(SettingsRegistry.all.filter { it.group == SettingGroup.DIAGNOSTICS }.all { it.webAccess == WebAccess.RESTRICT_ONLY })
    }

    @Test
    fun defaultsAreDocumentedValues() {
        val d = SettingsSnapshot.defaults()
        assertEquals(0L, d.revision)
        assertEquals("normal", d.choice(SettingsRegistry.TEXT_SCALE))
        assertTrue(d.flag(SettingsRegistry.DIGITS_ROW))
        assertEquals("keep keeps the 0.4 answer with no timer", "keep", d.choice(SettingsRegistry.ANSWER_SECONDS))
        assertTrue(d.flag(SettingsRegistry.CLARIFY_TIME))
        assertTrue(d.flag(SettingsRegistry.CLARIFY_YOUTUBE))
        assertTrue(d.flag(SettingsRegistry.CLARIFY_PLAYLIST))
        assertTrue(d.flag(SettingsRegistry.DIAG_AUDIO_SCREEN))
        assertTrue(d.flag(SettingsRegistry.DIAG_TTS))
        assertTrue(d.flag(SettingsRegistry.DIAG_BACKGROUND_PROBE))
    }

    @Test
    fun choiceListsAreFixed() {
        assertEquals(listOf("normal", "large", "huge"), SettingsRegistry.TEXT_SCALE.options.map { it.id })
        assertEquals(listOf("keep", "5", "10", "20", "30"), SettingsRegistry.ANSWER_SECONDS.options.map { it.id })
        assertEquals("Не скрывать", SettingsRegistry.ANSWER_SECONDS.options.first().label)
    }

    @Test
    fun diagnosticLabelsSayShowNotTurnOff() {
        val diagnostics = SettingsRegistry.all.filter { it.group == SettingGroup.DIAGNOSTICS }
        assertEquals(3, diagnostics.size)
        for (key in diagnostics) {
            assertTrue(key.label, key.label.startsWith("Показывать "))
            assertFalse(key.label, key.label.contains("ключ", ignoreCase = true))
        }
    }

    @Test
    fun availabilityIsAnExactSubsetInRegistryOrder() {
        assertTrue(SettingsAvailability.NONE.isEmpty)
        assertEquals(emptyList<SettingKey>(), SettingsAvailability.NONE.keys)
        for (key in SettingsRegistry.all) assertFalse(key.id, SettingsAvailability.NONE.isAvailable(key))
        val some = SettingsAvailability.of(listOf(SettingsRegistry.DIAG_TTS, SettingsRegistry.TEXT_SCALE, SettingsRegistry.TEXT_SCALE))
        assertFalse(some.isEmpty)
        assertEquals(listOf(SettingsRegistry.TEXT_SCALE, SettingsRegistry.DIAG_TTS), some.keys)
        assertTrue(some.isAvailable(SettingsRegistry.TEXT_SCALE))
        assertTrue(some.isAvailable("diagnostics.tts"))
        assertFalse(some.isAvailable(SettingsRegistry.DIGITS_ROW))
        assertFalse(some.isAvailable("DIAGNOSTICS.TTS"))
        assertFalse(some.isAvailable("diagnostics.tts "))
        assertFalse(some.isAvailable(""))
        assertEquals(SettingsAvailability.of(SettingsRegistry.all), SettingsAvailability.of(SettingsRegistry.all.reversed()))
        assertEquals(SettingsRegistry.all, SettingsAvailability.of(SettingsRegistry.all).keys)
        assertEquals(SettingsAvailability.NONE, SettingsAvailability.of(emptyList()))
    }

    @Test
    fun labelsAreFixedNonEmptyRussianText() {
        val labels = SettingsRegistry.all.map { it.label } +
            SettingGroup.entries.map { it.label } +
            SettingsRegistry.all.filterIsInstance<ChoiceKey>().flatMap { k -> k.options.map { it.label } }
        for (label in labels) {
            assertTrue(label, label.isNotBlank() && label.length <= 64)
            assertTrue(label, label.any { it in 'А'..'я' })
            assertFalse(label, label.any { it == '<' || it == '>' || it == '&' || it == '"' || it == '\\' })
        }
        assertTrue(SettingGroup.entries.any { it.label.contains("Джарвис") })
    }

    @Test
    fun lookupIsExact() {
        assertSame(SettingsRegistry.DIAG_TTS, SettingsRegistry.byId("diagnostics.tts"))
        assertNull(SettingsRegistry.byId("DIAGNOSTICS.TTS"))
        assertNull(SettingsRegistry.byId("diagnostics.tts "))
        assertNull(SettingsRegistry.byId("revision"))
        assertNull(SettingsRegistry.byId(""))
    }

    @Test
    fun snapshotRejectsIncompleteOrInvalidValues() {
        val full = SettingsSnapshot.defaults().asMap()
        assertThrows(IllegalArgumentException::class.java) { SettingsSnapshot(0, full - "display.text_scale") }
        assertThrows(IllegalArgumentException::class.java) { SettingsSnapshot(0, full + ("extra.key" to flag(true))) }
        assertThrows(IllegalArgumentException::class.java) { SettingsSnapshot(0, full + ("display.text_scale" to choice("tiny"))) }
        assertThrows(IllegalArgumentException::class.java) { SettingsSnapshot(0, full + ("display.digits_row" to choice("true"))) }
        assertThrows(IllegalArgumentException::class.java) { SettingsSnapshot(-1, full) }
    }

    @Test
    fun snapshotMapIsACopy() {
        val d = SettingsSnapshot.defaults()
        val map = d.asMap() as MutableMap<String, SettingValue>
        map["display.digits_row"] = flag(false)
        assertTrue(d.flag(SettingsRegistry.DIGITS_ROW))
        assertEquals(SettingsSnapshot.defaults(), d)
    }
}
