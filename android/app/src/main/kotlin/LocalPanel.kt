package local.yajarvis.kotlin.app

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.webkit.ClientCertRequest
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.HttpAuthHandler
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SafeBrowsingResponse
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebMessage
import android.webkit.WebMessagePort
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream
import local.yajarvis.limit.FixedWindowLimiter
import local.yajarvis.panel.FlatJson
import local.yajarvis.panel.PanelApi
import local.yajarvis.panel.PanelBridge
import local.yajarvis.panel.PanelGate
import local.yajarvis.panel.PanelIntercept
import local.yajarvis.panel.PanelOpen as CorePanelOpen
import local.yajarvis.panel.PanelRefusal
import local.yajarvis.settings.SettingsAvailability
import local.yajarvis.settings.SettingsRepository

/*
 * The in-app local settings panel (YJ-053 slice A, YJ-086): the pure panel core, served to one platform WebView
 * of this Activity. Offline only.
 *
 * Contract:
 * - Opens only from an explicit tap on the native settings screen. PanelGate.open is the only source of the core
 *   (the gate and the asset preflight run there); a WebView exists only after it passed. No automatic open, no
 *   restore after recreation.
 * - Lives at most [PanelLimits.SESSION_MILLIS] (monotonic clock). The host closes it on Back, the Stop button,
 *   pause, stop, focus loss, destroy, the deadline and each lost admission.
 * - The page origin is the synthetic PanelApi.ORIGIN. Each request goes through shouldInterceptRequest: an exact
 *   GET of PanelIntercept.URLS goes to PanelApi.intercept; each other request gets an empty 404. The result is
 *   never null, so no request reaches a network stack. Network loads are blocked and the block is read back.
 *   The platform response takes the validated PanelResponse.mimeType and PanelResponse.charset as they are;
 *   the adapter parses no content type.
 * - Writes go only through one WebMessagePort, posted once after the exact entry page finished, with the exact
 *   target origin PanelBridge.HANDSHAKE_TARGET_ORIGIN. No object is injected into the page and no script is run
 *   into the page by the app.
 * - Each navigation, popup, permission, file chooser, JS dialog, HTTP auth, client certificate and TLS error is
 *   denied. Console output of the page is dropped. Nothing is logged and no message text is kept.
 *
 * Threads:
 * - Main: open, start, close, page callbacks, the handshake, reply delivery.
 * - Platform request thread: [Client.shouldInterceptRequest]. It reads only volatile fields. It serves GET only
 *   (no write), so its unlocked admission read is enough.
 * - [worker]: port callbacks and the bridge (the store write runs here, not on main).
 *
 * Admission (YJ-095): the worker checks the admission (live, deadline, bridge open) and calls the bridge inside one
 * [admission] lock. [revoke] sets `live` false inside the same lock. So each bridge call is either admitted before
 * the revoke and ends before [revoke] returns, or it is refused; a port callback that the worker runs after the
 * revoke never writes. Each terminal callback (navigation, main frame failure, renderer gone, lost admission)
 * revokes at once on main, then asks the host to close. Lock rules: the worker holds [admission] only around the
 * limiter and the bridge call, never posts to or waits for main inside it; main takes [admission] only in [revoke]
 * and holds no other lock of this class or of the bridge then. So main can wait for at most one bounded store
 * write, and no thread waits for a thread that waits for it.
 * Delivery: [deliver] checks the deadline again on main, just before postMessage. After the deadline it closes the
 * session with [PanelEnd.EXPIRED]; the reply is not posted and [PanelHost.panelReplied] is not called.
 * Close order (main): admission off, pending replies dropped, port closed, bridge (and API) closed (a running
 * request ends first), WebView stopped, detached and destroyed, worker quit.
 */

internal object PanelLimits {
    /** The longest life of one panel session. */
    const val SESSION_MILLIS = 5 * 60 * 1000L

    /** The fixed rate window of port requests: at most [RATE_MAX] requests in [RATE_WINDOW_MILLIS]. */
    const val RATE_MAX = 10
    const val RATE_WINDOW_MILLIS = 5_000L
}

/** Why a panel session ended. The host shows a fixed text for it. */
internal enum class PanelEnd { USER, BACK, EXPIRED, LIFECYCLE, RENDERER_GONE, NAVIGATION, LOAD_FAILED }

/** Why the panel did not open. The native screen stays and shows a fixed text. */
internal enum class PanelOpenFailure { STORE_CORRUPT, STORE_UNREADABLE, NO_AVAILABLE_KEY, ASSETS, WEBVIEW_MISSING, WEBVIEW_POLICY }

internal sealed interface PanelOpen {
    class Opened(val panel: LocalPanel) : PanelOpen
    class Refused(val failure: PanelOpenFailure) : PanelOpen
}

/** The Activity side. All calls come on the main thread. */
internal interface PanelHost {
    /** The panel asks the host to close it. The host calls [LocalPanel.close]. */
    fun panelEnded(panel: LocalPanel, reason: PanelEnd)

    /** A reply went to the page. The host reads the settings again. */
    fun panelReplied(panel: LocalPanel)

    /** The full admission of the Activity: visible, focused, settings screen, idle session, no probe. */
    fun panelAdmitted(): Boolean
}

internal class LocalPanel private constructor(
    /** The WebView of this session. The host shows it; only this class configures, stops and destroys it. */
    val view: WebView,
    private val api: PanelApi,
    private val bridge: PanelBridge,
    private val host: PanelHost,
    /** The monotonic end of this session (SystemClock.elapsedRealtime). */
    val deadline: Long
) {
    companion object {
        private const val RATE_LIMITED = "{\"type\":\"result\",\"id\":0,\"status\":429,\"body\":{\"error\":\"rate_limited\"}}"
        private const val TOO_LARGE = "{\"type\":\"result\",\"id\":0,\"status\":413,\"body\":{\"error\":\"too_large\"}}"

        /**
         * Opens one session, or refuses it. Main thread only. Order: PanelGate.open (the gate, the asset
         * preflight, then the core objects), the WebView, its policy readback, the session and its clients.
         * Each failure after PanelGate.open closes the core (bridge.close also closes the API) and destroys the
         * WebView it created, so nothing of a refused session stays open.
         */
        fun open(activity: Activity, repository: SettingsRepository, available: SettingsAvailability, host: PanelHost): PanelOpen {
            // PanelGate.open runs the asset load in its own guard, on this thread, never first on the request
            // thread. The catch here only keeps an unexpected failure of the call itself fail-closed.
            val gate = (try {
                PanelGate.open(repository, available)
            } catch (_: LinkageError) {
                null
            } catch (_: Exception) {
                null
            }) ?: return PanelOpen.Refused(PanelOpenFailure.ASSETS)
            val (api, bridge) = when (gate) {
                is CorePanelOpen.Refused -> return PanelOpen.Refused(failureOf(gate.refusal))
                is CorePanelOpen.Opened -> gate.api to gate.bridge
            }
            val view = try {
                WebView(activity)
            } catch (_: LinkageError) {
                null
            } catch (_: Exception) {
                null
            }
            if (view == null) {
                bridge.close()
                return PanelOpen.Refused(PanelOpenFailure.WEBVIEW_MISSING)
            }
            val safe = try {
                configure(view)
            } catch (_: LinkageError) {
                false
            } catch (_: Exception) {
                false
            }
            if (!safe) {
                bridge.close()
                destroyQuietly(view)
                return PanelOpen.Refused(PanelOpenFailure.WEBVIEW_POLICY)
            }
            var panel: LocalPanel? = null
            try {
                val created = LocalPanel(view, api, bridge, host, SystemClock.elapsedRealtime() + PanelLimits.SESSION_MILLIS)
                panel = created
                view.webViewClient = created.Client()
                view.webChromeClient = Chrome()
                return PanelOpen.Opened(created)
            } catch (_: LinkageError) {
            } catch (_: Exception) {
            }
            // The session or a client did not attach. close() of a created session closes the core, destroys the
            // WebView and stops the worker; without a session only the core and the WebView exist.
            val failed = panel
            if (failed != null) {
                failed.close()
            } else {
                bridge.close()
                destroyQuietly(view)
            }
            return PanelOpen.Refused(PanelOpenFailure.WEBVIEW_POLICY)
        }

        /** Exhaustive: a new core refusal is a compile error here, never a silent open. */
        private fun failureOf(refusal: PanelRefusal): PanelOpenFailure = when (refusal) {
            PanelRefusal.STORE_CORRUPT -> PanelOpenFailure.STORE_CORRUPT
            PanelRefusal.STORE_UNREADABLE -> PanelOpenFailure.STORE_UNREADABLE
            PanelRefusal.NO_AVAILABLE_KEY -> PanelOpenFailure.NO_AVAILABLE_KEY
            PanelRefusal.ASSETS_UNAVAILABLE -> PanelOpenFailure.ASSETS
        }

        /** Sets the policy and reads it back. False means: do not use this WebView. */
        @SuppressLint("SetJavaScriptEnabled")
        @Suppress("DEPRECATION")
        private fun configure(view: WebView): Boolean {
            WebView.setWebContentsDebuggingEnabled(false)
            val s = view.settings
            // Network first: blocked, and read back below.
            s.blockNetworkLoads = true
            s.blockNetworkImage = true
            s.loadsImagesAutomatically = false
            // The page script is needed; it comes only from the three fixed core assets (CSP script-src 'self').
            s.javaScriptEnabled = true
            s.javaScriptCanOpenWindowsAutomatically = false
            s.setSupportMultipleWindows(false)
            s.allowFileAccess = false
            s.allowContentAccess = false
            s.allowFileAccessFromFileURLs = false
            s.allowUniversalAccessFromFileURLs = false
            s.setGeolocationEnabled(false)
            s.domStorageEnabled = false
            s.databaseEnabled = false
            s.cacheMode = WebSettings.LOAD_NO_CACHE
            s.setSupportZoom(false)
            s.builtInZoomControls = false
            s.displayZoomControls = false
            s.mediaPlaybackRequiresUserGesture = true
            s.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            s.safeBrowsingEnabled = false
            s.saveFormData = false
            s.setNeedInitialFocus(false)
            val cookies = CookieManager.getInstance()
            cookies.setAcceptCookie(false)
            cookies.setAcceptThirdPartyCookies(view, false)
            view.setNetworkAvailable(false)
            view.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            // No text selection: its action menu can open other apps.
            view.isLongClickable = false
            view.isHapticFeedbackEnabled = false
            view.setOnLongClickListener { true }
            return s.blockNetworkLoads &&
                s.blockNetworkImage &&
                s.javaScriptEnabled &&
                !s.javaScriptCanOpenWindowsAutomatically &&
                !s.supportMultipleWindows() &&
                !s.allowFileAccess &&
                !s.allowContentAccess &&
                !s.allowFileAccessFromFileURLs &&
                !s.allowUniversalAccessFromFileURLs &&
                !s.domStorageEnabled &&
                !s.databaseEnabled &&
                s.cacheMode == WebSettings.LOAD_NO_CACHE &&
                !s.supportZoom() &&
                s.mediaPlaybackRequiresUserGesture &&
                s.mixedContentMode == WebSettings.MIXED_CONTENT_NEVER_ALLOW &&
                !cookies.acceptCookie() &&
                !cookies.acceptThirdPartyCookies(view)
        }

        private fun destroyQuietly(view: WebView) {
            try {
                view.stopLoading()
            } catch (_: Exception) {
            }
            try {
                (view.parent as? ViewGroup)?.removeView(view)
            } catch (_: Exception) {
            }
            try {
                view.destroy()
            } catch (_: Exception) {
            }
        }

        private fun closeQuietly(port: WebMessagePort?) {
            try {
                port?.close()
            } catch (_: Exception) {
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = HandlerThread("yajarvis-panel").apply { start() }
    private val workerHandler = Handler(worker.looper)

    /** Worker thread only, inside [admission]. */
    private val limiter = FixedWindowLimiter(PanelLimits.RATE_MAX, PanelLimits.RATE_WINDOW_MILLIS)

    /** The lock that orders each worker admission and bridge call against [revoke]. See the file comment. */
    private val admission = Any()

    /**
     * The admission of this session for the request and worker threads. Written only in [revoke], inside
     * [admission]. Volatile for the unlocked read of the request thread and of main.
     */
    @Volatile
    private var live = true

    /** Main thread only. */
    private var closed = false
    private var started = false
    private var entryStarted = false
    private var mainFrameFailed = false
    private var handshakePosted = false
    private var appPort: WebMessagePort? = null

    val isClosed: Boolean get() = closed

    /** Seconds left at [now] (monotonic), rounded up, never negative. */
    fun secondsLeft(now: Long): Long = ((deadline - now).coerceAtLeast(0) + 999) / 1000

    fun expired(now: Long): Boolean = now >= deadline

    /** Request and worker threads: open, not expired, bridge open. The main thread also checks the host. */
    private fun admits(): Boolean = live && SystemClock.elapsedRealtime() < deadline && !bridge.isClosed

    /**
     * Ends the admission. Any thread; main in practice. Idempotent. When it returns, no bridge call is running and
     * none can start. It waits only for a bridge call that the worker admitted before it, never for a queued one.
     */
    private fun revoke() {
        synchronized(admission) { live = false }
    }

    /** Loads the exact entry URL once. Main thread. */
    fun start() {
        if (closed || started) return
        started = true
        view.loadUrl(PanelApi.ENTRY_URL)
    }

    /** Ends the session. Main thread, idempotent. After it returns, no reply, request or callback acts. */
    fun close() {
        if (closed) return
        closed = true
        revoke()
        main.removeCallbacksAndMessages(this)
        workerHandler.removeCallbacksAndMessages(null)
        val port = appPort
        appPort = null
        closeQuietly(port)
        bridge.close()
        destroyQuietly(view)
        worker.quitSafely()
    }

    /** Posts [block] on main with this session as the token, so [close] drops it. */
    private fun onMain(block: () -> Unit) {
        val message = Message.obtain(main, Runnable { if (!closed) block() })
        message.obj = this
        main.sendMessage(message)
    }

    private fun end(reason: PanelEnd) = onMain { host.panelEnded(this, reason) }

    /** Main thread: a terminal callback. The admission ends now; the host closes the session on the next main turn. */
    private fun terminate(reason: PanelEnd) {
        revoke()
        end(reason)
    }

    /** Main thread, from onPageFinished of the exact entry. One handshake per session, never a retry. */
    private fun postHandshake() {
        handshakePosted = true
        val ports = try {
            view.createWebMessageChannel()
        } catch (_: Exception) {
            return
        }
        if (ports.size != 2) {
            ports.forEach { closeQuietly(it) }
            return
        }
        val own = ports[0]
        val page = ports[1]
        try {
            own.setWebMessageCallback(PortCallback(), workerHandler)
            appPort = own
            view.postWebMessage(WebMessage(PanelBridge.HANDSHAKE, arrayOf(page)), Uri.parse(PanelBridge.HANDSHAKE_TARGET_ORIGIN))
        } catch (_: Exception) {
            // The page stays read-only and says so.
            appPort = null
            closeQuietly(own)
            closeQuietly(page)
        }
    }

    /**
     * Main thread: one reply to the current live port only. The deadline is checked here again, just before
     * postMessage: a reply that the worker queued before the deadline but that runs after it is not posted, and
     * the session closes with [PanelEnd.EXPIRED] without [PanelHost.panelReplied].
     */
    private fun deliver(reply: String) {
        if (closed || !live) return
        if (expired(SystemClock.elapsedRealtime())) {
            revoke()
            host.panelEnded(this, PanelEnd.EXPIRED)
            return
        }
        if (!host.panelAdmitted()) {
            revoke()
            host.panelEnded(this, PanelEnd.LIFECYCLE)
            return
        }
        val port = appPort ?: return
        try {
            port.postMessage(WebMessage(reply))
        } catch (_: Exception) {
            // A closed port drops the reply.
        }
        host.panelReplied(this)
    }

    /** Worker thread. The message text is passed to the bridge only; it is never kept or logged. */
    private inner class PortCallback : WebMessagePort.WebMessageCallback() {
        override fun onMessage(port: WebMessagePort?, message: WebMessage?) {
            // The page has no reason to transfer a port. Close each one.
            message?.ports?.forEach { closeQuietly(it) }
            val data = message?.data
            // One admission point for the check and the bridge entry, ordered against revoke(). An admitted call
            // ends inside the lock; nothing here posts to or waits for main while the lock is held.
            val reply = synchronized(admission) {
                if (!admits()) return
                when {
                    !limiter.tryAcquire(SystemClock.elapsedRealtime()) -> RATE_LIMITED
                    data != null && data.length > FlatJson.MAX_BYTES -> TOO_LARGE
                    else -> bridge.onMessage(data)
                }
            }
            if (!admits()) return
            onMain { deliver(reply) }
        }
    }

    private inner class Client : WebViewClient() {
        /** Request thread. Never null: each request gets a response from here. */
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
            val method = request.method ?: return empty404()
            val url = request.url?.toString() ?: return empty404()
            if (request.isForMainFrame && url != PanelApi.ENTRY_URL) return empty404()
            if (!admits() || PanelIntercept.match(method, url) == null) return empty404()
            return try {
                val headers = request.requestHeaders.orEmpty().map { (name, value) -> name to value }
                val response = api.intercept(method, url, headers)
                if (!admits()) return empty404()
                // Two values that the core validated at construction (no parameters, fixed charset): no parse here.
                WebResourceResponse(response.mimeType, response.charset, response.status, response.reason,
                    LinkedHashMap(response.headers), ByteArrayInputStream(response.body()))
            } catch (_: Exception) {
                empty404()
            }
        }

        @Deprecated("Deprecated in Java")
        override fun shouldInterceptRequest(view: WebView, url: String?): WebResourceResponse = empty404()

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true

        @Deprecated("Deprecated in Java")
        override fun shouldOverrideUrlLoading(view: WebView, url: String?): Boolean = true

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            if (closed) return
            if (url == PanelApi.ENTRY_URL && !entryStarted) entryStarted = true else terminate(PanelEnd.NAVIGATION)
        }

        override fun onPageFinished(view: WebView, url: String?) {
            if (closed || handshakePosted || !entryStarted || mainFrameFailed) return
            if (url != PanelApi.ENTRY_URL || view.url != PanelApi.ENTRY_URL) return
            if (!admits() || !host.panelAdmitted()) return terminate(PanelEnd.LIFECYCLE)
            postHandshake()
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) failMainFrame()
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
            if (request.isForMainFrame) failMainFrame()
        }

        private fun failMainFrame() {
            if (closed || mainFrameFailed) return
            mainFrameFailed = true
            terminate(PanelEnd.LOAD_FAILED)
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError?) = handler.cancel()

        override fun onReceivedHttpAuthRequest(view: WebView, handler: HttpAuthHandler, authHost: String?, realm: String?) =
            handler.cancel()

        override fun onReceivedClientCertRequest(view: WebView, request: ClientCertRequest) = request.cancel()

        override fun onFormResubmission(view: WebView, dontResend: Message, resend: Message) {
            dontResend.sendToTarget()
        }

        override fun onSafeBrowsingHit(view: WebView, request: WebResourceRequest, threatType: Int, callback: SafeBrowsingResponse) =
            callback.backToSafety(false)

        /** The renderer is gone: the host closes and destroys this WebView. True keeps the app process alive. */
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail?): Boolean {
            terminate(PanelEnd.RENDERER_GONE)
            return true
        }
    }

    private fun empty404(): WebResourceResponse = WebResourceResponse(
        "text/plain", "utf-8", 404, "Not Found", LinkedHashMap(PanelApi.SECURITY_HEADERS), ByteArrayInputStream(ByteArray(0))
    )

    /** Denies each page request for a window, a permission, a file, a dialog or a full screen view. */
    private class Chrome : WebChromeClient() {
        override fun onPermissionRequest(request: PermissionRequest) = request.deny()

        override fun onGeolocationPermissionsShowPrompt(origin: String?, callback: GeolocationPermissions.Callback) =
            callback.invoke(origin, false, false)

        override fun onShowFileChooser(
            webView: WebView?,
            filePathCallback: ValueCallback<Array<Uri>>?,
            fileChooserParams: WebChromeClient.FileChooserParams?
        ): Boolean {
            filePathCallback?.onReceiveValue(null)
            return true
        }

        override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?) = false

        override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult): Boolean {
            result.cancel()
            return true
        }

        override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult): Boolean {
            result.cancel()
            return true
        }

        override fun onJsPrompt(view: WebView?, url: String?, message: String?, defaultValue: String?, result: JsPromptResult): Boolean {
            result.cancel()
            return true
        }

        override fun onJsBeforeUnload(view: WebView?, url: String?, message: String?, result: JsResult): Boolean {
            result.cancel()
            return true
        }

        override fun onShowCustomView(view: View?, callback: WebChromeClient.CustomViewCallback?) {
            callback?.onCustomViewHidden()
        }

        /** Page console output is dropped: nothing of the page reaches logcat. */
        override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean = true
    }
}
