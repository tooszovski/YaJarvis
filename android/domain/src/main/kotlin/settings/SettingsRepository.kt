package local.yajarvis.settings

/**
 * Persistence port of the settings. The app adapter implements it with one private file.
 * - [read] returns the stored text, or null when nothing is stored. It reads at most
 *   [SettingsCodec.MAX_CHARS] + 1 characters; a longer file is returned as that bounded prefix (decode rejects it).
 *   An I/O failure is an exception (for example `IOException`), never null: null means "no file".
 * - [write] replaces the stored text atomically (temporary file, then rename) and returns true only after a checked
 *   commit makes the new text visible. Durability across power loss also requires directory sync; the
 *   store may report a committed but unsynced directory separately. On false or on an exception the old text must stay.
 * The repository catches each [Exception] of both calls and keeps neither the exception nor its message.
 *
 * Bounded work (YJ-080 N6). The repository calls [write] while it holds its update lock, and the panel calls
 * the repository while it holds its own lock. So the adapter must keep [write] short and local:
 * - one private file in app storage, at most [SettingsCodec.MAX_CHARS] characters, one atomic replace;
 * - no network, no wait for another component, no retry loop, no call back into the repository or the panel.
 * The port has only [read] and [write]. It has no reset and no delete: the repository never removes the file.
 */
interface SettingsStore {
    fun read(): String?
    fun write(text: String): Boolean
}

/**
 * Result of the load at construction.
 * - [STORED], [MISSING]: writes are allowed. Only [MISSING] gives the defaults as the trusted start state.
 * - [CORRUPT], [UNREADABLE]: the stored file can hold valid content that this process cannot use (for example
 *   a file of a newer or older registry). The status is fixed for the process. In these states:
 *   1. The repository keeps the file. It never replaces, resets or deletes it, and it calls no store write.
 *   2. Reads give the defaults as a safe display value only. They are not the stored values.
 *   3. Each change gives [UpdateResult.StoreFailed]; [isReadOnly] is true.
 *   4. The panel does not open (`PanelGate.open` refuses with a typed refusal).
 *   5. The native screen shows the values read-only with a fixed error text for this status.
 *   Recovery (replace the file) is deferred. It can only be a later native-only feature with an explicit owner
 *   confirmation and its own review. No code path of this package does it.
 */
enum class LoadStatus {
    STORED, MISSING, CORRUPT, UNREADABLE;

    val allowsWrites: Boolean get() = this == STORED || this == MISSING

    /** True for [CORRUPT] and [UNREADABLE]: the settings are read-only for this process. */
    val isReadOnly: Boolean get() = !allowsWrites
}

sealed interface UpdateResult {
    /** The patch is applied. [changed] lists the key ids with a new value; empty means a no-op (no new revision). */
    data class Applied(val snapshot: SettingsSnapshot, val changed: List<String>) : UpdateResult

    /** The expected revision is not the current revision. Nothing changed. */
    data class Stale(val current: SettingsSnapshot) : UpdateResult

    /** At least one entry of the patch is invalid. Nothing changed. */
    data class Rejected(val rejections: List<Rejection>, val current: SettingsSnapshot) : UpdateResult

    /**
     * The store did not accept the new text, or the load status forbids writes ([LoadStatus.allowsWrites] is
     * false), or the revision is at [SettingsSnapshot.MAX_REVISION]. In the last two cases no write was tried.
     * Nothing changed.
     */
    data class StoreFailed(val current: SettingsSnapshot) : UpdateResult
}

/**
 * The single owner of the current settings. Safe for concurrent callers. Each update is all or nothing:
 * 1. The whole patch is validated for the writer. One invalid entry rejects the whole patch.
 * 2. The expected revision must equal the current revision.
 * 3. A patch without a change returns [UpdateResult.Applied] with no new revision and no store write.
 * 4. When [loadStatus] forbids writes (CORRUPT or UNREADABLE), each valid change gives
 *    [UpdateResult.StoreFailed] and the store is not called.
 * 5. When the revision is at [SettingsSnapshot.MAX_REVISION], each valid change gives
 *    [UpdateResult.StoreFailed] and the store is not called.
 * 6. The new snapshot is written to the store. Only after a successful write does it become current.
 * The repository never starts an operation. Callers read [current] when they need a value.
 * Admission: one update at a time holds the lock, and it does at most one short store write (see [SettingsStore]).
 * [current] takes no lock.
 */
class SettingsRepository(private val store: SettingsStore) {
    private val lock = Any()

    @Volatile
    private var state: SettingsSnapshot

    val loadStatus: LoadStatus

    init {
        var unreadable = false
        val text = try {
            store.read()
        } catch (_: Exception) {
            // Checked I/O exceptions included. The exception and its message are dropped on purpose.
            unreadable = true
            null
        }
        val decoded = text?.let(SettingsCodec::decode)
        state = decoded ?: SettingsSnapshot.defaults()
        loadStatus = when {
            unreadable -> LoadStatus.UNREADABLE
            text == null -> LoadStatus.MISSING
            decoded == null -> LoadStatus.CORRUPT
            else -> LoadStatus.STORED
        }
    }

    fun current(): SettingsSnapshot = state

    /** Same as [LoadStatus.isReadOnly] of [loadStatus]. */
    val isReadOnly: Boolean get() = loadStatus.isReadOnly

    fun update(expectedRevision: Long, patch: Map<String, SettingValue>, writer: Writer): UpdateResult = synchronized(lock) {
        val current = state
        val rejections = SettingsPolicy.validate(patch, writer)
        if (rejections.isNotEmpty()) return UpdateResult.Rejected(rejections, current)
        if (expectedRevision != current.revision) return UpdateResult.Stale(current)
        val changed = SettingsRegistry.all.filter { key -> patch[key.id].let { it != null && it != current.value(key) } }.map { it.id }
        if (changed.isEmpty()) return UpdateResult.Applied(current, emptyList())
        if (!loadStatus.allowsWrites) return UpdateResult.StoreFailed(current)
        if (current.revision >= SettingsSnapshot.MAX_REVISION) return UpdateResult.StoreFailed(current)
        val next = current.next(patch)
        val saved = try {
            store.write(SettingsCodec.encode(next))
        } catch (_: Exception) {
            // Checked I/O exceptions included. The exception and its message are dropped on purpose.
            false
        }
        if (!saved) return UpdateResult.StoreFailed(current)
        state = next
        UpdateResult.Applied(next, changed)
    }
}

/**
 * The store text of a snapshot: a fixed line format, ASCII only.
 * ```
 * yajarvis-settings 1
 * revision=<decimal>
 * <key id>=<true|false|option id>
 * ```
 * Decode is strict: wrong header, bad revision, unknown or repeated key, bad value, CR, missing final newline or
 * more than [MAX_CHARS] characters give null (the repository then shows the defaults, reports CORRUPT and
 * refuses writes, so the stored text stays).
 * A missing key gets its default, so a later version can add keys. Defaults fill missing keys only; they never
 * replace a bad value.
 */
object SettingsCodec {
    const val HEADER = "yajarvis-settings 1"
    const val MAX_CHARS = 4096
    private const val REVISION = "revision="

    /** The digits of [SettingsSnapshot.MAX_REVISION]. A longer revision text does not decode. */
    private const val MAX_REVISION_DIGITS = 18

    fun encode(snapshot: SettingsSnapshot): String = buildString {
        append(HEADER).append('\n')
        append(REVISION).append(snapshot.revision).append('\n')
        for (key in SettingsRegistry.all) {
            append(key.id).append('=')
            when (val value = snapshot.value(key)) {
                is SettingValue.Flag -> append(value.on)
                is SettingValue.Choice -> append(value.id)
            }
            append('\n')
        }
    }

    fun decode(text: String): SettingsSnapshot? {
        if (text.length > MAX_CHARS || !text.endsWith("\n")) return null
        val lines = text.substring(0, text.length - 1).split('\n')
        if (lines.size < 2 || lines[0] != HEADER || !lines[1].startsWith(REVISION)) return null
        val revision = parseRevision(lines[1].substring(REVISION.length)) ?: return null
        val values = LinkedHashMap<String, SettingValue>()
        for (line in lines.drop(2)) {
            val eq = line.indexOf('=')
            if (eq <= 0) return null
            val id = line.substring(0, eq)
            val raw = line.substring(eq + 1)
            val key = SettingsRegistry.byId(id) ?: return null
            if (id in values) return null
            values[id] = when (key) {
                is FlagKey -> when (raw) {
                    "true" -> SettingValue.Flag(true)
                    "false" -> SettingValue.Flag(false)
                    else -> return null
                }
                is ChoiceKey -> if (key.hasOption(raw)) SettingValue.Choice(raw) else return null
            }
        }
        return SettingsSnapshot(revision, SettingsRegistry.all.associate { it.id to (values[it.id] ?: it.default) })
    }

    private fun parseRevision(text: String): Long? {
        if (text.isEmpty() || text.length > MAX_REVISION_DIGITS) return null
        if (text.any { it !in '0'..'9' }) return null
        if (text.length > 1 && text[0] == '0') return null
        return text.toLong()
    }
}
