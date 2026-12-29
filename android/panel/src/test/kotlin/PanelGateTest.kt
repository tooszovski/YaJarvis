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
    fun shippedAssetsPassThePreflight() {
        assertTrue(PanelGate.assetsReady())
    }
}
