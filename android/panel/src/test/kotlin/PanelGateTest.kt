package local.yajarvis.panel

import local.yajarvis.settings.LoadStatus
import local.yajarvis.settings.SettingsAvailability
import local.yajarvis.settings.SettingsRegistry
import local.yajarvis.settings.SettingsRepository
import local.yajarvis.settings.SettingsStore
import org.junit.Assert.*
import org.junit.Test

class PanelGateTest {
    private val one = SettingsAvailability.of(listOf(SettingsRegistry.TEXT_SCALE))

    @Test
    fun panelOpensOnlyForAUsableStoreAndAnAvailableKey() {
        assertNull(PanelGate.refusal(LoadStatus.STORED, one))
        assertNull(PanelGate.refusal(LoadStatus.MISSING, one))
        assertEquals(PanelRefusal.STORE_CORRUPT, PanelGate.refusal(LoadStatus.CORRUPT, one))
        assertEquals(PanelRefusal.STORE_UNREADABLE, PanelGate.refusal(LoadStatus.UNREADABLE, one))
        assertEquals(PanelRefusal.NO_AVAILABLE_KEY, PanelGate.refusal(LoadStatus.STORED, SettingsAvailability.NONE))
        assertEquals(PanelRefusal.NO_AVAILABLE_KEY, PanelGate.refusal(LoadStatus.MISSING, SettingsAvailability.NONE))
        assertEquals("store refusal wins", PanelRefusal.STORE_CORRUPT, PanelGate.refusal(LoadStatus.CORRUPT, SettingsAvailability.NONE))
    }

    @Test
    fun gateReadsTheRepositoryLoadStatus() {
        assertNull(PanelGate.refusal(SettingsRepository(PanelMemoryStore()), one))
        assertEquals(PanelRefusal.STORE_CORRUPT, PanelGate.refusal(SettingsRepository(PanelMemoryStore("garbage\n")), one))
        val unreadable = object : SettingsStore {
            override fun read(): String? = throw java.io.IOException("read failure fixture")
            override fun write(text: String): Boolean = throw AssertionError("no write expected")
        }
        assertEquals(PanelRefusal.STORE_UNREADABLE, PanelGate.refusal(SettingsRepository(unreadable), one))
    }

    @Test
    fun refusalIdsAreFixed() {
        assertEquals(listOf("store_corrupt", "store_unreadable", "no_available_key", "assets_unavailable"), PanelRefusal.entries.map { it.id })
    }

    @Test
    fun openCreatesTheSessionAfterTheGateAndTheAssets() {
        val store = PanelMemoryStore()
        val opened = PanelGate.open(SettingsRepository(store), one)
        assertTrue(opened.toString(), opened is PanelOpen.Opened)
        opened as PanelOpen.Opened
        assertEquals(200, opened.api.intercept("GET", PanelApi.ENTRY_URL).status)
        assertTrue(opened.bridge.onMessage("{\"type\":\"state\",\"id\":1}").startsWith("{\"type\":\"result\",\"id\":1,\"status\":200,"))
        opened.bridge.close()
        assertTrue(opened.api.isClosed)
        assertEquals(0, store.writes)
    }

    @Test
    fun storeAndAvailabilityRefusalsWinAndSkipThePreflight() {
        var preflights = 0
        val preflight = { preflights++; true }
        val corruptStore = PanelMemoryStore("garbage\n")
        assertEquals(PanelOpen.Refused(PanelRefusal.STORE_CORRUPT), PanelGate.open(SettingsRepository(corruptStore), one, preflight))
        val unreadable = object : SettingsStore {
            override fun read(): String? = throw java.io.IOException("read failure fixture")
            override fun write(text: String): Boolean = throw AssertionError("no write expected")
        }
        assertEquals(PanelOpen.Refused(PanelRefusal.STORE_UNREADABLE), PanelGate.open(SettingsRepository(unreadable), one, preflight))
        assertEquals(PanelOpen.Refused(PanelRefusal.NO_AVAILABLE_KEY), PanelGate.open(SettingsRepository(PanelMemoryStore()), SettingsAvailability.NONE, preflight))
        assertEquals(PanelOpen.Refused(PanelRefusal.STORE_CORRUPT), PanelGate.open(SettingsRepository(corruptStore), SettingsAvailability.NONE, preflight))
        assertEquals("a refusal runs no preflight", 0, preflights)
        assertEquals(0, corruptStore.writes)
        assertEquals("the corrupt file stays", "garbage\n", corruptStore.text)
        assertEquals(PanelOpen.Refused(PanelRefusal.STORE_CORRUPT), PanelGate.open(SettingsRepository(corruptStore), one))
    }

    @Test
    fun assetFailureGivesATypedRefusalAndCreatesNothing() {
        val failures: List<() -> Boolean> = listOf(
            { false },
            { throw ExceptionInInitializerError(IllegalStateException("missing asset fixture")) },
            { throw NoClassDefFoundError("asset fixture") },
            { throw IllegalStateException("asset fixture") }
        )
        for (preflight in failures) {
            val store = PanelMemoryStore()
            assertEquals(PanelOpen.Refused(PanelRefusal.ASSETS_UNAVAILABLE), PanelGate.open(SettingsRepository(store), one, preflight))
            assertEquals(0, store.writes)
        }
    }

    @Test
    fun openSettingsRefusesLikeTheWebViewGateAndCreatesNothing() {
        val corrupt = PanelMemoryStore("garbage\n")
        assertEquals(SettingsOpen.Refused(PanelRefusal.STORE_CORRUPT), PanelGate.openSettings(SettingsRepository(corrupt), one))
        val unreadable = object : SettingsStore {
            override fun read(): String? = throw java.io.IOException("read failure fixture")
            override fun write(text: String): Boolean = throw AssertionError("no write expected")
        }
        assertEquals(SettingsOpen.Refused(PanelRefusal.STORE_UNREADABLE), PanelGate.openSettings(SettingsRepository(unreadable), one))
        val empty = PanelMemoryStore()
        assertEquals(SettingsOpen.Refused(PanelRefusal.NO_AVAILABLE_KEY), PanelGate.openSettings(SettingsRepository(empty), SettingsAvailability.NONE))
        assertEquals("store refusal wins", SettingsOpen.Refused(PanelRefusal.STORE_CORRUPT), PanelGate.openSettings(SettingsRepository(corrupt), SettingsAvailability.NONE))
        assertEquals(0, corrupt.writes)
        assertEquals(0, empty.writes)
        assertEquals("the corrupt file stays", "garbage\n", corrupt.text)
    }

    @Test
    fun openSettingsCreatesOnlyAnIndependentSettingsSession() {
        val store = PanelMemoryStore()
        val repository = SettingsRepository(store)
        val web = PanelGate.open(repository, one)
        assertTrue(web.toString(), web is PanelOpen.Opened)
        web as PanelOpen.Opened
        val opened = PanelGate.openSettings(repository, one)
        assertTrue(opened.toString(), opened is SettingsOpen.Opened)
        opened as SettingsOpen.Opened
        val read = opened.settings.read()
        assertEquals(200, read.status)
        assertEquals(web.api.stateJsonOrNull(), read.json)
        assertEquals(200, opened.settings.update("{\"revision\":0,\"display.text_scale\":\"large\"}".toByteArray()).status)
        val stale = web.bridge.onMessage("{\"type\":\"write\",\"id\":1,\"revision\":0,\"display.text_scale\":\"huge\"}")
        assertTrue("one repository serializes both sessions", stale.startsWith("{\"type\":\"result\",\"id\":1,\"status\":409,"))
        opened.settings.close()
        assertTrue(opened.settings.isClosed)
        assertFalse("closing the settings session leaves the WebView session open", web.api.isClosed)
        assertEquals(200, web.api.intercept("GET", "${PanelApi.ORIGIN}/api/state").status)
        val second = PanelGate.openSettings(repository, one) as SettingsOpen.Opened
        web.bridge.close()
        assertFalse("closing the WebView session leaves another settings session open", second.settings.isClosed)
        assertEquals(200, second.settings.read().status)
        second.settings.close()
        assertEquals(1, store.writes)
    }

    @Test
    fun shippedAssetsPassThePreflight() {
        assertTrue(PanelGate.assetsReady())
    }
}
