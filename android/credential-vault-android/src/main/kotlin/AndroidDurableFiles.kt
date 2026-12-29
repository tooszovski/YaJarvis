package local.yajarvis.credential.vault.platform

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import local.yajarvis.credential.vault.DurableFiles
import local.yajarvis.credential.vault.ReadResult
import local.yajarvis.credential.vault.WriteOutcome

/**
 * [DurableFiles] on one app-private directory under `Context.getNoBackupFilesDir()` (YJ-172).
 *
 * One [replace]:
 * 1. Write `<name>.tmp` completely (create or truncate), then `fsync` it.
 * 2. `rename(2)` it over `<name>`: atomic within one file system.
 * 3. `fsync` the directory, so that the rename itself survives a power loss.
 *
 * A failure in step 1 leaves `<name>` as it was: [WriteOutcome.NOT_APPLIED]. A failure in step 2 or 3 is
 * [WriteOutcome.UNCERTAIN]. Only after step 3 the result is [WriteOutcome.DURABLE]. The content is ciphertext or a
 * header; no plaintext reaches a file. A `.tmp` record left by a death holds the same kind of bytes and is
 * overwritten by the next replace of that name.
 *
 * [read] uses `stat(2)` first: ENOENT is [ReadResult.Absent]; each other error, a record that is not a regular
 * record, or a read error is [ReadResult.Unreadable]; a size above the limit is [ReadResult.TooLarge] before any
 * byte is read.
 *
 * What the platform promises for `fsync` and `rename` on the device storage is not proven here (YJ-111 T3, G3).
 */
class AndroidDurableFiles internal constructor(private val directory: File) : DurableFiles {

    override fun read(name: String, maxBytes: Int): ReadResult {
        val file = File(directory, checked(name))
        val size = try {
            val stat = Os.stat(file.path)
            if (!OsConstants.S_ISREG(stat.st_mode)) return ReadResult.Unreadable
            stat.st_size
        } catch (e: ErrnoException) {
            return if (e.errno == OsConstants.ENOENT) ReadResult.Absent else ReadResult.Unreadable
        }
        if (size > maxBytes) return ReadResult.TooLarge
        return try {
            FileInputStream(file).use { input ->
                // One byte more than the limit: a record that grew after stat is refused, not cut.
                val buffer = ByteArray(maxBytes + 1)
                var total = 0
                while (total < buffer.size) {
                    val n = input.read(buffer, total, buffer.size - total)
                    if (n < 0) break
                    total += n
                }
                if (total > maxBytes) ReadResult.TooLarge else ReadResult.Bytes(buffer.copyOf(total))
            }
        } catch (_: IOException) {
            ReadResult.Unreadable
        } catch (_: SecurityException) {
            ReadResult.Unreadable
        }
    }

    override fun replace(name: String, bytes: ByteArray): WriteOutcome {
        val target = File(directory, checked(name))
        val temp = File(directory, checked(name) + TEMP_SUFFIX)
        try {
            FileOutputStream(temp, false).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
        } catch (_: IOException) {
            return WriteOutcome.NOT_APPLIED
        } catch (_: SecurityException) {
            return WriteOutcome.NOT_APPLIED
        }
        try {
            Os.rename(temp.path, target.path)
        } catch (_: ErrnoException) {
            return WriteOutcome.UNCERTAIN
        }
        return if (syncDirectory(directory)) WriteOutcome.DURABLE else WriteOutcome.UNCERTAIN
    }

    internal companion object {
        const val TEMP_SUFFIX = ".tmp"

        /** The record names of the vault engine: `slot<N>.fence`, `slot<N>.value` and `vault.ready`. */
        private val NAME = Regex("""(slot[1-9]\.(fence|value))|(vault\.ready)""")

        fun checked(name: String): String {
            require(NAME.matches(name)) { "not a vault record name" }
            return name
        }

        /**
         * Creates [directory] in its parent when it is missing, then syncs the parent, also for a directory that
         * already existed (YJ-194). Returns the adapter only after a successful sync; else it throws
         * [VaultDirectoryUnavailable] and makes no adapter (fail closed, see [DirectoryPreparation]).
         */
        fun prepare(directory: File): AndroidDurableFiles {
            DirectoryPreparation.prepare(directory, PlatformDirectorySteps)
            return AndroidDurableFiles(directory)
        }

        /** The platform steps of [DirectoryPreparation]. */
        private object PlatformDirectorySteps : DirectorySteps {
            override fun isDirectory(directory: File): Boolean = try {
                directory.isDirectory
            } catch (_: SecurityException) {
                false
            }

            override fun create(directory: File): Boolean = try {
                directory.mkdir()
            } catch (_: SecurityException) {
                false
            }

            override fun sync(directory: File): Boolean = syncDirectory(directory)
        }

        /** `fsync(2)` on a directory, so that a rename or a new entry in it is durable. */
        fun syncDirectory(directory: File): Boolean {
            val fd: FileDescriptor = try {
                Os.open(directory.path, OsConstants.O_RDONLY, 0)
            } catch (_: ErrnoException) {
                return false
            }
            return try {
                Os.fsync(fd)
                true
            } catch (_: ErrnoException) {
                false
            } finally {
                try {
                    Os.close(fd)
                } catch (_: ErrnoException) {
                    // The sync result is already known.
                }
            }
        }
    }
}
