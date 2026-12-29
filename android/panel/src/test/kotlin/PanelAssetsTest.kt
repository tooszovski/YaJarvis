package local.yajarvis.panel

import local.yajarvis.settings.DisplayPreferences
import local.yajarvis.settings.SettingsRegistry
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

    /**
     * Exact SHA-256 of each shipped file (YJ-071 F8). Change a pin only together with a reviewed change of that
     * file. The pins identify the exact reviewed bytes.
     */
    private val pinnedSha256 = mapOf(
        "/index.html" to "3ae68374eec1222c945e47588680f36098788b11bc12f86698d4b81195767165",
        "/panel.css" to "dbd6a48b355b1d150fb7b364431dd47e2739d3982c527cc07385fbbbe9052dca",
        "/panel.js" to "5012121fc036658cca7c28a5aaed345fd2b6eba5d2e6aabe923b96dac5572d79"
    )

    @Test
    fun assetHashesArePinned() {
        assertEquals(PanelAssets.all.map { it.path }.toSet(), pinnedSha256.keys)
        for (asset in PanelAssets.all) assertEquals("SHA-256 pin of ${asset.path}", pinnedSha256[asset.path], asset.sha256)
    }

    @Test
    fun assetsAreLfOnlyUtf8WithoutBom() {
        for (asset in PanelAssets.all) {
            val bytes = asset.bytes()
            assertFalse("${asset.path} has CR", bytes.contains('\r'.code.toByte()))
            assertFalse("${asset.path} has a BOM", bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte())
            assertEquals("${asset.path} ends with LF", '\n'.code.toByte(), bytes.last())
            assertArrayEquals("${asset.path} is valid UTF-8", bytes, bytes.toString(Charsets.UTF_8).toByteArray(Charsets.UTF_8))
        }
    }

    @Test
    fun assetTypeIsTwoValidatedValues() {
        assertEquals(listOf("text/html", "text/css", "text/javascript"), PanelAssets.all.map { it.mimeType })
        for (asset in PanelAssets.all) {
            assertEquals("utf-8", asset.charset)
            assertEquals("${asset.mimeType}; charset=utf-8", asset.contentType)
        }
        assertThrows(IllegalArgumentException::class.java) { PanelAsset("/x", "text/html; charset=utf-8", byteArrayOf(1)) }
    }

    @Test
    fun reloadStaysEnabledAndRecoversWithoutASecondWrite() {
        assertFalse("reload is never disabled", js.contains("byId('reload').disabled"))
        assertTrue(js.contains("byId('reload').addEventListener('click', reload);"))
        val start = js.indexOf("function reload() {")
        assertTrue(start >= 0)
        val body = js.substring(start, js.indexOf("\n  }\n", start))
        assertEquals("function reload() {\n    recoverId = pendingId;\n    load();", body)
        assertTrue(js.contains(
            "if (pendingId !== 0 && pendingId === recoverId) {\n          pendingId = 0;\n          adopt(body);\n" +
                "          setStatus(TEXT.ready);\n        } else if (pendingId === 0 && adopt(body)) {\n          setStatus(TEXT.ready);\n        }"
        ))
        assertEquals("one write post only, in send()", 1, js.occurrences("postMessage("))
        assertEquals("send(): one definition and one call in each of the two controls", 3, js.occurrences("send("))
        assertTrue("a reply for a dropped write goes to lateReply",
            js.contains("if (pendingId === 0 || (reply.id !== pendingId && reply.id !== 0)) {\n      lateReply(reply.status, body);\n      return;\n    }"))
    }

    /** YJ-096 M1: the page keeps the newest state; an older read or reply never replaces it. */
    @Test
    fun everyStateGoesThroughMonotonicAdopt() {
        assertEquals(1, js.occurrences("function adopt(next) {"))
        assertTrue(js.contains("if (state === null || next.revision >= state.revision) {\n      state = next;\n      return true;\n    }\n    return false;"))
        assertEquals("the only state assignment is in adopt()", 1, Regex("(?<!var )\\bstate = ").findAll(js).count())
        assertTrue(js.contains("var state = null;"))
        assertEquals("adopt: one definition and five calls", 6, js.occurrences("adopt("))
    }

    /** YJ-096 M1: a late reply never sends, takes only a newer state and says saved only when no write waits. */
    @Test
    fun lateReplyAdoptsOnlyANewerStateWithoutAWrite() {
        val start = js.indexOf("function lateReply(status, body) {")
        assertTrue(start >= 0)
        val body = js.substring(start, js.indexOf("\n  }\n", start))
        assertTrue(body.contains("var next = status === 200 ? body : (status === 409 ? body.state : null);"))
        assertTrue(body.contains("if (!validState(next) || !adopt(next)) {\n      return;\n    }"))
        assertTrue(body.contains("if (status === 200 && pendingId === 0) {\n      setStatus(TEXT.saved);\n    }"))
        assertFalse("no write from a late reply", body.contains("send(") || body.contains("postMessage("))
        assertFalse("a late reply does not end the wait of another write", body.contains("pendingId = 0"))
        assertEquals("one definition and one call", 2, js.occurrences("lateReply("))
    }

    /**
     * YJ-096: a JavaScript number is exact only up to 2^53 - 1. The page refuses a larger revision and sends no
     * write at that value, so the reply revision is exact. The store ceiling stays higher (codec limit).
     */
    @Test
    fun revisionStaysAnExactJavaScriptInteger() {
        val limit = (1L shl 53) - 1
        assertTrue(js.contains("var MAX_REVISION = $limit;"))
        assertTrue(limit < local.yajarvis.settings.SettingsSnapshot.MAX_REVISION)
        assertTrue(js.contains("Number.isSafeInteger(value.revision) &&\n      value.revision >= 0 && value.revision <= MAX_REVISION && Array.isArray(value.settings);"))
        assertTrue(js.contains("return state !== null && state.revision >= MAX_REVISION;"))
        assertTrue("no write at the limit", js.contains("return port !== null && pendingId === 0 && state !== null && !atLimit();"))
        assertTrue(js.contains("byId('link').textContent = port === null ? TEXT.noPort : (atLimit() ? TEXT.limit : TEXT.port);"))
    }

    /** YJ-096 B2: the radio rows are 48px touch targets with a visible keyboard focus; no select rule is left. */
    @Test
    fun choiceRowsAreLargeTargetsWithVisibleFocus() {
        assertTrue(css.contains("fieldset.choices { flex: 1 1 100%; min-width: 0; margin: 0; padding: 0; border: 0; }"))
        val choice = css.substring(css.indexOf(".choice {"), css.indexOf("}", css.indexOf(".choice {")))
        assertTrue(choice.contains("min-height: 48px;"))
        assertTrue(choice.contains("display: flex;"))
        assertTrue(css.contains("input[type=\"radio\"] { flex: 0 0 auto; width: 28px; height: 28px; margin: 0; accent-color: var(--accent); }"))
        assertTrue(css.contains(":focus-visible { outline: 3px solid var(--accent); outline-offset: 2px; }"))
        assertTrue(css.contains("min-height: 48px;\n  margin-top: 20px;"))
        assertFalse(css.contains("select"))
    }

    /** YJ-096 N1: the footer about diagnostic entries shows only with a restrict-only setting on the page. */
    @Test
    fun diagnosticsFooterOnlyWithARestrictOnlySetting() {
        assertTrue(html.contains("<p id=\"diagnostics\" class=\"note\" hidden>"))
        assertTrue(js.contains("byId('diagnostics').hidden = !hasRestrictOnly();"))
        assertTrue(js.contains("return item !== null && typeof item === 'object' && item.web === 'restrict_only';"))
        val render = js.substring(js.indexOf("function render() {"), js.indexOf("function send(key, value) {"))
        assertTrue("before the early return, so a null state hides it", render.indexOf("hasRestrictOnly()") < render.indexOf("if (state === null) {"))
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
        assertEquals(setOf("div", "label", "input", "fieldset", "legend", "p", "section", "h2"), tags)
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
        assertTrue(js.contains("if (linked || !fromApp(event) || event.data !== HANDSHAKE || !event.ports || event.ports.length !== 1) {"))
        assertTrue(js.contains("var MAX_ID = ${PanelBridge.MAX_ID};"))
        assertTrue(js.contains("reply.type !== 'result'"))
    }

    @Test
    fun scriptGuardsTheHandshakeSourceAndOrigin() {
        assertEquals(1, js.occurrences("function fromApp(event) {"))
        assertTrue(js.contains("return event.source === null && (event.origin === '' || event.origin === window.origin);"))
        assertEquals("one message listener only", 1, js.occurrences("addEventListener('message'"))
        assertEquals("one definition and one call", 2, js.occurrences("fromApp("))
        assertTrue("the guard runs before the port is taken", js.indexOf("!fromApp(event)") < js.indexOf("port = event.ports[0];"))
        assertEquals(1, js.occurrences("port = event.ports[0];"))
        for (word in listOf("window.postMessage", "opener", "window.parent", "window.top", "'*'", "\"*\"", "document.referrer")) {
            assertFalse("panel.js has $word", js.contains(word))
        }
    }

    @Test
    fun noAudioSecretOrTokenAccess() {
        val words = listOf(
            "audio", "speech", "microphone", "MediaRecorder", "MediaStream", "AudioContext", "webkitSpeech",
            "token", "secret", "password", "Authorization", "Bearer", "apiKey", "api_key",
            "settings.json", "seed.json", "yandex", "vless", "vmess", "trojan", "AIza", "sk-", "xai-", "eyJ",
            "clipboard", "geolocation", "bluetooth", "usb", "serial", "share("
        )
        for ((name, content) in listOf("index.html" to html, "panel.css" to css, "panel.js" to js)) {
            for (word in words) assertFalse("$name has $word", content.contains(word, ignoreCase = true))
        }
    }

    @Test
    fun diagnosticTextsSayHideNotTurnOff() {
        for ((name, content) in listOf("index.html" to html, "panel.js" to js)) {
            assertFalse("$name says turn off", content.contains("выключ", ignoreCase = true))
            assertFalse("$name says turn on", content.contains("включ", ignoreCase = true))
        }
        assertTrue(html.contains("<p id=\"diagnostics\" class=\"note\" hidden>Пункты диагностики Джарвиса здесь можно только скрыть. Скрытие не останавливает уже запущенную проверку. Показать пункты снова можно только в настройках приложения.</p>"))
        assertTrue(js.contains("restrictOn: 'Пункт показан. Здесь его можно только скрыть. Скрытие не останавливает уже запущенную проверку.',"))
        assertTrue(js.contains("restrictOff: 'Пункт скрыт. Показать его снова можно только в настройках приложения ЯДжарвис.'"))
    }

    @Test
    fun noLinkTextNamesTheNativeFallback() {
        val text = "Связь с приложением не установлена: здесь изменения недоступны. Изменить настройки можно в настройках приложения ЯДжарвис."
        assertTrue(html.contains("<p id=\"link\" class=\"note\">$text</p>"))
        assertTrue(js.contains("noPort: '$text',"))
    }

    @Test
    fun boundedReadStopsAtTheLimit() {
        fun oneByteStream(size: Int) = object : java.io.InputStream() {
            var left = size
            override fun read(): Int = if (left-- > 0) 'a'.code else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                if (left <= 0) return -1
                b[off] = 'a'.code.toByte()
                left--
                return 1
            }
        }
        assertEquals(0, PanelAssets.readBounded(oneByteStream(0), 10).size)
        assertEquals(5, PanelAssets.readBounded(oneByteStream(5), 10).size)
        assertEquals(10, PanelAssets.readBounded(oneByteStream(10), 10).size)
        assertEquals(10, PanelAssets.readBounded(oneByteStream(11), 10).size)
        val big = oneByteStream(100_000)
        assertEquals(PanelAssets.MAX_ASSET_BYTES + 1, PanelAssets.readBounded(big, PanelAssets.MAX_ASSET_BYTES + 1).size)
        assertEquals("no byte past the limit is read", 100_000 - PanelAssets.MAX_ASSET_BYTES - 1, big.left)
        val bytes = ByteArray(20_000) { (it % 127).toByte() }
        assertArrayEquals(bytes, PanelAssets.readBounded(java.io.ByteArrayInputStream(bytes), 20_000))
        assertArrayEquals(bytes.copyOf(12_345), PanelAssets.readBounded(java.io.ByteArrayInputStream(bytes), 12_345))
        assertEquals(0, PanelAssets.readBounded(java.io.ByteArrayInputStream(bytes), 0).size)
    }

    /**
     * YJ-089: a choice is a native radio group, never an HTML select. A select may open a system popup window in
     * the WebView; that window takes the focus and the app then closes the panel (fail closed).
     */
    @Test
    fun choiceIsANativeRadioGroupWithoutSelect() {
        for (word in listOf("make('select'", "make('option'", ".selected", "control.value")) {
            assertFalse("panel.js has $word", js.contains(word))
        }
        assertEquals(1, js.occurrences("function choiceGroup(item, controlId) {"))
        assertTrue(js.contains("if (item.kind === 'choice' && Array.isArray(item.options)) {\n      wrap.appendChild(choiceGroup(item, controlId));"))
        assertTrue("group name from a legend", js.contains("group.appendChild(make('legend', 'name', String(item.label)));"))
        assertTrue(js.contains("radio.type = 'radio';"))
        assertTrue("one group per key", js.contains("radio.name = controlId;"))
        assertTrue(js.contains("radio.checked = option.id === item.value;"))
        assertTrue("disabled while a write waits or without a port", js.contains("radio.disabled = !canWrite();"))
        assertTrue("label text only; the radio goes in front of it", js.contains("choice.insertBefore(radio, choice.firstChild);"))
        assertTrue("a write only for the newly checked option",
            js.contains("if (radio.checked) {\n          send(item.key, radio.value);\n        }"))
        assertFalse("no ARIA attribute writes", js.contains(".role ="))
    }

    @Test
    fun renderKeepsTheKeyboardFocusOfASettingControl() {
        assertEquals(1, js.occurrences("function rememberFocus(root) {"))
        assertEquals(1, js.occurrences("function restoreFocus() {"))
        assertTrue(js.contains("focusId = active.id && root.contains(active) ? active.id : '';"))
        assertTrue("never a disabled control", js.contains("if (target !== null && !target.disabled) {\n      target.focus();"))
        assertEquals("one focus call only", 1, js.occurrences(".focus("))
        val render = js.substring(js.indexOf("function render() {"), js.indexOf("function send(key, value) {"))
        assertTrue("remember before the old nodes go", render.indexOf("rememberFocus(root);") < render.indexOf("root.removeChild("))
        assertTrue("restore after the new nodes exist", render.indexOf("section.appendChild(row(item));") < render.indexOf("restoreFocus();"))
    }

    // ---- YJ-140: one readable text scale, white descriptions ------------------------------------------------

    private fun functionBody(name: String): String {
        val start = js.indexOf("function $name {")
        assertTrue("panel.js has function $name", start >= 0)
        return js.substring(start, js.indexOf("\n  }\n", start))
    }

    private val optionIds get() = SettingsRegistry.TEXT_SCALE.options.map { it.id }

    /** The CSS root percentage of one option, from the same scale as the native theme. */
    private fun percent(id: String): Int = Math.round(DisplayPreferences.textScale(id) * 100)

    @Test
    fun scriptTextScaleComesOnlyFromTheAcceptedState() {
        assertTrue("the known ids are the registry options", js.contains("var TEXT_SCALES = [${optionIds.joinToString(", ") { "'$it'" }}];"))
        val body = functionBody("textScale()")
        assertTrue("conservative default", body.contains("var scale = 'normal';"))
        assertTrue("no state gives the default", body.contains("if (state !== null) {"))
        assertTrue("only the text scale choice of the state counts", body.contains(
            "if (item !== null && typeof item === 'object' && item.key === '${SettingsRegistry.TEXT_SCALE.id}' && item.kind === 'choice' &&\n" +
                "            TEXT_SCALES.indexOf(item.value) >= 0) {\n          scale = item.value;\n        }"
        ))
        assertEquals("one definition and one call", 2, js.occurrences("textScale("))
        assertEquals("one write of the size, only in render()", 1, js.occurrences("dataset"))
        assertEquals(1, js.occurrences("documentElement"))
        val render = js.substring(js.indexOf("function render() {"), js.indexOf("function send(key, value) {"))
        val apply = render.indexOf("document.documentElement.dataset.textScale = textScale();")
        assertTrue("render() applies the size", apply >= 0)
        assertTrue("before the early return, so each render applies it", apply < render.indexOf("if (state === null) {"))
        for (word in listOf(".style", "documentElement.className", "classList", "setProperty", "insertRule", "cssText")) {
            assertFalse("panel.js has $word", js.contains(word))
        }
    }

    /** Each path that adopts a state renders it after, so the size never stays at an older state (no stale size). */
    @Test
    fun everyAdoptedStateIsRenderedWithItsSize() {
        for (name in listOf("lateReply(status, body)", "onPortMessage(event)")) {
            val body = functionBody(name)
            assertTrue("$name renders after its last adopt", body.lastIndexOf("render();") > body.lastIndexOf("adopt("))
        }
        val load = js.substring(js.indexOf("function load() {"), js.indexOf("function reload() {"))
        assertTrue("load renders after its adopt", load.lastIndexOf("render();") > load.lastIndexOf("adopt("))
    }

    /** The accepted state of a read, a write reply and a stale reply carries the value that the script reads. */
    @Test
    fun acceptedStateFixturesCarryTheScaleTheScriptReads() {
        val value = Regex("\"key\":\"${Regex.escape(SettingsRegistry.TEXT_SCALE.id)}\"[^{}]*?\"kind\":\"choice\",\"value\":\"([a-z]+)\"")
        fun shown(json: String): String = requireNotNull(value.find(json)) { json }.groupValues[1]
        val fixture = PanelFixture()
        assertEquals("normal", shown(fixture.bridge.onMessage("{\"type\":\"state\",\"id\":1}")))
        var revision = 0L
        for ((index, id) in (optionIds.reversed() + optionIds).withIndex()) {
            val reply = fixture.bridge.onMessage("{\"type\":\"write\",\"id\":${index + 2},\"revision\":$revision,\"${SettingsRegistry.TEXT_SCALE.id}\":\"$id\"}")
            revision = fixture.repository.current().revision
            if (reply.contains("\"status\":200,")) {
                assertEquals(id, shown(reply))
            } else {
                // A write of the shown value changes nothing; the store keeps the same value.
                assertEquals(id, fixture.repository.current().choice(SettingsRegistry.TEXT_SCALE))
            }
            assertEquals(id, shown(fixture.bridge.onMessage("{\"type\":\"state\",\"id\":99}")))
            assertTrue("the script knows $id", js.contains("'$id'"))
        }
        // A stale write gets 409 with the current state; the script adopts that state and shows its size.
        val stale = fixture.bridge.onMessage("{\"type\":\"write\",\"id\":100,\"revision\":0,\"${SettingsRegistry.TEXT_SCALE.id}\":\"huge\"}")
        assertTrue(stale, stale.contains("\"status\":409,"))
        assertEquals(fixture.repository.current().choice(SettingsRegistry.TEXT_SCALE), shown(stale))
    }

    @Test
    fun cssScalesAllTextThroughOneRootAttribute() {
        val sizes = Regex("font-size:\\s*([^;]+);").findAll(css).map { it.groupValues[1].trim() }.toList()
        val roots = setOf("100%") + optionIds.filter { percent(it) != 100 }.map { "${percent(it)}%" }
        assertEquals("normal is the browser default", 100, percent("normal"))
        for (size in sizes) {
            assertTrue("font-size $size is rem or a root rule", size in roots || Regex("^\\d+(\\.\\d+)?rem$").matches(size))
        }
        assertEquals("one root size rule per option, normal at the root", roots.size, sizes.count { it in roots })
        assertTrue(css.contains(":root {\n  color-scheme: dark;"))
        assertTrue(css.contains("  font-size: 100%;\n}"))
        for (id in optionIds.filter { percent(it) != 100 }) {
            assertTrue("rule of $id", css.contains(":root[data-text-scale=\"$id\"] { font-size: ${percent(id)}%; }"))
        }
        assertEquals(optionIds.size - 1, css.occurrences("data-text-scale"))
        assertTrue("the 0.4 body size stays at normal", css.contains("font-size: 1.25rem;"))
        // Touch targets and controls keep their px size at every scale.
        assertTrue(css.contains("input[type=\"checkbox\"] { width: 32px; height: 32px; margin: 8px; accent-color: var(--accent); }"))
        assertTrue(css.contains("min-height: 48px;\n  margin-top: 20px;\n  font-size: 1.125rem;"))
        assertFalse("no px text size", Regex("font-size:\\s*[0-9.]+px").containsMatchIn(css))
        assertFalse("no compounding em text size", Regex("font-size:\\s*[0-9.]+em").containsMatchIn(css))
    }

    @Test
    fun cssDescriptionsAreWhiteAndTheAccentStays() {
        assertTrue(css.contains("--fg: #ffffff;"))
        assertFalse("no muted gray text", css.contains("--muted"))
        assertTrue(css.contains(".note { color: var(--fg);"))
        assertTrue(css.contains(".hint { flex: 1 1 100%; margin: 0; color: var(--fg);"))
        assertTrue("accent unchanged", css.contains("--accent: #7cc4ff;"))
        assertTrue(css.contains("h2 { font-size: 1.375rem; margin: 24px 0 8px; color: var(--accent); }"))
        assertTrue("disabled affordance unchanged", css.contains("input:disabled, button:disabled { opacity: 0.5; }"))
        val colors = Regex("(?<![-\\w])color:\\s*([^;]+);").findAll(css).map { it.groupValues[1].trim() }.toSet()
        assertEquals("text is white or accent only", setOf("var(--fg)", "var(--accent)"), colors)
    }

    @Test
    fun scriptRespectsRestrictOnly() {
        assertTrue(js.contains("var restrictOnly = item.web === 'restrict_only';"))
        assertTrue(js.contains("control.disabled = !canWrite() || (restrictOnly && item.value !== true);"))
        assertTrue(js.contains("if (restrictOnly && control.checked) {"))
    }
}
