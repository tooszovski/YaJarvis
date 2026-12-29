package local.yajarvis.settings

/**
 * The look of the app screens from the settings (YJ-096, YJ-140): the pure consumer of the wired display keys.
 *
 * - It reads only [KEYS]. Each other registry key has no effect on the result.
 * - "normal" is exactly 1: every screen then keeps the system font scale unchanged (the 0.4 look).
 * - Each option of [SettingsRegistry.TEXT_SCALE] has an explicit scale. An option without a scale is a
 *   programming error: [textScale] throws, and `DisplayPreferencesTest` fails for a new option without a scale.
 *   A snapshot holds only registry options, so the throw cannot come from a stored or web value.
 * - [fontScale] is the one place where the text scale meets the system font scale. The app theme applies it once
 *   for all text roles (YJ-140); no screen scales a text style by itself.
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

        /**
         * The font scale of the app screens: the system (accessibility) font scale multiplied once by [textScale].
         * Conservative fallback: a [textScale] that is not exactly one of the option scales (also NaN or infinite)
         * gives factor 1, so a bad value never changes the system size. A [systemFontScale] that is not finite
         * and positive is returned unchanged: this function never invents a system scale.
         */
        fun fontScale(systemFontScale: Float, textScale: Float): Float {
            if (!systemFontScale.isFinite() || systemFontScale <= 0f) return systemFontScale
            val factor = if (textScale in SCALES.values) textScale else 1f
            return systemFontScale * factor
        }
    }
}
