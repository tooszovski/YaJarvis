package local.yajarvis.settings

/**
 * The look of the command screen from the settings (YJ-096): the pure consumer of the wired display keys.
 *
 * - It reads only [KEYS]. Each other registry key has no effect on the result.
 * - "normal" is exactly 1: the command screen then uses the same style objects as 0.4.
 * - Each option of [SettingsRegistry.TEXT_SCALE] has an explicit scale. An option without a scale is a
 *   programming error: [textScale] throws, and `DisplayPreferencesTest` fails for a new option without a scale.
 *   A snapshot holds only registry options, so the throw cannot come from a stored or web value.
 *
 * The app renders these values; the Compose style scaling stays in the app.
 */
data class DisplayPreferences(val textScale: Float, val digitsRow: Boolean) {
    companion object {
        /** The registry keys that this consumer reads, in registry order. */
        val KEYS: List<SettingKey> = listOf(SettingsRegistry.TEXT_SCALE, SettingsRegistry.DIGITS_ROW)

        private val SCALES: Map<String, Float> = mapOf(
            "normal" to 1f,
            "large" to 1.25f,
            "huge" to 1.5f
        )

        fun of(snapshot: SettingsSnapshot): DisplayPreferences = DisplayPreferences(
            textScale(snapshot.choice(SettingsRegistry.TEXT_SCALE)),
            snapshot.flag(SettingsRegistry.DIGITS_ROW)
        )

        /** The scale of one [SettingsRegistry.TEXT_SCALE] option. An unknown option throws. */
        fun textScale(optionId: String): Float =
            requireNotNull(SCALES[optionId]) { "No text scale for option $optionId" }
    }
}
