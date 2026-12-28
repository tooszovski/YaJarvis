package local.yajarvis.panel

import local.yajarvis.settings.SettingsRepository
import local.yajarvis.settings.SettingsStore

/** In-memory [SettingsStore] for panel tests. It records each write and can fail on demand. */
class PanelMemoryStore(var text: String? = null) : SettingsStore {
    var writes = 0
    var failWrites = false

    override fun read(): String? = text

    override fun write(text: String): Boolean {
        writes++
        if (failWrites) return false
        this.text = text
        return true
    }
}

class PanelFixture(val store: PanelMemoryStore = PanelMemoryStore()) {
    val repository = SettingsRepository(store)
    val api = PanelApi(repository)
    val bridge = PanelBridge(api)
}

val WRITE_HEADERS: List<Pair<String, String>> = listOf("X-YaJarvis" to "1", "Content-Type" to "application/json")

fun getRequest(path: String, headers: List<Pair<String, String>> = emptyList()) = PanelRequest("GET", path, headers)

fun putRequest(body: String, headers: List<Pair<String, String>> = WRITE_HEADERS) =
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
