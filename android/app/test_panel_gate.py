"""Red/green tests of panel_gate.py. Synthetic source trees and APK zips in temporary directories, plus one
read-only check of the committed tree.

Run: python3 -I app/test_panel_gate.py   (from android/; :app:testPanelGate runs it).
"""
import contextlib
import hashlib
import io
import pathlib
import shutil
import sys
import tempfile
import unittest
import warnings
import zipfile
from unittest import mock

HERE = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import panel_gate as gate  # noqa: E402

PAGES = {
    'panel/index.html': b'<!doctype html>\n<p>fixture</p>\n',
    'panel/panel.css': b'body { margin: 0; }\n',
    'panel/panel.js': b"'use strict';\n",
}


def sha(data):
    return hashlib.sha256(data).hexdigest()


def assets_test(pins):
    lines = ',\n'.join(f'        "/{name[len("panel/"):]}" to "{digest}"' for name, digest in pins.items())
    return ('class PanelAssetsTest {\n'
            '    private val pinnedSha256 = mapOf(\n' + lines + '\n    )\n}\n')


ASSETS = '''object PanelAssets {
    const val MAX_ASSET_BYTES = 64 * 1024

    val INDEX: PanelAsset = load("/index.html", "panel/index.html", "text/html")
    val STYLE: PanelAsset = load("/panel.css", "panel/panel.css", "text/css")
    val SCRIPT: PanelAsset = load("/panel.js", "panel/panel.js", "text/javascript")
}
'''

LOCAL_PANEL = '''package local.yajarvis.kotlin.app

import android.net.Uri
import android.net.http.SslError
import android.webkit.WebView
import local.yajarvis.panel.PanelGate

// The page never gets addJavascriptInterface or evaluateJavascript, and file:// stays closed.
/* A block comment that names java.net.Socket and loadData( is not code. */
internal class LocalPanel {
    fun open(activity: Any) = WebView(activity)

    fun configure(view: WebView, s: Any, cookies: Any): Boolean {
        WebView.setWebContentsDebuggingEnabled(false)
        s.blockNetworkLoads = true
        s.blockNetworkImage = true
        s.javaScriptCanOpenWindowsAutomatically = false
        s.setSupportMultipleWindows(false)
        s.allowFileAccess = false
        s.allowContentAccess = false
        s.allowFileAccessFromFileURLs = false
        s.allowUniversalAccessFromFileURLs = false
        s.domStorageEnabled = false
        s.databaseEnabled = false
        s.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        cookies.setAcceptCookie(false)
        cookies.setAcceptThirdPartyCookies(view, false)
        view.setNetworkAvailable(false)
        return s.blockNetworkLoads &&
            !s.allowFileAccess &&
            !s.allowContentAccess &&
            !s.allowUniversalAccessFromFileURLs &&
            true
    }

    fun start(view: WebView) {
        view.loadUrl(PanelApi.ENTRY_URL)
    }

    fun handshake(view: WebView, page: Any) {
        view.postWebMessage(WebMessage(PanelBridge.HANDSHAKE, arrayOf(page)), Uri.parse(PanelBridge.HANDSHAKE_TARGET_ORIGIN))
    }

    fun ssl(error: SslError?) = Unit
    val label = "${if (error == null) { "a" } else "b"} // still a string"
}
'''

APP_MANIFEST = '''<manifest xmlns:android="http://schemas.android.com/apk/res/android" xmlns:tools="http://schemas.android.com/tools">
    <uses-permission android:name="${applicationId}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION" tools:node="remove"/>
    <!-- No INTERNET permission and no usesCleartextTraffic: this comment is not checked. -->
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE"/>
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_MICROPHONE"/>
    <uses-permission android:name="android.permission.RECORD_AUDIO"/>
    <uses-permission android:name="android.permission.POST_NOTIFICATIONS"/>
    <application android:allowBackup="false" android:label="x">
        <activity android:name=".MainActivity" android:exported="true"/>
    </application>
</manifest>
'''
AUDIO_MANIFEST = '''<manifest xmlns:android="http://schemas.android.com/apk/res/android">
    <uses-permission android:name="android.permission.RECORD_AUDIO"/>
</manifest>
'''

ADMISSION = '    private fun {name}() {{\n        // A comment line inside the body.\n        if (remote.busy) return\n    }}\n\n'

MAIN_ACTIVITY = ('package local.yajarvis.kotlin.app\nimport local.yajarvis.panel.PanelGate\n\n'
                 'class MainActivity {\n'
                 '    val p = LocalPanel(); val w = WIRED_SETTINGS\n'
                 '    fun copy() = ClipData.newPlainText("a", "b")\n'
                 '    private val panelHost = object : PanelHost {\n'
                 '        override fun panelAdmitted(): Boolean = remote.webPanel && settingsAdmitted()\n'
                 '    }\n'
                 '    private val remoteHost = object : RemoteFeaturesHost {\n'
                 '        override fun remoteAdmitted(): Boolean = remoteEntryAdmitted()\n'
                 '    }\n'
                 '    private val remote: RemoteFeatures = remoteFeatures(remoteHost)\n\n'
                 '    fun onCreate() {\n'
                 '        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)\n'
                 '        show(PanelGate.refusal(settingsRepository, WIRED_SETTINGS), remote.webPanel, notice)\n'
                 '    }\n\n'
                 '    /** The admissions. remote.busy in a comment does not count. */\n' +
                 ''.join(ADMISSION.format(name=name) for name in gate.ADMISSIONS) +
                 '    fun openPanel() {\n        if (!remote.webPanel) {\n            return\n        }\n    }\n\n'
                 '    fun closeProcess() = remote.close()\n'
                 '    fun onWindowFocusChanged() = remote.leave(RemoteLeave.WINDOW)\n'
                 '    fun onPause() = remote.leave(RemoteLeave.PAUSE)\n'
                 '    fun onStop() = remote.leave(RemoteLeave.BACKGROUND)\n'
                 '    fun onUserLeaveHint() = remote.leave(RemoteLeave.BACKGROUND)\n'
                 '    fun onDestroy() = remote.close()\n'
                 '}\n')

REMOTE_SEAM = ('package local.yajarvis.kotlin.app\n'
               '/* The seam. Dialog, Toast, Bundle, internal fun remoteFeatures( and java.net are comment words. */\n'
               'internal interface RemoteFeatures {\n    val busy: Boolean\n    val webPanel: Boolean\n'
               '    fun enter(): RemoteEntry\n}\n'
               'internal enum class RemoteEntry { ENTERED, NOT_ADMITTED, UNAVAILABLE_IN_BUILD, CLOSED }\n'
               'internal enum class RemoteLeave { BACK, USER, WINDOW, PAUSE, BACKGROUND }\n')

OFFLINE_STUB = ('package local.yajarvis.kotlin.app\n'
                'internal fun remoteFeatures(host: RemoteFeaturesHost): RemoteFeatures = OfflineRemoteFeatures\n'
                'private object OfflineRemoteFeatures : RemoteFeatures {\n'
                '    override val busy: Boolean get() = false\n'
                '    override val webPanel: Boolean get() = true\n'
                '    override fun enter(): RemoteEntry = RemoteEntry.UNAVAILABLE_IN_BUILD\n'
                '}\n')

CONNECTED_STUB = ('package local.yajarvis.kotlin.app\n'
                  '// RemoteEntry.ENTERED, java.net.Socket, Dialog and window.clearFlags( in a comment are not code.\n'
                  'internal fun remoteFeatures(host: RemoteFeaturesHost): RemoteFeatures = ConnectedRemoteFeatures(host)\n'
                  'private class ConnectedRemoteFeatures(private val host: RemoteFeaturesHost) : RemoteFeatures {\n'
                  '    override val busy: Boolean get() = processOwner != null\n'
                  '    override val webPanel: Boolean get() = false\n'
                  '    override fun enter(): RemoteEntry { return RemoteEntry.ENTERED }\n'
                  '}\n')

CONNECTED_ACTIVITY = '<activity android:name=".MainActivity" android:label="Джарвис · Сеть" tools:replace="android:label"/>'
CONNECTED_MANIFEST = ('<manifest xmlns:android="http://schemas.android.com/apk/res/android" '
                      'xmlns:tools="http://schemas.android.com/tools">\n'
                      '    <!-- No ACCESS_NETWORK_STATE, service or networkSecurityConfig: this comment is not checked. -->\n'
                      '    <uses-permission android:name="android.permission.INTERNET"/>\n'
                      '    <application android:label="Джарвис · Сеть" android:usesCleartextTraffic="false" '
                      'tools:replace="android:label">\n'
                      '        ' + CONNECTED_ACTIVITY + '\n'
                      '    </application>\n'
                      '</manifest>\n')

GRADLE_PROPERTIES = 'android.useAndroidX=true\n# yajarvis.connected=true is only a comment\nyajarvis.connectedNote=1\n'

SOURCES = {
    'app/src/main/kotlin/LocalPanel.kt': LOCAL_PANEL,
    'app/src/main/kotlin/MainActivity.kt': MAIN_ACTIVITY,
    'app/src/main/kotlin/RemoteFeatures.kt': REMOTE_SEAM,
    'app/src/offline/kotlin/OfflineRemoteFeatures.kt': OFFLINE_STUB,
    'app/src/connected/kotlin/ConnectedRemoteFeatures.kt': CONNECTED_STUB,
    'app/src/main/kotlin/SettingsFiles.kt':
        'package local.yajarvis.kotlin.app\nimport local.yajarvis.settings.SettingsRegistry\n'
        'internal val WIRED_SETTINGS = 1\nobject AppSettings { fun f(c: Context) = File(c.filesDir, "s.txt") }\n',
    'app/src/main/kotlin/SettingsScreen.kt':
        'package local.yajarvis.kotlin.app\n'
        'val text = "Веб-панель недоступна: нет рабочего системного WebView. Настройки работают здесь."\n',
    'app/src/main/kotlin/BackgroundMicService.kt':
        'package local.yajarvis.kotlin.app\n// Never a settings screen and never the panel.\n'
        'class BackgroundMicService { fun i(c: Context) = Intent(c, BackgroundMicService::class.java) }\n',
    'app/src/main/kotlin/BackgroundMicNotification.kt': 'package local.yajarvis.kotlin.app\nobject BackgroundMicNotification\n',
    'app/src/main/kotlin/CommandCards.kt':
        'package local.yajarvis.kotlin.app\nimport local.yajarvis.settings.SettingsSnapshot\nobject CommandCards\n',
    'audio/src/main/kotlin/AndroidAudio.kt':
        'package local.yajarvis.audio\n'
        '/** Never opens a settings screen /* nested: no panel */ and this is still the comment. */\n'
        'class AndroidAudio { val route = "a // b"; val k = 1 }\n',
    'speech/src/main/kotlin/local/yajarvis/speech/vosk/VoskSpeech.kt':
        'package local.yajarvis.speech.vosk\nobject VoskSpeech { val c = \'"\' }\n',
    'native-integration/src/main/kotlin/NativeClarifier.kt': 'package local.yajarvis.nativeintegration\nobject NativeClarifier\n',
    'domain/src/main/kotlin/settings/Settings.kt': 'package local.yajarvis.settings\nobject SettingsRegistry\n',
    'panel/src/main/kotlin/PanelAssets.kt': ASSETS,
}
for _name in ('SpeechRecognition.kt', 'WakeRecognition.kt', 'WakeRunner.kt', 'ForegroundWake.kt', 'Runner.kt', 'Session.kt',
              'BackgroundMicRunner.kt', 'BackgroundMicSession.kt', 'TtsProbe.kt'):
    SOURCES['domain/src/main/kotlin/' + _name] = 'package local.yajarvis.session\n// A settings screen is never started.\n'


class Tree:
    """A complete synthetic android directory that passes the gate."""

    def __init__(self, tmp):
        self.root = pathlib.Path(tmp) / 'android'
        self.pins = {name: sha(data) for name, data in PAGES.items()}
        files = dict(SOURCES)
        files['panel/src/test/kotlin/PanelAssetsTest.kt'] = assets_test(self.pins)
        files['app/src/main/AndroidManifest.xml'] = APP_MANIFEST
        files['audio/src/main/AndroidManifest.xml'] = AUDIO_MANIFEST
        files['speech/src/main/AndroidManifest.xml'] = '<?xml version="1.0" encoding="utf-8"?>\n<manifest />\n'
        files[gate.CONNECTED_MANIFEST] = CONNECTED_MANIFEST
        files[gate.GRADLE_PROPERTIES] = GRADLE_PROPERTIES
        for rel, text in files.items():
            self.write(rel, text)
        for name, data in PAGES.items():
            self.path(gate.RESOURCES + '/' + name).parent.mkdir(parents=True, exist_ok=True)
            self.path(gate.RESOURCES + '/' + name).write_bytes(data)

    def path(self, rel):
        return self.root / rel

    def write(self, rel, text):
        self.path(rel).parent.mkdir(parents=True, exist_ok=True)
        self.path(rel).write_text(text, encoding='utf-8')

    def read(self, rel):
        return self.path(rel).read_text(encoding='utf-8')

    def replace(self, rel, old, new):
        text = self.read(rel)
        if old not in text:
            raise AssertionError(f'fixture text {old!r} not in {rel}')
        self.write(rel, text.replace(old, new))

    def append(self, rel, text):
        self.write(rel, self.read(rel) + text)


class FixtureCase(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory(prefix='yajarvis-panel-gate-test.')
        self.tmp = pathlib.Path(self._tmp.name)
        self.tree = Tree(self._tmp.name)

    def tearDown(self):
        self._tmp.cleanup()

    def fresh(self):
        shutil.rmtree(self.tree.root)
        self.tree = Tree(self._tmp.name)


class CodeOnlyTest(unittest.TestCase):
    def test_comments_go_strings_stay(self):
        cases = {
            'val a = "x // y" // gone\nval b = 1': 'val a = "x // y" \nval b = 1',
            'a /* 1 /* 2 */ 3 */ b': 'a   b',
            '"${f("/*")}" + x // c': '"${f("/*")}" + x ',
            'val q = \'"\' // c\nval r = 2': 'val q = \'"\' \nval r = 2',
            '"""a // b""" // c': '"""a // b""" ',
            '"a\\" // b" // c': '"a\\" // b" ',
            '"${m.getOrElse(k) { "}" }}" /* c */ + y': '"${m.getOrElse(k) { "}" }}"   + y',
        }
        for text, expected in cases.items():
            with self.subTest(text=text):
                self.assertEqual(gate.code_only(text), expected)


class PanelSourceTest(FixtureCase):
    def check(self, pins=None):
        gate.check_panel_source(self.tree.root, self.tree.pins if pins is None else pins)

    def test_green(self):
        self.check()

    def test_red_changed_page_byte(self):
        for name, data in PAGES.items():
            with self.subTest(name=name):
                self.tree.path(gate.RESOURCES + '/' + name).write_bytes(data[:-1] + b' ')
                with self.assertRaisesRegex(gate.GateError, f'{name}: SHA-256 .* differs from the pin'):
                    self.check()
                self.tree.path(gate.RESOURCES + '/' + name).write_bytes(data)
        self.check()

    def test_red_extra_or_missing_resource(self):
        for rel in ('panel/extra.js', 'panel/sub/index.html', 'other.txt', 'panel/.hidden'):
            with self.subTest(case='extra', rel=rel):
                path = self.tree.path(gate.RESOURCES + '/' + rel)
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(b'x\n')
                with self.assertRaisesRegex(gate.GateError, 'must hold exactly'):
                    self.check()
                self.fresh()
        for name in PAGES:
            with self.subTest(case='missing', name=name):
                self.tree.path(gate.RESOURCES + '/' + name).unlink()
                with self.assertRaisesRegex(gate.GateError, 'must hold exactly'):
                    self.check()
                self.fresh()

    def test_red_symlink_page(self):
        name = 'panel/panel.css'
        target = self.tmp / 'elsewhere.css'
        target.write_bytes(PAGES[name])
        self.tree.path(gate.RESOURCES + '/' + name).unlink()
        self.tree.path(gate.RESOURCES + '/' + name).symlink_to(target)
        with self.assertRaisesRegex(gate.GateError, 'missing file'):
            self.check()

    def test_red_size_out_of_bounds(self):
        name = 'panel/panel.js'
        for data in (b'', b'a' * (gate.MAX_BYTES + 1)):
            with self.subTest(size=len(data)):
                self.tree.path(gate.RESOURCES + '/' + name).write_bytes(data)
                pins = dict(self.tree.pins, **{name: sha(data)})
                self.tree.write(gate.ASSETS_TEST, assets_test(pins))
                with self.assertRaisesRegex(gate.GateError, f'{name}: size {len(data)} is not in'):
                    self.check(pins)
                self.fresh()

    def test_red_test_pins_differ(self):
        cases = {
            'other digest': assets_test(dict(self.tree.pins, **{'panel/panel.css': '0' * 64})),
            'fourth file': assets_test(dict(self.tree.pins, **{'panel/extra.js': '0' * 64})),
            'missing file': assets_test({k: v for k, v in self.tree.pins.items() if k != 'panel/panel.js'}),
        }
        for case, text in cases.items():
            with self.subTest(case=case):
                self.tree.write(gate.ASSETS_TEST, text)
                with self.assertRaisesRegex(gate.GateError, 'pins differ from the literal pins'):
                    self.check()
        text = assets_test(self.tree.pins)
        first = text.splitlines()[2]
        self.tree.write(gate.ASSETS_TEST, text.replace(first, first + '\n' + first))
        with self.assertRaisesRegex(gate.GateError, 'pinned twice'):
            self.check()
        self.tree.write(gate.ASSETS_TEST, text.replace(first, first + '\n        // a comment'))
        with self.assertRaisesRegex(gate.GateError, 'unexpected line'):
            self.check()
        self.tree.write(gate.ASSETS_TEST, 'class PanelAssetsTest\n')
        with self.assertRaisesRegex(gate.GateError, 'no pinnedSha256 block'):
            self.check()

    def test_red_assets_source_changed(self):
        cases = {
            'fourth load': ('    val SCRIPT', '    val EXTRA: PanelAsset = load("/x.js", "panel/x.js", "text/javascript")\n'
                                            '    val SCRIPT', 'page load list'),
            'other resource': ('"panel/panel.css"', '"other/panel.css"', 'page load list'),
            'larger bound': ('64 * 1024', '128 * 1024', 'MAX_ASSET_BYTES'),
        }
        for case, (old, new, message) in cases.items():
            with self.subTest(case=case):
                self.tree.replace(gate.ASSETS_SOURCE, old, new)
                with self.assertRaisesRegex(gate.GateError, message):
                    self.check()
                self.tree.write(gate.ASSETS_SOURCE, ASSETS)

    def test_red_literal_pins_name_other_files(self):
        with self.assertRaisesRegex(gate.GateError, 'literal pins do not name'):
            self.check(dict(self.tree.pins, **{'panel/extra.js': '0' * 64}))


class IsolationTest(FixtureCase):
    def problems(self):
        return gate.isolation_problems(self.tree.root)

    def assert_problem(self, message):
        problems = self.problems()
        self.assertTrue(any(message in p for p in problems), f'{message!r} not in {problems}')

    def test_green_with_comment_and_string_mentions(self):
        self.assertEqual(self.problems(), [])
        gate.check_source(self.tree.root, self.tree.pins)

    def test_red_cases(self):
        audio = 'audio/src/main/kotlin/AndroidAudio.kt'
        speech = 'speech/src/main/kotlin/local/yajarvis/speech/vosk/VoskSpeech.kt'
        panel = gate.LOCAL_PANEL
        screen = gate.APP + 'SettingsScreen.kt'
        files = gate.APP + 'SettingsFiles.kt'
        manifest = 'app/src/main/AndroidManifest.xml'
        cases = {
            'audio imports settings': (audio, 'append', 'import local.yajarvis.settings.SettingsRegistry\n',
                                       'audio or speech code names settings'),
            'speech names the panel gate': (speech, 'append', 'val g = PanelGate\n', 'audio or speech code names Panel'),
            'speech string names settings': (speech, 'append', 'val t = "Settings"\n', 'audio or speech code names Settings'),
            'code after a // string': (audio, 'append', 'val u = "x//y"; val p = SettingsRepository\n',
                                       'audio or speech code names Settings'),
            'domain session names settings': ('domain/src/main/kotlin/Session.kt', 'append', 'val s = settings\n',
                                              'audio or speech code names settings'),
            'probe service names the wired keys': (gate.APP + 'BackgroundMicService.kt', 'append',
                                                   'val w = WIRED_SETTINGS\n', 'names the panel or the settings owner'),
            'other app file opens the panel': (gate.APP + 'CommandCards.kt', 'append', 'val p = LocalPanel.open()\n',
                                               'names the panel or the settings owner'),
            'other app file imports the panel core': (gate.APP + 'CommandCards.kt', 'append',
                                                      'import local.yajarvis.panel.PanelApi\n',
                                                      'names the panel or the settings owner'),
            'injected object': (panel, 'append', 'fun x(v: WebView) = v.addJavascriptInterface(Any(), "app")\n',
                                'injected page object'),
            'script into the page': (screen, 'append', 'fun x(v: Any) = v.evaluateJavascript("1", null)\n',
                                     'script run into the page'),
            'file access enabled': (panel, 'replace', ('s.allowFileAccess = false', 's.allowFileAccess = true'),
                                    'WebView file or content access enabled'),
            'content access setter': (panel, 'append', 'fun x(s: Any) = s.setAllowContentAccess(true)\n',
                                      'WebView file or content access enabled'),
            'network loads enabled': (panel, 'replace', ('s.blockNetworkLoads = true', 's.blockNetworkLoads = false'),
                                      'WebView network enabled'),
            'network loads line gone': (panel, 'replace', ('        s.blockNetworkLoads = true\n', ''),
                                        "missing policy line 's.blockNetworkLoads = true'"),
            'network available': (screen, 'append', 'fun x(v: Any) = v.setNetworkAvailable(true)\n',
                                  'WebView network enabled'),
            'mixed content': (panel, 'append', 'val m = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW\n',
                              'WebView mixed content'),
            'debugging': (panel, 'append', 'fun d() = WebView.setWebContentsDebuggingEnabled(true)\n',
                          'WebView debugging enabled'),
            'dom storage': (panel, 'replace', ('s.domStorageEnabled = false', 's.domStorageEnabled = true'),
                            'WebView storage enabled'),
            'java.net in speech': (speech, 'append', 'import java.net.URL\n', 'network API'),
            'socket in native': ('native-integration/src/main/kotlin/NativeClarifier.kt', 'append',
                                 'val s = java.nio.channels.SocketChannel.open()\n', 'network API'),
            'http client in domain settings': ('domain/src/main/kotlin/settings/Settings.kt', 'append',
                                               'val c: HttpURLConnection? = null\n', 'network API'),
            'http package in the panel': (panel, 'append', 'import android.net.http.HttpResponseCache\n', 'network API'),
            'file url': (panel, 'append', 'val f = "file:///sdcard/x.html"\n', 'file or content URL'),
            'content url in the panel core': ('panel/src/main/kotlin/PanelAssets.kt', 'append',
                                              'val c = "content://x"\n', 'file or content URL'),
            'second page load': (panel, 'append', 'fun again(v: WebView) = v.loadUrl(PanelApi.ENTRY_URL)\n',
                                 "expected exactly one call 'view.loadUrl(PanelApi.ENTRY_URL)', found 2"),
            'other entry url': (panel, 'replace', ('view.loadUrl(PanelApi.ENTRY_URL)', 'view.loadUrl("https://x")'),
                                "expected exactly one call 'view.loadUrl(PanelApi.ENTRY_URL)', found 1"),
            'wildcard handshake origin': (panel, 'replace', ('Uri.parse(PanelBridge.HANDSHAKE_TARGET_ORIGIN)',
                                                             'Uri.parse("*")'), 'expected exactly one call'),
            'second webview': (panel, 'append', 'fun two(a: Any) = WebView(a)\n', "'WebView(activity)', found 2"),
            'page load outside the panel': (screen, 'append', 'fun x(v: Any) = v.loadUrl("https://x")\n',
                                            'WebView call outside LocalPanel.kt'),
            'webkit import outside the panel': (gate.APP + 'MainActivity.kt', 'append', 'import android.webkit.WebView\n',
                                                'WebView call outside LocalPanel.kt'),
            'activity start from the screen': (screen, 'append', 'fun x(c: Any) = c.startActivity(Intent(Intent.ACTION_VIEW))\n',
                                               'transport out of the app'),
            'clipboard in the panel': (panel, 'append', 'val c: ClipboardManager? = null\n', 'transport out of the app'),
            'log in the store': (files, 'append', 'fun x() = Log.d("t", "m")\n', 'transport out of the app'),
            'external storage in the store': (files, 'append', 'fun x(c: Context) = c.getExternalFilesDir(null)\n',
                                              'transport out of the app'),
            'internet permission': (manifest, 'replace', ('<application', '<uses-permission android:name='
                                                          '"android.permission.INTERNET"/>\n    <application'),
                                    'forbidden INTERNET'),
            'cleartext': (manifest, 'replace', ('android:allowBackup="false"',
                                                'android:allowBackup="false" android:usesCleartextTraffic="true"'),
                          'forbidden usesCleartextTraffic'),
            'network security config': (manifest, 'replace', ('android:allowBackup="false"',
                                                              'android:networkSecurityConfig="@xml/n"'),
                                        'forbidden networkSecurityConfig'),
            'other permission': (manifest, 'replace', ('<application', '<uses-permission android:name='
                                                       '"android.permission.CAMERA"/>\n    <application'),
                                 'uses-permission set'),
            'network state in audio': ('audio/src/main/AndroidManifest.xml', 'replace',
                                       ('RECORD_AUDIO"/>', 'RECORD_AUDIO"/>\n    <uses-permission android:name='
                                                           '"android.permission.ACCESS_NETWORK_STATE"/>'),
                                       'forbidden NETWORK_STATE'),
            'permission in speech': ('speech/src/main/AndroidManifest.xml', 'replace',
                                     ('<manifest />', '<manifest><uses-permission android:name="x"/></manifest>'),
                                     'uses-permission set'),
            'provider': (manifest, 'replace', ('</application>', '<provider android:name="p"/>\n    </application>'),
                         'forbidden <provider'),
        }
        for case, (rel, how, change, message) in cases.items():
            with self.subTest(case=case):
                self.assertEqual(self.problems(), [])
                if how == 'append':
                    self.tree.append(rel, change)
                else:
                    self.tree.replace(rel, *change)
                self.assert_problem(message)
                with self.assertRaisesRegex(gate.GateError, 'source isolation'):
                    gate.check_source(self.tree.root, self.tree.pins)
                self.fresh()

    def test_red_missing_known_source(self):
        for rel in ('domain/src/main/kotlin/Session.kt', gate.APP + 'BackgroundMicService.kt', gate.LOCAL_PANEL,
                    gate.REMOTE_SEAM):
            with self.subTest(rel=rel):
                self.tree.path(rel).unlink()
                self.assert_problem(f'missing known source {rel}')
                self.fresh()

    def test_red_module_without_sources(self):
        for module in gate.MODULES:
            with self.subTest(module=module):
                shutil.rmtree(self.tree.path(module + '/src/main/kotlin'))
                with self.assertRaisesRegex(gate.GateError, f'no Kotlin source in {module}'):
                    self.problems()
                self.fresh()

    def test_red_variant_without_sources(self):
        for rel in gate.VARIANT_SOURCES:
            with self.subTest(rel=rel):
                shutil.rmtree(self.tree.path(rel))
                with self.assertRaisesRegex(gate.GateError, f'no Kotlin source in {rel}'):
                    self.problems()
                self.fresh()


class VariantTest(FixtureCase):
    """YJ-181 / C6: the variant source sets, the remote seam, the MainActivity wiring and the connected manifest."""

    def problems(self):
        return gate.isolation_problems(self.tree.root)

    def assert_red(self, message):
        problems = self.problems()
        self.assertTrue(any(message in p for p in problems), f'{message!r} not in {problems}')
        with self.assertRaisesRegex(gate.GateError, 'source isolation'):
            gate.check_source(self.tree.root, self.tree.pins)

    def run_cases(self, cases):
        for case, (rel, how, change, message) in cases.items():
            with self.subTest(case=case):
                self.assertEqual(self.problems(), [])
                if how == 'append':
                    self.tree.append(rel, change)
                elif how == 'write':
                    self.tree.write(rel, change)
                else:
                    self.tree.replace(rel, *change)
                self.assert_red(message)
                self.fresh()

    def test_green(self):
        self.assertEqual(self.problems(), [])
        gate.check_source(self.tree.root, self.tree.pins)

    def test_admission_list_is_complete(self):
        self.assertEqual(gate.ADMISSIONS, ('commandScreenShown', 'settingsAdmitted', 'commandAdmitted', 'showAudio',
                                           'startDry', 'startCapture', 'startWake', 'startScreenWake', 'audioEvent',
                                           'edit', 'submit'))

    def test_red_seam_and_variant_sources(self):
        offline, connected, seam = gate.OFFLINE_STUB, gate.CONNECTED_STUB, gate.REMOTE_SEAM
        extra = gate.CONNECTED_DIR + '/kotlin/platform/Extra.kt'
        pkg = 'package local.yajarvis.kotlin.app\n'
        cases = {
            'connected enters twice': (connected, 'append', 'val extra = RemoteEntry.ENTERED\n', 'expected exactly one'),
            'connected enters in another file': (extra, 'write', pkg + 'val e = RemoteEntry.ENTERED\n', 'must stay closed'),
            'offline enters': (offline, 'replace', ('RemoteEntry.UNAVAILABLE_IN_BUILD', 'RemoteEntry.ENTERED'),
                               'must stay closed'),
            'connected keeps the panel': (connected, 'replace', ('webPanel: Boolean get() = false',
                                                                 'webPanel: Boolean get() = true'),
                                          "expected exactly one 'override val webPanel: Boolean get() = false'"),
            'connected busy': (connected, 'replace', ('busy: Boolean get() = processOwner != null', 'busy: Boolean get() = true'),
                               "expected exactly one 'override val busy"),
            'offline drops the panel': (offline, 'replace', ('webPanel: Boolean get() = true',
                                                             'webPanel: Boolean get() = false'),
                                        "expected exactly one 'override val webPanel: Boolean get() = true'"),
            'factory in main': (seam, 'append', 'internal fun remoteFeatures(h: Any) = h\n',
                                'main source set: expected 0 remoteFeatures factory, found 1'),
            'second connected factory': (extra, 'write', pkg + 'internal fun remoteFeatures(h: Any) = h\n',
                                         'connected source set: expected 1 remoteFeatures factory, found 2'),
            'no offline factory': (offline, 'replace', ('internal fun remoteFeatures(', 'internal fun other('),
                                   'offline source set: expected 1 remoteFeatures factory, found 0'),
            'verifier outside composition': (extra, 'write', pkg + 'val v = HttpsURLConnection.getDefaultHostnameVerifier()\n',
                                             'network API'),
            'other verifier call in composition': (gate.CONNECTED_DIR + '/kotlin/ConnectedComposition.kt', 'write',
                                                     pkg + 'val verifier = HttpsURLConnection.getDefaultHostnameVerifier()\nval x = HttpsURLConnection.getDefaultHostnameVerifier()\n',
                                                     'network API'),
            'aliased tls import': (gate.CONNECTED_DIR + '/kotlin/ConnectedComposition.kt', 'write',
                                   pkg + 'import javax.net.ssl.HttpsURLConnection as Net\n', 'network API'),
            'tls member import': (gate.CONNECTED_DIR + '/kotlin/ConnectedComposition.kt', 'write',
                                  pkg + 'import javax.net.ssl.HttpsURLConnection.setDefaultHostnameVerifier\n', 'network API'),
            'extended verifier call': (gate.CONNECTED_DIR + '/kotlin/ConnectedComposition.kt', 'write',
                                       pkg + 'val verifier = HttpsURLConnection.getDefaultHostnameVerifier().verify(x, y)\n',
                                       'network API'),
            'socket in connected': (extra, 'write', pkg + 'val s = javax.net.ssl.SSLSocketFactory.getDefault()\n',
                                    'network API'),
            'url in offline': (offline, 'append', 'val u = java.net.URL("https://x")\n', 'network API'),
            'webview in connected': (extra, 'write', pkg + 'fun w(c: Any) = WebView(c)\n',
                                     'WebView call outside LocalPanel.kt'),
            'panel in connected': (extra, 'write', pkg + 'import local.yajarvis.panel.PanelApi\n',
                                   'names the panel or the settings owner'),
            'settings owner in the seam': (seam, 'append', 'val r: SettingsRepository? = null\n',
                                           'names the panel or the settings owner'),
            'dialog in connected': (extra, 'write', pkg + 'fun d() = AlertDialog()\n', 'window outside the secure'),
            'basic dialog in connected': (extra, 'write', pkg + 'fun d() = BasicAlertDialog()\n',
                                          'window outside the secure'),
            'popup in the seam': (seam, 'append', 'fun p() = Popup()\n', 'window outside the secure'),
            'toast in connected': (extra, 'write', pkg + 'fun t(c: Any) = Toast.makeText(c, "k", 0)\n',
                                   'window outside the secure'),
            'text field in connected': (extra, 'write', pkg + 'fun f() = OutlinedTextField()\n',
                                        'system input or saved state'),
            'saveable in connected': (extra, 'write', pkg + 'fun s() = rememberSaveable { 1 }\n',
                                      'system input or saved state'),
            'preferences in offline': (offline, 'append', 'fun p(c: Any) = c.getSharedPreferences("x", 0)\n',
                                       'system input or saved state'),
            'receiver in connected': (extra, 'write', pkg + 'fun r(c: Any) = c.registerReceiver(null, null)\n',
                                      'background work or autostart'),
            'service in offline': (offline, 'append', 'fun s(c: Any) = c.startForegroundService(null)\n',
                                   'background work or autostart'),
            'work manager in connected': (extra, 'write', pkg + 'val w = WorkManager.getInstance()\n',
                                          'background work or autostart'),
            'log in connected': (extra, 'write', pkg + 'fun l() = Log.i("t", "secret")\n', 'transport out of the app'),
            'clipboard in connected': (extra, 'write', pkg + 'val c: ClipboardManager? = null\n',
                                       'transport out of the app'),
            'intent in the seam': (seam, 'append', 'fun i() = Intent(Intent.ACTION_VIEW)\n', 'transport out of the app'),
            'secure flag in connected': (extra, 'write', pkg + 'val f = FLAG_SECURE\n', 'window flag outside'),
            'clear flags in connected': (extra, 'write', pkg + 'fun c(w: Any) = w.clearFlags(8192)\n',
                                         'window flag outside'),
        }
        self.run_cases(cases)

    def test_red_activity_wiring(self):
        activity = gate.MAIN_ACTIVITY
        cases = {
            'secure flag gone': (activity, 'replace', (gate.SECURE_WINDOW, 'Unit'),
                                 'expected exactly one ' + repr(gate.SECURE_WINDOW)),
            'secure flag cleared': (activity, 'append', 'fun x(window: Any) = window.clearFlags(8192)\n',
                                    'window flag outside'),
            'second window flag call': (activity, 'append', 'fun y(window: Any) = window.addFlags(1)\n',
                                        'window flag outside'),
            'window manager elsewhere': (gate.APP + 'CommandCards.kt', 'append',
                                         'val f = android.view.WindowManager.LayoutParams.FLAG_SECURE\n',
                                         'window flag outside'),
            'panel admitted without the build check': (activity, 'replace', ('remote.webPanel && settingsAdmitted()',
                                                                             'settingsAdmitted()'),
                                                       'expected 1 of'),
            'open panel without the build check': (activity, 'replace', ('if (!remote.webPanel) {', 'if (false) {'),
                                                   "expected 1 of 'if (!remote.webPanel) {'"),
            'settings screen without the build value': (activity, 'replace', ('remote.webPanel, notice', 'true, notice'),
                                                        'expected 1 of'),
            'no seam': (activity, 'replace', ('= remoteFeatures(remoteHost)', '= null'), 'expected 1 of'),
            'other entry admission': (activity, 'replace', ('= remoteEntryAdmitted()', '= true'), 'expected 1 of'),
            'one close': (activity, 'replace', ('fun onDestroy() = remote.close()', 'fun onDestroy() = Unit'),
                          "expected 2 of 'remote.close()', found 1"),
        }
        for reason in ('WINDOW', 'PAUSE', 'BACKGROUND'):
            cases[f'no leave {reason}'] = (activity, 'replace', (f'remote.leave(RemoteLeave.{reason})', 'Unit'),
                                           f"expected {2 if reason == 'BACKGROUND' else 1} of 'remote.leave(RemoteLeave.{reason})', found 0")
        for name in gate.ADMISSIONS:
            body = ADMISSION.format(name=name)
            cases[f'{name} ignores remote'] = (activity, 'replace', (body, body.replace('remote.busy', 'busy')),
                                               f'admission {name} does not read remote.busy')
            cases[f'{name} gone'] = (activity, 'replace', (f'private fun {name}()', f'private fun {name}Old()'),
                                     f'expected exactly one admission {name}')
        self.run_cases(cases)

    def test_red_connected_manifest(self):
        manifest = gate.CONNECTED_MANIFEST
        internet = '<uses-permission android:name="android.permission.INTERNET"/>'
        cleartext = 'android:usesCleartextTraffic="false"'
        app_tail = '\n    </application>'

        def element(xml):
            return (app_tail, '\n        ' + xml + app_tail)

        cases = {
            'second permission': ('replace', (internet, internet + '\n    <uses-permission android:name='
                                                                  '"android.permission.ACCESS_NETWORK_STATE"/>'),
                                  'manifest children'),
            'sdk permission': ('replace', (internet, internet.replace('uses-permission', 'uses-permission-sdk-23')),
                               'manifest children'),
            'other permission': ('replace', ('android.permission.INTERNET', 'android.permission.CAMERA'),
                                 '<uses-permission> attributes'),
            'permission max sdk': ('replace', ('INTERNET"/>', 'INTERNET" android:maxSdkVersion="30"/>'),
                                   '<uses-permission> attributes'),
            'no permission': ('replace', (internet, ''), 'manifest children'),
            'queries': ('replace', (internet, internet + '\n    <queries><package android:name="x"/></queries>'),
                        'manifest children'),
            'uses-feature': ('replace', (internet, internet + '\n    <uses-feature android:name="x"/>'),
                             'manifest children'),
            'cleartext true': ('replace', (cleartext, 'android:usesCleartextTraffic="true"'), '<application> attributes'),
            'cleartext missing': ('replace', (' ' + cleartext, ''), '<application> attributes'),
            'network security config': ('replace', (cleartext, cleartext + ' android:networkSecurityConfig="@xml/n"'),
                                        '<application> attributes'),
            'debuggable': ('replace', (cleartext, cleartext + ' android:debuggable="true"'), '<application> attributes'),
            'backup': ('replace', (cleartext, cleartext + ' android:allowBackup="true"'), '<application> attributes'),
            'offline label': ('replace', ('Джарвис · Сеть', 'Джарвис · Аудио'), 'attributes'),
            'service': ('replace', element('<service android:name=".S" android:exported="false"/>'),
                        'application children'),
            'receiver': ('replace', element('<receiver android:name=".R" android:exported="false"/>'),
                         'application children'),
            'provider': ('replace', element('<provider android:name=".P" android:authorities="x"/>'),
                         'application children'),
            'activity-alias': ('replace', element('<activity-alias android:name=".A" '
                                                  'android:targetActivity=".MainActivity"/>'), 'application children'),
            'second activity': ('replace', element('<activity android:name=".Other"/>'), 'application children'),
            'meta-data': ('replace', element('<meta-data android:name="x" android:value="y"/>'),
                          'application children'),
            'activity intent filter': ('replace', (CONNECTED_ACTIVITY, CONNECTED_ACTIVITY.replace(
                '/>', '><intent-filter><action android:name="android.intent.action.VIEW"/></intent-filter></activity>')),
                                       'activity overlay has child elements'),
            'activity exported': ('replace', ('tools:replace="android:label"/>',
                                              'tools:replace="android:label" android:exported="true"/>'),
                                  '<activity> attributes'),
            'other activity': ('replace', ('".MainActivity"', '".Other"'), '<activity> attributes'),
            'manifest package': ('replace', ('<manifest ', '<manifest package="x" '), '<manifest> attributes'),
            'doctype': ('replace', ('<manifest ', '<!DOCTYPE manifest>\n<manifest '), 'DOCTYPE'),
            'malformed': ('replace', ('</manifest>', ''), 'not well-formed'),
        }
        self.run_cases({case: (manifest, how, change, message) for case, (how, change, message) in cases.items()})
        self.tree.path(manifest).unlink()
        self.assert_red('missing file')

    def test_red_source_sets(self):
        cases = {
            'debug source set': ('app/src/debug/kotlin/X.kt', 'package x\n', 'must hold exactly the source sets'),
            'catalog manifest': ('app/src/catalog/AndroidManifest.xml', '<manifest/>\n',
                                 'must hold exactly the source sets'),
            'file in app/src': ('app/src/notes.txt', 'x\n', 'must hold exactly the source sets'),
            'offline manifest': (gate.OFFLINE_DIR + '/AndroidManifest.xml', '<manifest/>\n',
                                 'app/src/offline: unexpected file AndroidManifest.xml'),
            'offline java': (gate.OFFLINE_DIR + '/java/X.java', 'class X {}\n', 'unexpected file java/X.java'),
            'connected resource': (gate.CONNECTED_DIR + '/res/values/strings.xml', '<resources/>\n',
                                   'unexpected file res/values/strings.xml'),
            'connected asset': (gate.CONNECTED_DIR + '/assets/x.html', '<p>x</p>\n', 'unexpected file assets/x.html'),
            'connected text file': (gate.CONNECTED_DIR + '/kotlin/README.md', 'x\n', 'unexpected file kotlin/README.md'),
        }
        self.run_cases({case: (rel, 'write', text, message) for case, (rel, text, message) in cases.items()})
        target = self.tmp / 'Elsewhere.kt'
        target.write_text('package local.yajarvis.kotlin.app\n', encoding='utf-8')
        self.tree.path(gate.CONNECTED_DIR + '/kotlin/Linked.kt').symlink_to(target)
        self.assertTrue(any('unexpected file kotlin/Linked.kt' in p for p in gate.source_set_problems(self.tree.root)))
        with self.assertRaisesRegex(gate.GateError, 'missing file'):
            self.problems()

    def test_red_gradle_properties_select_connected(self):
        for line in ('yajarvis.connected=true', 'yajarvis.connected = true', '  yajarvis.connected:true',
                     'yajarvis.connected true', 'yajarvis.connected'):
            with self.subTest(line=line):
                self.tree.append(gate.GRADLE_PROPERTIES, line + '\n')
                self.assert_red('sets yajarvis.connected')
                self.fresh()


class ApkTest(FixtureCase):
    def apk(self, entries):
        path = self.tmp / 'app.apk'
        with warnings.catch_warnings():
            warnings.simplefilter('ignore', UserWarning)  # zipfile: "Duplicate name"
            with zipfile.ZipFile(path, 'w') as z:
                for name, data in entries:
                    z.writestr(name, data)
        return path

    def entries(self, **change):
        base = [('AndroidManifest.xml', b'm'), ('classes.dex', b'dex'), ('assets/panel/readme.txt', b'not served'),
                ('META-INF/panel.txt', b'not served')]
        return base + [(name, change.get(name, data)) for name, data in PAGES.items()]

    def check(self, apk, pins=None):
        gate.check_apk(apk, self.tree.pins if pins is None else pins)

    def test_green(self):
        self.check(self.apk(self.entries()))

    def test_red_missing_entry(self):
        for name in PAGES:
            with self.subTest(name=name):
                entries = [e for e in self.entries() if e[0] != name]
                with self.assertRaisesRegex(gate.GateError, 'missing panel entry'):
                    self.check(self.apk(entries))

    def test_red_extra_entry(self):
        for name in ('panel/extra.js', 'panel/sub/index.html', 'Panel/index.html', 'PANEL/panel.js', 'panel/',
                     'panel', 'panel\\index.html', './panel/panel.css'):
            with self.subTest(name=name):
                with self.assertRaisesRegex(gate.GateError, 'unexpected panel entry'):
                    self.check(self.apk(self.entries() + [(name, b'x\n')]))
        with self.assertRaisesRegex(gate.GateError, 'unexpected panel entry|duplicate panel entry'):
            self.check(self.apk(self.entries() + [('/panel/index.html', PAGES['panel/index.html'])]))

    def test_red_duplicate_entry(self):
        for name, data in PAGES.items():
            for copy in (data, b'other\n'):
                with self.subTest(name=name, same=copy == data):
                    with self.assertRaisesRegex(gate.GateError, 'duplicate panel entry'):
                        self.check(self.apk(self.entries() + [(name, copy)]))

    def test_red_bad_hash(self):
        for name, data in PAGES.items():
            with self.subTest(name=name):
                apk = self.apk(self.entries(**{name: data.replace(b'\n', b' \n', 1)}))
                with self.assertRaisesRegex(gate.GateError, f'{name}: SHA-256 .* differs from the pin'):
                    self.check(apk)

    def test_red_size_out_of_bounds(self):
        name = 'panel/index.html'
        for data in (b'', b'a' * (gate.MAX_BYTES + 1)):
            with self.subTest(size=len(data)):
                pins = dict(self.tree.pins, **{name: sha(data)})
                with self.assertRaisesRegex(gate.GateError, f'{name}: size {len(data)} is not in'):
                    self.check(self.apk(self.entries(**{name: data})), pins)

    def test_cli_exit_codes(self):
        root = str(self.tree.root)
        good = self.apk(self.entries())
        (self.tmp / 'bad.apk').write_bytes(b'not a zip')
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            with mock.patch.object(gate, 'PINS', self.tree.pins):
                self.assertEqual(gate.main(['check-source', root]), 0)
                self.assertEqual(gate.main(['check-apk', str(good), root]), 0)
                self.assertEqual(gate.main(['check-apk', str(self.tmp / 'absent.apk'), root]), 1)
                self.assertEqual(gate.main(['check-apk', str(self.tmp / 'bad.apk'), root]), 1)
            # The literal pins are not the fixture pins: the fixture tree and APK fail the real gate.
            self.assertEqual(gate.main(['check-source', root]), 1)
            self.assertEqual(gate.main(['check-apk', str(good), root]), 1)
            self.assertEqual(gate.main(['unknown']), 2)
            self.assertEqual(gate.main([]), 2)


class CommittedTreeTest(unittest.TestCase):
    """The committed android directory passes the gate (read only). A page change needs a new reviewed pin."""

    def test_committed_tree_passes(self):
        gate.check_source(HERE.parent)

    def test_committed_variants(self):
        """The committed connected overlay, both stubs and the seam pass alone, and the labels differ."""
        self.assertEqual(gate.connected_manifest_problems(HERE.parent), [])
        self.assertEqual(gate.source_set_problems(HERE.parent), [])
        self.assertEqual(gate.gradle_properties_problems(HERE.parent), [])
        self.assertEqual(gate.CONNECTED_LABEL, 'Джарвис · Сеть')
        main = (HERE / 'src/main/AndroidManifest.xml').read_text(encoding='utf-8')
        self.assertNotIn(gate.CONNECTED_LABEL, main)
        self.assertIn('android:label="Джарвис · Аудио"', main)

    def test_literal_pins_are_the_three_page_files(self):
        self.assertEqual(sorted(gate.PINS), ['panel/index.html', 'panel/panel.css', 'panel/panel.js'])
        self.assertTrue(all(len(v) == 64 and int(v, 16) >= 0 for v in gate.PINS.values()))
        self.assertEqual(len(set(gate.PINS.values())), 3)


if __name__ == '__main__':
    unittest.main(verbosity=2)
