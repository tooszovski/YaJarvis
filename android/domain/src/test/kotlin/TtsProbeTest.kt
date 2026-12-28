package local.yajarvis.session

import org.junit.Assert.*
import org.junit.Test

class TtsProbeTest {
    private val offline = TtsVoice("ru-RU-local", "ru", "RU", networkRequired = false, features = setOf("embeddedTts"))

    @Test fun installedRussianVoiceWithoutNetworkIsEligible() {
        assertTrue(TtsVoices.eligible(offline))
        assertTrue(TtsVoices.eligible(offline.copy(features = emptySet())))
        assertEquals(offline, TtsVoices.choose(listOf(offline)))
    }

    @Test fun eachUnknownOrConflictingPropertyRejectsTheVoice() {
        val rejected = mapOf(
            "network required" to offline.copy(networkRequired = true),
            "network unknown" to offline.copy(networkRequired = null),
            "features unknown" to offline.copy(features = null),
            "not installed" to offline.copy(features = setOf(TtsVoices.NOT_INSTALLED)),
            "network synthesis" to offline.copy(features = setOf("embeddedTts", TtsVoices.NETWORK_SYNTHESIS)),
            "network retries" to offline.copy(features = setOf(TtsVoices.NETWORK_RETRIES)),
            "network timeout" to offline.copy(features = setOf(TtsVoices.NETWORK_TIMEOUT)),
            "other language" to offline.copy(language = "en", country = "US"),
            "language unknown" to offline.copy(language = null),
            "language case" to offline.copy(language = "RU"),
            "blank name" to offline.copy(name = " ")
        )
        for ((case, voice) in rejected) {
            assertFalse(case, TtsVoices.eligible(voice))
            assertNull(case, TtsVoices.choose(listOf(voice)))
        }
    }

    @Test fun emptyOrMissingListHasNoChoice() {
        assertNull(TtsVoices.choose(null))
        assertNull(TtsVoices.choose(emptyList()))
    }

    @Test fun choiceIsStableAndPrefersRussia() {
        val ua = offline.copy(name = "a-ru-UA", country = "UA")
        val ruB = offline.copy(name = "b-ru-RU")
        val ruC = offline.copy(name = "c-ru-RU")
        val network = offline.copy(name = "0-network", networkRequired = true)
        for (order in listOf(listOf(ua, ruC, ruB, network), listOf(network, ruB, ua, ruC), listOf(ruC, network, ua, ruB))) {
            assertEquals(ruB, TtsVoices.choose(order))
        }
        assertEquals(ua, TtsVoices.choose(listOf(network, ua)))
    }

    /** T4: a name that occurs twice is never usable, eligible or not, in either order. */
    @Test fun duplicateNamesAreRejectedBeforeSelection() {
        val ineligible = offline.copy(networkRequired = true)
        val otherEligible = offline.copy(features = emptySet())
        val duplicates = mapOf(
            "eligible then ineligible" to listOf(offline, ineligible),
            "ineligible then eligible" to listOf(ineligible, offline),
            "eligible then other eligible" to listOf(offline, otherEligible),
            "other eligible then eligible" to listOf(otherEligible, offline),
            "equal entries" to listOf(offline, offline)
        )
        val unique = offline.copy(name = "z-ru-RU-unique")
        for ((case, voices) in duplicates) {
            assertTrue(case, voices.any(TtsVoices::eligible))
            assertEquals(case, emptyList<TtsVoice>(), TtsVoices.usable(voices))
            assertNull(case, TtsVoices.choose(voices))
            // Another eligible voice with a unique name stays usable; the duplicate name never comes back.
            for (order in listOf(voices + unique, listOf(unique) + voices)) {
                assertEquals(case, listOf(unique), TtsVoices.usable(order))
                assertEquals(case, unique, TtsVoices.choose(order))
            }
        }
    }

    @Test fun labelKeepsOnlyBoundedIdentifiers() {
        assertEquals("com.example.tts", TtsVoices.label("com.example.tts"))
        assertEquals("ru-ru-x_1", TtsVoices.label("ru-ru-x_1 ✓\n"))
        assertNull(TtsVoices.label(null))
        assertNull(TtsVoices.label("голос"))
        assertEquals(64, TtsVoices.label("a".repeat(200))!!.length)
    }

    @Test fun reportSummaryHoldsOnlyBoundedFields() {
        val report = TtsReport("com.example.tts", 3, 2, 1, "ru-RU-local", confirmed = true)
        assertEquals(
            "default com.example.tts · voices 3 · ru 2 · eligible 1 · voice ru-RU-local · setVoice ok",
            report.summary()
        )
        assertEquals("default - · voices - · ru 0 · eligible 0", TtsReport().summary())
    }

    @Test fun signalsKeepFirstStatusAndIgnoreForeignCallbacks() {
        val signals = TtsSignals("yj-tts-1")
        assertNull(signals.initialized)
        signals.initialized(true)
        signals.initialized(false)
        assertEquals(true, signals.initialized)
        signals.utterance("yj-tts-0", UtteranceEvent.DONE)
        signals.utterance(null, UtteranceEvent.ERROR)
        signals.utterance("yj-tts-1", UtteranceEvent.START)
        assertNull(signals.ended)
        signals.utterance("yj-tts-1", UtteranceEvent.DONE)
        signals.utterance("yj-tts-1", UtteranceEvent.ERROR)
        assertEquals(UtteranceEvent.DONE, signals.ended)
    }
}
