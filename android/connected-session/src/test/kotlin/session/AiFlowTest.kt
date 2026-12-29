package local.yajarvis.connected.session

import local.yajarvis.remote.CredentialStatus
import local.yajarvis.remote.ai.AiProvider
import local.yajarvis.remote.ai.AiText
import local.yajarvis.remote.ai.DraftResult
import local.yajarvis.remote.ai.TypedDraft
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** SE tests of the external AI flow (YJ-184): reviewed profile, consent, exact preview, separate send, text only. */
class AiFlowTest {

    private fun draft(text: String): TypedDraft = (TypedDraft.fromAiKeyboard(text) as DraftResult.Valid).draft

    @Test
    fun consentIsOffAtStartAndAfterAProviderChange() {
        val rig = Rig()
        rig.session.enter(SessionScreen.EXTERNAL_AI)
        val consent = checkNotNull(rig.projection().ai.consent)
        assertFalse(consent.granted)
        assertTrue(consent.text.contains("api.openai.com"))
        assertTrue(consent.text.contains("точный текст"))
        rig.readyAi()
        assertTrue(rig.projection().ai.consent!!.granted)
        accepted(rig.session.selectAiModel(AiProvider.GEMINI, null))
        rig.writer.runAll()
        val moved = checkNotNull(rig.projection().ai.consent)
        assertFalse(moved.granted)
        assertEquals(AiProvider.GEMINI, moved.prompt.provider)
        assertTrue(moved.text.contains("generativelanguage.googleapis.com"))
    }

    @Test
    fun onlyReviewedProfilesAreOffered() {
        val rig = Rig()
        rig.session.enter(SessionScreen.EXTERNAL_AI)
        val providers = rig.projection().ai.providers
        assertEquals(AiProvider.entries.toList(), providers.map { it.provider })
        assertTrue(providers.all { it.profiles.size == 1 })
        accepted(rig.session.selectAiModel(AiProvider.OPENAI, "gpt-4-free-text"))
        rig.writer.runAll()
        assertTrue(rig.projection().notice!!.contains("не проверена"))
    }

    @Test
    fun aSendNeedsThePreviewAndASeparateConfirmationAndSendsTheExactTextOnly() {
        val rig = Rig()
        rig.readyAi()
        accepted(rig.session.previewAi(draft("  $PROMPT  ")))
        val preview = checkNotNull(rig.projection().ai.preview)
        assertEquals(PROMPT, preview.exactText)
        assertEquals("api.openai.com", preview.host)
        assertTrue(preview.sendable)
        assertEquals(AiText.sendButton(AiProvider.OPENAI), preview.sendLabel)
        rig.remote.runAll()
        assertTrue("a preview alone sends nothing", rig.transport.calls.isEmpty())

        val ticket = checkNotNull(accepted(rig.session.sendAi(preview.serial)))
        assertEquals(OperationKind.AI_SEND, ticket.kind)
        assertRefused(ActionRefusal.STALE, rig.session.sendAi(preview.serial))
        rig.remote.runAll()
        rig.writer.runAll()
        val sent = rig.transport.sent.single()
        assertEquals("/v1/responses", sent.path)
        assertEquals(KEY_CANARY, sent.secret)
        assertTrue(sent.body.contains("\"input\":\"$PROMPT\""))
        val result = checkNotNull(rig.projection().ai.result)
        assertTrue(result.isAnswer)
        assertEquals(ANSWER, result.text)
        // No history: leaving drops the answer.
        rig.session.leave()
        rig.session.enter(SessionScreen.EXTERNAL_AI)
        assertNull(rig.projection().ai.result)
    }

    @Test
    fun anEditDropsThePreviewAndTheApproval() {
        val rig = Rig()
        rig.readyAi()
        accepted(rig.session.previewAi(draft(PROMPT)))
        val serial = checkNotNull(rig.projection().ai.preview).serial
        rig.session.aiDraftChanged()
        assertNull(rig.projection().ai.preview)
        assertRefused(ActionRefusal.STALE, rig.session.sendAi(serial))
        assertTrue(rig.transport.calls.isEmpty())
    }

    @Test
    fun withoutConsentThePreviewIsBlockedAndNothingIsSent() {
        val rig = Rig()
        rig.readyAi()
        accepted(rig.session.revokeAiConsent())
        rig.writer.runAll()
        accepted(rig.session.previewAi(draft(PROMPT)))
        val preview = checkNotNull(rig.projection().ai.preview)
        assertFalse(preview.sendable)
        assertEquals(AiText.block(local.yajarvis.remote.ai.AiBlock.DISABLED), preview.blockedText)
        assertRefused(ActionRefusal.DECLINED, rig.session.sendAi(preview.serial))
        rig.remote.runAll()
        assertTrue(rig.transport.calls.isEmpty())
    }

    @Test
    fun aRejectedKeyIsReportedAfterTheOutcomeAndBlocksTheNextSend() {
        val rig = Rig()
        rig.readyAi()
        rig.transport.status = { 401 }
        accepted(rig.session.previewAi(draft(PROMPT)))
        accepted(rig.session.sendAi(checkNotNull(rig.projection().ai.preview).serial))
        rig.remote.runAll()
        assertEquals(CredentialStatus.CONFIGURED_UNVERIFIED, rig.state(OPENAI_KEY).status)
        rig.writer.runAll()
        assertEquals(CredentialStatus.REJECTED, rig.state(OPENAI_KEY).status)
        // The result says "rejected", not "cancelled": the report came after the outcome.
        assertEquals(AiText.outcome(local.yajarvis.remote.ai.AiOutcome.AuthenticationRejected), rig.projection().ai.result?.text)
        accepted(rig.session.previewAi(draft(PROMPT)))
        assertFalse(checkNotNull(rig.projection().ai.preview).sendable)
    }

    @Test
    fun stopWaitingBeforeTheSendBoundaryWritesNothing() {
        val rig = Rig()
        rig.readyAi()
        accepted(rig.session.previewAi(draft(PROMPT)))
        val ticket = checkNotNull(accepted(rig.session.sendAi(checkNotNull(rig.projection().ai.preview).serial)))
        rig.transport.beforeConsume = { accepted(rig.session.cancelOperation(ticket)) }
        rig.remote.runAll()
        rig.writer.runAll()
        assertTrue(rig.transport.sent.isEmpty())
        assertEquals("Отправка отменена. Текст не отправлен", rig.projection().ai.result?.text)
        assertNull(rig.projection().warning)
        // The screen is usable again.
        accepted(rig.session.previewAi(draft(PROMPT)))
        assertTrue(checkNotNull(rig.projection().ai.preview).sendable)
    }

    @Test
    fun stopWaitingAfterTheSendBoundaryIsReportedAsMayHaveReachedTheProvider() {
        val rig = Rig()
        rig.readyAi()
        accepted(rig.session.previewAi(draft(PROMPT)))
        val ticket = checkNotNull(accepted(rig.session.sendAi(checkNotNull(rig.projection().ai.preview).serial)))
        rig.transport.afterConsume = { accepted(rig.session.cancelOperation(ticket)) }
        rig.remote.runAll()
        rig.writer.runAll()
        assertEquals(1, rig.transport.sent.size)
        val result = checkNotNull(rig.projection().ai.result)
        assertFalse(result.isAnswer)
        assertTrue(result.text.contains("мог получить текст"))
    }

    @Test
    fun aCancelOfAQueuedSendStartsNothing() {
        val rig = Rig()
        rig.readyAi()
        accepted(rig.session.previewAi(draft(PROMPT)))
        val ticket = checkNotNull(accepted(rig.session.sendAi(checkNotNull(rig.projection().ai.preview).serial)))
        accepted(rig.session.cancelOperation(ticket))
        assertNotNull(rig.projection().operation)
        assertTrue(rig.projection().operation!!.cancelRequested)
        rig.remote.runAll()
        rig.writer.runAll()
        assertTrue(rig.transport.calls.isEmpty())
        assertEquals(SessionText.NOT_STARTED, rig.projection().ai.result?.text)
        assertRefused(ActionRefusal.STALE, rig.session.cancelOperation(ticket))
    }
}
