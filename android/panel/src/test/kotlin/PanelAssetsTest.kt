package local.yajarvis.panel

import org.junit.Assert.*
import org.junit.Test

/**
 * Static policy of the page. JVM tests do not run the page script; only a WebView on a device runs it.
 * These checks keep the files free of external references, dynamic code, storage, sockets and capture APIs.
 */
class PanelAssetsTest {
    private fun text(asset: PanelAsset) = asset.bytes().toString(Charsets.UTF_8)

    private val html get() = text(PanelAssets.INDEX)
    private val css get() = text(PanelAssets.STYLE)
    private val js get() = text(PanelAssets.SCRIPT)

    @Test
    fun exactlyThreeAssetsLoad() {
        assertEquals(listOf("/index.html", "/panel.css", "/panel.js"), PanelAssets.all.map { it.path })
        for (asset in PanelAssets.all) {
            assertTrue(asset.size in 1..PanelAssets.MAX_ASSET_BYTES)
            assertTrue(asset.sha256, Regex("^[0-9a-f]{64}$").matches(asset.sha256))
            assertSame(asset, PanelAssets.byPath(asset.path))
        }
        assertEquals(3, PanelAssets.all.map { it.sha256 }.toSet().size)
        assertNull(PanelAssets.byPath("/"))
        assertNull(PanelAssets.byPath("index.html"))
        assertNull(PanelAssets.byPath("/panel/index.html"))
    }

    @Test
    fun assetBytesAreCopies() {
        val first = PanelAssets.SCRIPT.bytes()
        first.fill(0)
        assertNotEquals(0.toByte(), PanelAssets.SCRIPT.bytes()[0])
    }

    @Test
    fun noExternalReferenceDynamicCodeStorageOrCapture() {
        val caseInsensitive = listOf(
            "http:", "https:", "ws:", "wss:", "//", "url(", "@import", "data:", "blob:", "javascript:",
            "innerHTML", "outerHTML", "insertAdjacentHTML", "document.write", "WebSocket", "localStorage",
            "sessionStorage", "indexedDB", "cookie", "getUserMedia", "mediaDevices", "XMLHttpRequest", "import(",
            "navigator", "location", "window.open", "EventSource", "serviceWorker", "SharedWorker", "caches",
            "setTimeout", "setInterval", "sendBeacon", "RTCPeerConnection", "Notification", "addJavascriptInterface",
            "document.domain", "expression(", "behavior:", "srcdoc", "<iframe", "<object", "<embed", "<base",
            "<form", "<img", "<a ", "<svg", "<math", "<template", "<frame"
        )
        val patterns = listOf(Regex("\\beval\\b"), Regex("\\bFunction\\s*\\("), Regex("new\\s+Worker"), Regex("\\bimportScripts\\b"))
        for ((name, content) in listOf("index.html" to html, "panel.css" to css, "panel.js" to js)) {
            for (word in caseInsensitive) assertFalse("$name has $word", content.contains(word, ignoreCase = true))
            for (pattern in patterns) assertFalse("$name has ${pattern.pattern}", pattern.containsMatchIn(content))
        }
    }

    @Test
    fun htmlLoadsOnlyTheTwoLocalFiles() {
        val refs = Regex("\\b(src|href)\\s*=\\s*\"([^\"]*)\"", RegexOption.IGNORE_CASE).findAll(html).map { it.groupValues[2] }.toList()
        assertEquals(listOf("/panel.css", "/panel.js"), refs)
        assertEquals(1, html.occurrences("<script"))
        assertTrue(html.contains("<script src=\"/panel.js\" defer></script>"))
        assertEquals(1, html.occurrences("<link"))
        assertTrue(html.contains("<link rel=\"stylesheet\" href=\"/panel.css\">"))
        assertFalse(html.contains("<style", ignoreCase = true))
        assertFalse(Regex("\\sstyle\\s*=", RegexOption.IGNORE_CASE).containsMatchIn(html))
        assertFalse(Regex("\\son[a-z]+\\s*=", RegexOption.IGNORE_CASE).containsMatchIn(html))
    }

    @Test
    fun htmlCarriesTheSameContentSecurityPolicy() {
        val metaPolicy = PanelApi.CONTENT_SECURITY_POLICY.removeSuffix("; frame-ancestors 'none'")
        assertNotEquals(PanelApi.CONTENT_SECURITY_POLICY, metaPolicy)
        assertTrue(html.contains("<meta http-equiv=\"Content-Security-Policy\" content=\"$metaPolicy\">"))
        assertTrue(html.contains("<meta name=\"referrer\" content=\"no-referrer\">"))
    }

    @Test
    fun htmlUsesRussianLabels() {
        assertTrue(html.contains("<html lang=\"ru\">"))
        assertTrue(html.contains("<title>ЯДжарвис — настройки</title>"))
        assertTrue(html.contains("Джарвис"))
        assertTrue(html.contains("Панель работает только на этом экране. У приложения нет разрешения на сеть."))
        assertTrue(js.contains("ЯДжарвис"))
    }

    @Test
    fun scriptUsesOnlyTextContentAndTheFixedReadRoute() {
        assertTrue(js.startsWith("'use strict';\n"))
        assertEquals(1, js.occurrences("fetch("))
        assertTrue(js.contains("fetch('/api/state', { method: 'GET', credentials: 'omit', cache: 'no-store', redirect: 'error' })"))
        assertEquals(1, js.occurrences("createElement("))
        assertTrue(js.contains("document.createElement(tag)"))
        val tags = Regex("make\\('([a-z0-9]+)'").findAll(js).map { it.groupValues[1] }.toSet()
        assertEquals(setOf("div", "label", "input", "select", "option", "p", "section", "h2"), tags)
        assertTrue(js.contains(".textContent = "))
        assertFalse(js.contains("src", ignoreCase = true))
        assertFalse(js.contains("href", ignoreCase = true))
        assertFalse(js.contains("setAttribute"))
        assertEquals(1, js.occurrences("postMessage("))
        assertTrue(js.contains("port.postMessage(JSON.stringify(message))"))
    }

    @Test
    fun scriptAcceptsOnlyTheFirstHandshakePort() {
        assertTrue(js.contains("var HANDSHAKE = '${PanelBridge.HANDSHAKE}';"))
        assertTrue(js.contains("if (linked || event.data !== HANDSHAKE || !event.ports || event.ports.length !== 1) {"))
        assertTrue(js.contains("var MAX_ID = ${PanelBridge.MAX_ID};"))
        assertTrue(js.contains("reply.type !== 'result'"))
    }

    @Test
    fun scriptRespectsRestrictOnly() {
        assertTrue(js.contains("var restrictOnly = item.web === 'restrict_only';"))
        assertTrue(js.contains("control.disabled = !canWrite() || (restrictOnly && item.value !== true);"))
        assertTrue(js.contains("if (restrictOnly && control.checked) {"))
    }
}
