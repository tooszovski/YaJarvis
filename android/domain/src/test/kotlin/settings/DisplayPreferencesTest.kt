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

    /** YJ-140: the app font scale is the system font scale multiplied once by the option scale. */
    @Test
    fun fontScaleMultipliesTheSystemScaleOncePerOption() {
        val expected = mapOf("normal" to 1f, "large" to 1.25f, "huge" to 1.5f)
        for (system in listOf(1f, 0.85f, 1.3f, 2f)) {
            for (option in SettingsRegistry.TEXT_SCALE.options) {
                val display = DisplayPreferences.of(snapshotWith(SettingsRegistry.TEXT_SCALE, SettingValue.Choice(option.id)))
                val scaled = DisplayPreferences.fontScale(system, display.textScale)
                assertEquals("${option.id} at system $system", system * expected.getValue(option.id), scaled, 0f)
            }
        }
        assertEquals("normal keeps the system scale exactly", 1.3f, DisplayPreferences.fontScale(1.3f, 1f), 0f)
        assertEquals(1.875f, DisplayPreferences.fontScale(1.25f, 1.5f), 0f)
    }

    /** No double scale: the option scale applies to the system scale, never to an already scaled value of the app. */
    @Test
    fun fontScaleFromTheSameSystemScaleIsStable() {
        for (option in SettingsRegistry.TEXT_SCALE.options) {
            val scale = DisplayPreferences.textScale(option.id)
            val first = DisplayPreferences.fontScale(1.3f, scale)
            val again = DisplayPreferences.fontScale(1.3f, scale)
            assertEquals(option.id, first, again, 0f)
        }
        // A switch back to normal returns to the system scale, not to a stale scaled value.
        val huge = DisplayPreferences.fontScale(1.3f, 1.5f)
        assertNotEquals(1.3f, huge, 0f)
        assertEquals(1.3f, DisplayPreferences.fontScale(1.3f, DisplayPreferences.textScale("normal")), 0f)
    }

    @Test
    fun invalidTextScaleFallsBackToTheSystemScale() {
        for (bad in listOf(0f, -1f, 0.5f, 1.2f, 1.249f, 1.75f, 2f, 3f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            assertEquals("text scale $bad", 1.3f, DisplayPreferences.fontScale(1.3f, bad), 0f)
            assertEquals("text scale $bad", 1f, DisplayPreferences.fontScale(1f, bad), 0f)
        }
        // A constructed value outside the options gets no effect either.
        assertEquals(1f, DisplayPreferences.fontScale(1f, DisplayPreferences(4f, true).textScale), 0f)
    }

    @Test
    fun invalidSystemScaleIsReturnedUnchanged() {
        assertEquals(0f, DisplayPreferences.fontScale(0f, 1.5f), 0f)
        assertEquals(-1f, DisplayPreferences.fontScale(-1f, 1.5f), 0f)
        assertTrue(DisplayPreferences.fontScale(Float.NaN, 1.5f).isNaN())
        assertEquals(Float.POSITIVE_INFINITY, DisplayPreferences.fontScale(Float.POSITIVE_INFINITY, 1.25f), 0f)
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
