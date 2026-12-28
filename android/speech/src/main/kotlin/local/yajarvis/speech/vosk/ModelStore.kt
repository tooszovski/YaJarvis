package local.yajarvis.speech.vosk

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

/**
 * Copies the packaged model from assets into [root]/<archive sha256>/model. Every file is checked
 * against the size and SHA-256 in the packaged manifest. A "complete" marker is written into a
 * partial directory that is then renamed, so a reader never opens a partial copy. Other model
 * identities and stale partial copies under [root] are deleted. Never downloads.
 *
 * [stage] polls its cancel callback before each file and before each 64 KiB buffer, and throws
 * [CancelSignal] after it deletes the partial copy. One poll interval is one buffer read, hash,
 * write, or the fsync at the end of one file. Reuse checks the marker and file sizes, not hashes.
 */
internal class ModelStore(private val root: File, private val asset: (String) -> InputStream) {
    private class Entry(val sha: String, val size: Long, val path: String)
    private class Manifest(val id: String, val text: String, val files: List<Entry>)

    @Throws(IOException::class)
    fun stage(cancelled: () -> Boolean = { false }): File = synchronized(LOCK) {
        val poll = { if (cancelled()) throw CancelSignal() }
        poll()
        val manifest = readManifest()
        val target = File(root, manifest.id)
        val model = File(target, "model")
        if (!isComplete(target, model, manifest)) {
            val partial = File(root, manifest.id + PARTIAL)
            partial.deleteRecursively()
            target.deleteRecursively()
            try {
                for (entry in manifest.files) {
                    poll()
                    copy(entry, File(partial, "model/${entry.path}"), poll)
                }
                poll()
                write(File(partial, COMPLETE), manifest.text.toByteArray())
                poll()
                if (!partial.renameTo(target)) throw IOException("model rename failed")
            } catch (e: Throwable) {
                partial.deleteRecursively()
                throw e
            }
        }
        root.listFiles()?.filter { it.name != manifest.id }?.forEach { it.deleteRecursively() }
        model
    }

    /** A staged model whose files were all hashed again just now. [files] maps path to SHA-256. */
    class Verified(val dir: File, val archiveSha: String, val files: Map<String, String>)

    /**
     * Stages like [stage], then hashes every staged file again and requires the model directory to
     * hold exactly the manifest files: no extra file (for example a graph/HCLG.fst or a words.txt
     * that would change the decoding graph or the symbol table), no symlink, no special file.
     * On a mismatch it deletes the staged copy, so the next call copies it again, and throws
     * IOException. Polls [cancelled] like [stage], also before each 64 KiB buffer of the check.
     * The check protects against a damaged or changed cache. It does not protect against a writer
     * that changes the files after the check and before the native open.
     */
    @Throws(IOException::class)
    fun stageVerified(cancelled: () -> Boolean = { false }): Verified = synchronized(LOCK) {
        val model = stage(cancelled)
        val manifest = readManifest()
        val poll = { if (cancelled()) throw CancelSignal() }
        try {
            verifyTree(model, manifest, poll)
        } catch (e: CancelSignal) {
            throw e
        } catch (e: Exception) {
            deleteNoFollow(File(root, manifest.id))
            throw IOException("staged model does not match manifest")
        }
        Verified(model, manifest.id, manifest.files.associate { it.path to it.sha })
    }

    /** Best effort. Removes a symlink itself, never its target (File.deleteRecursively follows links). */
    private fun deleteNoFollow(dir: File) {
        try {
            Files.walkFileTree(dir.toPath(), object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.deleteIfExists(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(d: Path, e: IOException?): FileVisitResult {
                    Files.deleteIfExists(d)
                    return FileVisitResult.CONTINUE
                }
            })
        } catch (e: IOException) {
            // The copy stays unusable: the next verification fails again, so the wake path stays closed.
        }
    }

    private fun verifyTree(model: File, manifest: Manifest, poll: () -> Unit) {
        val expected = manifest.files.associateBy { it.path }
        val parents = expected.keys.flatMap { path ->
            path.split('/').dropLast(1).runningReduce { a, b -> "$a/$b" }
        }.toSet()
        val found = HashSet<String>()
        fun walk(dir: File, prefix: String) {
            val children = dir.listFiles() ?: throw IOException("model directory unreadable")
            for (child in children) {
                poll()
                val rel = prefix + child.name
                val path = child.toPath()
                when {
                    Files.isSymbolicLink(path) -> throw IOException("symlink in model")
                    Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) && rel in parents -> walk(child, "$rel/")
                    Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && rel in expected -> found.add(rel)
                    else -> throw IOException("unexpected model entry")
                }
            }
        }
        walk(model, "")
        if (found != expected.keys) throw IOException("missing model file")
        for (entry in manifest.files) {
            poll()
            val file = File(model, entry.path)
            if (file.length() != entry.size) throw IOException("model file size differs")
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            FileInputStream(file).use { input ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    poll()
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    if (total > entry.size) throw IOException("model file larger than manifest")
                    digest.update(buffer, 0, n)
                }
            }
            val sha = digest.digest().joinToString("") { "%02x".format(it) }
            if (total != entry.size || sha != entry.sha) throw IOException("model file does not match manifest")
        }
    }

    private fun isComplete(target: File, model: File, manifest: Manifest): Boolean {
        val marker = File(target, COMPLETE)
        return marker.isFile && marker.readText() == manifest.text &&
            manifest.files.all { File(model, it.path).let { f -> f.isFile && f.length() == it.size } }
    }

    private fun readManifest(): Manifest {
        // Bounded read without InputStream.readNBytes, which needs API 33 (minSdk is 30).
        val bytes = asset(MANIFEST).use { input ->
            val data = ByteArray(MAX_MANIFEST + 1)
            var total = 0
            while (total < data.size) {
                val n = input.read(data, total, data.size - total)
                if (n < 0) break
                total += n
            }
            if (total > MAX_MANIFEST) invalid()
            data.copyOf(total)
        }
        val lines = String(bytes, Charsets.UTF_8).lines().map(String::trim)
            .filter { it.isNotEmpty() && !it.startsWith("#") }
        if (lines.firstOrNull() != "vosk-model 1") invalid()
        val head = lines.getOrNull(1)?.split(" ") ?: invalid()
        if (head.size != 4 || head[0] != "archive" || !SHA.matches(head[1])) invalid()
        val seen = HashSet<String>()
        val files = lines.drop(2).map { line ->
            val p = line.split(" ")
            if (p.size != 4 || p[0] != "file" || !SHA.matches(p[1]) || !safe(p[3]) || !seen.add(p[3])) invalid()
            val size = p[2].toLongOrNull()?.takeIf { it in 0..MAX_FILE } ?: invalid()
            Entry(p[1], size, p[3])
        }
        if (files.isEmpty()) invalid()
        return Manifest(head[1], lines.joinToString("\n"), files)
    }

    private fun copy(entry: Entry, target: File, poll: () -> Unit) {
        target.parentFile?.mkdirs()
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        asset("$ASSET_DIR/${entry.path}").use { input ->
            FileOutputStream(target).use { output ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    poll()
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    if (total > entry.size) throw IOException("model file larger than manifest")
                    digest.update(buffer, 0, n)
                    output.write(buffer, 0, n)
                }
                output.fd.sync()
            }
        }
        val sha = digest.digest().joinToString("") { "%02x".format(it) }
        if (total != entry.size || sha != entry.sha) throw IOException("model file does not match manifest")
    }

    private fun write(file: File, bytes: ByteArray) =
        FileOutputStream(file).use { it.write(bytes); it.fd.sync() }

    private fun invalid(): Nothing = throw IOException("invalid model manifest")

    private fun safe(path: String) =
        SAFE_PATH.matches(path) && path.split('/').none { it == "." || it == ".." }

    companion object {
        const val ASSET_DIR = "vosk/model"
        const val MANIFEST = "vosk/manifest.txt"
        private const val COMPLETE = "complete"
        private const val PARTIAL = ".partial"
        private const val MAX_MANIFEST = 64 * 1024
        private const val MAX_FILE = 512L * 1024 * 1024
        private val SHA = Regex("[0-9a-f]{64}")
        private val SAFE_PATH = Regex("[A-Za-z0-9_.-]+(/[A-Za-z0-9_.-]+)*")
        private val LOCK = Any()
    }
}
