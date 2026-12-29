package local.yajarvis.connected.session

import local.yajarvis.connected.state.MutationReceipt
import local.yajarvis.remote.CredentialStatus
import local.yajarvis.remote.HttpMethod
import local.yajarvis.remote.scenario.ScenarioSlot
import local.yajarvis.remote.scenario.ScenarioText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** SE tests of the Yandex scenario flow (YJ-184): explicit catalog GET, allowlist, 30 s card, GET then one POST. */
class ScenarioFlowTest {

    @Test
    fun theCatalogGetNeedsTheNoticeAndAnExplicitConfirmationAndLaunchesNothing() {
        val rig = Rig()
        rig.saveCredential(YANDEX, TOKEN_CANARY)
        rig.session.enter(SessionScreen.SCENARIOS)
        accepted(rig.session.requestCatalogLoad())
        val notice = checkNotNull(rig.projection().scenarios.catalogNotice)
        assertEquals(SessionText.CATALOG_NOTICE, notice.text)
        rig.remote.runAll()
        assertTrue("a notice alone sends nothing", rig.transport.calls.isEmpty())
        assertRefused(ActionRefusal.STALE, rig.session.confirmCatalogLoad(notice.serial + 1))

        val ticket = checkNotNull(accepted(rig.session.confirmCatalogLoad(notice.serial)))
        assertEquals(OperationKind.CATALOG_LOAD, ticket.kind)
        assertTrue(rig.projection().remoteBusy)
        rig.remote.runAll()
        rig.writer.runAll()
        assertEquals(listOf("GET /v1.0/user/info"), rig.transport.sentPaths())
        assertTrue(rig.transport.roles.all { it == Role.REMOTE })
        val catalog = checkNotNull(rig.projection().scenarios.catalog)
        assertEquals(5, catalog.entries.size)
        assertFalse(rig.projection().remoteBusy)
        // The token went once, with its exact generation; no POST followed.
        assertEquals(TOKEN_CANARY, rig.transport.sent.single().secret)
        assertEquals(rig.state(YANDEX).generation, rig.transport.sent.single().generation)
    }

    @Test
    fun onlyActiveEntriesBindAndThereAreAtMostThreeSlots() {
        val rig = Rig()
        rig.saveCredential(YANDEX, TOKEN_CANARY)
        val catalog = rig.loadCatalog()
        val inactive = catalog.entries.single { !it.active }.index
        assertRefused(ActionRefusal.INVALID_INPUT, rig.session.bindScenario(ScenarioSlot.ONE, catalog.serial, inactive))
        assertRefused(ActionRefusal.INVALID_INPUT, rig.session.bindScenario(ScenarioSlot.ONE, catalog.serial, 99))
        assertRefused(ActionRefusal.STALE, rig.session.bindScenario(ScenarioSlot.ONE, catalog.serial + 1, 0))
        for ((i, slot) in ScenarioSlot.entries.withIndex()) accepted(rig.session.bindScenario(slot, catalog.serial, i))
        rig.writer.runAll()
        assertEquals(3, rig.projection().scenarios.bindings.size)
        assertEquals(3, ScenarioSlot.entries.size)
        // A duplicate ID is refused by the allowlist.
        accepted(rig.session.bindScenario(ScenarioSlot.ONE, catalog.serial, 1))
        rig.writer.runAll()
        assertTrue(rig.projection().notice!!.contains("нельзя привязать"))
        accepted(rig.session.unbindScenario(ScenarioSlot.TWO))
        accepted(rig.session.clearScenarios())
        rig.writer.runAll()
        assertTrue(rig.projection().scenarios.bindings.isEmpty())
        assertEquals(listOf("GET /v1.0/user/info"), rig.transport.sentPaths())
    }

    @Test
    fun aLaunchSendsOneCheckGetThenAtMostOnePostAndTheCardWorksOnce() {
        val rig = Rig()
        rig.boundScenario()
        accepted(rig.session.previewScenario(ScenarioSlot.ONE))
        val card = checkNotNull(rig.projection().scenarios.card)
        assertEquals("scn-light", card.id)
        assertEquals(SessionText.CHECK_TEXT, card.checkText)
        assertEquals(ScenarioText.CONFIRM_BUTTON, card.buttonLabel)
        val before = rig.transport.sent.size
        val ticket = checkNotNull(accepted(rig.session.launchScenario(card.serial)))
        assertEquals(OperationKind.SCENARIO_LAUNCH, ticket.kind)
        assertRefused(ActionRefusal.STALE, rig.session.launchScenario(card.serial))
        rig.remote.runAll()
        rig.writer.runAll()
        assertEquals(listOf("GET /v1.0/user/info", "POST /v1.0/scenarios/scn-light/actions"), rig.transport.sentPaths().drop(before))
        assertEquals(ScenarioText.ACCEPTED, rig.projection().scenarios.result)
        // The card was consumed: a second tap sends nothing.
        assertRefused(ActionRefusal.STALE, rig.session.launchScenario(card.serial))
        rig.remote.runAll()
        assertEquals(before + 2, rig.transport.sent.size)
    }

    @Test
    fun aCardExpiresAfter30SecondsAndSendsNothing() {
        val rig = Rig()
        rig.boundScenario()
        accepted(rig.session.previewScenario(ScenarioSlot.ONE))
        val card = checkNotNull(rig.projection().scenarios.card)
        assertEquals(ConnectedSession.CARD_MILLIS, card.remainingMillis)
        val before = rig.transport.calls.size
        rig.clock.now += ConnectedSession.CARD_MILLIS - 1
        assertNotNull(rig.projection().scenarios.card)
        rig.clock.now += 1
        assertNull(rig.projection().scenarios.card)
        assertRefused(ActionRefusal.EXPIRED, rig.session.launchScenario(card.serial))
        rig.remote.runAll()
        assertEquals(before, rig.transport.calls.size)
        assertEquals(ScenarioText.refusal(local.yajarvis.remote.scenario.ScenarioRefusal.EXPIRED), rig.projection().scenarios.result)
    }

    @Test
    fun aFailedCheckGetStopsThePostAndUnbindsAMissingScenario() {
        val rig = Rig()
        rig.boundScenario()
        rig.transport.catalog = CATALOG_LIGHT_OFF_JSON
        accepted(rig.session.previewScenario(ScenarioSlot.ONE))
        accepted(rig.session.launchScenario(checkNotNull(rig.projection().scenarios.card).serial))
        rig.remote.runAll()
        rig.writer.runAll()
        assertTrue(rig.transport.sent.none { it.method == HttpMethod.POST })
        assertTrue(rig.projection().scenarios.result!!.contains("выключен"))

        // The scenario is gone from the account: the slot is unbound after the outcome, on the writer.
        rig.transport.catalog = """{"status":"ok","scenarios":[]}"""
        accepted(rig.session.previewScenario(ScenarioSlot.ONE))
        accepted(rig.session.launchScenario(checkNotNull(rig.projection().scenarios.card).serial))
        rig.remote.runAll()
        assertEquals(1, rig.projection().scenarios.bindings.size)
        rig.writer.runAll()
        assertTrue(rig.projection().scenarios.bindings.isEmpty())
        assertTrue(rig.transport.sent.none { it.method == HttpMethod.POST })
    }

    @Test
    fun aRejectionIsReportedAfterTheOutcomeOnTheWriterWithTheExactGeneration() {
        val rig = Rig()
        rig.saveCredential(YANDEX, TOKEN_CANARY)
        val generation = rig.state(YANDEX).generation
        rig.transport.status = { 401 }
        var statusInsideSend: CredentialStatus? = null
        rig.transport.afterConsume = { statusInsideSend = rig.state(YANDEX).status }
        rig.session.enter(SessionScreen.SCENARIOS)
        accepted(rig.session.requestCatalogLoad())
        accepted(rig.session.confirmCatalogLoad(checkNotNull(rig.projection().scenarios.catalogNotice).serial))
        rig.remote.runAll()
        // Not reported inside the send, and not yet after it: the report waits for the writer.
        assertEquals(CredentialStatus.CONFIGURED_UNVERIFIED, statusInsideSend)
        assertEquals(CredentialStatus.CONFIGURED_UNVERIFIED, rig.state(YANDEX).status)
        // The operation stays active until the report is complete: no next operation is admitted.
        assertTrue(rig.projection().remoteBusy)
        assertRefused(ActionRefusal.BUSY, rig.session.requestCatalogLoad())
        rig.writer.runAll()
        assertEquals(CredentialStatus.REJECTED, rig.state(YANDEX).status)
        assertTrue(rig.state(YANDEX).generation > generation)
        assertFalse(rig.projection().remoteBusy)
        assertTrue(rig.store.calls.all { it.second == Role.WRITER })
        assertTrue(rig.slot(YANDEX).revocationText!!.contains(SessionText.LOGICAL_REVOCATION))
    }

    @Test
    fun aLateRejectionOfAnOlderTokenNeverMarksTheNewerOne() {
        val rig = Rig()
        rig.saveCredential(YANDEX, TOKEN_CANARY)
        rig.transport.status = { 401 }
        // A replacement on the writer while the GET is in flight (after its send boundary).
        rig.transport.afterConsume = {
            SessionThreads.runAs(Role.WRITER) {
                val stage = checkNotNull(rig.vault.stage(YANDEX, NEW_TOKEN_CANARY.toCharArray()))
                assertTrue(rig.repository.replaceCredential(stage) is MutationReceipt.Applied)
            }
        }
        rig.session.enter(SessionScreen.SCENARIOS)
        accepted(rig.session.requestCatalogLoad())
        accepted(rig.session.confirmCatalogLoad(checkNotNull(rig.projection().scenarios.catalogNotice).serial))
        rig.remote.runAll()
        rig.writer.runAll()
        assertEquals(CredentialStatus.CONFIGURED_UNVERIFIED, rig.state(YANDEX).status)
        assertEquals(NEW_TOKEN_CANARY, rig.vault.leaseIfGeneration(YANDEX, rig.state(YANDEX).generation)?.use { lease ->
            val out = ByteArray(lease.length)
            lease.consumeInto(out, 0)
            String(out, Charsets.US_ASCII)
        })
    }

    @Test
    fun anAllowlistChangeDuringASendReportsAlreadySending() {
        val rig = Rig()
        rig.boundScenario()
        accepted(rig.session.previewScenario(ScenarioSlot.ONE))
        accepted(rig.session.launchScenario(checkNotNull(rig.projection().scenarios.card).serial))
        // The owner unbinds while the POST is past its send boundary; the writer runs during the send.
        rig.transport.afterConsume = { request ->
            if (request.method == HttpMethod.POST) {
                accepted(rig.session.unbindScenario(ScenarioSlot.ONE))
                rig.writer.runAll()
            }
        }
        rig.remote.runAll()
        rig.writer.runAll()
        assertTrue(rig.projection().notice!!.contains(SessionText.ALREADY_SENDING))
        assertEquals(1, rig.transport.sent.count { it.method == HttpMethod.POST })
    }

    @Test
    fun noLaunchHappensWithoutTheExplicitCardButton() {
        val rig = Rig()
        rig.boundScenario()
        accepted(rig.session.previewScenario(ScenarioSlot.ONE))
        rig.session.leave()
        rig.session.enter(SessionScreen.SCENARIOS)
        rig.remote.runAll()
        rig.writer.runAll()
        rig.session.tick()
        assertTrue(rig.transport.sent.none { it.method == HttpMethod.POST })
        assertNull(rig.projection().scenarios.card)
    }
}
