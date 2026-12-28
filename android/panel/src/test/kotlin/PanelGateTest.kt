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
        assertEquals(listOf("store_corrupt", "store_unreadable", "no_available_key"), PanelRefusal.entries.map { it.id })
    }
}
