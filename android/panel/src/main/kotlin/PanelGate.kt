package local.yajarvis.panel

import local.yajarvis.settings.LoadStatus
import local.yajarvis.settings.SettingsAvailability
import local.yajarvis.settings.SettingsRepository

/**
 * The exact request match of the adapter's request interception (gate A5). Pure: no decode, no parse, no I/O.
 *
 * A request matches only when both are true:
 * 1. The method text is exactly [METHOD] (`GET`). The page writes only through the message port, so no write
 *    goes through interception.
 * 2. The full URL text is exactly one of [URLS]: [PanelApi.ORIGIN] plus one GET path of [PanelApi.GET_PATHS].
 *    A query, a fragment, a port, user information, a case change, a percent escape, a dot segment or a
 *    trailing slash makes the text different, so it does not match.
 * The adapter passes the URL text that the platform gives, never a decoded path. For a request that does not
 * match, the adapter returns [PanelApi.notFound] and never passes the request on.
 */
object PanelIntercept {
    const val METHOD = "GET"

    private val byUrl: Map<String, String> = PanelApi.GET_PATHS.associateBy { PanelApi.ORIGIN + it }

    /** The full URL texts that interception may serve, in route order. */
    val URLS: List<String> = byUrl.keys.toList()

    /** The panel path for an exact match, or null. */
    fun match(method: String, url: String): String? = if (method == METHOD) byUrl[url] else null
}

/** Why the app must not open the panel. */
enum class PanelRefusal(val id: String) {
    /** The stored settings file does not decode. The repository refuses writes; the file stays. */
    STORE_CORRUPT("store_corrupt"),

    /** The stored settings file could not be read. The repository refuses writes; the file stays. */
    STORE_UNREADABLE("store_unreadable"),

    /** No key has a wired consumer yet, so the panel would show controls without effect. */
    NO_AVAILABLE_KEY("no_available_key"),

    /** A static page file is missing or bad, so the request match cannot load. Nothing of the panel runs. */
    ASSETS_UNAVAILABLE("assets_unavailable")
}

/** Result of [PanelGate.open]. */
sealed interface PanelOpen {
    /** The gate passed and the assets loaded. The adapter serves [api] and [bridge] for one panel session. */
    class Opened internal constructor(val api: PanelApi, val bridge: PanelBridge) : PanelOpen

    /** The adapter does not open the panel and keeps the native screen as the only place for settings. */
    data class Refused(val refusal: PanelRefusal) : PanelOpen
}

/**
 * The open gate of the app adapter (gates A1 and A3). The adapter calls [open] before it creates the WebView.
 * [open] is the only way to get a [PanelApi] and a [PanelBridge]:
 * 1. It runs [refusal]. A store refusal wins over the availability refusal.
 * 2. It loads the static files and the request match in a guard. A load failure (also the initializer error of
 *    a missing file) gives [PanelRefusal.ASSETS_UNAVAILABLE] on the calling thread of [open], never later on the
 *    request interception thread.
 * 3. Only then it creates the API and the bridge.
 * A refusal creates nothing and calls no store write. The adapter shows the refusal as a fixed native text.
 */
object PanelGate {
    fun open(repository: SettingsRepository, available: SettingsAvailability): PanelOpen =
        open(repository, available) { assetsReady() }

    /** [preflight] is a seam for tests. Production uses [assetsReady]. */
    internal fun open(repository: SettingsRepository, available: SettingsAvailability, preflight: () -> Boolean): PanelOpen {
        refusal(repository, available)?.let { return PanelOpen.Refused(it) }
        val ready = try {
            preflight()
        } catch (_: Exception) {
            false
        } catch (_: LinkageError) {
            // ExceptionInInitializerError on the first failed load, NoClassDefFoundError on each later use.
            false
        }
        if (!ready) return PanelOpen.Refused(PanelRefusal.ASSETS_UNAVAILABLE)
        val api = PanelApi(repository, available)
        return PanelOpen.Opened(api, PanelBridge(api))
    }

    /** Loads the three files and the request match. True only when each file has a valid size and type. */
    internal fun assetsReady(): Boolean {
        val assets = PanelAssets.all
        return assets.size == 3 &&
            assets.all { it.size in 1..PanelAssets.MAX_ASSET_BYTES && it.charset == PanelApi.CHARSET } &&
            PanelIntercept.URLS.size == PanelApi.GET_PATHS.size
    }

    fun refusal(loadStatus: LoadStatus, available: SettingsAvailability): PanelRefusal? = when (loadStatus) {
        LoadStatus.CORRUPT -> PanelRefusal.STORE_CORRUPT
        LoadStatus.UNREADABLE -> PanelRefusal.STORE_UNREADABLE
        LoadStatus.STORED, LoadStatus.MISSING -> if (available.isEmpty) PanelRefusal.NO_AVAILABLE_KEY else null
    }

    fun refusal(repository: SettingsRepository, available: SettingsAvailability): PanelRefusal? =
        refusal(repository.loadStatus, available)
}
