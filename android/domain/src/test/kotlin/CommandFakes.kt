package local.yajarvis.command

import java.time.ZoneId
import java.time.ZonedDateTime
import local.yajarvis.session.Answer
import local.yajarvis.session.Clarifier
import local.yajarvis.session.CommandResult
import local.yajarvis.session.Completion
import local.yajarvis.session.ForegroundAudio
import local.yajarvis.session.LocalInput
import local.yajarvis.session.Phase
import local.yajarvis.session.Request
import local.yajarvis.session.Result
import local.yajarvis.session.State

/** Manual clocks. Only the test moves them. */
internal class ManualClocks {
    var mono = 50_000L
    var wall: ZonedDateTime = ZonedDateTime.of(2026, 12, 29, 14, 5, 7, 0, ZoneId.of("Europe/Moscow"))
    val monotonic = MonotonicClock { mono }
    val wallClock = WallClock { wall }

    fun coordinator(active: Boolean = true) = CommandCoordinator(wallClock, monotonic).also { if (active) it.enter() }
}

/**
 * The answer that the trusted raw path of `AudioRunner` forms from [raw]: the accepted text, and the local
 * eligibility flag from the raw text before normalization. A test that needs another origin builds [Answer] itself.
 */
internal fun trusted(raw: String, result: CommandResult = CommandResult.Unsupported) =
    Answer(requireNotNull(Clarifier.accept(raw)), result, localEligible = LocalInput.eligible(raw))

/** A settled answer as `Session` renders it after a confirmed release of the trusted raw path. */
internal fun answered(id: Long, text: String, result: CommandResult = CommandResult.Unsupported) =
    State(result = Result.ANSWER, id = id, answer = trusted(text, result))

/** Records each request. The test delivers the single report of a run. */
internal class ScriptedAudio : ForegroundAudio {
    override val unreleased = false
    override val busy = false
    val requests = ArrayList<Request>()
    private val reports = ArrayList<(Completion) -> Unit>()
    var cancels = 0

    override fun start(request: Request, progress: (Phase) -> Unit, report: (Completion) -> Unit) {
        requests += request
        reports += report
    }

    override fun cancel() {
        cancels++
    }

    override fun watch(listener: () -> Unit) = AutoCloseable {}

    override fun settled(listener: () -> Unit) = AutoCloseable {}

    fun finish(completion: Completion) = reports.last()(completion)
}
