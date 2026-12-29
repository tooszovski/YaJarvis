package local.yajarvis.settings

import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class StagedSettingsStoreTest {
    private companion object {
        const val NAME = "yajarvis-settings.txt"
        const val STAGING = "$NAME.staging"
        val SIDES = listOf(STAGING, "$NAME.new", "$NAME.bak")
        const val OLD = "yajarvis-settings 1\nrevision=1\n"
        const val NEW = "yajarvis-settings 1\nrevision=2\n"
    }

    /** An in-memory directory. Each call is logged; a contract violation is recorded, never thrown into the store. */
    private class FakeOps : SettingsFileOps {
        val files = LinkedHashMap<String, ByteArray>()
        val others = HashSet<String>()
        val kindFailures = HashSet<String>()
        val log = ArrayList<String>()
        val violations = ArrayList<String>()
        var open = 0
        var failCreate = false
        var failWrite = false
        var failSync = false
        var failClose = false
        var failRename = false
        var failUnlink = false
        var failDirSync = false
        var beforeCreate: () -> Unit = {}

        val effects: List<String> get() = log.filter { !it.startsWith("kind ") && !it.startsWith("read ") }

        override fun kind(name: String): StorePathKind {
            log += "kind $name"
            if (name in kindFailures) throw IOException("EACCES")
            return when (name) {
                in others -> StorePathKind.OTHER
                in files -> StorePathKind.REGULAR
                else -> StorePathKind.ABSENT
            }
        }

        override fun readAtMost(name: String, limit: Int): ByteArray {
            log += "read $name $limit"
            val bytes = files[name] ?: throw IOException("ENOENT")
            return bytes.copyOf(minOf(limit, bytes.size))
        }

        override fun createExclusive(name: String): StagedFile {
            beforeCreate()
            log += "create $name"
            if (failCreate || name in files || name in others) throw IOException("EEXIST")
            files[name] = ByteArray(0)
            open++
            return object : StagedFile {
                var closed = false

                override fun writeFully(bytes: ByteArray) {
                    log += "write"
                    if (closed) violations += "write after close"
                    if (failWrite) {
                        files[name] = bytes.copyOf(bytes.size / 2)
                        throw IOException("ENOSPC")
                    }
                    files[name] = bytes.copyOf()
                }

                override fun sync() {
                    log += "sync"
                    if (closed) violations += "sync after close"
                    if (failSync) throw IOException("EIO")
                }

                override fun close() {
                    log += "close"
                    if (closed) violations += "double close"
                    closed = true
                    open--
                    if (failClose) throw IOException("EIO")
                }
            }
        }

        override fun rename(from: String, to: String) {
            log += "rename $from $to"
            if (open != 0) violations += "rename with an open descriptor"
            if (failRename) throw IOException("EIO")
            files[to] = files.remove(from) ?: throw IOException("ENOENT")
        }

        override fun unlink(name: String) {
            log += "unlink $name"
            if (failUnlink) throw IOException("EIO")
            files.remove(name) ?: throw IOException("ENOENT")
        }

        override fun syncDirectory() {
            log += "syncdir"
            if (failDirSync) throw IOException("EIO")
        }
    }

    private fun withOld(): FakeOps = FakeOps().apply { files[NAME] = OLD.toByteArray(Charsets.US_ASCII) }

    private fun assertOld(ops: FakeOps) = assertArrayEquals(OLD.toByteArray(Charsets.US_ASCII), ops.files[NAME])

    @Test fun onlyAnExactAbsenceIsMissing() {
        assertNull(StagedSettingsStore(FakeOps(), NAME).read())
        for (failing in listOf(NAME) + SIDES) {
            val ops = FakeOps().apply { kindFailures += failing }
            assertThrows(failing, IOException::class.java) { StagedSettingsStore(ops, NAME).read() }
        }
    }

    @Test fun aStoredFileIsReadBack() {
        assertEquals(OLD, StagedSettingsStore(withOld(), NAME).read())
    }

    @Test fun eachSideFileMakesTheStoreReadOnlyAndStays() {
        for (side in SIDES) {
            for (target in listOf(true, false)) {
                val ops = if (target) withOld() else FakeOps()
                ops.files[side] = byteArrayOf(1, 2, 3)
                val store = StagedSettingsStore(ops, NAME)
                assertThrows(side, SettingsReadException::class.java) { store.read() }
                assertEquals(side, StoreWrite.REFUSED_PATH, store.commit(NEW))
                assertFalse(side, store.write(NEW))
                assertArrayEquals(side, byteArrayOf(1, 2, 3), ops.files[side])
                if (target) assertOld(ops) else assertFalse(NAME in ops.files)
                assertEquals(side, emptyList<String>(), ops.effects)
            }
        }
    }

    @Test fun aTargetThatIsNotARegularFileIsNeverReplaced() {
        val ops = FakeOps().apply { others += NAME }
        val store = StagedSettingsStore(ops, NAME)
        assertThrows(SettingsReadException::class.java) { store.read() }
        assertEquals(StoreWrite.REFUSED_PATH, store.commit(NEW))
        assertEquals(emptyList<String>(), ops.effects)
    }

    @Test fun aStatusFailureRefusesTheWrite() {
        for (failing in listOf(NAME) + SIDES) {
            val ops = withOld().apply { kindFailures += failing }
            assertEquals(failing, StoreWrite.REFUSED_PATH, StagedSettingsStore(ops, NAME).commit(NEW))
            assertEquals(failing, emptyList<String>(), ops.effects)
            assertOld(ops)
        }
    }

    @Test fun theReadIsBoundedAndNotDecodedAsUtf8() {
        val ops = FakeOps().apply { files[NAME] = ByteArray(5_000) { 'a'.code.toByte() } }
        val text = StagedSettingsStore(ops, NAME).read()!!
        assertEquals(SettingsCodec.MAX_CHARS + 1, text.length)
        assertTrue(ops.log.contains("read $NAME ${SettingsCodec.MAX_CHARS + 1}"))
        assertNull(SettingsCodec.decode(text))

        // "é" in UTF-8: two bytes above 0x7F become two non-ASCII chars, so the strict codec rejects the file.
        val utf8 = FakeOps().apply { files[NAME] = (OLD + "é\n").toByteArray(Charsets.UTF_8) }
        val raw = StagedSettingsStore(utf8, NAME).read()!!
        assertEquals(OLD.length + 3, raw.length)
        assertNull(SettingsCodec.decode(raw))
    }

    @Test fun aCommitSyncsTheStagingFileBeforeTheCloseAndTheRename() {
        for (ops in listOf(withOld(), FakeOps())) {
            val store = StagedSettingsStore(ops, NAME)
            assertEquals(StoreWrite.COMMITTED, store.commit(NEW))
            assertEquals(
                listOf("create $STAGING", "write", "sync", "close", "rename $STAGING $NAME", "syncdir"),
                ops.effects
            )
            assertArrayEquals(NEW.toByteArray(Charsets.US_ASCII), ops.files[NAME])
            assertFalse(STAGING in ops.files)
            assertEquals(0, ops.open)
            assertEquals(emptyList<String>(), ops.violations)
            assertEquals(NEW, store.read())
        }
    }

    @Test fun onlyBoundedAsciiInputIsWritten() {
        for (text in listOf("revision=é\n", "a".repeat(SettingsCodec.MAX_CHARS + 1), "а\n")) {
            val ops = withOld()
            val store = StagedSettingsStore(ops, NAME)
            assertEquals(StoreWrite.REFUSED_INPUT, store.commit(text))
            assertFalse(store.write(text))
            assertEquals(emptyList<String>(), ops.log)
            assertOld(ops)
        }
        val ops = withOld()
        val full = "a".repeat(SettingsCodec.MAX_CHARS)
        assertEquals(StoreWrite.COMMITTED, StagedSettingsStore(ops, NAME).commit(full))
        assertEquals(SettingsCodec.MAX_CHARS, ops.files[NAME]!!.size)
    }

    @Test fun eachFailureBeforeTheRenameKeepsTheOldTargetAndRemovesOnlyTheOwnStagingFile() {
        val steps = listOf<Pair<String, (FakeOps) -> Unit>>(
            "write" to { o: FakeOps -> o.failWrite = true },
            "sync" to { o: FakeOps -> o.failSync = true },
            "close" to { o: FakeOps -> o.failClose = true },
            "rename" to { o: FakeOps -> o.failRename = true },
        )
        for ((step, fail) in steps) {
            for (useWrite in listOf(false, true)) {
                val ops = withOld().also(fail)
                val store = StagedSettingsStore(ops, NAME)
                if (useWrite) assertFalse(step, store.write(NEW)) else assertEquals(step, StoreWrite.FAILED_BEFORE_COMMIT, store.commit(NEW))
                assertOld(ops)
                assertFalse(step, STAGING in ops.files)
                assertEquals(step, 0, ops.open)
                assertEquals(step, "unlink $STAGING", ops.effects.last())
                assertFalse(step, "syncdir" in ops.effects)
                assertEquals(step, emptyList<String>(), ops.violations)
                // The store stays usable: the old text reads back and the next write commits.
                assertEquals(step, OLD, store.read())
            }
        }
        // A failed sync never reaches the rename, and the descriptor is still released.
        val ops = withOld().apply { failSync = true }
        StagedSettingsStore(ops, NAME).commit(NEW)
        assertEquals(listOf("create $STAGING", "write", "sync", "close", "unlink $STAGING"), ops.effects)
    }

    @Test fun aFailedCleanupLeavesTheStagingFileAndLocksTheStore() {
        val ops = withOld().apply {
            failSync = true
            failUnlink = true
        }
        val store = StagedSettingsStore(ops, NAME)
        assertEquals(StoreWrite.FAILED_STAGING_LEFT, store.commit(NEW))
        assertOld(ops)
        assertTrue(STAGING in ops.files)

        ops.failSync = false
        ops.failUnlink = false
        ops.log.clear()
        assertEquals(StoreWrite.REFUSED_PATH, store.commit(NEW))
        assertEquals(emptyList<String>(), ops.effects)
        assertTrue(STAGING in ops.files)
        assertThrows(SettingsReadException::class.java) { StagedSettingsStore(ops, NAME).read() }
        assertOld(ops)
    }

    @Test fun aFailedCreateRemovesNothing() {
        val failed = withOld().apply { failCreate = true }
        assertEquals(StoreWrite.FAILED_BEFORE_COMMIT, StagedSettingsStore(failed, NAME).commit(NEW))
        assertEquals(listOf("create $STAGING"), failed.effects)
        assertOld(failed)

        // A foreign staging file that appears after the check is not created by this call, so it is not removed.
        val raced = withOld()
        raced.beforeCreate = { raced.files[STAGING] = byteArrayOf(9) }
        assertEquals(StoreWrite.FAILED_BEFORE_COMMIT, StagedSettingsStore(raced, NAME).commit(NEW))
        assertEquals(listOf("create $STAGING"), raced.effects)
        assertArrayEquals(byteArrayOf(9), raced.files[STAGING])
        assertOld(raced)
    }

    @Test fun aFailedDirectorySyncIsACommitWithoutCrashDurability() {
        val ops = withOld().apply { failDirSync = true }
        val store = StagedSettingsStore(ops, NAME)
        assertEquals(StoreWrite.COMMITTED_UNSYNCED_DIRECTORY, store.commit(NEW))
        assertArrayEquals(NEW.toByteArray(Charsets.US_ASCII), ops.files[NAME])
        assertFalse(STAGING in ops.files)

        val next = withOld().apply { failDirSync = true }
        assertTrue(StagedSettingsStore(next, NAME).write(NEW))
        assertTrue(StoreWrite.COMMITTED.committed && StoreWrite.COMMITTED_UNSYNCED_DIRECTORY.committed)
        for (result in StoreWrite.values()) {
            if (result != StoreWrite.COMMITTED && result != StoreWrite.COMMITTED_UNSYNCED_DIRECTORY) assertFalse(result.committed)
        }
    }

    @Test fun onlyPlainFileNamesAreAccepted() {
        val bad = listOf("", ".hidden", "..", "a/b", "a\\b", "a b", "naïve", "a\u0000b", "x".repeat(97), "x".repeat(90))
        for (name in bad) {
            assertThrows(name, IllegalArgumentException::class.java) { StagedSettingsStore(FakeOps(), name) }
        }
        assertEquals(STAGING, StagedSettingsStore(FakeOps(), NAME).stagingName)
    }
}
