package local.yajarvis.settings

import org.junit.Assert.*
import org.junit.Test

/** The display consumer of the wired keys (gate A1, YJ-096 B4). */
class DisplayPreferencesTest {
    private val defaults = SettingsSnapshot.defaults()

    private fun snapshotWith(key: SettingKey, value: SettingValue) = defaults.next(mapOf(key.id to value))

    private val expectedScales = mapOf("normal" to 1f, "large" to 1.25f, "huge" to 1.5f)

    @Test
    fun readsExactlyTheTwoDisplayKeys() {
        assertEquals(listOf(SettingsRegistry.TEXT_SCALE, SettingsRegistry.DIGITS_ROW), DisplayPreferences.KEYS)
        assertTrue(DisplayPreferences.KEYS.all { it.group == SettingGroup.DISPLAY && it.webAccess == WebAccess.READ_WRITE })
        assertEquals("registry order", SettingsRegistry.all.filter { it in DisplayPreferences.KEYS }, DisplayPreferences.KEYS)
    }

    @Test
    fun defaultsKeepThe04Look() {
        val display = DisplayPreferences.of(defaults)
        assertEquals(DisplayPreferences(1f, true), display)
        assertEquals("normal is exactly 1, so the app keeps the same style objects", 1f, display.textScale, 0f)
    }

    @Test
    fun eachTextScaleOptionHasItsScale() {
        assertEquals("a new option needs a scale and this test", expectedScales.keys, SettingsRegistry.TEXT_SCALE.options.map { it.id }.toSet())
        for (option in SettingsRegistry.TEXT_SCALE.options) {
            val display = DisplayPreferences.of(snapshotWith(SettingsRegistry.TEXT_SCALE, SettingValue.Choice(option.id)))
            assertEquals(option.id, expectedScales.getValue(option.id), display.textScale, 0f)
            assertEquals(option.id, expectedScales.getValue(option.id), DisplayPreferences.textScale(option.id), 0f)
            assertTrue("the text scale changes no other value", display.digitsRow)
        }
    }

    @Test
    fun scalesGrowInOptionOrder() {
        val scales = SettingsRegistry.TEXT_SCALE.options.map { DisplayPreferences.textScale(it.id) }
        assertEquals(scales.sorted(), scales)
        assertEquals(scales.size, scales.toSet().size)
    }

    @Test
    fun unknownOptionThrowsInsteadOfASilentDefault() {
        for (id in listOf("", "tiny", "Normal", "NORMAL", "normal ", "1")) {
            assertThrows(id, IllegalArgumentException::class.java) { DisplayPreferences.textScale(id) }
        }
    }

    @Test
    fun digitsRowFollowsTheFlag() {
        assertFalse(DisplayPreferences.of(snapshotWith(SettingsRegistry.DIGITS_ROW, SettingValue.Flag(false))).digitsRow)
        assertTrue(DisplayPreferences.of(snapshotWith(SettingsRegistry.DIGITS_ROW, SettingValue.Flag(true))).digitsRow)
        assertEquals(1f, DisplayPreferences.of(snapshotWith(SettingsRegistry.DIGITS_ROW, SettingValue.Flag(false))).textScale, 0f)
    }

    @Test
    fun bothKeysTogether() {
        val snapshot = defaults.next(mapOf(
            SettingsRegistry.TEXT_SCALE.id to SettingValue.Choice("huge"),
            SettingsRegistry.DIGITS_ROW.id to SettingValue.Flag(false)
        ))
        assertEquals(DisplayPreferences(1.5f, false), DisplayPreferences.of(snapshot))
    }

    @Test
    fun otherKeysHaveNoEffect() {
        val base = DisplayPreferences.of(defaults)
        val others = SettingsRegistry.all.filter { it !in DisplayPreferences.KEYS }
        assertEquals(SettingsRegistry.all.size - 2, others.size)
        for (key in others) {
            val changed: SettingValue = when (key) {
                is FlagKey -> SettingValue.Flag(!key.defaultOn)
                is ChoiceKey -> SettingValue.Choice(key.options.first { it.id != key.defaultId }.id)
            }
            assertEquals(key.id, base, DisplayPreferences.of(snapshotWith(key, changed)))
        }
    }
}
