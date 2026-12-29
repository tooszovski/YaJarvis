package local.yajarvis.credential.vault

/**
 * A deterministic in-memory [DurableFiles] that models the atomic replace of the Android adapter step by step
 * (YJ-172). Test double only: no file, no thread, no sleep.
 *
 * Two layers:
 * - [visible]: what a read sees. It survives a process death (the page cache of the kernel).
 * - [durable]: what survives a power loss.
 *
 * One [replace] runs four steps, as `AndroidDurableFiles` does:
 * 1. [Step.WRITE_TEMP]: write the temporary record. A failure: [WriteOutcome.NOT_APPLIED].
 * 2. [Step.SYNC_TEMP]: fsync the temporary record. A failure: [WriteOutcome.NOT_APPLIED].
 * 3. [Step.RENAME]: the atomic switch, the new content becomes visible. A failure: [WriteOutcome.UNCERTAIN].
 * 4. [Step.SYNC_DIR]: fsync the directory, the new content becomes durable. A failure: [WriteOutcome.UNCERTAIN].
 *
 * [onStep] runs before each step. It can throw [ProcessDeath] (the process dies before the step) or return a
 * [Fault] for the step. After a death the disk is frozen: each later call throws [ProcessDeath] again and changes
 * nothing. [afterProcessDeath] and [afterPowerLoss] give the disk that a new process sees.
 *
 * A power loss during step 3 or 4 can keep the switch or lose it. [afterProcessDeath] covers "kept" and
 * [afterPowerLoss] covers "lost", so the two images cover both branches of the one write in progress.
 */
internal class SimulatedDisk private constructor(
    private val visible: MutableMap<String, ByteArray>,
    private val durable: MutableMap<String, ByteArray>
) : DurableFiles {
    constructor() : this(LinkedHashMap(), LinkedHashMap())

    enum class Step { WRITE_TEMP, SYNC_TEMP, RENAME, SYNC_DIR }

    enum class Fault {
        /** The step fails with an I/O error and has no effect. */
        FAILS,

        /** Only for [Step.RENAME]: the switch happens, then the call reports an error. */
        FAILS_AFTER_EFFECT
    }

    /** Thrown by [onStep] to stop the process at a step. An Error, so no `catch (Exception)` swallows it. */
    class ProcessDeath : Error("synthetic process death")

    /** Every replace step that started, in order: the record name and the step. */
    val steps = mutableListOf<Pair<String, Step>>()

    /** Every read, in order: the record name. */
    val reads = mutableListOf<String>()

    /** Records whose reads fail with an I/O error. */
    val unreadable = mutableSetOf<String>()

    /** Runs before each step. Return a fault, or null for success. */
    var onStep: ((name: String, step: Step) -> Fault?)? = null

    private var dead = false

    override fun read(name: String, maxBytes: Int): ReadResult {
        if (dead) throw ProcessDeath()
        reads += name
        if (name in unreadable) return ReadResult.Unreadable
        val bytes = visible[name] ?: return ReadResult.Absent
        if (bytes.size > maxBytes) return ReadResult.TooLarge
        return ReadResult.Bytes(bytes.copyOf())
    }

    override fun replace(name: String, bytes: ByteArray): WriteOutcome {
        val copy = bytes.copyOf()
        if (step(name, Step.WRITE_TEMP) != null) return WriteOutcome.NOT_APPLIED
        if (step(name, Step.SYNC_TEMP) != null) return WriteOutcome.NOT_APPLIED
        when (step(name, Step.RENAME)) {
            null -> visible[name] = copy
            Fault.FAILS -> return WriteOutcome.UNCERTAIN
            Fault.FAILS_AFTER_EFFECT -> {
                visible[name] = copy
                return WriteOutcome.UNCERTAIN
            }
        }
        if (step(name, Step.SYNC_DIR) != null) return WriteOutcome.UNCERTAIN
        durable[name] = copy
        return WriteOutcome.DURABLE
    }

    private fun step(name: String, step: Step): Fault? {
        if (dead) throw ProcessDeath()
        steps += name to step
        return try {
            onStep?.invoke(name, step)
        } catch (death: ProcessDeath) {
            dead = true
            throw death
        }
    }

    /** The disk of a new process after a process death: everything that was visible. */
    fun afterProcessDeath(): SimulatedDisk = SimulatedDisk(copyOf(visible), copyOf(visible))

    /**
     * The disk of a new process after a process death, when the kernel did not yet write the cache back: a read sees
     * everything that was visible, and a later power loss keeps only what was durable (YJ-185).
     */
    fun afterProcessDeathWithCache(): SimulatedDisk = SimulatedDisk(copyOf(visible), copyOf(durable))

    /** The disk of a new process after a power loss: only what was durable. */
    fun afterPowerLoss(): SimulatedDisk = SimulatedDisk(copyOf(durable), copyOf(durable))

    /** The visible content of [name], for checks of the stored bytes. */
    fun peek(name: String): ByteArray? = visible[name]?.copyOf()

    /** Every visible record, for privacy checks. */
    fun allRecords(): Map<String, ByteArray> = copyOf(visible)

    /** Changes a record in both layers, as damage on the medium would. */
    fun damage(name: String, change: (ByteArray) -> ByteArray?) {
        val now = visible[name]
        val changed = if (now == null) null else change(now.copyOf())
        if (changed == null) {
            visible.remove(name)
            durable.remove(name)
        } else {
            visible[name] = changed
            durable[name] = changed.copyOf()
        }
    }

    /** Puts a record in both layers. */
    fun put(name: String, bytes: ByteArray) {
        visible[name] = bytes.copyOf()
        durable[name] = bytes.copyOf()
    }

    private companion object {
        fun copyOf(map: Map<String, ByteArray>): MutableMap<String, ByteArray> =
            LinkedHashMap<String, ByteArray>().also { out -> for ((k, v) in map) out[k] = v.copyOf() }
    }
}
