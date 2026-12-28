package local.yajarvis.speech.vosk

import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ModelStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun sha(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private class Assets(val files: MutableMap<String, ByteArray>) : (String) -> InputStream {
        val opened = mutableListOf<String>()
        var failAfterBytes = -1
        val bytesRead = mutableMapOf<String, Int>()
        override fun invoke(name: String): InputStream {
            opened += name
            val bytes = files[name] ?: throw FileNotFoundException(name)
            if (name == ModelStore.MANIFEST) return ByteArrayInputStream(bytes)
            if (failAfterBytes < 0) return object : ByteArrayInputStream(bytes) {
                override fun read(b: ByteArray, off: Int, len: Int): Int =
                    super.read(b, off, len).also { if (it > 0) bytesRead.merge(name, it) { a, b -> a + b } }
            }
            return object : InputStream() {
                var pos = 0
                override fun read(): Int {
                    if (pos >= failAfterBytes) throw IOException("interrupted")
                    return if (pos < bytes.size) bytes[pos++].toInt() and 0xff else -1
                }
            }
        }
    }

    private fun model(id: Char, content: Map<String, ByteArray>, manifestFiles: Map<String, ByteArray> = content): Assets {
        val manifest = buildString {
            append("# comment\nvosk-model 1\n")
            append("archive ${id.toString().repeat(64)} 123 root/\n")
            manifestFiles.forEach { (path, bytes) -> append("file ${sha(bytes)} ${bytes.size} $path\n") }
        }
        val files = mutableMapOf(ModelStore.MANIFEST to manifest.toByteArray())
        content.forEach { (path, bytes) -> files["${ModelStore.ASSET_DIR}/$path"] = bytes }
        return Assets(files)
    }

    private val files = mapOf("conf/model.conf" to "a".toByteArray(), "am/final.mdl" to ByteArray(70_000) { it.toByte() })

    private fun expectFailure(store: ModelStore) {
        try {
            store.stage()
            fail("staging must fail")
        } catch (expected: IOException) {
        }
    }

    @Test fun stagesVerifiedCopyIntoIdentityDirectory() {
        val root = tmp.newFolder("vosk")
        val dir = ModelStore(root, model('a', files)).stage()
        assertEquals(File(root, "a".repeat(64) + "/model"), dir)
        assertEquals("a", File(dir, "conf/model.conf").readText())
        assertEquals(70_000L, File(dir, "am/final.mdl").length())
        assertEquals(listOf("a".repeat(64)), root.list()!!.toList())
    }

    @Test fun reusesCompleteStagingWithoutCopying() {
        val root = tmp.newFolder("vosk")
        ModelStore(root, model('a', files)).stage()
        val assets = model('a', files)
        ModelStore(root, assets).stage()
        assertEquals(listOf(ModelStore.MANIFEST), assets.opened)
    }

    @Test fun restagesWhenAStagedFileIsDamaged() {
        val root = tmp.newFolder("vosk")
        val dir = ModelStore(root, model('a', files)).stage()
        File(dir, "am/final.mdl").writeBytes(ByteArray(3))
        ModelStore(root, model('a', files)).stage()
        assertEquals(70_000L, File(dir, "am/final.mdl").length())
    }

    @Test fun changedIdentityReplacesOldModel() {
        val root = tmp.newFolder("vosk")
        ModelStore(root, model('a', files)).stage()
        val dir = ModelStore(root, model('b', files)).stage()
        assertEquals(listOf("b".repeat(64)), root.list()!!.toList())
        assertTrue(File(dir, "conf/model.conf").isFile)
    }

    @Test fun missingAssetFailsWithoutCompleteStaging() {
        val root = tmp.newFolder("vosk")
        expectFailure(ModelStore(root, model('a', files - "am/final.mdl", manifestFiles = files)))
        assertTrue(root.list()!!.isEmpty())
    }

    @Test fun manifestAtTheSizeLimitIsReadAndLargerFails() {
        val base = model('a', files).files.getValue(ModelStore.MANIFEST)
        val padded = base + "#".repeat(64 * 1024 - base.size - 1).toByteArray() + "\n".toByteArray()
        assertEquals(64 * 1024, padded.size)
        val atLimit = model('a', files).apply { this.files[ModelStore.MANIFEST] = padded }
        ModelStore(tmp.newFolder(), atLimit).stage()
        val larger = model('a', files).apply { this.files[ModelStore.MANIFEST] = padded + "\n".toByteArray() }
        expectFailure(ModelStore(tmp.newFolder(), larger))
    }

    @Test fun missingManifestFails() {
        expectFailure(ModelStore(tmp.newFolder("vosk"), Assets(mutableMapOf())))
    }

    @Test fun wrongHashFailsWithoutCompleteStaging() {
        val root = tmp.newFolder("vosk")
        val damaged = files + ("conf/model.conf" to "b".toByteArray())
        expectFailure(ModelStore(root, model('a', damaged, manifestFiles = files)))
        assertTrue(root.list()!!.isEmpty())
    }

    @Test fun longerAssetThanManifestFails() {
        val root = tmp.newFolder("vosk")
        val longer = files + ("conf/model.conf" to "aa".toByteArray())
        expectFailure(ModelStore(root, model('a', longer, manifestFiles = files)))
        assertTrue(root.list()!!.isEmpty())
    }

    @Test fun interruptedCopyLeavesNoCompleteStagingAndRecovers() {
        val root = tmp.newFolder("vosk")
        val assets = model('a', files).apply { failAfterBytes = 10_000 }
        expectFailure(ModelStore(root, assets))
        assertFalse(File(root, "a".repeat(64)).exists())
        val dir = ModelStore(root, model('a', files)).stage()
        assertEquals(70_000L, File(dir, "am/final.mdl").length())
        assertEquals(listOf("a".repeat(64)), root.list()!!.toList())
    }

    @Test fun unsafeOrInvalidManifestFails() {
        val bad = listOf(
            "vosk-model 1\narchive ${"a".repeat(64)} 1 r/\nfile ${"0".repeat(64)} 1 ../x\n",
            "vosk-model 1\narchive ${"a".repeat(64)} 1 r/\nfile ${"0".repeat(64)} 1 /etc/x\n",
            "vosk-model 1\narchive ${"a".repeat(64)} 1 r/\nfile ${"0".repeat(64)} 1 a/./b\n",
            "vosk-model 1\narchive ${"a".repeat(64)} 1 r/\nfile ${"0".repeat(64)} 1 a\\b\n",
            "vosk-model 1\narchive ${"a".repeat(64)} 1 r/\nfile ${"0".repeat(64)} 1 a\nfile ${"0".repeat(64)} 1 a\n",
            "vosk-model 1\narchive ${"A".repeat(64)} 1 r/\nfile ${"0".repeat(64)} 1 a\n",
            "vosk-model 1\narchive ${"a".repeat(64)} 1 r/\nfile ${"0".repeat(64)} -1 a\n",
            "vosk-model 1\narchive ${"a".repeat(64)} 1 r/\n",
            "vosk-model 2\narchive ${"a".repeat(64)} 1 r/\nfile ${"0".repeat(64)} 1 a\n",
            "vosk-model 1\nfile ${"0".repeat(64)} 1 a\n"
        )
        for (manifest in bad) {
            val root = tmp.newFolder()
            expectFailure(ModelStore(root, Assets(mutableMapOf(ModelStore.MANIFEST to manifest.toByteArray()))))
            assertTrue(manifest, root.list()!!.isEmpty())
        }
    }

    // Cancellation during staging (step 2, step 3)

    private fun expectCancel(store: ModelStore, cancelled: () -> Boolean) {
        try {
            store.stage(cancelled)
            fail("staging must be cancelled")
        } catch (expected: CancelSignal) {
        }
    }

    private val big = mapOf("conf/model.conf" to "a".toByteArray(), "am/final.mdl" to ByteArray(300_000) { it.toByte() })

    @Test fun cancelInsideALargeFileStopsTheCopyAndDeletesThePartialCopy() {
        val root = tmp.newFolder("vosk")
        val assets = model('a', big)
        val mdl = "${ModelStore.ASSET_DIR}/am/final.mdl"
        expectCancel(ModelStore(root, assets)) { (assets.bytesRead[mdl] ?: 0) > 0 }
        val read = assets.bytesRead.getValue(mdl)
        assertTrue("copy stopped after $read bytes", read in 1 until 300_000)
        assertTrue(root.list()!!.isEmpty())
        val dir = ModelStore(root, model('a', big)).stage()
        assertEquals(300_000L, File(dir, "am/final.mdl").length())
    }

    @Test fun cancelAtEveryStagingPollLeavesNoModelAndRecovers() {
        var polls = 0
        ModelStore(tmp.newFolder(), model('a', big)).stage { polls++; false }
        // Start, two files, one poll per 64 KiB buffer and at end of file, marker, rename.
        assertTrue("polls $polls", polls >= 1 + 2 + (300_000 / 65_536 + 2) + 2)
        for (n in 1..polls) {
            val root = tmp.newFolder()
            var calls = 0
            expectCancel(ModelStore(root, model('a', big))) { ++calls >= n }
            assertTrue("poll $n", root.list()!!.isEmpty())
            ModelStore(root, model('a', big)).stage()
            assertEquals(listOf("a".repeat(64)), root.list()!!.toList())
        }
    }

    @Test fun cancelOnReuseKeepsTheCompleteModel() {
        val root = tmp.newFolder("vosk")
        val dir = ModelStore(root, model('a', files)).stage()
        expectCancel(ModelStore(root, model('a', files))) { true }
        assertEquals(70_000L, File(dir, "am/final.mdl").length())
        val assets = model('a', files)
        ModelStore(root, assets).stage()
        assertEquals(listOf(ModelStore.MANIFEST), assets.opened)
    }

    @Test fun engineCancelAfterStagingStartsNoNativeCall() {
        val root = tmp.newFolder("vosk")
        val engine = VoskEngine(ModelStore(root, model('a', files)))
        var calls = 0
        // Staging polls first; the poll after staging returns true. A native call would throw a link error instead.
        ModelStore(tmp.newFolder(), model('a', files)).stage { calls++; false }
        val stagingPolls = calls
        var n = 0
        try {
            engine.openModel { ++n > stagingPolls }
            fail("open must be cancelled")
        } catch (expected: CancelSignal) {
        }
        assertTrue(File(root, "a".repeat(64) + "/model/am/final.mdl").isFile)
    }

    @Test fun enginePrepareStagesAndReuses() {
        val root = tmp.newFolder("vosk")
        VoskEngine(ModelStore(root, model('a', files))).prepare { false }
        val assets = model('a', files)
        VoskEngine(ModelStore(root, assets)).prepare { false }
        assertEquals(listOf(ModelStore.MANIFEST), assets.opened)
        expectCancel(ModelStore(tmp.newFolder(), model('a', files))) { true }
    }
}
