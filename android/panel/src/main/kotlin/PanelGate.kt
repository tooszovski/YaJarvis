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

/** Result of [PanelGate.openSettings]. */
sealed interface SettingsOpen {
    /** The gate passed. The caller serves [settings] for one session of its own transport. */
    class Opened internal constructor(val settings: PanelSettingsContract) : SettingsOpen

    /** The caller opens no session and keeps the native screen as the only place for settings. */
    data class Refused(val refusal: PanelRefusal) : SettingsOpen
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

    /**
     * The open gate of a settings session for a transport other than the in-app WebView (YJ-114). The planned
     * user is the authenticated LAN transport of YJ-112, which does not exist yet.
     * 1. It runs [refusal], with the same rules as [open]: a corrupt or unreadable store, or no available key,
     *    gives a typed refusal. A refusal creates nothing and calls no store write.
     * 2. Only then it creates one new [PanelSettingsContract]. It does not load the WebView files and creates no
     *    [PanelApi] and no [PanelBridge]: the session has no route, no synthetic WebView origin and no port.
     * The caller must run its own transport checks (pairing, session, request rules, limits) before each call
     * of the session, must close the session when its transport session ends, and must never open a session
     * from network input alone. Each call gives a new independent session; close of one has no effect on another
     * session or on the WebView session.
     *
     * Required before the first production caller (shared admission): all sessions of one repository, also the
     * WebView session, share the repository lock, and the session locks do not limit mutations across sessions.
     * A JVM monitor queues each waiter without a limit and without fairness. So the caller must add one admission
     * control that all sessions of the repository share: at most one admitted mutation at a time, a fixed refusal
     * for each other mutation (never a wait), and a limit on the number of open sessions. Until that control
     * exists, the close of a session waits for its own running call, and that call can wait behind commits of
     * other sessions. The guarantee that no call of a session starts after its close returns stays true.
     */
    fun openSettings(repository: SettingsRepository, available: SettingsAvailability): SettingsOpen {
        refusal(repository, available)?.let { return SettingsOpen.Refused(it) }
        return SettingsOpen.Opened(PanelSettingsContract(repository, available))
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
