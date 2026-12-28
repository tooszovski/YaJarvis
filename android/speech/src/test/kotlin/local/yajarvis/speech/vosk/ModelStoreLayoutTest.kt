package local.yajarvis.speech.vosk

import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * [ModelStore] cache layout safety: no link follow, removal of exact known paths only, foreign data
 * stays. Every test works only in a fresh [TemporaryFolder] with synthetic model files.
 */
class ModelStoreLayoutTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun sha(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private val files = mapOf(
        "conf/model.conf" to "conf".toByteArray(),
        "graph/Gr.fst" to ByteArray(150_000) { (it * 7).toByte() },
        "graph/phones/word_boundary.int" to "1 nonword".toByteArray()
    )

    private class Assets(val manifest: ByteArray, val files: Map<String, ByteArray>) : (String) -> InputStream {
        val opened = mutableListOf<String>()
        val copied get() = opened.any { it != ModelStore.MANIFEST }
        override fun invoke(name: String): InputStream {
            opened += name
            return when {
                name == ModelStore.MANIFEST -> ByteArrayInputStream(manifest)
                name.startsWith(ModelStore.ASSET_DIR + "/") ->
                    ByteArrayInputStream(files[name.removePrefix(ModelStore.ASSET_DIR + "/")] ?: throw FileNotFoundException(name))
                else -> throw FileNotFoundException(name)
            }
        }
    }

    private fun assets(id: Char = 'a'): Assets {
        val manifest = buildString {
            append("vosk-model 1\narchive ${id.toString().repeat(64)} 1 root/\n")
            files.forEach { (path, bytes) -> append("file ${sha(bytes)} ${bytes.size} $path\n") }
        }
        return Assets(manifest.toByteArray(), files)
    }

    private val idA = "a".repeat(64)

    private fun expectRefused(label: String = "", block: () -> Unit) {
        try {
            block()
            fail("$label: the store must refuse the layout")
        } catch (expected: IOException) {
            assertTrue("$label: ${expected.message}", expected.message!!.startsWith(ModelStore.UNKNOWN_LAYOUT))
        }
    }

    private fun expectCancel(block: () -> Unit) {
        try {
            block()
            fail("must be cancelled")
        } catch (expected: CancelSignal) {
        }
    }

    private fun names(root: File) = root.list()!!.toSet()

    private val idC = "c".repeat(64)

    /** Entries that the store must never remove. Returns their names in [root]. */
    private fun plantForeign(root: File): Set<String> {
        File(root, "notes.txt").writeText("n")
        File(root, "foreign").mkdirs()
        File(root, "foreign/inner.txt").writeText("i")
        // An identity name without a marker, and a partial copy of another identity without a marker.
        File(root, "$idC/model/conf").mkdirs()
        File(root, "$idC/model/conf/model.conf").writeText("conf")
        File(root, "$idC.partial/model").mkdirs()
        return setOf("notes.txt", "foreign", idC, "$idC.partial")
    }

    private fun assertForeignIntact(root: File) {
        assertEquals("n", File(root, "notes.txt").readText())
        assertEquals("i", File(root, "foreign/inner.txt").readText())
        assertEquals("conf", File(root, "$idC/model/conf/model.conf").readText())
        assertTrue(File(root, "$idC.partial/model").isDirectory)
    }

    /** A complete staged copy of identity [id] in its own fresh root. */
    private fun stagedCopy(id: Char): File {
        val root = tmp.newFolder()
        ModelStore(root, assets(id)).stage()
        return File(root, id.toString().repeat(64))
    }

    // Root

    @Test fun rootMustBeARealDirectoryAndMissingRootIsCreated() {
        val real = tmp.newFolder("real").also { File(it, "keep").writeText("k") }
        val link = File(tmp.root, "link")
        Files.createSymbolicLink(link.toPath(), real.toPath())
        expectRefused("root link") { ModelStore(link, assets()).stage() }
        assertEquals(listOf("keep"), real.list()!!.toList())
        assertTrue(Files.isSymbolicLink(link.toPath()))

        val file = tmp.newFile("file")
        expectRefused("root file") { ModelStore(file, assets()).stage() }
        assertTrue(file.isFile)

        val missing = File(tmp.root, "new/vosk")
        assertEquals(File(missing, "$idA/model"), ModelStore(missing, assets()).stageVerified().dir)
    }

    // Symlinks in the layout: target, model, parent, file, marker, extra, partial

    @Test fun symlinkAtAnyLayoutLevelIsRefusedAndNothingIsRemoved() {
        for (rel in listOf("", "/model", "/model/graph", "/model/graph/phones", "/model/graph/Gr.fst", "/complete")) {
            val root = tmp.newFolder()
            ModelStore(root, assets()).stage()
            val mirror = tmp.newFolder()
            ModelStore(mirror, assets()).stage()
            val path = File(root, idA + rel)
            assertTrue(rel, path.deleteRecursively())
            // The link points at a valid copy, so a link follow would accept or remove the mirror.
            Files.createSymbolicLink(path.toPath(), File(mirror, idA + rel).toPath())
            expectRefused("stage $rel") { ModelStore(root, assets()).stage() }
            expectRefused("verify $rel") { ModelStore(root, assets()).stageVerified() }
            assertTrue(rel, Files.isSymbolicLink(path.toPath()))
            assertFalse(rel, File(root, "$idA.partial").exists())
            val check = assets()
            ModelStore(mirror, check).stageVerified()
            assertFalse("mirror $rel is intact", check.copied)
        }
    }

    @Test fun extraSymlinkKeepsForegroundReuseAndRefusesTheWakePath() {
        val root = tmp.newFolder()
        val dir = ModelStore(root, assets()).stage()
        val outside = File(tmp.newFolder("outside"), "words.txt").apply { writeText("foreign") }
        val link = File(dir, "graph/words.txt")
        Files.createSymbolicLink(link.toPath(), outside.toPath())
        val reuse = assets()
        assertEquals(dir, ModelStore(root, reuse).stage())
        assertFalse("foreground reuse is unchanged", reuse.copied)
        expectRefused { ModelStore(root, assets()).stageVerified() }
        assertTrue(Files.isSymbolicLink(link.toPath()))
        assertEquals("foreign", outside.readText())
    }

    @Test fun partialSymlinkIsRefusedOrLeftAndItsTargetStays() {
        val outside = tmp.newFolder("outside").also { File(it, "keep").writeText("k") }
        // No complete copy: the store must replace the partial copy, so it refuses.
        val root = tmp.newFolder()
        val partial = File(root, "$idA.partial").toPath()
        Files.createSymbolicLink(partial, outside.toPath())
        expectRefused { ModelStore(root, assets()).stage() }
        assertTrue(Files.isSymbolicLink(partial))
        assertFalse(File(root, idA).exists())
        assertEquals(listOf("keep"), outside.list()!!.toList())
        // A complete copy: reuse and the check succeed, and the stale link stays.
        val root2 = tmp.newFolder()
        ModelStore(root2, assets()).stage()
        val partial2 = File(root2, "$idA.partial").toPath()
        Files.createSymbolicLink(partial2, outside.toPath())
        ModelStore(root2, assets()).stage()
        ModelStore(root2, assets()).stageVerified()
        assertTrue(Files.isSymbolicLink(partial2))
        assertEquals(listOf("keep"), outside.list()!!.toList())
    }

    // Marker

    @Test fun invalidMarkerInTheKnownLayoutIsRepaired() {
        val text = File(stagedCopy('a'), "complete").readText()
        val sameSize = text.toCharArray().also { it[0] = 'w' }.concatToString()
        assertEquals(text.length, sameSize.length)
        val variants = mapOf(
            "same size" to sameSize,
            "garbage" to "garbage",
            "empty" to "",
            "longer" to text + "\n",
            "oversized" to text + "x".repeat(70_000),
            "other identity" to text.replace(idA, "b".repeat(64)),
            "missing" to null
        )
        for ((label, marker) in variants) {
            val root = tmp.newFolder()
            ModelStore(root, assets()).stage()
            val file = File(root, "$idA/complete")
            if (marker == null) assertTrue(file.delete()) else file.writeText(marker)
            val repair = assets()
            ModelStore(root, repair).stage()
            assertTrue(label, repair.copied)
            assertEquals(label, text, file.readText())
            assertEquals(label, setOf(idA), names(root))
            ModelStore(root, assets()).stageVerified()
        }
    }

    @Test fun markerOfAnotherTypeIsRefused() {
        val root = tmp.newFolder()
        ModelStore(root, assets()).stage()
        val marker = File(root, "$idA/complete")
        assertTrue(marker.delete())
        assertTrue(marker.mkdir())
        expectRefused { ModelStore(root, assets()).stage() }
        assertTrue(marker.isDirectory)
        assertTrue(File(root, "$idA/model/graph/Gr.fst").isFile)
    }

    // Same-size mutation

    @Test fun sameSizeMutationIsRepairedByTheCheckOnlyAndForeignEntriesStay() {
        val root = tmp.newFolder()
        val foreign = plantForeign(root)
        val dir = ModelStore(root, assets()).stageVerified().dir
        File(dir, "conf/model.conf").writeText("cong")
        val reuse = assets()
        ModelStore(root, reuse).stage()
        assertFalse("reuse checks sizes only", reuse.copied)
        try {
            ModelStore(root, assets()).stageVerified()
            fail("verification must fail")
        } catch (expected: IOException) {
            assertEquals("staged model does not match manifest", expected.message)
        }
        assertEquals(foreign, names(root))
        assertForeignIntact(root)
        ModelStore(root, assets()).stageVerified()
        assertEquals("conf", File(dir, "conf/model.conf").readText())
        assertEquals(foreign + idA, names(root))
    }

    // Stale partial copy of the current identity

    @Test fun stalePartialOfTheCurrentIdentityIsRemovedExactly() {
        val root = tmp.newFolder()
        val foreign = plantForeign(root)
        val partial = File(root, "$idA.partial")
        File(partial, "model/conf").mkdirs()
        File(partial, "model/conf/model.conf").writeText("co")
        File(partial, "model/graph").mkdirs()
        File(partial, "model/graph/Gr.fst").writeBytes(ByteArray(10))
        ModelStore(root, assets()).stageVerified()
        assertEquals(foreign + idA, names(root))
        assertForeignIntact(root)
    }

    @Test fun stalePartialWithAForeignEntryIsRefusedAndStays() {
        val root = tmp.newFolder()
        val partial = File(root, "$idA.partial")
        File(partial, "model/conf").mkdirs()
        File(partial, "model/conf/model.conf").writeText("co")
        File(partial, "model/notes").writeText("foreign")
        expectRefused { ModelStore(root, assets()).stage() }
        assertEquals("foreign", File(partial, "model/notes").readText())
        assertEquals("co", File(partial, "model/conf/model.conf").readText())
        assertFalse(File(root, idA).exists())
        // With a complete copy, reuse succeeds and leaves the unknown partial copy.
        val root2 = tmp.newFolder()
        ModelStore(root2, assets()).stage()
        File(root2, "$idA.partial/model").mkdirs()
        File(root2, "$idA.partial/model/notes").writeText("foreign")
        ModelStore(root2, assets()).stageVerified()
        assertEquals("foreign", File(root2, "$idA.partial/model/notes").readText())
    }

    // Other identities and foreign entries

    @Test fun otherIdentityIsRemovedOnlyWhenItsMarkerBindsTheExactLayout() {
        val root = tmp.newFolder()
        val foreign = plantForeign(root)
        val b = "b".repeat(64)
        assertTrue(stagedCopy('b').renameTo(File(root, b)))
        // A copy with its marker before the rename: the marker binds it, so it is removed.
        assertTrue(stagedCopy('d').renameTo(File(root, "d".repeat(64) + ".partial")))
        // The marker names another identity than the directory name.
        val f = "f".repeat(64)
        assertTrue(stagedCopy('e').renameTo(File(root, f)))
        // A bound marker, but an extra file that is not in that manifest.
        val g = "1".repeat(64)
        assertTrue(stagedCopy('1').renameTo(File(root, g)))
        File(root, "$g/model/graph/extra").writeText("x")
        // A marker that parses but is not in the store format.
        val h = "2".repeat(64)
        assertTrue(stagedCopy('2').renameTo(File(root, h)))
        File(root, "$h/complete").apply { writeText("# note\n" + readText()) }
        // A bound marker and a link in the tree.
        val k = "3".repeat(64)
        assertTrue(stagedCopy('3').renameTo(File(root, k)))
        val outside = File(tmp.newFolder("outside"), "model.conf").apply { writeText("conf") }
        val link = File(root, "$k/model/conf/model.conf")
        assertTrue(link.delete())
        Files.createSymbolicLink(link.toPath(), outside.toPath())

        ModelStore(root, assets()).stageVerified()

        assertEquals(foreign + setOf(idA, f, g, h, k), names(root))
        assertForeignIntact(root)
        assertEquals("x", File(root, "$g/model/graph/extra").readText())
        assertTrue(File(root, "$f/model/graph/Gr.fst").isFile)
        assertTrue(File(root, "$h/model/graph/Gr.fst").isFile)
        assertTrue(Files.isSymbolicLink(link.toPath()))
        assertEquals("conf", outside.readText())
    }

    // Cancellation

    @Test fun cancelAtEveryPollRemovesOnlyThePartialCopyAndKeepsForeignEntries() {
        var polls = 0
        ModelStore(tmp.newFolder(), assets()).stage { polls++; false }
        for (n in 1..polls) {
            val root = tmp.newFolder()
            val foreign = plantForeign(root)
            var calls = 0
            expectCancel { ModelStore(root, assets()).stage { ++calls >= n } }
            assertEquals("poll $n", foreign, names(root))
            assertForeignIntact(root)
            ModelStore(root, assets()).stageVerified()
            assertEquals("poll $n", foreign + idA, names(root))
        }
    }

    @Test fun cancelDuringARepairLeavesNoPartialCopyAndRecovers() {
        var polls = 0
        ModelStore(tmp.newFolder(), assets()).stage { polls++; false }
        for (n in 1..polls) {
            val root = tmp.newFolder()
            val foreign = plantForeign(root)
            val dir = ModelStore(root, assets()).stage()
            File(dir, "graph/Gr.fst").writeBytes(ByteArray(3))
            var calls = 0
            expectCancel { ModelStore(root, assets()).stage { ++calls >= n } }
            assertFalse("poll $n", File(root, "$idA.partial").exists())
            assertForeignIntact(root)
            ModelStore(root, assets()).stageVerified()
            assertEquals("poll $n", foreign + idA, names(root))
        }
    }

    // Manifest

    @Test fun manifestPathThatIsAlsoAParentFails() {
        val root = tmp.newFolder()
        val zero = "0".repeat(64)
        val manifest = "vosk-model 1\narchive $idA 1 r/\nfile $zero 1 a\nfile $zero 1 a/b\n"
        try {
            ModelStore(root, Assets(manifest.toByteArray(), emptyMap())).stage()
            fail("staging must fail")
        } catch (expected: IOException) {
            assertEquals("invalid model manifest", expected.message)
        }
        assertTrue(root.list()!!.isEmpty())
    }
}
