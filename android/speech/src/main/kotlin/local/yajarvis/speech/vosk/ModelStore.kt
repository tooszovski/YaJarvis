package local.yajarvis.speech.vosk

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

/**
 * Copies the packaged model from assets into [root]/<archive sha256>/model. Every file is checked
 * against the size and SHA-256 in the packaged manifest. A "complete" marker that holds the manifest
 * text is written into [root]/<id>.partial, which is then renamed to [root]/<id>, so a reader never
 * opens a partial copy. Never downloads.
 *
 * Known layout and cleanup. The store removes only paths that it can name from a manifest: the
 * directories <id> and <id>.partial, the "complete" marker, the "model" directory, the manifest files
 * and their parent directories. Every check uses lstat (links are not followed), every read opens with
 * O_NOFOLLOW, and every write creates a new file with O_EXCL|O_NOFOLLOW. A removal enumerates the exact
 * paths, deepest first, with unlink/rmdir, so it never removes a directory that is not empty.
 * - If a directory that must be removed holds a symlink, a special file, a wrong type or a name that is
 *   not in the manifest, the store removes nothing from it and throws [IOException] with
 *   [UNKNOWN_LAYOUT]. It does not repair that layout; clearing the app data does.
 * - Content damage in the known layout (wrong size or hash, wrong, missing or oversized marker, missing
 *   file, a stale <id>.partial of the current identity) is repaired: the exact paths are removed and
 *   copied again.
 * - Another identity <other> or <other>.partial is removed only when its own "complete" marker is a
 *   manifest for that same identity, written in the store format, and its tree is in that manifest's
 *   layout. Other entries of [root] (foreign files, partial copies without a marker, unknown names, an
 *   unknown layout) stay; a successful stage does not fail because of them.
 * - [root] must be a real directory, not a symlink, and is never removed. If it does not exist it is
 *   created. Its ancestors are not checked (on Android /data/user/0 can be a link) and never touched.
 *
 * Limit: every check runs before the action (check, then act). The store protects against a damaged
 * cache, a stale or interrupted copy and a planted link. It does not protect against a hostile writer
 * that changes [root] while the store runs, or after the check and before the native open; the app
 * sandbox is the protection there. One process lock serializes the callers of this class only.
 *
 * [stage] polls its cancel callback before each file and before each 64 KiB buffer, and throws
 * [CancelSignal] after it removes the partial copy. One poll interval is one buffer read, hash,
 * write, or the fsync at the end of one file. Reuse checks the marker and file sizes, not hashes.
 */
internal class ModelStore(private val root: File, private val asset: (String) -> InputStream) {
    private class Entry(val sha: String, val size: Long, val path: String)

    private class Manifest(val id: String, val text: String, val files: List<Entry>) {
        val paths: Set<String> = files.mapTo(HashSet()) { it.path }

        /** Parent directories of the files; each one comes after its own parent. */
        val parents: Set<String> = LinkedHashSet<String>().apply {
            for (entry in files) addAll(entry.path.split('/').dropLast(1).runningReduce { a, b -> "$a/$b" })
        }
    }

    private class Staged(val manifest: Manifest, val target: Path, val model: Path, val dir: File)

    /** A directory under [root] is not in the known layout. Nothing in it was removed. */
    private class UnknownLayout(what: String) : IOException("${ModelStore.UNKNOWN_LAYOUT}: $what")

    @Throws(IOException::class)
    fun stage(cancelled: () -> Boolean = { false }): File = synchronized(LOCK) {
        stageLocked { if (cancelled()) throw CancelSignal() }.dir
    }

    /** A staged model whose files were all hashed again just now. [files] maps path to SHA-256. */
    class Verified(val dir: File, val archiveSha: String, val files: Map<String, String>)

    /**
     * Stages like [stage], then requires the model directory to hold exactly the manifest layout and
     * hashes every staged file again: no extra file (for example a graph/HCLG.fst or a words.txt that
     * would change the decoding graph or the symbol table), no symlink, no special file.
     * - An extra name, a symlink or a special file: throws IOException with [UNKNOWN_LAYOUT] and
     *   removes nothing, so the wake path stays closed until the app data is cleared.
     * - A content mismatch in the known layout: removes the exact staged paths, so the next call copies
     *   them again, and throws IOException.
     * Polls [cancelled] like [stage], also before each entry and each 64 KiB buffer of the check; a
     * cancel during the check keeps the staged copy. The check protects against a damaged or changed
     * cache. It does not protect against a writer that changes the files after the check and before
     * the native open.
     */
    @Throws(IOException::class)
    fun stageVerified(cancelled: () -> Boolean = { false }): Verified = synchronized(LOCK) {
        val poll = { if (cancelled()) throw CancelSignal() }
        val staged = stageLocked(poll)
        val manifest = staged.manifest
        val entries = knownEntries(staged.target, manifest, poll)
        try {
            verifyContent(staged.model, manifest, poll)
        } catch (e: CancelSignal) {
            throw e
        } catch (e: Exception) {
            val mismatch = IOException("staged model does not match manifest")
            try {
                remove(entries)
            } catch (r: IOException) {
                mismatch.addSuppressed(r)
            }
            throw mismatch
        }
        Verified(staged.dir, manifest.id, manifest.files.associate { it.path to it.sha })
    }

    private fun stageLocked(poll: () -> Unit): Staged {
        poll()
        val manifest = readManifest()
        val base = rootDir()
        val target = base.resolve(manifest.id)
        val model = target.resolve(MODEL)
        if (!isComplete(target, model, manifest)) {
            val partial = base.resolve(manifest.id + PARTIAL)
            // Check both directories before the first removal, so an unknown layout keeps everything.
            val stalePartial = knownEntries(partial, manifest)
            val staleTarget = knownEntries(target, manifest)
            remove(stalePartial)
            remove(staleTarget)
            try {
                Files.createDirectory(partial)
                Files.createDirectory(partial.resolve(MODEL))
                for (entry in manifest.files) {
                    poll()
                    copy(entry, partial.resolve(MODEL), poll)
                }
                poll()
                write(partial.resolve(COMPLETE), manifest.text.toByteArray())
                poll()
                Files.move(partial, target, StandardCopyOption.ATOMIC_MOVE)
            } catch (e: Throwable) {
                try {
                    remove(knownEntries(partial, manifest))
                } catch (r: IOException) {
                    e.addSuppressed(r)
                }
                throw e
            }
        }
        removeStale(base, manifest)
        return Staged(manifest, target, model, File(File(root, manifest.id), MODEL))
    }

    /** [root] as a real directory. Creates it if it does not exist. Never follows a link at [root]. */
    private fun rootDir(): Path {
        val path = root.toPath()
        if (attributes(path) == null) Files.createDirectories(path)
        if (attributes(path)?.isDirectory != true) throw UnknownLayout("model root is not a directory")
        return path
    }

    private fun isComplete(target: Path, model: Path, manifest: Manifest): Boolean = try {
        val marker = target.resolve(COMPLETE)
        val expected = manifest.text.toByteArray()
        attributes(target)?.isDirectory == true &&
            attributes(model)?.isDirectory == true &&
            attributes(marker)?.isRegularFile == true &&
            openNoFollow(marker).use { readBounded(it, expected.size) }?.contentEquals(expected) == true &&
            manifest.parents.all { attributes(model.resolve(it))?.isDirectory == true } &&
            manifest.files.all { entry ->
                attributes(model.resolve(entry.path))?.let { it.isRegularFile && it.size() == entry.size } == true
            }
    } catch (e: IOException) {
        false
    }

    /**
     * Lists [dir] (an <id> or <id>.partial directory) for removal, deepest path first, when every
     * entry is in the layout of [manifest]: the marker, the model directory, the manifest parent
     * directories and the manifest files. Entries can be missing or have wrong content. Returns an
     * empty list when [dir] does not exist. Throws [UnknownLayout] for any other name or type.
     */
    private fun knownEntries(dir: Path, manifest: Manifest, poll: () -> Unit = {}): List<Path> {
        val attrs = attributes(dir) ?: return emptyList()
        val name = dir.fileName.toString()
        if (!attrs.isDirectory) throw UnknownLayout(name)
        val out = ArrayList<Path>()
        for (child in children(dir)) {
            poll()
            val rel = child.fileName.toString()
            val a = attributes(child) ?: continue
            when {
                rel == COMPLETE && a.isRegularFile -> out.add(child)
                rel == MODEL && a.isDirectory -> walkModel(child, "", manifest, out, poll)
                else -> throw UnknownLayout("$name/$rel")
            }
        }
        out.add(dir)
        return out
    }

    private fun walkModel(dir: Path, prefix: String, manifest: Manifest, out: MutableList<Path>, poll: () -> Unit) {
        for (child in children(dir)) {
            poll()
            val rel = prefix + child.fileName.toString()
            val a = attributes(child) ?: continue
            when {
                a.isDirectory && rel in manifest.parents -> walkModel(child, "$rel/", manifest, out, poll)
                a.isRegularFile && rel in manifest.paths -> out.add(child)
                else -> throw UnknownLayout("$MODEL/$rel")
            }
        }
        out.add(dir)
    }

    /** unlink/rmdir of the exact paths from [knownEntries]. A directory that is not empty stays. */
    private fun remove(paths: List<Path>) {
        for (path in paths) Files.deleteIfExists(path)
    }

    /**
     * Best effort, after a successful stage: removes a stale <id>.partial of the current identity and
     * other identities that a marker binds to a manifest. Leaves everything else. Never throws.
     */
    private fun removeStale(base: Path, manifest: Manifest) {
        val names = try {
            children(base).map { it.fileName.toString() }
        } catch (e: IOException) {
            return
        }
        for (name in names) {
            if (name == manifest.id) continue
            val id = name.removeSuffix(PARTIAL)
            if (!SHA.matches(id)) continue
            try {
                val dir = base.resolve(name)
                val owner = if (id == manifest.id) manifest else markerManifest(dir, id) ?: continue
                remove(knownEntries(dir, owner))
            } catch (e: IOException) {
                // Unknown layout or a concurrent change: the entry stays.
            }
        }
    }

    /** The manifest in the "complete" marker of [dir] if it is in the store format and names [id]. */
    private fun markerManifest(dir: Path, id: String): Manifest? {
        if (attributes(dir)?.isDirectory != true) return null
        val marker = dir.resolve(COMPLETE)
        if (attributes(marker)?.isRegularFile != true) return null
        val bytes = openNoFollow(marker).use { readBounded(it, MAX_MANIFEST) } ?: return null
        val other = try {
            parseManifest(bytes)
        } catch (e: IOException) {
            return null
        }
        return other.takeIf { it.id == id && it.text == String(bytes, Charsets.UTF_8) }
    }

    private fun verifyContent(model: Path, manifest: Manifest, poll: () -> Unit) {
        for (entry in manifest.files) {
            poll()
            val file = model.resolve(entry.path)
            val attrs = attributes(file)
            if (attrs == null || !attrs.isRegularFile) throw IOException("missing model file")
            if (attrs.size() != entry.size) throw IOException("model file size differs")
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            openNoFollow(file).use { input ->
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
            if (total != entry.size || hex(digest) != entry.sha) throw IOException("model file does not match manifest")
        }
    }

    /** Copies one file into a fresh partial [model] directory. Creates parents and the file new. */
    private fun copy(entry: Entry, model: Path, poll: () -> Unit) {
        var dir = model
        for (part in entry.path.split('/').dropLast(1)) {
            dir = dir.resolve(part)
            val attrs = attributes(dir)
            if (attrs == null) Files.createDirectory(dir) else if (!attrs.isDirectory) throw UnknownLayout("$MODEL/${entry.path}")
        }
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        asset("$ASSET_DIR/${entry.path}").use { input ->
            createNew(model.resolve(entry.path)).use { output ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    poll()
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    if (total > entry.size) throw IOException("model file larger than manifest")
                    digest.update(buffer, 0, n)
                    writeFully(output, ByteBuffer.wrap(buffer, 0, n))
                }
                output.force(true)
            }
        }
        if (total != entry.size || hex(digest) != entry.sha) throw IOException("model file does not match manifest")
    }

    private fun write(path: Path, bytes: ByteArray) =
        createNew(path).use { writeFully(it, ByteBuffer.wrap(bytes)); it.force(true) }

    private fun createNew(path: Path): FileChannel =
        FileChannel.open(path, StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW, LinkOption.NOFOLLOW_LINKS)

    private fun writeFully(channel: FileChannel, buffer: ByteBuffer) {
        while (buffer.hasRemaining()) channel.write(buffer)
    }

    private fun openNoFollow(path: Path): InputStream =
        Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)

    /** lstat: the attributes of [path] itself, or null if it does not exist. */
    private fun attributes(path: Path): BasicFileAttributes? = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (e: NoSuchFileException) {
        null
    }

    private fun children(dir: Path): List<Path> = Files.newDirectoryStream(dir).use { it.toList() }

    private fun hex(digest: MessageDigest) = digest.digest().joinToString("") { "%02x".format(it) }

    /** Bounded read without InputStream.readNBytes, which needs API 33 (minSdk is 30). Null above [max]. */
    private fun readBounded(input: InputStream, max: Int): ByteArray? {
        val data = ByteArray(max + 1)
        var total = 0
        while (total < data.size) {
            val n = input.read(data, total, data.size - total)
            if (n < 0) break
            total += n
        }
        return if (total > max) null else data.copyOf(total)
    }

    private fun readManifest(): Manifest =
        parseManifest(asset(MANIFEST).use { readBounded(it, MAX_MANIFEST) } ?: invalid())

    private fun parseManifest(bytes: ByteArray): Manifest {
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
        val manifest = Manifest(head[1], lines.joinToString("\n"), files)
        // A path that is both a file and a parent directory has no single layout.
        if (manifest.paths.any { it in manifest.parents }) invalid()
        return manifest
    }

    private fun invalid(): Nothing = throw IOException("invalid model manifest")

    private fun safe(path: String) =
        SAFE_PATH.matches(path) && path.split('/').none { it == "." || it == ".." }

    companion object {
        const val ASSET_DIR = "vosk/model"
        const val MANIFEST = "vosk/manifest.txt"

        /** Message prefix of the IOException for a layout that the store refuses to touch. */
        const val UNKNOWN_LAYOUT = "model cache layout not recognized"
        private const val COMPLETE = "complete"
        private const val MODEL = "model"
        private const val PARTIAL = ".partial"
        private const val MAX_MANIFEST = 64 * 1024
        private const val MAX_FILE = 512L * 1024 * 1024
        private val SHA = Regex("[0-9a-f]{64}")
        private val SAFE_PATH = Regex("[A-Za-z0-9_.-]+(/[A-Za-z0-9_.-]+)*")
        private val LOCK = Any()
    }
}
