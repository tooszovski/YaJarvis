package local.yajarvis.connected.session

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import local.yajarvis.connected.state.StageId
import local.yajarvis.credential.vault.CredentialVault
import local.yajarvis.credential.vault.KeyCleanup
import local.yajarvis.remote.CredentialSlot

/*
 * Gates and ports of the connected session (YJ-184, plan YJ-111 C5). No network, no platform type, no secret.
 */

/**
 * The runtime gates of the connected build (YJ-111 D6) as the session sees them. The connected composition (C7) passes
 * its constants `TRANSPORT`, `VAULT`, `YANDEX` and `AI`; each one is false in this build. This class has no setter and
 * no parser: no intent, preference, debug setting or remote value can open a gate. [CLOSED] is the default everywhere.
 */
class SessionGates(
    val transport: Boolean = false,
    val vault: Boolean = false,
    val yandex: Boolean = false,
    val ai: Boolean = false
) {
    /** Credential entry stays closed while TRANSPORT or VAULT is false (D6). */
    val credentialEntry: Boolean get() = transport && vault

    /** The Yandex scenario slice: TRANSPORT, VAULT and YANDEX. */
    val scenarios: Boolean get() = transport && vault && yandex

    /** The external AI slice: TRANSPORT, VAULT and AI. A provider is sendable only with a reviewed profile. */
    val externalAi: Boolean get() = transport && vault && ai

    override fun toString() = "SessionGates(transport=$transport, vault=$vault, yandex=$yandex, ai=$ai)"

    companion object {
        /** Every gate closed: nothing remote, no credential entry. */
        val CLOSED = SessionGates()
    }
}

/**
 * One dedicated serial worker. The composition gives the session two of them: the `state-writer` (YJ-111 F7) and
 * the remote worker. Rules for every implementation:
 * - [submit] queues [task] after every task queued before it and returns at once. It never runs [task] on the
 *   calling thread and never runs two tasks at the same time.
 * - False: the task was not queued (the worker is shut down). The session then fails closed.
 */
fun interface SerialRunner {
    fun submit(task: Runnable): Boolean
}

/**
 * A [SerialRunner] on one named daemon thread, for the composition. [close] stops new tasks and lets the queued ones
 * finish; it does not interrupt a task.
 */
class SingleThreadRunner(name: String) : SerialRunner, AutoCloseable {
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, name).apply { isDaemon = true }
    }

    override fun submit(task: Runnable): Boolean = try {
        executor.execute(task)
        true
    } catch (_: RejectedExecutionException) {
        false
    }

    override fun close() {
        executor.shutdown()
    }
}

/**
 * The app audio admission (YJ-111 D4): true while a voice, playback or recording operation is active. A remote
 * request during an audio operation is refused. It must return at once and must not block or call the session.
 */
fun interface AudioActivity {
    fun active(): Boolean

    companion object {
        val NONE = AudioActivity { false }
    }
}

/**
 * The change signal for the UI. It carries no data: the UI reads [ConnectedSession.projection] on the main thread.
 * The session calls it from any of its threads, outside its own lock. It must return at once (post to the main thread).
 */
fun interface SessionListener {
    fun changed()
}

/**
 * The provisioning side of the vault, used only on the writer worker. Status, stage ID and cleanup result only: no
 * method returns a value. [VaultProvisioning] adapts the real [CredentialVault].
 */
interface CredentialProvisioning {
    /** Stages a copy of [secret] for [slot]; null when refused. The caller erases [secret] after the call. */
    fun stage(slot: CredentialSlot, secret: CharArray): StageId?

    /** Erases every staged value. */
    fun discardAllStages()

    /** The key cleanup result of [slot] (YJ-194). No key store call. */
    fun keyCleanup(slot: CredentialSlot): KeyCleanup

    /** One explicit, bounded key cleanup attempt of the owner (YJ-194). Never called by the session on its own. */
    fun retryKeyCleanup(slot: CredentialSlot): KeyCleanup
}

/** The real vault as [CredentialProvisioning]. */
class VaultProvisioning(private val vault: CredentialVault) : CredentialProvisioning {
    override fun stage(slot: CredentialSlot, secret: CharArray): StageId? = vault.stage(slot, secret)

    override fun discardAllStages() = vault.discardAllStages()

    override fun keyCleanup(slot: CredentialSlot): KeyCleanup = vault.keyCleanup(slot)

    override fun retryKeyCleanup(slot: CredentialSlot): KeyCleanup = vault.retryKeyCleanup(slot)

    override fun toString() = "VaultProvisioning"
}

/** The worker that runs a task of the session. Only the session sets it; tests read it. */
internal enum class Role { WRITER, REMOTE }

/**
 * The role of the current thread while it runs a session task. The session checks it before each repository write
 * and before each coordinator send, so a mutation on the main thread or inside a network send fails at once.
 */
internal object SessionThreads {
    private val role = ThreadLocal<Role?>()

    fun current(): Role? = role.get()

    fun <T> runAs(next: Role, block: () -> T): T {
        val before = role.get()
        role.set(next)
        try {
            return block()
        } finally {
            if (before == null) role.remove() else role.set(before)
        }
    }

    fun require(expected: Role) {
        check(role.get() == expected) { "wrong worker" }
    }
}
