package local.yajarvis.settings

import org.junit.Assert.*
import org.junit.Test

class SettingsPolicyTest {
    private fun reject(key: String?, reason: RejectReason) = Rejection(key, reason)

    @Test
    fun emptyPatchIsRejected() {
        assertEquals(listOf(reject(null, RejectReason.EMPTY_PATCH)), SettingsPolicy.validate(emptyMap(), Writer.WEB))
        assertEquals(listOf(reject(null, RejectReason.EMPTY_PATCH)), SettingsPolicy.validate(emptyMap(), Writer.NATIVE))
    }

    @Test
    fun validValuesPassForBothWriters() {
        val patch = mapOf(
            "display.text_scale" to choice("huge"),
            "display.digits_row" to flag(false),
            "display.answer_seconds" to choice("30"),
            "commands.clarify_time" to flag(false),
            "commands.clarify_youtube" to flag(true),
            "commands.clarify_playlist" to flag(false)
        )
        assertEquals(emptyList<Rejection>(), SettingsPolicy.validate(patch, Writer.WEB))
        assertEquals(emptyList<Rejection>(), SettingsPolicy.validate(patch, Writer.NATIVE))
    }

    @Test
    fun webCanOnlyTurnDiagnosticsOff() {
        for (id in listOf("diagnostics.audio_screen", "diagnostics.tts", "diagnostics.background_probe")) {
            assertEquals(emptyList<Rejection>(), SettingsPolicy.validate(mapOf(id to flag(false)), Writer.WEB))
            assertEquals(listOf(reject(id, RejectReason.RESTRICT_ONLY)), SettingsPolicy.validate(mapOf(id to flag(true)), Writer.WEB))
            assertEquals(emptyList<Rejection>(), SettingsPolicy.validate(mapOf(id to flag(true)), Writer.NATIVE))
            assertEquals(emptyList<Rejection>(), SettingsPolicy.validate(mapOf(id to flag(false)), Writer.NATIVE))
        }
    }

    @Test
    fun unknownKeyIsRejected() {
        for (id in listOf("display.TEXT_SCALE", "revision", "", "yandex_token", "display.text_scale.x")) {
            assertEquals(listOf(reject(id, RejectReason.UNKNOWN_KEY)), SettingsPolicy.validate(mapOf(id to flag(true)), Writer.NATIVE))
        }
    }

    @Test
    fun wrongTypeIsRejected() {
        assertEquals(
            listOf(reject("display.text_scale", RejectReason.WRONG_TYPE)),
            SettingsPolicy.validate(mapOf("display.text_scale" to flag(true)), Writer.WEB)
        )
        assertEquals(
            listOf(reject("display.digits_row", RejectReason.WRONG_TYPE)),
            SettingsPolicy.validate(mapOf("display.digits_row" to choice("true")), Writer.WEB)
        )
        assertEquals(
            listOf(reject("diagnostics.tts", RejectReason.WRONG_TYPE)),
            SettingsPolicy.validate(mapOf("diagnostics.tts" to choice("false")), Writer.NATIVE)
        )
    }

    @Test
    fun valueOutsideTheListIsRejected() {
        for (bad in listOf("", "Normal", "normal ", "15", "0", "xlarge")) {
            assertEquals(
                listOf(reject("display.text_scale", RejectReason.NOT_IN_LIST)),
                SettingsPolicy.validate(mapOf("display.text_scale" to choice(bad)), Writer.NATIVE)
            )
        }
        assertEquals(
            listOf(reject("display.answer_seconds", RejectReason.NOT_IN_LIST)),
            SettingsPolicy.validate(mapOf("display.answer_seconds" to choice("15")), Writer.WEB)
        )
    }

    @Test
    fun everyRejectionIsReportedInPatchOrder() {
        val patch = linkedMapOf(
            "display.digits_row" to flag(false),
            "nope" to flag(true),
            "display.text_scale" to choice("tiny"),
            "diagnostics.tts" to flag(true),
            "commands.clarify_time" to choice("x")
        )
        assertEquals(
            listOf(
                reject("nope", RejectReason.UNKNOWN_KEY),
                reject("display.text_scale", RejectReason.NOT_IN_LIST),
                reject("diagnostics.tts", RejectReason.RESTRICT_ONLY),
                reject("commands.clarify_time", RejectReason.WRONG_TYPE)
            ),
            SettingsPolicy.validate(patch, Writer.WEB)
        )
    }

    @Test
    fun maxPatchKeysEqualsRegistrySize() {
        assertEquals(9, SettingsPolicy.MAX_PATCH_KEYS)
    }
}
