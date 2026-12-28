package local.yajarvis.settings

import org.junit.Assert.*
import org.junit.Test

class SettingsRepositoryTest {
    @Test
    fun missingStoreGivesDefaults() {
        val repo = SettingsRepository(MemoryStore())
        assertEquals(LoadStatus.MISSING, repo.loadStatus)
        assertEquals(SettingsSnapshot.defaults(), repo.current())
    }

    @Test
    fun corruptStoreGivesDefaultsAndIsNotOverwrittenOnLoad() {
        val store = MemoryStore("garbage\n")
        val repo = SettingsRepository(store)
        assertEquals(LoadStatus.CORRUPT, repo.loadStatus)
        assertEquals(SettingsSnapshot.defaults(), repo.current())
        assertEquals(0, store.writes)
        assertEquals("garbage\n", store.text)
    }

    @Test
    fun unreadableStoreGivesDefaults() {
        val store = MemoryStore().apply { throwOnRead = true }
        val repo = SettingsRepository(store)
        assertEquals(LoadStatus.UNREADABLE, repo.loadStatus)
        assertEquals(SettingsSnapshot.defaults(), repo.current())
    }

    @Test
    fun checkedReadExceptionGivesUnreadableAndDoesNotEscape() {
        val store = MemoryStore("garbage\n").apply { throwOnRead = true; checked = true }
        val repo = SettingsRepository(store)
        assertEquals(LoadStatus.UNREADABLE, repo.loadStatus)
        assertEquals(SettingsSnapshot.defaults(), repo.current())
        assertEquals(1, store.reads)
        assertEquals(0, store.writes)
    }

    @Test
    fun checkedWriteExceptionGivesStoreFailedAndDoesNotEscape() {
        val store = MemoryStore().apply { throwOnWrite = true; checked = true }
        val repo = SettingsRepository(store)
        val result = repo.update(0, mapOf("display.digits_row" to flag(false)), Writer.WEB)
        assertEquals(UpdateResult.StoreFailed(SettingsSnapshot.defaults()), result)
        assertEquals(SettingsSnapshot.defaults(), repo.current())
        assertEquals(1, store.writes)
        assertNull(store.text)
    }

    @Test
    fun corruptStoreRefusesEveryWriteAndKeepsTheStoredText() {
        val stored = SettingsCodecTestText.valid.replace("revision=3", "revision=x")
        val store = MemoryStore(stored)
        val repo = SettingsRepository(store)
        assertEquals(LoadStatus.CORRUPT, repo.loadStatus)
        assertFalse(repo.loadStatus.allowsWrites)
        for (writer in Writer.entries) {
            val result = repo.update(0, mapOf("display.digits_row" to flag(false)), writer)
            assertEquals(writer.name, UpdateResult.StoreFailed(SettingsSnapshot.defaults()), result)
        }
        assertEquals(0, store.writes)
        assertEquals(stored, store.text)
        assertEquals(SettingsSnapshot.defaults(), repo.current())
    }

    @Test
    fun unreadableStoreRefusesEveryWriteAndNeverCallsWrite() {
        for (checked in listOf(false, true)) {
            val store = MemoryStore(SettingsCodecTestText.valid).apply { throwOnRead = true; this.checked = checked }
            val repo = SettingsRepository(store)
            assertEquals(LoadStatus.UNREADABLE, repo.loadStatus)
            store.throwOnRead = false
            for (writer in Writer.entries) {
                assertEquals(UpdateResult.StoreFailed(SettingsSnapshot.defaults()), repo.update(0, mapOf("diagnostics.tts" to flag(false)), writer))
            }
            assertEquals(0, store.writes)
            assertEquals(SettingsCodecTestText.valid, store.text)
            assertEquals("a new process reads the intact text", LoadStatus.STORED, SettingsRepository(store).loadStatus)
        }
    }

    @Test
    fun refusedLoadStillValidatesFirst() {
        val repo = SettingsRepository(MemoryStore("garbage\n"))
        assertTrue(repo.update(0, mapOf("diagnostics.tts" to flag(true)), Writer.WEB) is UpdateResult.Rejected)
        assertTrue(repo.update(5, mapOf("display.digits_row" to flag(false)), Writer.NATIVE) is UpdateResult.Stale)
        assertEquals("no-op writes nothing", UpdateResult.Applied(SettingsSnapshot.defaults(), emptyList()), repo.update(0, mapOf("diagnostics.tts" to flag(true)), Writer.NATIVE))
    }

    @Test
    fun onlyStoredAndMissingAllowWrites() {
        assertEquals(setOf(LoadStatus.STORED, LoadStatus.MISSING), LoadStatus.entries.filter { it.allowsWrites }.toSet())
        assertEquals(setOf(LoadStatus.CORRUPT, LoadStatus.UNREADABLE), LoadStatus.entries.filter { it.isReadOnly }.toSet())
    }

    @Test
    fun fileOfAnotherRegistryIsReadOnlyAndKept() {
        val defaults = SettingsCodec.encode(SettingsSnapshot.defaults())
        val texts = listOf(
            defaults + "display.future_key=true\n",
            defaults.replace("display.text_scale=normal", "display.text_scale=giant"),
            defaults.replace("revision=0", "revision=7").replace("display.digits_row=true", "display.digits_row=false") + "commands.removed=false\n"
        )
        for (text in texts) {
            val store = MemoryStore(text)
            val repo = SettingsRepository(store)
            assertEquals(text, LoadStatus.CORRUPT, repo.loadStatus)
            assertTrue(repo.isReadOnly)
            assertEquals("reads give the safe defaults", SettingsSnapshot.defaults(), repo.current())
            for (writer in Writer.entries) {
                for (patch in listOf(mapOf("display.digits_row" to flag(false)), mapOf("display.text_scale" to choice("huge")))) {
                    assertEquals(UpdateResult.StoreFailed(SettingsSnapshot.defaults()), repo.update(0, patch, writer))
                }
            }
            assertEquals("no write, no reset", 0, store.writes)
            assertEquals("the file stays byte for byte", text, store.text)
            assertEquals("a new process still sees the same file", LoadStatus.CORRUPT, SettingsRepository(store).loadStatus)
        }
        assertFalse(SettingsRepository(MemoryStore()).isReadOnly)
        assertFalse(SettingsRepository(MemoryStore(defaults)).isReadOnly)
    }

    @Test
    fun storePortHasNoResetOrDelete() {
        assertEquals(setOf("read", "write"), SettingsStore::class.java.declaredMethods.map { it.name }.toSet())
    }

    @Test
    fun revisionCeilingRefusesEachChangeAndKeepsTheText() {
        val max = SettingsSnapshot.MAX_REVISION
        val text = SettingsCodec.encode(SettingsSnapshot.defaults()).replace("revision=0\n", "revision=$max\n")
        val store = MemoryStore(text)
        val repo = SettingsRepository(store)
        assertEquals(LoadStatus.STORED, repo.loadStatus)
        assertEquals(max, repo.current().revision)
        for (writer in Writer.entries) {
            assertEquals(UpdateResult.StoreFailed(repo.current()), repo.update(max, mapOf("display.digits_row" to flag(false)), writer))
        }
        assertEquals("a no-op still applies", UpdateResult.Applied(repo.current(), emptyList()), repo.update(max, mapOf("display.digits_row" to flag(true)), Writer.NATIVE))
        assertTrue(repo.update(max - 1, mapOf("display.digits_row" to flag(false)), Writer.NATIVE) is UpdateResult.Stale)
        assertEquals(0, store.writes)
        assertEquals(text, store.text)
        assertEquals(repo.current(), SettingsCodec.decode(SettingsCodec.encode(repo.current())))
    }

    @Test
    fun lastRevisionBelowTheCeilingWritesADecodableCeiling() {
        val max = SettingsSnapshot.MAX_REVISION
        val store = MemoryStore(SettingsCodec.encode(SettingsSnapshot.defaults()).replace("revision=0\n", "revision=${max - 1}\n"))
        val repo = SettingsRepository(store)
        val result = repo.update(max - 1, mapOf("display.digits_row" to flag(false)), Writer.NATIVE)
        assertTrue(result is UpdateResult.Applied)
        assertEquals(max, repo.current().revision)
        assertEquals(1, store.writes)
        assertEquals(repo.current(), SettingsCodec.decode(store.text!!))
        assertEquals(LoadStatus.STORED, SettingsRepository(store).loadStatus)
    }

    @Test
    fun snapshotRevisionIsBoundedByTheCodec() {
        assertEquals(18, SettingsSnapshot.MAX_REVISION.toString().length)
        val full = SettingsSnapshot.defaults().asMap()
        assertEquals(SettingsSnapshot.MAX_REVISION, SettingsSnapshot(SettingsSnapshot.MAX_REVISION, full).revision)
        assertThrows(IllegalArgumentException::class.java) { SettingsSnapshot(SettingsSnapshot.MAX_REVISION + 1, full) }
        assertThrows(IllegalArgumentException::class.java) { SettingsSnapshot(Long.MAX_VALUE, full) }
        val over = SettingsCodec.encode(SettingsSnapshot.defaults()).replace("revision=0\n", "revision=${SettingsSnapshot.MAX_REVISION + 1}\n")
        assertNull(SettingsCodec.decode(over))
    }

    @Test
    fun storedTextIsLoaded() {
        val store = MemoryStore()
        val repo = SettingsRepository(store)
        val result = repo.update(0, mapOf("display.text_scale" to choice("large")), Writer.NATIVE)
        assertTrue(result is UpdateResult.Applied)
        val again = SettingsRepository(MemoryStore(store.text))
        assertEquals(LoadStatus.STORED, again.loadStatus)
        assertEquals(1L, again.current().revision)
        assertEquals("large", again.current().choice(SettingsRegistry.TEXT_SCALE))
    }

    @Test
    fun appliedUpdateBumpsRevisionAndWritesOnce() {
        val store = MemoryStore()
        val repo = SettingsRepository(store)
        val result = repo.update(0, linkedMapOf("diagnostics.tts" to flag(false), "display.digits_row" to flag(false)), Writer.WEB)
        result as UpdateResult.Applied
        assertEquals(1L, result.snapshot.revision)
        assertEquals(listOf("display.digits_row", "diagnostics.tts"), result.changed)
        assertFalse(repo.current().flag(SettingsRegistry.DIAG_TTS))
        assertFalse(repo.current().flag(SettingsRegistry.DIGITS_ROW))
        assertEquals(1, store.writes)
        assertEquals(SettingsCodec.encode(repo.current()), store.text)
    }

    @Test
    fun staleRevisionChangesNothing() {
        val store = MemoryStore()
        val repo = SettingsRepository(store)
        repo.update(0, mapOf("display.digits_row" to flag(false)), Writer.NATIVE)
        val before = repo.current()
        for (rev in listOf(0L, 2L, -1L, Long.MAX_VALUE)) {
            val result = repo.update(rev, mapOf("display.text_scale" to choice("huge")), Writer.WEB)
            assertEquals(UpdateResult.Stale(before), result)
        }
        assertEquals(before, repo.current())
        assertEquals(1, store.writes)
    }

    @Test
    fun oneBadEntryRejectsTheWholePatch() {
        val store = MemoryStore()
        val repo = SettingsRepository(store)
        val patch = linkedMapOf(
            "display.text_scale" to choice("huge"),
            "display.digits_row" to flag(false),
            "diagnostics.audio_screen" to flag(true)
        )
        val result = repo.update(0, patch, Writer.WEB)
        assertEquals(
            UpdateResult.Rejected(listOf(Rejection("diagnostics.audio_screen", RejectReason.RESTRICT_ONLY)), SettingsSnapshot.defaults()),
            result
        )
        assertEquals(SettingsSnapshot.defaults(), repo.current())
        assertEquals(0, store.writes)
    }

    @Test
    fun rejectionWinsOverStaleRevision() {
        val repo = SettingsRepository(MemoryStore())
        val result = repo.update(7, mapOf("nope" to flag(true)), Writer.WEB)
        assertTrue(result is UpdateResult.Rejected)
    }

    @Test
    fun nativeCanTurnDiagnosticsBackOn() {
        val repo = SettingsRepository(MemoryStore())
        repo.update(0, mapOf("diagnostics.background_probe" to flag(false)), Writer.WEB)
        val result = repo.update(1, mapOf("diagnostics.background_probe" to flag(true)), Writer.NATIVE)
        assertTrue(result is UpdateResult.Applied)
        assertTrue(repo.current().flag(SettingsRegistry.DIAG_BACKGROUND_PROBE))
        assertEquals(2L, repo.current().revision)
    }

    @Test
    fun noOpPatchKeepsRevisionAndDoesNotWrite() {
        val store = MemoryStore()
        val repo = SettingsRepository(store)
        val result = repo.update(0, mapOf("display.text_scale" to choice("normal"), "diagnostics.tts" to flag(true)), Writer.NATIVE)
        assertEquals(UpdateResult.Applied(SettingsSnapshot.defaults(), emptyList()), result)
        assertEquals(0, store.writes)
        val webNoOp = repo.update(0, mapOf("diagnostics.tts" to flag(true)), Writer.WEB)
        assertTrue("web may not set true even as a no-op", webNoOp is UpdateResult.Rejected)
    }

    @Test
    fun storeFailureChangesNothing() {
        for (throwing in listOf(false, true)) {
            val store = MemoryStore().apply { if (throwing) throwOnWrite = true else failWrites = true }
            val repo = SettingsRepository(store)
            val result = repo.update(0, mapOf("display.digits_row" to flag(false)), Writer.NATIVE)
            assertEquals(UpdateResult.StoreFailed(SettingsSnapshot.defaults()), result)
            assertEquals(SettingsSnapshot.defaults(), repo.current())
            assertNull(store.text)
            store.failWrites = false
            store.throwOnWrite = false
            assertTrue(repo.update(0, mapOf("display.digits_row" to flag(false)), Writer.NATIVE) is UpdateResult.Applied)
        }
    }

    @Test
    fun concurrentWritersWithTheSameRevisionGetExactlyOneApply() {
        val repo = SettingsRepository(MemoryStore())
        val results = java.util.Collections.synchronizedList(ArrayList<UpdateResult>())
        val threads = (0 until 8).map { i ->
            Thread { results += repo.update(0, mapOf("display.answer_seconds" to choice(if (i % 2 == 0) "5" else "30")), Writer.WEB) }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertEquals(1, results.count { it is UpdateResult.Applied && it.changed.isNotEmpty() })
        assertEquals(1L, repo.current().revision)
    }
}
