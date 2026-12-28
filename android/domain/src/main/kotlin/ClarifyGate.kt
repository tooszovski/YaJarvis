package local.yajarvis.session

import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/**
 * Runs at most one clarification at a time. While a request is outstanding, [ask] rejects new text,
 * so [worker] holds at most one task and no request waits in a queue.
 *
 * [forget] makes the outstanding request stale. Its result is dropped when the call returns,
 * but the gate stays [busy] until then, because a running call cannot be cancelled.
 *
 * Call every member on the thread of [main]. The worker task holds only the gate and the text,
 * not the caller. Listeners run on the thread of [main].
 */
class ClarifyGate(
    private val clarifier: Clarifier,
    private val worker: Executor,
    private val main: Executor
) {
    /** True from an accepted [ask] until the call returns, also after [forget]. */
    var busy = false
        private set

    /** The result of the newest request. [ask] and [forget] clear it. */
    var answer: CommandResult? = null
        private set

    /** True while the newest request runs and nothing made it stale. */
    var asking = false
        private set

    private var ticket = 0L
    private val listeners = LinkedHashSet<() -> Unit>()

    /** Starts a clarification of [text]. Returns false and changes nothing while a request is outstanding. */
    fun ask(text: String): Boolean {
        if (busy) return false
        val id = ++ticket
        busy = true
        asking = true
        answer = null
        try {
            worker.execute { call(id, text) }
        } catch (e: RejectedExecutionException) {
            busy = false
            asking = false
            answer = CommandResult.Error
            changed()
            return false
        }
        changed()
        return true
    }

    /** Drops the answer and makes the outstanding request stale. The gate stays busy until the call returns. */
    fun forget() {
        ticket++
        asking = false
        answer = null
        changed()
    }

    /** Calls [listener] after each change of [busy], [asking] or [answer]. */
    fun watch(listener: () -> Unit): AutoCloseable {
        listeners += listener
        return AutoCloseable { listeners -= listener }
    }

    private fun call(id: Long, text: String) {
        val result = try {
            clarifier.clarify(text)
        } catch (e: Exception) {
            CommandResult.Error
        }
        main.execute {
            busy = false
            if (id == ticket) {
                asking = false
                answer = result
            }
            changed()
        }
    }

    private fun changed() {
        for (listener in listeners.toList()) listener()
    }
}
