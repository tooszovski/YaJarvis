package local.yajarvis.connected.session

/*
 * Typed results of the action facade (YJ-184). No secret, no request, no owner content.
 */

/** The protected native screens of the connected settings. One is in front at most. */
enum class SessionScreen { CREDENTIALS, SCENARIOS, EXTERNAL_AI }

/** The kinds of remote operation. Each one is started only by an explicit owner action. */
enum class OperationKind { CATALOG_LOAD, SCENARIO_LAUNCH, AI_SEND }

/**
 * The identity of one remote operation. Only the session creates it. The UI keeps it to cancel exactly this
 * operation; a ticket of an earlier operation is stale.
 */
class OperationTicket internal constructor(
    val id: Long,
    val kind: OperationKind,
    internal val epoch: Long,
    internal val screen: SessionScreen
) {
    override fun toString() = "OperationTicket(#$id, $kind)"
}

/** Why the session did not accept an action. Nothing was queued, staged or sent. */
enum class ActionRefusal {
    /** [ConnectedSession.start] did not run, or the repository is not open yet. */
    NOT_STARTED,

    /** The credential store could not be read at the start; every write is refused until the app restarts. */
    STORAGE_UNAVAILABLE,

    /** A runtime gate of this build is closed (YJ-111 D6). */
    GATE_CLOSED,

    /** The action belongs to another screen, or no screen is in front (paused, focus lost, left). */
    NOT_ON_SCREEN,

    /** A remote operation is active. Remote operations are refused, not queued. */
    BUSY,

    /** The bounded writer queue is full. */
    QUEUE_FULL,

    /** A cleanup was not confirmed in time; remote operations stay closed until the process ends. */
    REMOTE_CLOSED,

    /** An audio operation is active (YJ-111 D4). */
    AUDIO_ACTIVE,

    /** The notice, card, preview, entry or ticket of the action is no longer the current one. */
    STALE,

    /** The 30 s launch card expired. */
    EXPIRED,

    /** The input is not allowed (character, length, inactive scenario, empty entry). */
    INVALID_INPUT,

    /** The slot is blocked in this process (unknown floor after an uncertain storage write). */
    SLOT_BLOCKED,

    /** The coordinator refused; the projection shows its reason as text. */
    DECLINED,

    /** A worker did not accept the task. The session failed closed. */
    WORKER_UNAVAILABLE,

    /** The session is shut down. */
    SHUT_DOWN
}

/** The immediate answer to one action. The final result appears in the projection. */
sealed interface ActionAck {
    /** Accepted. [ticket] is set for a remote operation, null for a local step or a queued write. */
    class Accepted internal constructor(val ticket: OperationTicket?) : ActionAck {
        override fun toString() = "Accepted($ticket)"
    }

    class Refused internal constructor(val reason: ActionRefusal) : ActionAck {
        override fun toString() = "Refused($reason)"
    }
}
