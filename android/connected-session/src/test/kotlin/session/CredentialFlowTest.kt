package local.yajarvis.connected.session

import local.yajarvis.credential.vault.KeyCleanup
import local.yajarvis.credential.vault.WriteOutcome
import local.yajarvis.remote.CredentialStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** SE tests of the credential entry: buffer, writer, vault failures, revocation and key cleanup (YJ-184). */
class CredentialFlowTest {

    @Test
    fun aSaveStagesAndCommitsOnlyOnTheWriterErasesEveryBufferAndSendsNothing() {
        val rig = Rig()
        rig.session.enter(SessionScreen.CREDENTIALS)
        accepted(rig.session.beginCredentialEntry(YANDEX))
        // The notice comes first; no key press is taken before it.
        assertRefused(ActionRefusal.INVALID_INPUT, rig.session.typeCredentialChar('a'))
        accepted(rig.session.acceptEntryNotice())
        for (c in TOKEN_CANARY) accepted(rig.session.typeCredentialChar(c))
        val buffer = checkNotNull(rig.session.entryBufferForErasureCheck())
        assertEquals(TOKEN_CANARY.length, rig.projection().entry?.length)

        val writesBefore = rig.store.calls.size
        accepted(rig.session.saveCredentialEntry())
        // The main-thread buffer is erased at once; the store is not touched before the writer runs.
        assertTrue(allZero(buffer))
        assertNull(rig.projection().entry)
        assertEquals(writesBefore, rig.store.calls.size)
        assertEquals(CredentialStatus.MISSING, rig.state(YANDEX).status)

        rig.writer.runAll()
        assertEquals(CredentialStatus.CONFIGURED_UNVERIFIED, rig.state(YANDEX).status)
        // The copy that the writer staged is erased after the stage.
        assertTrue(rig.provisioning.secrets.all { allZero(it) })
        // Every store and vault call ran on the writer.
        assertTrue(rig.store.calls.all { it.second == Role.WRITER })
        assertTrue(rig.provisioning.roles.all { it == Role.WRITER })
        // No request follows a save.
        assertTrue(rig.transport.calls.isEmpty())
        assertTrue(rig.projection().notice!!.contains(SessionText.NO_REQUEST_AFTER_SAVE))
    }

    @Test
    fun queuedSaveIsCancelledByLeaveShutdownOrIdleTimeout() {
        for (mode in 0..2) {
            val rig = Rig()
            rig.session.enter(SessionScreen.CREDENTIALS)
            accepted(rig.session.beginCredentialEntry(YANDEX))
            accepted(rig.session.acceptEntryNotice())
            for (c in TOKEN_CANARY) accepted(rig.session.typeCredentialChar(c))
            accepted(rig.session.saveCredentialEntry())
            when (mode) {
                0 -> rig.session.leave()
                1 -> rig.session.shutdown()
                else -> { rig.clock.now += CredentialEntry.IDLE_MILLIS; rig.session.tick() }
            }
            rig.writer.runAll()
            assertEquals(CredentialStatus.MISSING, rig.state(YANDEX).status)
            assertTrue(rig.provisioning.secrets.isEmpty())
        }
    }

    @Test
    fun onlyTheEmbeddedAlphabetAndAtMost512CharactersAreAccepted() {
        val rig = Rig()
        rig.session.enter(SessionScreen.CREDENTIALS)
        accepted(rig.session.beginCredentialEntry(OPENAI_KEY))
        accepted(rig.session.acceptEntryNotice())
        for (c in listOf(' ', '/', '+', '=', 'ж', '\n')) assertRefused(ActionRefusal.INVALID_INPUT, rig.session.typeCredentialChar(c))
        repeat(CredentialEntry.MAX_LENGTH) { accepted(rig.session.typeCredentialChar('a')) }
        assertRefused(ActionRefusal.INVALID_INPUT, rig.session.typeCredentialChar('a'))
        accepted(rig.session.deleteCredentialChar())
        assertEquals(CredentialEntry.MAX_LENGTH - 1, rig.projection().entry?.length)
        // An empty entry cannot be saved.
        rig.session.cancelCredentialEntry()
        accepted(rig.session.beginCredentialEntry(OPENAI_KEY))
        accepted(rig.session.acceptEntryNotice())
        assertRefused(ActionRefusal.INVALID_INPUT, rig.session.saveCredentialEntry())
    }

    @Test
    fun aReplacementNeedsASecondConfirmationThatNamesItsEffect() {
        val rig = Rig()
        rig.saveCredential(YANDEX, TOKEN_CANARY)
        val first = rig.state(YANDEX).generation
        rig.session.enter(SessionScreen.CREDENTIALS)
        accepted(rig.session.beginCredentialEntry(YANDEX))
        accepted(rig.session.acceptEntryNotice())
        for (c in NEW_TOKEN_CANARY) accepted(rig.session.typeCredentialChar(c))
        accepted(rig.session.saveCredentialEntry())
        val entry = checkNotNull(rig.projection().entry)
        assertEquals(EntryStep.CONFIRM_REPLACE, entry.step)
        assertTrue(entry.effectText!!.contains("привязки сценариев"))
        rig.writer.runAll()
        // Nothing changed before the confirmation.
        assertEquals(first, rig.state(YANDEX).generation)
        accepted(rig.session.confirmCredentialReplacement())
        rig.writer.runAll()
        assertTrue(rig.state(YANDEX).generation > first)
        assertTrue(rig.slot(YANDEX).revocationText!!.contains(SessionText.LOGICAL_REVOCATION))
    }

    @Test
    fun leavingErasesTheBufferAndDiscardsEveryStage() {
        val rig = Rig()
        rig.session.enter(SessionScreen.CREDENTIALS)
        accepted(rig.session.beginCredentialEntry(YANDEX))
        accepted(rig.session.acceptEntryNotice())
        for (c in TOKEN_CANARY) accepted(rig.session.typeCredentialChar(c))
        val buffer = checkNotNull(rig.session.entryBufferForErasureCheck())
        val discards = rig.provisioning.discards
        rig.session.leave()
        assertTrue(allZero(buffer))
        assertNull(rig.projection().entry)
        rig.writer.runAll()
        assertTrue(rig.provisioning.discards > discards)
        assertEquals(CredentialStatus.MISSING, rig.state(YANDEX).status)
        // The keyboard is refused off screen.
        assertRefused(ActionRefusal.NOT_ON_SCREEN, rig.session.beginCredentialEntry(YANDEX))
    }

    @Test
    fun anIdleEntryIsErasedAfter120Seconds() {
        val rig = Rig()
        rig.session.enter(SessionScreen.CREDENTIALS)
        accepted(rig.session.beginCredentialEntry(YANDEX))
        accepted(rig.session.acceptEntryNotice())
        accepted(rig.session.typeCredentialChar('a'))
        val buffer = checkNotNull(rig.session.entryBufferForErasureCheck())
        rig.clock.now += CredentialEntry.IDLE_MILLIS - 1
        rig.session.tick()
        assertNotNull(rig.projection().entry)
        rig.clock.now += 1
        rig.session.tick()
        assertNull(rig.projection().entry)
        assertTrue(allZero(buffer))
        assertEquals(SessionText.IDLE_ERASED, rig.projection().notice)
        // A key press after the idle limit is refused too, also without a tick.
        accepted(rig.session.beginCredentialEntry(YANDEX))
        accepted(rig.session.acceptEntryNotice())
        rig.clock.now += CredentialEntry.IDLE_MILLIS
        assertRefused(ActionRefusal.STALE, rig.session.typeCredentialChar('a'))
        assertNull(rig.projection().entry)
    }

    @Test
    fun theYandexEntryShowsTheOwnerPilotNoticeWithScopesAndNoInheritedAuthorization() {
        val rig = Rig()
        rig.session.enter(SessionScreen.CREDENTIALS)
        accepted(rig.session.beginCredentialEntry(YANDEX))
        val notice = checkNotNull(rig.projection().entry).noticeText
        for (part in listOf("тестовый OAuth-токен владельца", "не вход в Алису", "не доступ, унаследованный от колонки",
            "iot:view", "iot:control", "тремя", "нет общего секрета", "api.iot.yandex.net")) {
            assertTrue("missing: $part", notice.contains(part))
        }
        assertEquals("api.iot.yandex.net", rig.slot(YANDEX).host)
    }

    @Test
    fun aStageRefusalOfTheVaultChangesNothingAndErasesTheCopy() {
        val rig = Rig()
        rig.provisioning.refuseStage = true
        rig.saveCredential(YANDEX, TOKEN_CANARY)
        assertEquals(CredentialStatus.MISSING, rig.state(YANDEX).status)
        assertEquals(SessionText.STAGE_REFUSED, rig.projection().notice)
        assertTrue(rig.provisioning.secrets.single().let { allZero(it) })
        assertTrue(rig.provisioning.discards > 0)
    }

    @Test
    fun anUncertainFenceFailsClosedClearsTheStageAndBlocksTheSlotUntilRestart() {
        val rig = Rig()
        rig.files.fenceOutcome = WriteOutcome.UNCERTAIN
        rig.saveCredential(YANDEX, TOKEN_CANARY)
        val slot = rig.slot(YANDEX)
        assertTrue(slot.floorUnknown)
        assertEquals(CredentialStatus.STORAGE_UNAVAILABLE, slot.status)
        assertFalse(slot.canEnter)
        assertTrue(rig.projection().notice!!.startsWith("Результат неизвестен"))
        // The stage is gone in the vault, and the slot refuses a new entry.
        val stage = rig.provisioning.stages.single()
        assertFalse(rig.vault.holdsStage(stage))
        assertRefused(ActionRefusal.SLOT_BLOCKED, rig.session.beginCredentialEntry(YANDEX))
        assertTrue(rig.transport.calls.isEmpty())
    }

    @Test
    fun aFailedValueCommitIsResultUnknownAndTheOldValueIsNeverLeasedAgain() {
        val rig = Rig()
        rig.saveCredential(YANDEX, TOKEN_CANARY)
        val old = rig.state(YANDEX).generation
        rig.files.valueOutcome = WriteOutcome.NOT_APPLIED
        rig.saveCredential(YANDEX, NEW_TOKEN_CANARY)
        assertTrue(rig.projection().notice!!.startsWith("Результат неизвестен"))
        assertEquals(CredentialStatus.STORAGE_UNAVAILABLE, rig.state(YANDEX).status)
        assertNull(rig.leases.leaseIfGeneration(YANDEX, old))
        assertNull(rig.vault.leaseIfGeneration(YANDEX, old))
    }

    @Test
    fun anUnreadableStoreKeepsEveryWriteAndEveryRemoteOperationClosed() {
        val files = MemoryFiles()
        files.unreadable += "vault.ready"
        val rig = Rig(files = files)
        assertEquals(SessionPhase.STORAGE_UNAVAILABLE, rig.projection().phase)
        rig.session.enter(SessionScreen.CREDENTIALS)
        assertRefused(ActionRefusal.STORAGE_UNAVAILABLE, rig.session.beginCredentialEntry(YANDEX))
        rig.session.enter(SessionScreen.SCENARIOS)
        assertRefused(ActionRefusal.STORAGE_UNAVAILABLE, rig.session.requestCatalogLoad())
        assertTrue(rig.projection().credentials.none { it.canEnter })
    }

    @Test
    fun aRemovalNeedsConfirmationAndStatesLogicalRevocationApartFromKeyCleanup() {
        val rig = Rig()
        rig.saveCredential(OPENAI_KEY, KEY_CANARY)
        rig.session.enter(SessionScreen.CREDENTIALS)
        accepted(rig.session.requestCredentialRemoval(OPENAI_KEY))
        assertTrue(rig.projection().removal!!.effectText.contains("отозвано логически"))
        assertEquals(CredentialStatus.CONFIGURED_UNVERIFIED, rig.state(OPENAI_KEY).status)
        accepted(rig.session.confirmCredentialRemoval(OPENAI_KEY))
        rig.writer.runAll()
        val slot = rig.slot(OPENAI_KEY)
        assertEquals(CredentialStatus.MISSING, slot.status)
        assertEquals(KeyCleanup.CLEAN, slot.keyCleanup)
        val text = slot.revocationText!!
        assertTrue(text.contains(SessionText.LOGICAL_REVOCATION))
        assertTrue(text.contains("Физическое стирание с носителя не утверждается"))
        assertFalse(text.contains("уничтожен"))
    }

    @Test
    fun aPendingKeyCleanupIsDisclosedAndRetriedOnlyByAnExplicitBoundedAction() {
        val rig = Rig()
        rig.saveCredential(OPENAI_KEY, KEY_CANARY)
        rig.cipher.destroyThrows = true
        rig.session.enter(SessionScreen.CREDENTIALS)
        accepted(rig.session.requestCredentialRemoval(OPENAI_KEY))
        accepted(rig.session.confirmCredentialRemoval(OPENAI_KEY))
        rig.writer.runAll()
        val slot = rig.slot(OPENAI_KEY)
        assertEquals(CredentialStatus.MISSING, slot.status)
        assertEquals(KeyCleanup.PENDING, slot.keyCleanup)
        assertTrue(slot.revocationText!!.contains(SessionText.LOGICAL_REVOCATION))
        assertTrue(slot.revocationText!!.contains("не подтверждено"))
        assertTrue(slot.canRetryCleanup)

        // No automatic retry: ticks, screens and time do not delete keys.
        val calls = rig.cipher.destroyCalls
        repeat(5) {
            rig.clock.now += 60_000
            rig.session.tick()
            rig.session.leave()
            rig.session.enter(SessionScreen.CREDENTIALS)
            rig.writer.runAll()
        }
        assertEquals(calls, rig.cipher.destroyCalls)
        assertEquals(0, rig.provisioning.retries)

        // One explicit retry is one key store attempt, on the writer.
        accepted(rig.session.retryKeyCleanup(OPENAI_KEY))
        rig.writer.runAll()
        assertEquals(1, rig.provisioning.retries)
        assertEquals(KeyCleanup.PENDING, rig.slot(OPENAI_KEY).keyCleanup)
        rig.cipher.destroyThrows = false
        accepted(rig.session.retryKeyCleanup(OPENAI_KEY))
        rig.writer.runAll()
        assertEquals(KeyCleanup.CLEAN, rig.slot(OPENAI_KEY).keyCleanup)
        assertRefused(ActionRefusal.INVALID_INPUT, rig.session.retryKeyCleanup(OPENAI_KEY))
    }

    @Test
    fun theWriterQueueIsBoundedForOwnerActions() {
        val rig = Rig()
        rig.saveCredential(YANDEX, TOKEN_CANARY)
        rig.saveCredential(OPENAI_KEY, KEY_CANARY)
        rig.session.enter(SessionScreen.CREDENTIALS)
        rig.writer.runAll()
        repeat(ConnectedSession.MAX_PENDING_WRITES) {
            accepted(rig.session.requestCredentialRemoval(if (it % 2 == 0) YANDEX else OPENAI_KEY))
            accepted(rig.session.confirmCredentialRemoval(if (it % 2 == 0) YANDEX else OPENAI_KEY))
        }
        accepted(rig.session.requestCredentialRemoval(YANDEX))
        assertRefused(ActionRefusal.QUEUE_FULL, rig.session.confirmCredentialRemoval(YANDEX))
        rig.writer.runAll()
        assertEquals(CredentialStatus.MISSING, rig.state(YANDEX).status)
    }

    @Test
    fun credentialEntryStaysClosedWhileTransportOrVaultIsClosed() {
        for (gates in listOf(SessionGates.CLOSED, SessionGates(transport = true), SessionGates(vault = true, yandex = true, ai = true))) {
            val rig = Rig(gates = gates)
            rig.session.enter(SessionScreen.CREDENTIALS)
            assertRefused(ActionRefusal.GATE_CLOSED, rig.session.beginCredentialEntry(YANDEX))
            assertTrue(rig.projection().credentials.none { it.canEnter || it.canRemove })
        }
    }
}
