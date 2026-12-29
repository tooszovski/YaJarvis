package local.yajarvis.settings

/** Refusal of a known invalid settings path or oversized read. */
class SettingsReadException(message: String) : Exception(message)

/** The type of one exact path, from a status call that does not follow a symbolic link. */
enum class StorePathKind { ABSENT, REGULAR, OTHER }

/**
 * The file operations of one fixed private directory (YJ-095). The app adapter binds it to the private files
 * directory of the app; a test uses an in-memory fake. Each name is a plain file name in that directory.
 *
 * Each operation reports a failure with an exception. No operation returns a silent false.
 */
interface SettingsFileOps {
    /**
     * The kind of [name]. [StorePathKind.ABSENT] only for an exact "no such file" result (ENOENT). Each other
     * failure (no access, I/O error, a path part that is not a directory) is an exception, never ABSENT.
     */
    fun kind(name: String): StorePathKind

    /** Opens the regular file [name] without a symbolic link follow and reads at most [limit] bytes. */
    fun readAtMost(name: String, limit: Int): ByteArray

    /**
     * Creates [name] exclusively (never an existing path, never through a symbolic link), owner read and write only.
     * An exception means that this call created no file.
     */
    fun createExclusive(name: String): StagedFile

    /** One atomic rename of [from] to [to] in the same directory. An exception means that no rename occurred. */
    fun rename(from: String, to: String)

    /** Removes exactly the file [name]. Never a directory, never a pattern. */
    fun unlink(name: String)

    /** Syncs the directory entry changes of the directory to storage. */
    fun syncDirectory()
}

/** One open staging file that [SettingsFileOps.createExclusive] created. */
interface StagedFile {
    /** Writes all of [bytes], or throws. */
    fun writeFully(bytes: ByteArray)

    /** Syncs the content of the file to storage, or throws. */
    fun sync()

    /** Releases the descriptor. Throws if the close reports an error; the descriptor is released also then. */
    fun close()
}

/** The result of one [StagedSettingsStore.commit]. Only [committed] results changed the stored file. */
enum class StoreWrite(val committed: Boolean) {
    /** The text is not ASCII or is longer than [SettingsCodec.MAX_CHARS]. No file operation ran. */
    REFUSED_INPUT(false),

    /**
     * A side file exists (staging, or a legacy `.new` or `.bak`), the target is not a regular file, or a status
     * call failed. Nothing was created, renamed or removed.
     */
    REFUSED_PATH(false),

    /** A step before the rename failed. The old target is unchanged, and the own staging file is removed. */
    FAILED_BEFORE_COMMIT(false),

    /**
     * A step before the rename failed, and the removal of the own staging file also failed. The old target is
     * unchanged. The staging file stays, so each later read is UNREADABLE and each later write is [REFUSED_PATH].
     */
    FAILED_STAGING_LEFT(false),

    /** The rename replaced the target, and the directory sync succeeded: the new text survives a power loss. */
    COMMITTED(true),

    /**
     * The rename replaced the target, so the new text is the visible stored text now. The directory sync failed,
     * so the replace is not proven to survive a power loss: after a crash the old text can come back.
     */
    COMMITTED_UNSYNCED_DIRECTORY(true)
}

/**
 * [SettingsStore] on one file in one private directory, with a checked staged write (YJ-095).
 *
 * Read:
 * 1. If a side file (`<name>.staging`, legacy AtomicFile `<name>.new` or `<name>.bak`) is present, or its status
 *    is not known, read throws (UNREADABLE). The side file and the target stay as they are.
 * 2. Exact absence of the target: null (MISSING). Any other status failure, or a target that is not a regular
 *    file: an exception (UNREADABLE).
 * 3. At most [SettingsCodec.MAX_CHARS] + 1 bytes, one char per byte (ISO-8859-1). A byte above 0x7F becomes a
 *    char that the strict ASCII codec rejects (CORRUPT). No lenient UTF-8 decode runs.
 *
 * Write ([commit]):
 * 1. Bounded ASCII input only.
 * 2. No side file, and the target is absent or a regular file. Else [StoreWrite.REFUSED_PATH]; nothing is removed.
 * 3. Exclusive create of the staging file, write of all bytes, sync of the staging file, close (checked).
 * 4. One atomic same-directory rename of the staging file over the target. This is the commit point.
 * 5. Sync of the directory: the crash durability of the commit.
 * A failure in steps 3 or 4 leaves the old target unchanged and removes only the staging file that this call
 * created. Nothing else is ever removed, reset or rewritten. No exception text is kept.
 *
 * [write] returns true for both committed results: after the rename the target holds the new text, so false
 * would misreport the stored state. A failed directory sync is reported only by [commit].
 */
class StagedSettingsStore(private val ops: SettingsFileOps, private val fileName: String) : SettingsStore {
    init {
        // The side names must be plain too: the adapter accepts only plain names.
        require(isPlainName(fileName) && isPlainName("$fileName$STAGING_SUFFIX")) { "not a plain file name" }
    }

    val stagingName: String = "$fileName$STAGING_SUFFIX"

    /** The staging file first, then the legacy AtomicFile side files. Each one is kept as it is. */
    private val sideNames: List<String> = listOf(stagingName, "$fileName.new", "$fileName.bak")

    @Synchronized
    override fun read(): String? {
        for (side in sideNames) {
            if (ops.kind(side) != StorePathKind.ABSENT) throw SettingsReadException("settings side file")
        }
        return when (ops.kind(fileName)) {
            StorePathKind.ABSENT -> null
            StorePathKind.OTHER -> throw SettingsReadException("settings path is not a regular file")
            StorePathKind.REGULAR -> {
                val bytes = ops.readAtMost(fileName, READ_LIMIT)
                if (bytes.size > READ_LIMIT) throw SettingsReadException("settings read over the limit")
                String(bytes, Charsets.ISO_8859_1)
            }
        }
    }

    override fun write(text: String): Boolean = commit(text).committed

    @Synchronized
    fun commit(text: String): StoreWrite {
        if (text.length > SettingsCodec.MAX_CHARS || text.any { it.code > 0x7F }) return StoreWrite.REFUSED_INPUT
        val bytes = text.toByteArray(Charsets.US_ASCII)
        val clear = try {
            sideNames.all { ops.kind(it) == StorePathKind.ABSENT } && ops.kind(fileName) != StorePathKind.OTHER
        } catch (_: Exception) {
            false
        }
        if (!clear) return StoreWrite.REFUSED_PATH
        val staged = try {
            ops.createExclusive(stagingName)
        } catch (_: Exception) {
            // No file was created by this call: nothing to remove.
            return StoreWrite.FAILED_BEFORE_COMMIT
        }
        var open = true
        try {
            staged.writeFully(bytes)
            staged.sync()
            open = false
            staged.close()
            ops.rename(stagingName, fileName)
        } catch (_: Exception) {
            if (open) {
                try {
                    staged.close()
                } catch (_: Exception) {
                }
            }
            return removeOwnStaging()
        }
        return try {
            ops.syncDirectory()
            StoreWrite.COMMITTED
        } catch (_: Exception) {
            StoreWrite.COMMITTED_UNSYNCED_DIRECTORY
        }
    }

    /** Removes only the staging file that this call created. The target is not touched. */
    private fun removeOwnStaging(): StoreWrite = try {
        ops.unlink(stagingName)
        StoreWrite.FAILED_BEFORE_COMMIT
    } catch (_: Exception) {
        StoreWrite.FAILED_STAGING_LEFT
    }

    companion object {
        const val STAGING_SUFFIX = ".staging"
        private const val READ_LIMIT = SettingsCodec.MAX_CHARS + 1
        private const val MAX_NAME = 96

        /** ASCII letters, digits, '.', '-' and '_'; not empty, not starting with '.', no separator. */
        fun isPlainName(name: String): Boolean =
            name.isNotEmpty() && name.length <= MAX_NAME && name[0] != '.' &&
                name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '.' || it == '-' || it == '_' }
    }
}
