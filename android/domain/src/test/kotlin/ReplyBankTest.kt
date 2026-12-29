package local.yajarvis.voice

import local.yajarvis.command.AssistantIntent
import org.junit.Assert.*
import org.junit.Test

/** The pure mapping of the fixed reply bank (YJ-162) over every payload value, against the production registry. */
class ReplyBankTest {
    private fun two(n: Int) = n.toString().padStart(2, '0')

    private val objects: List<ReplyPayload> = listOf(
        ReplyPayload.CancelProposal, ReplyPayload.TimerCancelled, ReplyPayload.TimerAlreadyExpired,
        ReplyPayload.NoTimer, ReplyPayload.TimerBusy, ReplyPayload.ProposalExpired, ReplyPayload.NotSupported,
        ReplyPayload.NotExecuted, ReplyPayload.RepeatCommand
    )

    /** Every value of every payload kind: 1 440 clocks, 600 seconds for each of the 3 duration kinds, the rest. */
    private val payloads: List<ReplyPayload> = buildList {
        for (h in 0..23) for (m in 0..59) add(ReplyPayload.CurrentTime(h, m))
        for (s in AssistantIntent.MIN_SECONDS..AssistantIntent.MAX_SECONDS) {
            add(ReplyPayload.TimerRemaining(s))
            add(ReplyPayload.TimerProposal(s))
            add(ReplyPayload.TimerStarted(s))
        }
        for (end in TimerEnd.entries) add(ReplyPayload.TimerEnded(end))
        addAll(objects)
    }

    @Test fun everyPayloadHasACompleteBoundedClipList() {
        assertEquals(1, AssistantIntent.MIN_SECONDS)
        assertEquals(600, AssistantIntent.MAX_SECONDS)
        assertEquals(3_252, payloads.size)
        // Every payload kind of the sealed interface occurs.
        assertEquals(14, payloads.map { it.javaClass }.toSet().size)
        val plans = payloads.associateWith { requireNotNull(ReplyBank.plan(it)) { "no clips for $it" } }
        for ((payload, clips) in plans) {
            assertTrue(clips.isNotEmpty())
            assertEquals(ReplyBank.ids(payload), clips.map { it.id })
            assertTrue(ReplyBank.EXPECTED_IDS.containsAll(clips.map { it.id }))
            assertTrue(ReplyBank.frames(clips) <= ReplyAudio.MAX_SAMPLES)
        }
        // TimerCancelled and TimerEnded(CANCELLED) speak the same fixed sentence; every other outcome is distinct.
        assertEquals(3_251, plans.values.map { clips -> clips.map { it.id } }.toSet().size)
        val longest = plans.maxBy { ReplyBank.frames(it.value) }
        assertEquals(137_982L, ReplyBank.frames(longest.value))
        assertEquals(ReplyPayload.TimerProposal(274), longest.key)
        assertEquals(
            listOf("timer-propose", "minute-04", "second-34", "confirm-screen"),
            longest.value.map { it.id }
        )
        assertTrue(ReplyAudio.millis(137_982) < ReplyAudio.MAX_MILLIS)
    }

    @Test fun everyClipOfTheBankIsUsedByAtLeastOnePayload() {
        val used = payloads.flatMap { ReplyBank.ids(it)!! }.toSet()
        assertEquals(ReplyBank.EXPECTED_IDS, used)
    }

    @Test fun allClocksSpeakTheHourThenTheMinuteOrExactly() {
        for (h in 0..23) for (m in 0..59) {
            val expected = listOf("hour-${two(h)}", if (m == 0) "exactly" else "minute-${two(m)}")
            assertEquals(expected, ReplyBank.ids(ReplyPayload.CurrentTime(h, m)))
        }
    }

    /**
     * An independent oracle: the fixed Russian text of [SpokenText.duration]. Each "<number> <unit>" pair gives the
     * clip id; the accusative singular ("минуту", "секунду") gives the -acc- clip.
     */
    private fun oracle(seconds: Int, accusative: Boolean): List<String> =
        SpokenText.duration(seconds, accusative).split(' ').chunked(2).map { (number, word) ->
            val n = number.toInt()
            when {
                word == "минуту" -> "minute-acc-${two(n)}"
                word.startsWith("минут") -> "minute-${two(n)}"
                word == "секунду" -> "second-acc-${two(n)}"
                word.startsWith("секунд") -> "second-${two(n)}"
                else -> error("unknown unit $word")
            }
        }

    @Test fun allDurationsOfTheThreeKindsMatchTheSpokenTextGrammar() {
        for (s in AssistantIntent.MIN_SECONDS..AssistantIntent.MAX_SECONDS) {
            assertEquals(listOf("timer-status") + oracle(s, false), ReplyBank.ids(ReplyPayload.TimerRemaining(s)))
            assertEquals(
                listOf("timer-propose") + oracle(s, true) + "confirm-screen",
                ReplyBank.ids(ReplyPayload.TimerProposal(s))
            )
            assertEquals(listOf("timer-started") + oracle(s, true), ReplyBank.ids(ReplyPayload.TimerStarted(s)))
        }
    }

    @Test fun zeroPartsAreNeverSpokenAndFeminineOneTakesTheAccusative() {
        fun started(s: Int) = ReplyBank.ids(ReplyPayload.TimerStarted(s))!!.drop(1)
        fun remaining(s: Int) = ReplyBank.ids(ReplyPayload.TimerRemaining(s))!!.drop(1)
        assertEquals(listOf("minute-acc-01"), started(60))
        assertEquals(listOf("minute-01"), remaining(60))
        assertEquals(listOf("minute-10"), started(600))
        assertEquals(listOf("minute-10"), remaining(600))
        assertEquals(listOf("timer-propose", "minute-10", "confirm-screen"), ReplyBank.ids(ReplyPayload.TimerProposal(600)))
        assertEquals(listOf("second-acc-01"), started(1))
        assertEquals(listOf("second-01"), remaining(1))
        assertEquals(listOf("second-11"), started(11))
        assertEquals(listOf("minute-acc-01", "second-11"), started(71))
        assertEquals(listOf("minute-acc-01", "second-acc-21"), started(81))
        assertEquals(listOf("minute-02", "second-acc-51"), started(171))
        assertEquals(listOf("minute-02", "second-51"), remaining(171))
        assertEquals(listOf("hour-00", "exactly"), ReplyBank.ids(ReplyPayload.CurrentTime(0, 0)))
        assertEquals(listOf("hour-21", "minute-01"), ReplyBank.ids(ReplyPayload.CurrentTime(21, 1)))
        // The accusative minute occurs only for 60..119 seconds; "одиннадцать" never takes an accusative clip.
        val accusativeMinute = payloads.filter { ReplyBank.ids(it)!!.contains("minute-acc-01") }
        assertEquals(120, accusativeMinute.size)
        assertFalse(payloads.any { p -> ReplyBank.ids(p)!!.any { it.endsWith("acc-11") } })
    }

    @Test fun fixedPhrasesMapToSingleClips() {
        val expected = mapOf(
            ReplyPayload.TimerEnded(TimerEnd.EXPIRED) to "timer-end-expired",
            ReplyPayload.TimerEnded(TimerEnd.CANCELLED) to "timer-end-cancelled",
            ReplyPayload.TimerEnded(TimerEnd.STOPPED) to "timer-end-stopped",
            ReplyPayload.CancelProposal to "cancel-proposal",
            ReplyPayload.TimerCancelled to "timer-end-cancelled",
            ReplyPayload.TimerAlreadyExpired to "timer-already-expired",
            ReplyPayload.NoTimer to "no-timer",
            ReplyPayload.TimerBusy to "timer-busy",
            ReplyPayload.ProposalExpired to "proposal-expired",
            ReplyPayload.NotSupported to "not-supported",
            ReplyPayload.NotExecuted to "not-executed",
            ReplyPayload.RepeatCommand to "repeat-command"
        )
        for ((payload, id) in expected) assertEquals(listOf(id), ReplyBank.ids(payload))
    }

    @Test fun theRegistryIsTheExactReviewedBank() {
        val clips = ReplyBankRegistry.CLIPS
        assertEquals(164, clips.size)
        assertEquals(ReplyBank.EXPECTED_IDS, clips.map { it.id }.toSet())
        assertEquals(clips.map { it.id }.sorted(), clips.map { it.id })
        assertEquals(5_943_093L, clips.sumOf { it.frames.toLong() })
        assertEquals("8ced5b7bd68b6fe2491f1d1f4a4e9f4887339485a98da8b2b8b17a60eb15ebca", ReplyBankRegistry.MANIFEST_SHA256)
        assertEquals(164, ReplyBank.CLIPS.size)
        for (clip in clips) {
            assertEquals("reply-bank/${clip.id}.pcm", clip.path)
            assertEquals(clip.frames * 2, clip.bytes)
        }
    }

    @Test fun aMissingOrOversizedClipGivesTextOnly() {
        val time = ReplyPayload.CurrentTime(12, 0)
        assertNull(ReplyBank.plan(time, ReplyBank.CLIPS - "exactly"))
        assertNotNull(ReplyBank.plan(time, ReplyBank.CLIPS - "minute-01"))
        val digest = "0".repeat(64)
        val big = ReplyBank.EXPECTED_IDS.associateWith { ReplyClip(it, digest, 100_000) }
        assertNull(ReplyBank.plan(ReplyPayload.TimerProposal(274), big))
        assertNotNull(ReplyBank.plan(ReplyPayload.NoTimer, big))
        // Exactly at the limit is allowed; one frame more is not.
        val gaps = 3 * ReplyBank.GAP_FRAMES
        val each = (ReplyAudio.MAX_SAMPLES - gaps) / 4
        val rest = ReplyAudio.MAX_SAMPLES - gaps - 3 * each
        val edge = ReplyBank.EXPECTED_IDS.associateWith { ReplyClip(it, digest, each) } +
            ("confirm-screen" to ReplyClip("confirm-screen", digest, rest))
        assertEquals(ReplyAudio.MAX_SAMPLES.toLong(), ReplyBank.frames(ReplyBank.plan(ReplyPayload.TimerProposal(274), edge)!!))
        val over = edge + ("confirm-screen" to ReplyClip("confirm-screen", digest, rest + 1))
        assertNull(ReplyBank.plan(ReplyPayload.TimerProposal(274), over))
    }

    @Test fun aClipRefusesPathsBadDigestsAndBadLengths() {
        val digest = "a".repeat(64)
        for (id in listOf("", "../hour-00", "reply-bank/hour-00", "Hour-00", "hour_00", "hour-00.pcm", "-x", "x-")) {
            assertThrows(IllegalArgumentException::class.java) { ReplyClip(id, digest, 1) }
        }
        for (bad in listOf("A".repeat(64), "a".repeat(63), "a".repeat(65), "g".repeat(64))) {
            assertThrows(IllegalArgumentException::class.java) { ReplyClip("hour-00", bad, 1) }
        }
        assertThrows(IllegalArgumentException::class.java) { ReplyClip("hour-00", digest, 0) }
        assertThrows(IllegalArgumentException::class.java) { ReplyClip("hour-00", digest, ReplyAudio.MAX_SAMPLES + 1) }
        assertThrows(IllegalArgumentException::class.java) {
            ReplyBank.index(listOf(ReplyClip("hour-00", digest, 1), ReplyClip("hour-00", digest, 2)))
        }
        assertEquals("ReplyClip(hour-00)", ReplyClip("hour-00", digest, 1).toString())
    }

    @Test fun thePublicBankApiTakesNoText() {
        val textInputs = ReplyBank::class.java.declaredMethods
            .filter { java.lang.reflect.Modifier.isPublic(it.modifiers) }
            .filter { method -> method.parameterTypes.any { it == String::class.java || it == CharSequence::class.java } }
            .map { it.name }
        assertEquals(emptyList<String>(), textInputs)
        val render = ReplyRenderer::class.java.declaredMethods.single { it.name == "render" }
        assertFalse(render.parameterTypes.any { it == String::class.java })
    }
}
