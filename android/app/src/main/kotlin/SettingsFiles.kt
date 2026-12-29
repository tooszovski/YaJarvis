package local.yajarvis.kotlin.app

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import local.yajarvis.settings.SettingsAvailability
import local.yajarvis.settings.SettingsFileOps
import local.yajarvis.settings.DisplayPreferences
import local.yajarvis.settings.SettingsRepository
import local.yajarvis.settings.StagedFile
import local.yajarvis.settings.StagedSettingsStore
import local.yajarvis.settings.StorePathKind

/*
 * The settings adapter of the app (YJ-086, YJ-095): one private file, one repository per process.
 *
 * - The file lives only in the private files directory of the app (`allowBackup` is false). No external,
 *   shared or cache location is used.
 * - The staged write, the side file checks and the read rules are the pure StagedSettingsStore of :domain, with
 *   JVM tests there. This file only binds its file port to the private directory with android.system.Os calls.
 * - The store never deletes, resets or rewrites a file that it could not read or decode, and it keeps each legacy
 *   AtomicFile side file (".new", ".bak"). The repository then reports UNREADABLE or CORRUPT and refuses writes.
 * - Nothing here logs, and no exception text is kept.
 */

/** The registry keys that the app wires (gate A1). The native screen and the panel use exactly this value. */
internal val WIRED_SETTINGS: SettingsAvailability =
    SettingsAvailability.of(DisplayPreferences.KEYS)

/** The process-wide settings owner. Built once from the application context, on the first call. */
internal object AppSettings {
    private const val FILE_NAME = "yajarvis-settings.txt"

    @Volatile
    private var instance: SettingsRepository? = null

    fun repository(context: Context): SettingsRepository {
        instance?.let { return it }
        return synchronized(this) {
            instance ?: SettingsRepository(
                StagedSettingsStore(PrivateDirFileOps(context.applicationContext.filesDir), FILE_NAME)
            ).also { instance = it }
        }
    }
}

/**
 * [SettingsFileOps] on one app-private directory, with direct system calls:
 * - status: `lstat`; only errno ENOENT is ABSENT, each other errno is an IOException;
 * - read: `open(O_RDONLY | O_NOFOLLOW | O_CLOEXEC)`, `fstat` must give a regular file, bounded `read` loop;
 * - staging: `open(O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600)`, `write` loop, `fsync`, checked `close`;
 * - commit: `rename(2)` in the same directory (atomic replace, no copy fallback, no move to another directory);
 * - removal: `unlink(2)` of one exact name (never a directory);
 * - durability: `fsync` of the directory descriptor.
 * Each name must be a plain file name ([StagedSettingsStore.isPlainName]), so no path leaves [dir].
 */
internal class PrivateDirFileOps(private val dir: File) : SettingsFileOps {
    private fun path(name: String): String {
        if (!StagedSettingsStore.isPlainName(name)) throw IOException("not a plain file name")
        return File(dir, name).path
    }

    override fun kind(name: String): StorePathKind {
        val target = path(name)
        val stat = try {
            Os.lstat(target)
        } catch (e: ErrnoException) {
            if (e.errno == OsConstants.ENOENT) return StorePathKind.ABSENT
            throw IOException("status failed")
        }
        return if (OsConstants.S_ISREG(stat.st_mode)) StorePathKind.REGULAR else StorePathKind.OTHER
    }

    override fun readAtMost(name: String, limit: Int): ByteArray {
        if (limit < 0) throw IOException("negative limit")
        val fd = io { Os.open(path(name), OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 0) }
        try {
            if (!OsConstants.S_ISREG(io { Os.fstat(fd) }.st_mode)) throw IOException("not a regular file")
            val out = ByteArray(limit)
            var size = 0
            while (size < limit) {
                val count = io { Os.read(fd, out, size, limit - size) }
                if (count <= 0) break
                size += count
            }
            return out.copyOf(size)
        } finally {
            closeQuietly(fd)
        }
    }

    override fun createExclusive(name: String): StagedFile {
        val flags = OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL or
            OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC
        return OsStagedFile(io { Os.open(path(name), flags, OsConstants.S_IRUSR or OsConstants.S_IWUSR) })
    }

    override fun rename(from: String, to: String) {
        val source = path(from)
        val target = path(to)
        io { Os.rename(source, target) }
    }

    override fun unlink(name: String) {
        val target = path(name)
        // java.nio.Files.delete is public on API 26+ and reports failure.
        // The caller owns this exact staging file; never remove a directory or unknown path.
        if (kind(name) != StorePathKind.REGULAR) throw IOException("staging file is not regular")
        java.nio.file.Files.delete(File(target).toPath())
    }

    override fun syncDirectory() {
        val fd = io { Os.open(dir.path, OsConstants.O_RDONLY or OsConstants.O_CLOEXEC, 0) }
        try {
            if (!OsConstants.S_ISDIR(io { Os.fstat(fd) }.st_mode)) throw IOException("not a directory")
            io { Os.fsync(fd) }
        } finally {
            closeQuietly(fd)
        }
    }

    private class OsStagedFile(private val fd: FileDescriptor) : StagedFile {
        private var closed = false

        override fun writeFully(bytes: ByteArray) {
            var offset = 0
            while (offset < bytes.size) {
                val count = io { Os.write(fd, bytes, offset, bytes.size - offset) }
                if (count <= 0) throw IOException("short write")
                offset += count
            }
        }

        override fun sync() = io { Os.fsync(fd) }

        /** One close only: after a failed close(2) the descriptor is released too, so it is never closed again. */
        override fun close() {
            if (closed) return
            closed = true
            io { Os.close(fd) }
        }
    }

    private companion object {
        /** Maps an errno failure to an IOException with a fixed text. The errno text and the path are dropped. */
        inline fun <T> io(block: () -> T): T = try {
            block()
        } catch (_: ErrnoException) {
            throw IOException("file operation failed")
        }

        /** For read-only descriptors only: the read result is already complete when this runs. */
        fun closeQuietly(fd: FileDescriptor) {
            try {
                Os.close(fd)
            } catch (_: ErrnoException) {
            }
        }
    }
}
