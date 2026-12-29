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

SOURCES = {
    'app/src/main/kotlin/LocalPanel.kt': LOCAL_PANEL,
    'app/src/main/kotlin/MainActivity.kt':
        'package local.yajarvis.kotlin.app\nimport local.yajarvis.panel.PanelGate\n'
        'class MainActivity { val p = LocalPanel(); val w = WIRED_SETTINGS; fun copy() = ClipData.newPlainText("a", "b") }\n',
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
        for rel in ('domain/src/main/kotlin/Session.kt', gate.APP + 'BackgroundMicService.kt', gate.LOCAL_PANEL):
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

    def test_literal_pins_are_the_three_page_files(self):
        self.assertEqual(sorted(gate.PINS), ['panel/index.html', 'panel/panel.css', 'panel/panel.js'])
        self.assertTrue(all(len(v) == 64 and int(v, 16) >= 0 for v in gate.PINS.values()))
        self.assertEqual(len(set(gate.PINS.values())), 3)


if __name__ == '__main__':
    unittest.main(verbosity=2)
