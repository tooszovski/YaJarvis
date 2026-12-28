package local.yajarvis.kotlin.app

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import local.yajarvis.settings.SettingsAvailability
import local.yajarvis.settings.SettingsCodec
import local.yajarvis.settings.SettingsRegistry
import local.yajarvis.settings.SettingsRepository
import local.yajarvis.settings.SettingsStore

/*
 * The settings adapter of the app (YJ-086): one private file, one repository per process.
 *
 * - The file lives only in the private files directory of the app (`allowBackup` is false). No external,
 *   shared or cache location is used.
 * - The store never deletes, resets or rewrites a file that it could not read or decode. The repository reports
 *   CORRUPT or UNREADABLE, shows the defaults and refuses each write, so the file stays as it is.
 * - Nothing here logs, and no exception text is kept.
 */

/** The registry keys that the app wires (gate A1). The native screen and the panel use exactly this value. */
internal val WIRED_SETTINGS: SettingsAvailability =
    SettingsAvailability.of(listOf(SettingsRegistry.TEXT_SCALE, SettingsRegistry.DIGITS_ROW))

/** The process-wide settings owner. Built once from the application context, on the first call. */
internal object AppSettings {
    private const val FILE_NAME = "yajarvis-settings.txt"

    @Volatile
    private var instance: SettingsRepository? = null

    fun repository(context: Context): SettingsRepository {
        instance?.let { return it }
        return synchronized(this) {
            instance ?: SettingsRepository(
                AtomicFileSettingsStore(File(context.applicationContext.filesDir, FILE_NAME))
            ).also { instance = it }
        }
    }
}

/**
 * [SettingsStore] on [AtomicFile].
 *
 * Read:
 * - No file and no AtomicFile side file: null (MISSING).
 * - Any other open or read failure: an exception (UNREADABLE).
 * - At most [SettingsCodec.MAX_CHARS] + 1 bytes are read with `read(ByteArray, Int, Int)` only. Each byte maps
 *   to one char (ISO-8859-1), so a byte above 0x7F becomes a non-ASCII char. The codec accepts only exact ASCII
 *   lines, so such a file, and a file above the limit, decodes to null (CORRUPT). No lenient UTF-8 decode runs.
 *
 * Write:
 * - The text must be ASCII and at most [SettingsCodec.MAX_CHARS] chars, else false and no file change.
 * - [AtomicFile.startWrite], then the bytes, then an explicit `FileDescriptor.sync`, then
 *   [AtomicFile.finishWrite] (which syncs again). On API 30 `finishWrite` only logs a failed sync, so the
 *   explicit sync is the durability proof. Each failure calls [AtomicFile.failWrite], which restores the old file.
 */
internal class AtomicFileSettingsStore(private val file: File) : SettingsStore {
    private val atomic = AtomicFile(file)

    override fun read(): String? {
        val stream: InputStream = try {
            atomic.openRead()
        } catch (_: FileNotFoundException) {
            // FileNotFoundException also covers "exists, but no access". Only a full absence is MISSING.
            if (anyFileExists()) throw IOException("settings file not readable")
            return null
        }
        val bytes = stream.use { readBounded(it, SettingsCodec.MAX_CHARS + 1) }
        return String(bytes, Charsets.ISO_8859_1)
    }

    override fun write(text: String): Boolean {
        if (text.length > SettingsCodec.MAX_CHARS || text.any { it.code > 0x7F }) return false
        val bytes = text.toByteArray(Charsets.US_ASCII)
        var out: FileOutputStream? = null
        return try {
            out = atomic.startWrite()
            out.write(bytes)
            out.flush()
            out.fd.sync()
            atomic.finishWrite(out)
            true
        } catch (_: Exception) {
            out?.let { atomic.failWrite(it) }
            false
        }
    }

    /** The base file, or a side file that AtomicFile of API 30 and later may leave (".bak", ".new"). */
    private fun anyFileExists(): Boolean =
        file.exists() || File(file.path + ".bak").exists() || File(file.path + ".new").exists()

    private fun readBounded(stream: InputStream, limit: Int): ByteArray {
        val out = ByteArray(limit)
        var size = 0
        while (size < limit) {
            val count = stream.read(out, size, limit - size)
            if (count < 0) break
            size += count
        }
        return out.copyOf(size)
    }
}
