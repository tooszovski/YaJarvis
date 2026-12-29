package local.yajarvis.panel

import local.yajarvis.settings.SettingsAvailability
import local.yajarvis.settings.SettingsRegistry
import local.yajarvis.settings.SettingsRepository
import local.yajarvis.settings.SettingsStore

/**
 * In-memory [SettingsStore] for panel tests. It records each write and can fail on demand.
 * [onWrite] runs inside [write] before the write applies; a test uses it to hold a write open.
 */
class PanelMemoryStore(var text: String? = null) : SettingsStore {
    @Volatile
    var writes = 0
    var failWrites = false
    var onWrite: (() -> Unit)? = null

    override fun read(): String? = text

    override fun write(text: String): Boolean {
        writes++
        onWrite?.invoke()
        if (failWrites) return false
        this.text = text
        return true
    }
}

/** Each test fixture exposes all nine keys unless the test passes a smaller availability. */
val ALL_KEYS: SettingsAvailability = SettingsAvailability.of(SettingsRegistry.all)

class PanelFixture(
    val store: PanelMemoryStore = PanelMemoryStore(),
    val available: SettingsAvailability = ALL_KEYS
) {
    val repository = SettingsRepository(store)
    val api = PanelApi(repository, available)
    val bridge = PanelBridge(api)

    /** A second, independent settings session on the same repository, as a future transport gets it (YJ-114). */
    val contract = PanelSettingsContract(repository, available)
}

/** The complete header set of a valid write. */
val WRITE_HEADERS: List<Pair<String, String>> =
    listOf("Origin" to PanelApi.ORIGIN, "X-YaJarvis" to "1", "Content-Type" to "application/json")

internal fun getRequest(path: String, headers: List<Pair<String, String>> = emptyList()) = PanelRequest("GET", path, headers)

internal fun putRequest(body: String, headers: List<Pair<String, String>> = WRITE_HEADERS) =
    PanelRequest("PUT", PanelApi.SETTINGS_PATH, headers, body.toByteArray(Charsets.UTF_8))

fun String.occurrences(part: String): Int {
    var count = 0
    var from = 0
    while (true) {
        val at = indexOf(part, from)
        if (at < 0) return count
        count++
        from = at + part.length
    }
}
