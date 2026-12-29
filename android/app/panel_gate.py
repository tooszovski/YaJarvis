"""Panel page identity and source isolation gate of the Android app (YJ-097). Python 3 standard library only.

check-source <android dir>
    1. Panel identity: the three page files in panel/src/main/resources/panel, nothing else in that resource
       folder, each bounded and equal to the literal pins below; the pins in PanelAssetsTest.kt and the load
       list in PanelAssets.kt agree with them.
    2. Source isolation: a lightweight token scan of the main Kotlin sources and the source manifests. Comments
       are removed first; string literals stay. The scan is a gate against known mistakes, not a proof.
check-apk <apk> [android dir]
    Runs check-source on the android dir (default: the parent of this file), then checks that the APK holds
    exactly the three page entries, each once, bounded, with the literal pins.

Change a pin only together with a reviewed change of that page file, in the same commit as the PanelAssetsTest
pin. This script never derives a pin from an APK.
"""
import hashlib
import pathlib
import re
import sys
import zipfile
from collections import Counter

HERE = pathlib.Path(__file__).resolve().parent

# Exact SHA-256 of the reviewed page bytes, keyed by the APK entry name (the classpath name in :panel).
PINS = {
    'panel/index.html': '3ae68374eec1222c945e47588680f36098788b11bc12f86698d4b81195767165',
    'panel/panel.css': 'dbd6a48b355b1d150fb7b364431dd47e2739d3982c527cc07385fbbbe9052dca',
    'panel/panel.js': '5012121fc036658cca7c28a5aaed345fd2b6eba5d2e6aabe923b96dac5572d79',
}
# PanelAssets.MAX_ASSET_BYTES. A page file is 1..MAX_BYTES bytes.
MAX_BYTES = 64 * 1024
MAX_SOURCE_BYTES = 1024 * 1024

RESOURCES = 'panel/src/main/resources'
ASSETS_SOURCE = 'panel/src/main/kotlin/PanelAssets.kt'
ASSETS_TEST = 'panel/src/test/kotlin/PanelAssetsTest.kt'
LOADS = [('/index.html', 'panel/index.html', 'text/html'),
         ('/panel.css', 'panel/panel.css', 'text/css'),
         ('/panel.js', 'panel/panel.js', 'text/javascript')]

# Modules whose main Kotlin sources the scan reads. Each must exist and hold at least one file.
MODULES = ('app', 'audio', 'speech', 'domain', 'native-integration', 'panel')
APP = 'app/src/main/kotlin/'
LOCAL_PANEL = APP + 'LocalPanel.kt'
# The only app files that may name the panel or the settings owner (the host, the store, the screen, the panel).
SETTINGS_FILES = {APP + n for n in ('MainActivity.kt', 'SettingsFiles.kt', 'SettingsScreen.kt', 'LocalPanel.kt')}
# Files of the settings and panel path that must not move data out of the app.
TRANSPORT_FREE = {APP + n for n in ('SettingsFiles.kt', 'SettingsScreen.kt', 'LocalPanel.kt')}
# Audio and speech implementation. Whole modules, plus the named session and probe files of :domain and :app.
VOICE_MODULES = ('audio', 'speech')
VOICE_FILES = ['domain/src/main/kotlin/' + n for n in (
    'SpeechRecognition.kt', 'WakeRecognition.kt', 'WakeRunner.kt', 'Runner.kt', 'Session.kt',
    'BackgroundMicRunner.kt', 'BackgroundMicSession.kt', 'TtsProbe.kt', 'ForegroundWake.kt')] + \
    [APP + n for n in ('BackgroundMicService.kt', 'BackgroundMicNotification.kt')]

# Names of the panel and the settings owner. Allowed in SETTINGS_FILES only (in :app).
SETTINGS_TOKENS = re.compile(r'local\.yajarvis\.panel\b|\b(?:LocalPanel|PanelGate|SettingsRegistry|SettingsRepository|'
                             r'AtomicFileSettingsStore|AppSettings|WIRED_SETTINGS)\b')
# Audio and speech code names no setting and no panel, in an identifier or a string.
VOICE_WORDS = re.compile(r'settings|panel', re.IGNORECASE)
# Each scanned file. No injected page object, no script run into a page, no network stack or transport.
FORBIDDEN = [(re.compile(p), why) for p, why in (
    (r'\baddJavascriptInterface\b|\bJavascriptInterface\b', 'injected page object'),
    (r'\bevaluateJavascript\b', 'script run into the page'),
    (r'\bloadDataWithBaseURL\b|\bloadData\s*\(|\bpostUrl\s*\(', 'page load other than the entry URL'),
    (r'\bjava\.net\b|\bjavax\.net\b|\bHttpURLConnection\b|\bURLConnection\b|\bURL\s*\(', 'network API'),
    (r'\b\w*Socket\w*|\bokhttp3?\b|\bConnectivityManager\b|\bNetworkRequest\b|\bWifiManager\b|\bNsdManager\b|'
     r'\bDownloadManager\b', 'network API'),
    (r'\bandroid\.net\.http\.(?!SslError\b)', 'network API'),
    (r'file://|content://|android_asset|android_res', 'file or content URL'),
    (r'\ballow(?:File|Content|FileAccessFromFile|UniversalAccessFromFile)\w*\s*=\s*true\b|'
     r'\bsetAllow\w*\(\s*true\b', 'WebView file or content access enabled'),
    (r'\bblockNetwork(?:Loads|Image)\s*=\s*false\b|\bsetBlockNetwork\w*\(\s*false\b|'
     r'\bsetNetworkAvailable\(\s*true\b', 'WebView network enabled'),
    (r'\bjavaScriptCanOpenWindowsAutomatically\s*=\s*true\b|\bsetSupportMultipleWindows\(\s*true\b|'
     r'\bsetJavaScriptCanOpenWindowsAutomatically\(\s*true\b', 'WebView windows enabled'),
    (r'\bMIXED_CONTENT_ALWAYS_ALLOW\b|\bMIXED_CONTENT_COMPATIBILITY_MODE\b', 'WebView mixed content'),
    (r'\bsetWebContentsDebuggingEnabled\(\s*true\b', 'WebView debugging enabled'),
    (r'\b(?:domStorageEnabled|databaseEnabled)\s*=\s*true\b|\bsetAcceptCookie\(\s*true\b|'
     r'\bsetAcceptThirdPartyCookies\([^)]*\btrue\b', 'WebView storage enabled'),
)]
# Platform WebView calls. Allowed in LocalPanel.kt only.
WEBVIEW_ONLY = re.compile(r'\bandroid\.webkit\b|\bWebView\s*\(|\bloadUrl\s*\(|\bpostWebMessage\s*\(|'
                          r'\bcreateWebMessageChannel\b')
TRANSPORT = re.compile(r'\bstartActivity\w*\s*\(|\bIntent\s*\(|\bIntent\.ACTION_|\bPendingIntent\b|\bClipData\b|'
                       r'\bClipboardManager\b|\bcontentResolver\b|\bContentResolver\b|\bgetExternal\w*\(|'
                       r'\bexternal\w*Dir\b|\bcacheDir\b|\bEnvironment\.|\bFileProvider\b|\bMediaStore\b|'
                       r'\bsendBroadcast\b|\bLog\.[a-z]+\s*\(|\bprintln\s*\(')
# LocalPanel.kt: the policy lines that must stay, and the calls that must occur exactly once with this text.
PANEL_POLICY = (
    'WebView.setWebContentsDebuggingEnabled(false)', 's.blockNetworkLoads = true', 's.blockNetworkImage = true',
    's.javaScriptCanOpenWindowsAutomatically = false', 's.setSupportMultipleWindows(false)',
    's.allowFileAccess = false', 's.allowContentAccess = false', 's.allowFileAccessFromFileURLs = false',
    's.allowUniversalAccessFromFileURLs = false', 's.domStorageEnabled = false', 's.databaseEnabled = false',
    's.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW', 'cookies.setAcceptCookie(false)',
    'view.setNetworkAvailable(false)', 'return s.blockNetworkLoads &&', '!s.allowFileAccess &&',
    '!s.allowContentAccess &&', '!s.allowUniversalAccessFromFileURLs &&',
)
PANEL_ONCE = {
    r'\bloadUrl\s*\(': 'view.loadUrl(PanelApi.ENTRY_URL)',
    r'\bpostWebMessage\s*\(': 'view.postWebMessage(WebMessage(PanelBridge.HANDSHAKE, arrayOf(page)), '
                              'Uri.parse(PanelBridge.HANDSHAKE_TARGET_ORIGIN))',
    r'\bWebView\s*\(': 'WebView(activity)',
}
# Source manifests: the exact uses-permission sets (removals with tools:node="remove" do not count).
MANIFESTS = {
    'app/src/main/AndroidManifest.xml': {'android.permission.FOREGROUND_SERVICE',
                                         'android.permission.FOREGROUND_SERVICE_MICROPHONE',
                                         'android.permission.RECORD_AUDIO', 'android.permission.POST_NOTIFICATIONS'},
    'audio/src/main/AndroidManifest.xml': {'android.permission.RECORD_AUDIO'},
    'speech/src/main/AndroidManifest.xml': set(),
}
MANIFEST_FORBIDDEN = re.compile(r'INTERNET|NETWORK_STATE|WIFI_STATE|usesCleartextTraffic|networkSecurityConfig|'
                                r'<uses-permission-sdk|<provider\b')


class GateError(Exception):
    pass


def sha(data):
    return hashlib.sha256(data).hexdigest()


def read_bounded(path, limit):
    """The bytes of a regular file (no symlink) of at most limit bytes."""
    if path.is_symlink() or not path.is_file():
        raise GateError(f'missing file {path}')
    size = path.stat().st_size
    if size > limit:
        raise GateError(f'{path}: {size} bytes, more than {limit}')
    data = path.read_bytes()
    if len(data) != size:
        raise GateError(f'{path}: size changed during the read')
    return data


def check_page(name, data, pins):
    if not 1 <= len(data) <= MAX_BYTES:
        raise GateError(f'{name}: size {len(data)} is not in 1..{MAX_BYTES}')
    if sha(data) != pins[name]:
        raise GateError(f'{name}: SHA-256 {sha(data)} differs from the pin {pins[name]}')


# --- Panel identity -----------------------------------------------------------------------------------------

def test_pins(text):
    """The pins of PanelAssetsTest.kt, keyed by the APK entry name."""
    block = re.search(r'private val pinnedSha256 = mapOf\(\n(.*?)\n    \)', text, re.DOTALL)
    if not block:
        raise GateError(f'{ASSETS_TEST}: no pinnedSha256 block')
    lines = [line.strip().rstrip(',') for line in block.group(1).splitlines()]
    pairs = [re.fullmatch(r'"/([a-z]+\.[a-z]+)" to "([0-9a-f]{64})"', line) for line in lines]
    if not all(pairs):
        raise GateError(f'{ASSETS_TEST}: unexpected line in the pinnedSha256 block')
    names = ['panel/' + pair.group(1) for pair in pairs]
    if len(set(names)) != len(names):
        raise GateError(f'{ASSETS_TEST}: a file is pinned twice')
    return {name: pair.group(2) for name, pair in zip(names, pairs)}


def check_panel_source(root, pins=None):
    pins = PINS if pins is None else pins
    root = pathlib.Path(root)
    if set(pins) != {resource for _, resource, _ in LOADS}:
        raise GateError('the literal pins do not name exactly the three page files')
    resources = root / RESOURCES
    if not resources.is_dir() or resources.is_symlink():
        raise GateError(f'missing directory {resources}')
    found = sorted(p.relative_to(resources).as_posix() for p in resources.rglob('*') if not p.is_dir() or p.is_symlink())
    if found != sorted(pins):
        raise GateError(f'{RESOURCES} must hold exactly {sorted(pins)}, found {found}')
    for name in sorted(pins):
        check_page(name, read_bounded(resources / name, MAX_BYTES + 1), pins)
    pinned = test_pins(read_bounded(root / ASSETS_TEST, MAX_SOURCE_BYTES).decode('utf-8'))
    if pinned != pins:
        raise GateError(f'{ASSETS_TEST} pins differ from the literal pins of panel_gate.py')
    assets = read_bounded(root / ASSETS_SOURCE, MAX_SOURCE_BYTES).decode('utf-8')
    if '    const val MAX_ASSET_BYTES = 64 * 1024\n' not in assets:
        raise GateError(f'{ASSETS_SOURCE}: MAX_ASSET_BYTES is not 64 * 1024')
    loads = re.findall(r'\bload\("([^"]*)", "([^"]*)", "([^"]*)"\)', assets)
    if loads != LOADS:
        raise GateError(f'{ASSETS_SOURCE}: the page load list is not exactly {LOADS}')


# --- Source isolation ---------------------------------------------------------------------------------------

_CHAR = re.compile(r"'(?:\\.|[^'\\\n])*'")


def code_only(text):
    """Kotlin text without comments. String and char literals stay. Block comments nest, as in Kotlin."""
    out, i, n = [], 0, len(text)
    modes, braces = ['code'], [0]
    while i < n:
        mode, c = modes[-1], text[i]
        if mode == 'code':
            if text.startswith('//', i):
                end = text.find('\n', i)
                i = n if end < 0 else end
            elif text.startswith('/*', i):
                depth, i = 1, i + 2
                while i < n and depth:
                    if text.startswith('/*', i):
                        depth, i = depth + 1, i + 2
                    elif text.startswith('*/', i):
                        depth, i = depth - 1, i + 2
                    else:
                        i += 1
                out.append(' ')
            elif text.startswith('"""', i):
                modes.append('raw')
                out.append('"""')
                i += 3
            elif c == '"':
                modes.append('str')
                out.append(c)
                i += 1
            elif c == "'" and _CHAR.match(text, i):
                literal = _CHAR.match(text, i).group(0)
                out.append(literal)
                i += len(literal)
            else:
                if c == '{':
                    braces[-1] += 1
                elif c == '}':
                    if braces[-1] == 0 and len(modes) > 1:
                        modes.pop()  # the end of a ${...} template: back to the string
                        braces.pop()
                    else:
                        braces[-1] -= 1
                out.append(c)
                i += 1
        else:
            if mode == 'str' and c == '\\':
                out.append(text[i:i + 2])
                i += 2
            elif mode == 'str' and c in '"\n' or mode == 'raw' and text.startswith('"""', i):
                quote = '"""' if mode == 'raw' else c
                modes.pop()
                out.append(quote)
                i += len(quote)
            elif text.startswith('${', i):
                modes.append('code')
                braces.append(0)
                out.append('${')
                i += 2
            else:
                out.append(c)
                i += 1
    return ''.join(out)


def kotlin_sources(root):
    """{relative path: code without comments} of the main Kotlin sources of MODULES."""
    root = pathlib.Path(root)
    sources = {}
    for module in MODULES:
        base = root / module / 'src/main/kotlin'
        files = sorted(p for p in base.rglob('*.kt')) if base.is_dir() else []
        if not files:
            raise GateError(f'no Kotlin source in {module}/src/main/kotlin')
        for path in files:
            rel = path.relative_to(root).as_posix()
            sources[rel] = code_only(read_bounded(path, MAX_SOURCE_BYTES).decode('utf-8'))
    return sources


def manifest_problems(root):
    problems = []
    for rel, expected in MANIFESTS.items():
        text = read_bounded(pathlib.Path(root) / rel, MAX_SOURCE_BYTES).decode('utf-8')
        text = re.sub(r'<!--.*?-->', ' ', text, flags=re.DOTALL)
        found = MANIFEST_FORBIDDEN.search(text)
        if found:
            problems.append(f'{rel}: forbidden {found.group(0)}')
        names = set()
        for element in re.findall(r'<uses-permission\b[^>]*>', text):
            if re.search(r'\btools:node="remove"', element):
                continue
            name = re.search(r'\bandroid:name="([^"]*)"', element)
            names.add(name.group(1) if name else '<no name>')
        if names != expected:
            problems.append(f'{rel}: uses-permission set {sorted(names)} is not {sorted(expected)}')
    return problems


def isolation_problems(root):
    root = pathlib.Path(root)
    sources = kotlin_sources(root)
    problems = manifest_problems(root)
    voice = {rel for rel in sources if rel.split('/')[0] in VOICE_MODULES}
    for rel in VOICE_FILES + sorted(SETTINGS_FILES):
        if rel not in sources:
            problems.append(f'missing known source {rel}')
    voice |= {rel for rel in VOICE_FILES if rel in sources}
    for rel, code in sorted(sources.items()):
        for pattern, why in FORBIDDEN:
            found = pattern.search(code)
            if found:
                problems.append(f'{rel}: {why}: {found.group(0)}')
        if rel != LOCAL_PANEL:
            found = WEBVIEW_ONLY.search(code)
            if found:
                problems.append(f'{rel}: WebView call outside LocalPanel.kt: {found.group(0)}')
        if rel.startswith(APP) and rel not in SETTINGS_FILES:
            found = SETTINGS_TOKENS.search(code)
            if found:
                problems.append(f'{rel}: names the panel or the settings owner: {found.group(0)}')
        if rel in voice:
            found = VOICE_WORDS.search(code)
            if found:
                problems.append(f'{rel}: audio or speech code names {found.group(0)}')
        if rel in TRANSPORT_FREE:
            found = TRANSPORT.search(code)
            if found:
                problems.append(f'{rel}: transport out of the app: {found.group(0)}')
    panel = sources.get(LOCAL_PANEL)
    if panel is not None:
        for line in PANEL_POLICY:
            if line not in panel:
                problems.append(f'{LOCAL_PANEL}: missing policy line {line!r}')
        for pattern, exact in PANEL_ONCE.items():
            count = len(re.findall(pattern, panel))
            if count != 1 or exact not in panel:
                problems.append(f'{LOCAL_PANEL}: expected exactly one call {exact!r}, found {count}')
    return problems


def check_source(root, pins=None):
    check_panel_source(root, pins)
    problems = isolation_problems(root)
    if problems:
        raise GateError('source isolation:\n  ' + '\n  '.join(problems))


# --- APK ----------------------------------------------------------------------------------------------------

def is_panel_name(name):
    normal = name.replace('\\', '/')
    while normal.startswith(('/', './')):
        normal = normal[1:] if normal.startswith('/') else normal[2:]
    return normal.lower() == 'panel' or normal.lower().startswith('panel/')


def check_apk(apk, pins=None):
    pins = PINS if pins is None else pins
    with zipfile.ZipFile(apk) as app:
        entries = [info for info in app.infolist() if is_panel_name(info.filename)]
        counts = Counter(info.filename for info in entries)
        duplicate = sorted(name for name, count in counts.items() if count > 1)
        if duplicate:
            raise GateError(f'duplicate panel entry {duplicate}')
        extra = sorted(set(counts) - set(pins))
        if extra:
            raise GateError(f'unexpected panel entry {extra}')
        missing = sorted(set(pins) - set(counts))
        if missing:
            raise GateError(f'missing panel entry {missing}')
        for info in entries:
            if not 1 <= info.file_size <= MAX_BYTES:
                raise GateError(f'{info.filename}: size {info.file_size} is not in 1..{MAX_BYTES}')
            data = app.read(info)
            if len(data) != info.file_size:
                raise GateError(f'{info.filename}: size differs from the entry header')
            check_page(info.filename, data, pins)


def main(argv):
    try:
        if len(argv) == 2 and argv[0] == 'check-source':
            check_source(argv[1])
            print('panel gate: 3 pinned page files, source isolation clean (token scan, not a proof)')
        elif len(argv) in (2, 3) and argv[0] == 'check-apk':
            check_source(argv[2] if len(argv) == 3 else HERE.parent)
            check_apk(argv[1])
            print('panel gate: APK holds exactly the 3 pinned page files')
        else:
            print('usage: panel_gate.py check-source <android dir> | check-apk <apk> [android dir]', file=sys.stderr)
            return 2
    except (GateError, OSError, UnicodeDecodeError, zipfile.BadZipFile) as error:
        print(f'panel gate: {error}', file=sys.stderr)
        return 1
    return 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
