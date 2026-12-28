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

/** [ModelStore.stageVerified]: a full hash check of the staged copy before the wake path opens it. */
class ModelStoreVerifyTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun sha(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private val files = mapOf(
        "README" to "readme".toByteArray(),
        "conf/model.conf" to "conf".toByteArray(),
        "graph/Gr.fst" to ByteArray(150_000) { (it * 7).toByte() },
        "graph/phones/word_boundary.int" to "1 nonword".toByteArray()
    )

    private fun assets(id: Char = 'a', archive: String = id.toString().repeat(64)): (String) -> InputStream {
        val manifest = buildString {
            append("vosk-model 1\narchive $archive 1 root/\n")
            files.forEach { (path, bytes) -> append("file ${sha(bytes)} ${bytes.size} $path\n") }
        }.toByteArray()
        return { name ->
            when {
                name == ModelStore.MANIFEST -> ByteArrayInputStream(manifest)
                name.startsWith(ModelStore.ASSET_DIR + "/") ->
                    ByteArrayInputStream(files[name.removePrefix(ModelStore.ASSET_DIR + "/")] ?: throw FileNotFoundException(name))
                else -> throw FileNotFoundException(name)
            }
        }
    }

    private fun expectMismatch(store: ModelStore) {
        try {
            store.stageVerified()
            fail("verification must fail")
        } catch (expected: IOException) {
            assertEquals("staged model does not match manifest", expected.message)
        }
    }

    @Test fun returnsTheVerifiedDirectoryIdentityAndHashes() {
        val root = tmp.newFolder("vosk")
        val verified = ModelStore(root, assets()).stageVerified()
        assertEquals(File(root, "a".repeat(64) + "/model"), verified.dir)
        assertEquals("a".repeat(64), verified.archiveSha)
        assertEquals(files.mapValues { sha(it.value) }, verified.files)
    }

    @Test fun sameSizeDamageThatReuseMissesIsCaughtAndRecopied() {
        val root = tmp.newFolder("vosk")
        val dir = ModelStore(root, assets()).stageVerified().dir
        val gr = File(dir, "graph/Gr.fst")
        val bytes = gr.readBytes().also { it[100_000] = (it[100_000] + 1).toByte() }
        gr.writeBytes(bytes)
        ModelStore(root, assets()).stage() // reuse checks sizes only and keeps the damaged copy
        assertEquals(sha(bytes), sha(gr.readBytes()))
        expectMismatch(ModelStore(root, assets()))
        assertFalse("damaged copy is deleted", File(root, "a".repeat(64)).exists())
        val again = ModelStore(root, assets()).stageVerified()
        assertEquals(sha(files.getValue("graph/Gr.fst")), sha(File(again.dir, "graph/Gr.fst").readBytes()))
    }

    private fun expectRefused(label: String, block: () -> Unit) {
        try {
            block()
            fail("$label: the store must refuse the layout")
        } catch (expected: IOException) {
            assertTrue("$label: ${expected.message}", expected.message!!.startsWith(ModelStore.UNKNOWN_LAYOUT))
        }
    }

    // Intentional stricter change (YJ-036): an extra name is data that the store did not write, so the
    // check refuses the copy and removes nothing. Before, the check deleted the whole copy. Foreground
    // reuse still accepts the copy; the wake path stays closed until the app data is cleared.
    @Test fun extraFilesAndDirectoriesFailAndStay() {
        val extras = listOf("graph/HCLG.fst", "graph/words.txt", "words.txt", "graph/phones/extra", "new/file", ".hidden")
        for (extra in extras) {
            val root = tmp.newFolder()
            val dir = ModelStore(root, assets()).stageVerified().dir
            val file = File(dir, extra).apply { requireNotNull(parentFile).mkdirs(); writeText("x") }
            expectRefused(extra) { ModelStore(root, assets()).stageVerified() }
            assertEquals(extra, "x", file.readText())
            assertTrue(extra, File(dir, "graph/Gr.fst").isFile)
            assertEquals(extra, dir, ModelStore(root, assets()).stage())
            expectRefused("$extra again") { ModelStore(root, assets()).stageVerified() }
        }
        val root = tmp.newFolder()
        val dir = ModelStore(root, assets()).stageVerified().dir
        assertTrue(File(dir, "empty").mkdir())
        expectRefused("empty") { ModelStore(root, assets()).stageVerified() }
        assertTrue(File(dir, "empty").isDirectory)
    }

    // Intentional stricter change (YJ-036): reuse checks the layout without a link follow, so a link
    // fails reuse, and the store refuses to remove the link. Before, reuse accepted a link with the
    // staged size and the check removed the link. The link target always stays.
    @Test fun symlinksFailAndTheyAndTheirTargetsStay() {
        val outside = tmp.newFolder("outside")
        File(outside, "model.conf").writeBytes(files.getValue("conf/model.conf"))
        for (link in listOf("conf/model.conf", "conf")) {
            val root = tmp.newFolder()
            val dir = ModelStore(root, assets()).stageVerified().dir
            val path = File(dir, link)
            assertTrue(path.deleteRecursively())
            val target = if (link == "conf") outside else File(outside, "model.conf")
            Files.createSymbolicLink(path.toPath(), target.toPath())
            expectRefused("$link stage") { ModelStore(root, assets()).stage() }
            expectRefused("$link verify") { ModelStore(root, assets()).stageVerified() }
            assertEquals("target stays", "conf", File(outside, "model.conf").readText())
            assertEquals(listOf("model.conf"), outside.list()!!.toList())
            assertTrue("link stays", Files.isSymbolicLink(path.toPath()))
            assertTrue("copy stays", File(dir, "graph/Gr.fst").isFile)
            assertFalse("no partial copy", File(root, "a".repeat(64) + ".partial").exists())
        }
    }

    @Test fun cancelDuringTheHashCheckKeepsTheCopy() {
        val root = tmp.newFolder("vosk")
        ModelStore(root, assets()).stageVerified()
        var reusePolls = 0
        ModelStore(root, assets()).stage { reusePolls++; false }
        var total = 0
        ModelStore(root, assets()).stageVerified { total++; false }
        assertTrue("hash check polls", total > reusePolls + files.size)
        for (n in reusePolls + 1..total) {
            var calls = 0
            try {
                ModelStore(root, assets()).stageVerified { ++calls >= n }
                fail("poll $n must cancel")
            } catch (expected: CancelSignal) {
            }
            assertTrue("poll $n keeps the copy", File(root, "a".repeat(64) + "/model/graph/Gr.fst").isFile)
        }
        ModelStore(root, assets()).stageVerified()
    }

    @Test fun otherIdentityIsReportedForThePinCheck() {
        val verified = ModelStore(tmp.newFolder(), assets('b')).stageVerified()
        assertEquals("b".repeat(64), verified.archiveSha)
        assertFalse(verified.archiveSha == WakePins.ARCHIVE_SHA)
        assertFalse(verified.files == WakePins.FILES)
    }

    /**
     * W1: [VoskWakeEngine.verifiedModel] is the only binding of the staged model to [WakePins]. It stages and
     * hashes through the store and makes no native call, so it runs without libvosk. The staged copy itself
     * passes the store check; only the pin check refuses it, also when the archive ID alone equals the pin.
     */
    @Test fun wakeEngineRefusesAVerifiedModelThatIsNotThePin() {
        val cases = mapOf(
            "other archive, other files" to assets('b'),
            "pinned archive ID, other files" to assets(archive = WakePins.ARCHIVE_SHA)
        )
        for ((case, packaged) in cases) {
            val root = tmp.newFolder()
            val store = ModelStore(root, packaged)
            store.stageVerified() // The store accepts the copy: the refusal below comes from the pin check.
            try {
                VoskWakeEngine(store).verifiedModel { false }
                fail("$case: the pin check must refuse the model")
            } catch (expected: IOException) {
                assertEquals(case, "staged model is not the pinned wake model", expected.message)
            }
            assertTrue("$case: the pin check removes nothing", File(store.stageVerified().dir, "graph/Gr.fst").isFile)
        }
    }
}
