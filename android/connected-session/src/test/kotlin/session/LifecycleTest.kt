package local.yajarvis.connected.session

import local.yajarvis.connected.state.ConnectedStateRepository
import local.yajarvis.credential.vault.CredentialVault
import local.yajarvis.remote.HttpMethod
import local.yajarvis.remote.RemoteBinding
import local.yajarvis.remote.ai.DraftResult
import local.yajarvis.remote.ai.TypedDraft
import local.yajarvis.remote.scenario.ScenarioSlot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** SE tests of the session lifecycle (YJ-184): gates, entry and leave, visibility, hung cleanup, audio, workers. */
class LifecycleTest {

    private fun draft(text: String): TypedDraft = (TypedDraft.fromAiKeyboard(text) as DraftResult.Valid).draft

    @Test
    fun everyGateIsClosedByDefaultAndNothingRemoteIsPossible() {
        val clock = FakeClock()
        val files = MemoryFiles()
        val vault = CredentialVault(files, ToyCipher(), clock, 1L)
        val repository = ConnectedStateRepository(vault)
        val writer = ManualRunner()
        val remote = ManualRunner()
        val transport = ScriptedTransport(VaultCredentialLeases(vault, repository.credentialStatusSource))
        // Even with a connected binding, the default gates give each coordinator UnavailableInBuild.
        val session = ConnectedSession(
            repository, VaultProvisioning(vault), clock, writer, remote, binding = RemoteBinding.Connected(transport)
        )
        assertEquals(SessionGates.CLOSED.toString(), session.gates.toString())
        session.start()
        writer.runAll()
        session.enter(SessionScreen.SCENARIOS)
        assertRefused(ActionRefusal.GATE_CLOSED, session.requestCatalogLoad())
        session.enter(SessionScreen.EXTERNAL_AI)
        assertRefused(ActionRefusal.GATE_CLOSED, session.previewAi(draft(PROMPT)))
        session.enter(SessionScreen.CREDENTIALS)
        assertRefused(ActionRefusal.GATE_CLOSED, session.beginCredentialEntry(YANDEX))
        val projection = session.projection()
        assertFalse(projection.scenarios.available)
        assertFalse(projection.ai.available)
        assertNull(projection.ai.consent)
        remote.runAll()
        writer.runAll()
        assertTrue(transport.calls.isEmpty())
    }

    @Test
    fun oneSliceGateOpensOnlyItsOwnSlice() {
        val rig = Rig(gates = SessionGates(transport = true, vault = true, ai = true))
        rig.saveCredential(YANDEX, TOKEN_CANARY)
        rig.session.enter(SessionScreen.SCENARIOS)
        assertRefused(ActionRefusal.GATE_CLOSED, rig.session.requestCatalogLoad())
        assertRefused(ActionRefusal.GATE_CLOSED, rig.session.previewScenario(ScenarioSlot.ONE))
        rig.readyAi()
        assertTrue(rig.projection().ai.available)
    }

    @Test
    fun nothingIsAdmittedBeforeTheRepositoryIsOpenOnTheWriter() {
        val rig = Rig(start = false)
        rig.session.enter(SessionScreen.CREDENTIALS)
        assertRefused(ActionRefusal.NOT_STARTED, rig.session.beginCredentialEntry(YANDEX))
        accepted(rig.session.start())
        assertEquals(SessionPhase.STARTING, rig.projection().phase)
        assertRefused(ActionRefusal.NOT_STARTED, rig.session.beginCredentialEntry(YANDEX))
        rig.writer.runAll()
        assertEquals(SessionPhase.READY, rig.projection().phase)
        assertEquals(Role.WRITER, rig.store.calls.first { it.first == "load" }.second)
        accepted(rig.session.beginCredentialEntry(YANDEX))
        assertRefused(ActionRefusal.STALE, rig.session.start())
    }

    @Test
    fun aRemoteRequestDuringAnAudioOperationIsRefused() {
        val rig = Rig()
        rig.saveCredential(YANDEX, TOKEN_CANARY)
        rig.session.enter(SessionScreen.SCENARIOS)
        rig.audioActive = true
        assertRefused(ActionRefusal.AUDIO_ACTIVE, rig.session.requestCatalogLoad())
        rig.audioActive = false
        accepted(rig.session.requestCatalogLoad())
        val serial = checkNotNull(rig.projection().scenarios.catalogNotice).serial
        rig.audioActive = true
        assertRefused(ActionRefusal.AUDIO_ACTIVE, rig.session.confirmCatalogLoad(serial))
        rig.remote.runAll()
        assertTrue(rig.transport.calls.isEmpty())
    }

    @Test
    fun aSecondRemoteOperationIsRefusedNotQueued() {
        val rig = Rig()
        rig.boundScenario()
        accepted(rig.session.previewScenario(ScenarioSlot.ONE))
        accepted(rig.session.launchScenario(checkNotNull(rig.projection().scenarios.card).serial))
        assertTrue(rig.session.isRemoteBusy())
        assertRefused(ActionRefusal.BUSY, rig.session.previewScenario(ScenarioSlot.ONE))
        assertRefused(ActionRefusal.BUSY, rig.session.requestCatalogLoad())
        rig.remote.runAll()
        rig.writer.runAll()
        assertFalse(rig.session.isRemoteBusy())
    }

    @Test
    fun aResultIsShownOnlyWhenEpochScreenAndFocusStillMatch() {
        val rig = Rig()
        rig.readyAi()
        accepted(rig.session.previewAi(draft(PROMPT)))
        accepted(rig.session.sendAi(checkNotNull(rig.projection().ai.preview).serial))
        // The send returns an answer, then the owner leaves before the writer publishes it.
        rig.remote.runAll()
        rig.session.leave()
        rig.writer.runAll()
        rig.session.enter(SessionScreen.EXTERNAL_AI)
        assertNull(rig.projection().ai.result)
        // The answer is not shown, but the owner is told that the text may have reached the provider.
        assertEquals(SessionText.HIDDEN_RESULT, rig.projection().warning)
        rig.session.dismissNotices()
        assertNull(rig.projection().warning)
    }

    @Test
    fun lateCompletionLatchesTimeoutWithoutTick() {
        val rig = Rig()
        rig.saveCredential(YANDEX, TOKEN_CANARY)
        rig.session.enter(SessionScreen.SCENARIOS)
        accepted(rig.session.requestCatalogLoad())
        accepted(rig.session.confirmCatalogLoad(checkNotNull(rig.projection().scenarios.catalogNotice).serial))
        rig.session.leave()
        rig.clock.now += ConnectedSession.CLEANUP_MILLIS
        rig.remote.runAll()
        rig.writer.runAll()
        assertTrue(rig.session.isRemoteClosed())
    }

    @Test
    fun editOrCancellationAfterRemoteReturnHidesAnswer() {
        for (cancel in listOf(false, true)) {
            val rig = Rig()
            rig.readyAi()
            accepted(rig.session.previewAi(draft(PROMPT)))
            val ticket = (rig.session.sendAi(checkNotNull(rig.projection().ai.preview).serial) as ActionAck.Accepted).ticket!!
            rig.remote.runAll()
            if (cancel) accepted(rig.session.cancelOperation(ticket)) else rig.session.aiDraftChanged()
            rig.writer.runAll()
            assertNull(rig.projection().ai.result)
            assertEquals(SessionText.HIDDEN_RESULT, rig.projection().warning)
        }
    }

    @Test
    fun leaveAndReentryAfterTheCatalogAdmissionDecisionSendNothingUntilANewConfirmation() {
        val rig = Rig()
        rig.saveCredential(YANDEX, TOKEN_CANARY)
        rig.session.enter(SessionScreen.SCENARIOS)
        rig.writer.runAll()
        accepted(rig.session.requestCatalogLoad())
        accepted(rig.session.confirmCatalogLoad(checkNotNull(rig.projection().scenarios.catalogNotice).serial))
        // The remote worker decided go=true; before its work the owner leaves and enters the same screen again.
        var paused = 0
        rig.session.afterRemoteAdmissionHook = {
            paused += 1
            rig.session.leave()
            rig.session.enter(SessionScreen.SCENARIOS)
        }
        rig.remote.runAll()
        rig.session.afterRemoteAdmissionHook = null
        assertEquals(1, paused)
        assertTrue(rig.transport.calls.isEmpty())
        // The old operation is still active until the writer completes it: nothing new is admitted.
        assertTrue(rig.session.isRemoteBusy())
        assertRefused(ActionRefusal.BUSY, rig.session.requestCatalogLoad())
        rig.writer.runAll()
        assertFalse(rig.session.isRemoteBusy())
        assertNull(rig.projection().scenarios.catalog)
        assertNull(rig.projection().warning)
        assertTrue(rig.transport.calls.isEmpty())
        // Only a new explicit confirmation sends, and exactly one GET.
        accepted(rig.session.requestCatalogLoad())
        accepted(rig.session.confirmCatalogLoad(checkNotNull(rig.projection().scenarios.catalogNotice).serial))
        rig.remote.runAll()
        rig.writer.runAll()
        assertEquals(1, rig.transport.sent.size)
        assertEquals(HttpMethod.GET, rig.transport.sent.single().method)
        assertTrue(rig.projection().scenarios.catalog != null)
    }

    @Test
    fun aNewPreviewBetweenRemoteReturnAndPublicationHidesTheOldAnswerAndKeepsTheNewPreview() {
        val rig = Rig()
        rig.readyAi()
        accepted(rig.session.previewAi(draft(PROMPT)))
        accepted(rig.session.sendAi(checkNotNull(rig.projection().ai.preview).serial))
        rig.remote.runAll()
        assertEquals(1, rig.transport.sent.size)
        // The remote returned the answer; the writer has not published it yet. The owner previews a new text.
        val newText = "Сколько будет три плюс три"
        accepted(rig.session.previewAi(draft(newText)))
        val fresh = checkNotNull(rig.projection().ai.preview)
        rig.writer.runAll()
        val p = rig.projection()
        assertNull(p.ai.result)
        assertEquals(fresh.serial, p.ai.preview?.serial)
        assertEquals(newText, p.ai.preview?.exactText)
        assertEquals(SessionText.HIDDEN_RESULT, p.warning)
        assertTrue(texts(p).none { it.contains(ANSWER) })
        // No additional request.
        rig.remote.runAll()
        rig.writer.runAll()
        assertEquals(1, rig.transport.sent.size)
    }

    @Test
    fun aCatalogThatArrivesAfterLeavingIsNeverShown() {
        val rig = Rig()
        rig.saveCredential(YANDEX, TOKEN_CANARY)
        rig.session.enter(SessionScreen.SCENARIOS)
        accepted(rig.session.requestCatalogLoad())
        accepted(rig.session.confirmCatalogLoad(checkNotNull(rig.projection().scenarios.catalogNotice).serial))
        rig.transport.afterConsume = { rig.session.leave() }
        rig.remote.runAll()
        rig.writer.runAll()
        rig.session.enter(SessionScreen.SCENARIOS)
        assertNull(rig.projection().scenarios.catalog)
        // A GET has no side effect, so no warning.
        assertNull(rig.projection().warning)
    }

    @Test
    fun aHungCleanupClosesRemoteOperationsUntilTheProcessEnds() {
        val rig = Rig()
        rig.saveCredential(YANDEX, TOKEN_CANARY)
        rig.session.enter(SessionScreen.SCENARIOS)
        accepted(rig.session.requestCatalogLoad())
        accepted(rig.session.confirmCatalogLoad(checkNotNull(rig.projection().scenarios.catalogNotice).serial))
        // The remote worker does not return; the owner leaves.
        rig.session.leave()
        rig.clock.now += ConnectedSession.CLEANUP_MILLIS - 1
        rig.session.tick()
        assertFalse(rig.session.isRemoteClosed())
        rig.clock.now += 1
        rig.session.tick()
        assertTrue(rig.session.isRemoteClosed())
        assertTrue(rig.projection().warning!!.contains(SessionText.REMOTE_CLOSED))
        // The late return does not reopen anything; the queued request never started.
        rig.remote.runAll()
        rig.writer.runAll()
        assertTrue(rig.transport.calls.isEmpty())
        assertFalse(rig.session.isRemoteBusy())
        assertTrue(rig.session.isRemoteClosed())
        rig.session.enter(SessionScreen.SCENARIOS)
        assertRefused(ActionRefusal.REMOTE_CLOSED, rig.session.requestCatalogLoad())
        // Local writes stay possible.
        rig.session.enter(SessionScreen.CREDENTIALS)
        accepted(rig.session.beginCredentialEntry(OPENAI_KEY))
    }

    @Test
    fun aConfirmedCleanupInTimeKeepsRemoteOperationsOpen() {
        val rig = Rig()
        rig.saveCredential(YANDEX, TOKEN_CANARY)
        rig.session.enter(SessionScreen.SCENARIOS)
        accepted(rig.session.requestCatalogLoad())
        accepted(rig.session.confirmCatalogLoad(checkNotNull(rig.projection().scenarios.catalogNotice).serial))
        rig.session.leave()
        rig.clock.now += ConnectedSession.CLEANUP_MILLIS - 1
        rig.remote.runAll()
        rig.writer.runAll()
        rig.clock.now += 10_000
        rig.session.tick()
        assertFalse(rig.session.isRemoteClosed())
        rig.session.enter(SessionScreen.SCENARIOS)
        accepted(rig.session.requestCatalogLoad())
    }

    @Test
    fun aWorkerThatRefusesFailsClosed() {
        val rig = Rig()
        rig.saveCredential(YANDEX, TOKEN_CANARY)
        rig.session.enter(SessionScreen.SCENARIOS)
        rig.writer.runAll()
        accepted(rig.session.requestCatalogLoad())
        rig.remote.accepting = false
        assertRefused(
            ActionRefusal.WORKER_UNAVAILABLE,
            rig.session.confirmCatalogLoad(checkNotNull(rig.projection().scenarios.catalogNotice).serial)
        )
        assertTrue(rig.session.isRemoteClosed())
        assertFalse(rig.session.isRemoteBusy())
        rig.writer.accepting = false
        rig.session.enter(SessionScreen.CREDENTIALS)
        accepted(rig.session.beginCredentialEntry(OPENAI_KEY))
        accepted(rig.session.acceptEntryNotice())
        accepted(rig.session.typeCredentialChar('a'))
        val buffer = checkNotNull(rig.session.entryBufferForErasureCheck())
        assertRefused(ActionRefusal.WORKER_UNAVAILABLE, rig.session.saveCredentialEntry())
        assertTrue(allZero(buffer))
    }

    @Test
    fun theRepositoryMustBeNewAndIsWrittenOnlyThroughTheWriter() {
        val rig = Rig()
        try {
            ConnectedSession(rig.repository, rig.provisioning, rig.clock, ManualRunner(), ManualRunner())
            throw AssertionError("an open repository was accepted")
        } catch (_: IllegalArgumentException) {
            // Expected.
        }
        // A repository write from a test thread without the writer role is refused by the role check.
        try {
            SessionThreads.require(Role.WRITER)
            throw AssertionError("the role check passed off the writer")
        } catch (_: IllegalStateException) {
            // Expected.
        }
    }

    @Test
    fun shutdownLeavesDiscardsAndClosesEverything() {
        val rig = Rig()
        rig.session.enter(SessionScreen.CREDENTIALS)
        accepted(rig.session.beginCredentialEntry(YANDEX))
        accepted(rig.session.acceptEntryNotice())
        accepted(rig.session.typeCredentialChar('a'))
        val buffer = checkNotNull(rig.session.entryBufferForErasureCheck())
        rig.session.shutdown()
        assertTrue(allZero(buffer))
        rig.writer.runAll()
        assertEquals(SessionPhase.SHUT_DOWN, rig.projection().phase)
        assertTrue(rig.session.isRemoteClosed())
        assertRefused(ActionRefusal.SHUT_DOWN, rig.session.enter(SessionScreen.CREDENTIALS))
    }
}
