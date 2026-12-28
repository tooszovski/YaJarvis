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

    private fun assets(id: Char = 'a'): (String) -> InputStream {
        val manifest = buildString {
            append("vosk-model 1\narchive ${id.toString().repeat(64)} 1 root/\n")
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

    @Test fun extraFilesAndDirectoriesFail() {
        val extras = listOf("graph/HCLG.fst", "graph/words.txt", "words.txt", "graph/phones/extra", "new/file", ".hidden")
        for (extra in extras) {
            val root = tmp.newFolder()
            val dir = ModelStore(root, assets()).stageVerified().dir
            File(dir, extra).apply { parentFile.mkdirs(); writeText("x") }
            expectMismatch(ModelStore(root, assets()))
            assertTrue(extra, root.list()!!.isEmpty())
        }
        val root = tmp.newFolder()
        val dir = ModelStore(root, assets()).stageVerified().dir
        assertTrue(File(dir, "empty").mkdir())
        expectMismatch(ModelStore(root, assets()))
    }

    @Test fun symlinksFailAndTheirTargetsStay() {
        val outside = tmp.newFolder("outside")
        File(outside, "model.conf").writeBytes(files.getValue("conf/model.conf"))
        // A file link and a directory link that both keep the staged sizes, so reuse accepts them.
        for (link in listOf("conf/model.conf", "conf")) {
            val root = tmp.newFolder()
            val dir = ModelStore(root, assets()).stageVerified().dir
            val path = File(dir, link)
            path.deleteRecursively()
            val target = if (link == "conf") outside else File(outside, "model.conf")
            Files.createSymbolicLink(path.toPath(), target.toPath())
            ModelStore(root, assets()).stage()
            expectMismatch(ModelStore(root, assets()))
            assertEquals("target stays", "conf", File(outside, "model.conf").readText())
            assertFalse(Files.exists(path.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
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
}
