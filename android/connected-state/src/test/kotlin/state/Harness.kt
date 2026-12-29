package local.yajarvis.connected.state

import java.util.Collections
import local.yajarvis.remote.CredentialSlot
import local.yajarvis.remote.CredentialState
import local.yajarvis.remote.MonotonicClock
import local.yajarvis.remote.RemoteAdmission
import local.yajarvis.remote.RemoteBinding
import local.yajarvis.remote.RemoteTransport
import local.yajarvis.remote.Revocation
import local.yajarvis.remote.ai.ExternalAiCoordinator
import local.yajarvis.remote.scenario.CatalogResult
import local.yajarvis.remote.scenario.ScenarioApproval
import local.yajarvis.remote.scenario.ScenarioCatalog
import local.yajarvis.remote.scenario.ScenarioConfirmResult
import local.yajarvis.remote.scenario.ScenarioCoordinator
import local.yajarvis.remote.scenario.ScenarioOutcome
import local.yajarvis.remote.scenario.ScenarioPreviewResult
import local.yajarvis.remote.scenario.ScenarioRefusal
import local.yajarvis.remote.scenario.ScenarioSlot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/* Shared test support. Every value is synthetic. */

internal val YANDEX = CredentialSlot.YANDEX_SCENARIO_TOKEN
internal val OPENAI_KEY = CredentialSlot.OPENAI_OWNER_KEY
internal val GEMINI_KEY = CredentialSlot.GEMINI_OWNER_KEY
internal val GROK_KEY = CredentialSlot.GROK_OWNER_KEY
internal val NONE_TARGET = InvalidationTarget { Revocation.NONE }

/** The AI slice cannot send: the reviewed model registry is empty. A call here fails the test. */
internal val NO_AI_TRANSPORT = RemoteTransport { _, _, _, _ -> throw AssertionError("no AI send in this slice") }

internal inline fun <reified T : MutationReceipt> assertReceipt(receipt: MutationReceipt?): T {
    assertTrue("unexpected receipt $receipt", receipt is T)
    return receipt as T
}

internal fun assertRefused(reason: MutationRefusal, receipt: MutationReceipt?) {
    assertEquals(reason, assertReceipt<MutationReceipt.Refused>(receipt).reason)
}

internal fun assertRefusedOutcome(reason: ScenarioRefusal, outcome: ScenarioOutcome?) {
    assertTrue("unexpected outcome $outcome", outcome is ScenarioOutcome.Refused)
    assertEquals(reason, (outcome as ScenarioOutcome.Refused).reason)
}

/** Waits without sleep until [thread] is blocked on a monitor. Fails after five seconds. */
internal fun awaitBlocked(thread: Thread) {
    val end = System.nanoTime() + 5_000_000_000L
    while (thread.state != Thread.State.BLOCKED) {
        check(thread.isAlive && System.nanoTime() < end) { "thread is not blocked: ${thread.state}" }
        Thread.onSpinWait()
    }
}

/** The owner taps "enable" on the consent text that the current snapshot shows. */
internal fun ConnectedStateRepository.consentToShown(): MutationReceipt = grantAiConsent(snapshot().aiConsentPrompt())

/**
 * The repository wired to the real coordinators of `:remote-contract`, a fake store and a fake Yandex transport.
 * Pass [store] to open a new process over the durable state of an earlier one (see [FakeCredentialStore.restart]).
 */
internal class Harness(
    loaded: Map<CredentialSlot, CredentialState> = emptyMap(),
    loadFails: Boolean = false,
    val store: FakeCredentialStore = FakeCredentialStore(loaded).apply { this.loadFails = loadFails }
) {
    var now = 1_000L
    val clock = MonotonicClock { now }
    val repo = ConnectedStateRepository(store)
    val transport = FakeYandexTransport(store)
    val admission = RemoteAdmission()
    val scenario = ScenarioCoordinator(
        clock, repo.allowlistSource, repo.credentialStatusSource, RemoteBinding.Connected(transport), admission
    )
    val ai = ExternalAiCoordinator(
        clock, repo.aiConfigurationSource, repo.credentialStatusSource, RemoteBinding.Connected(NO_AI_TRANSPORT),
        admission = admission
    )
    val announced: MutableList<String> = Collections.synchronizedList(ArrayList())

    /** The snapshot that each target saw when it ran, in order. */
    val seen: MutableList<ConnectedSnapshot> = Collections.synchronizedList(ArrayList())
    val openReceipt = repo.open(
        InvalidationTarget { announced += "scenario"; seen += repo.snapshot(); scenario.allowlistOrCredentialChanged() },
        InvalidationTarget { announced += "ai"; seen += repo.snapshot(); ai.invalidate() }
    )
    lateinit var catalog: ScenarioCatalog

    fun replaceYandex(canary: String): MutationReceipt = replace(YANDEX, canary)

    /** Provisioning stages [canary] for [slot], then the owner commits exactly that stage. */
    fun replace(slot: CredentialSlot, canary: String): MutationReceipt = repo.replaceCredential(store.stage(slot, canary))

    /** Token generation 1, catalog GET, slot ONE bound, preview and confirmation. Clears the records afterwards. */
    fun approvedLaunch(): ScenarioApproval {
        assertReceipt<MutationReceipt.Applied>(replaceYandex("canary-yandex-1"))
        scenario.enterForeground()
        catalog = (scenario.loadCatalog() as CatalogResult.Loaded).catalog
        return approve(ScenarioSlot.ONE, "scn-light")
    }

    /** Binds [id] of [catalog] to [slot], previews and confirms. Clears the records afterwards. */
    fun approve(slot: ScenarioSlot, id: String): ScenarioApproval {
        val entry = catalog.entries.single { it.id.value == id }
        assertReceipt<MutationReceipt.Applied>(repo.bindScenario(slot, entry, catalog))
        val preview = (scenario.preview(slot) as ScenarioPreviewResult.Ready).preview
        val approval = (scenario.confirm(preview) as ScenarioConfirmResult.Approved).approval
        transport.sent.clear()
        announced.clear()
        seen.clear()
        return approval
    }
}
