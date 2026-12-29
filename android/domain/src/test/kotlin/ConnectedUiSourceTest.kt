package local.yajarvis.session

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * YJ-198 / C8a: source policy of the native connected screens in app/src/connected/kotlin/ui (architecture section 5
 * and the C8 row of section 3). `:app` has no host test source set, so this test reads the sources, as
 * [AppThemeSourceTest] and [VoiceReplySourceTest] do. It finds the directory next to the connected manifest that
 * android/domain/build.gradle.kts already passes in `yajarvis.connectedManifest`.
 *
 * The checks run on code with comments removed and string literals kept, so a comment cannot satisfy or break an
 * assertion. This is a check of known mistakes, not a Compose run: the device checks of section 6 still apply.
 *
 * android/domain/build.gradle.kts declares the ui directory as an input (`connectedUiSources`), so a ui-only change
 * reruns this test.
 */
class ConnectedUiSourceTest {
    private val directory: File by lazy {
        val manifest = File(requireNotNull(System.getProperty(CONNECTED_MANIFEST)) { "Gradle must set $CONNECTED_MANIFEST" })
        val dir = File(manifest.parentFile, "kotlin/ui")
        assertTrue("connected ui sources not found at ${dir.absolutePath}", dir.isDirectory)
        dir
    }

    private val files: Map<String, String> by lazy {
        directory.walkTopDown().filter { it.isFile }.associate { it.relativeTo(directory).path to code(it.readText()) }
    }

    private fun file(name: String): String = requireNotNull(files[name]) { "missing ui/$name" }

    private val all: String by lazy { files.values.joinToString("\n") }

    private fun count(text: String, part: String) = Regex(Regex.escape(part)).findAll(text).count()

    /** The body of the first function whose declaration contains [signature], braces balanced. */
    private fun body(text: String, signature: String): String {
        val at = text.indexOf(signature)
        assertTrue("missing $signature", at >= 0)
        val open = text.indexOf('{', at)
        var depth = 0
        for (i in open until text.length) {
            if (text[i] == '{') depth++
            if (text[i] == '}') {
                depth--
                if (depth == 0) return text.substring(open + 1, i)
            }
        }
        error("unbalanced $signature")
    }

    private fun assertBefore(text: String, first: String, second: String) {
        val a = text.indexOf(first)
        val b = text.indexOf(second)
        assertTrue("missing $first", a >= 0)
        assertTrue("missing $second", b >= 0)
        assertTrue("$first must come before $second", a < b)
    }

    @Test fun theUiDirectoryHoldsExactlyTheReviewedFiles() {
        assertEquals(EXPECTED_FILES, files.keys.toSortedSet())
        for ((name, text) in files) {
            assertTrue("$name: wrong package", text.trimStart().startsWith("package local.yajarvis.kotlin.app.remoteui\n"))
        }
    }

    @Test fun noSystemInputClipboardSavedStateOrExtraWindow() {
        for ((name, text) in files) {
            for (token in INPUT_AND_WINDOW) {
                assertFalse("$name uses $token", Regex(token).containsMatchIn(text))
            }
        }
    }

    @Test fun nothingStartsByItselfAndNothingReachesNetworkVoiceOrGates() {
        for ((name, text) in files) {
            for (token in AUTOMATIC_NETWORK_VOICE) {
                assertFalse("$name uses $token", Regex(token).containsMatchIn(text))
            }
        }
    }

    @Test fun noCredentialValueOrDraftConstructionInTheUi() {
        for ((name, text) in files) {
            for (token in SECRET_PATHS) {
                assertFalse("$name uses $token", Regex(token).containsMatchIn(text))
            }
        }
        val actions = file("RemoteUiAction.kt")
        // A credential character travels in one action type only, and its text form never shows it.
        assertEquals(1, count(actions, "class Key(val char: Char) : CredentialAction {"))
        assertEquals(1, count(actions, "override fun toString() = \"CredentialAction.Key\""))
        assertEquals(1, count(actions, "require(CredentialKeys.allowed(char))"))
        assertEquals(1, count(actions, "class Key(val char: Char) : AiAction {"))
        assertEquals(1, count(actions, "require(PromptKeys.allowed(char))"))
        assertFalse(Regex("""data class Key\b""").containsMatchIn(actions))
        // The keyboards are separate: each one sends only its own key action.
        val keyboards = file("EmbeddedKeyboards.kt")
        val credential = body(keyboards, "internal fun CredentialKeyboard(")
        val prompt = body(keyboards, "internal fun PromptKeyboard(")
        assertTrue(credential.contains("CredentialAction.Key(it)"))
        assertFalse(credential.contains("AiAction"))
        assertTrue(prompt.contains("AiAction.Key(it)"))
        assertFalse(prompt.contains("CredentialAction"))
        // Only the entry page renders the credential keyboard, and it shows the count, not characters.
        assertEquals(1, count(all, "CredentialKeyboard(entry.count, open, actions)"))
        assertEquals(1, count(all, "Notice(RemoteUiText.count(entry.count))"))
    }

    /** YJ-207 HIGH: TalkBack can speak each key label. The warning comes before the keyboard; the labels stay. */
    @Test fun credentialEntryWarnsAboutSpokenKeysBeforeTheKeyboard() {
        val screens = file("CredentialScreens.kt")
        assertBefore(body(screens, "internal fun CredentialList("), "PrivateEntryWarning()", "CredentialRow(row, open, actions)")
        assertBefore(
            body(screens, "internal fun CredentialEntry("), "PrivateEntryWarning()", "CredentialKeyboard(entry.count, open, actions)"
        )
        val warning = body(screens, "internal fun PrivateEntryWarning(")
        assertTrue(warning.contains("SectionTitle(RemoteUiText.PRIVATE_ENTRY_TITLE)"))
        assertTrue(warning.contains("Text(RemoteUiText.PRIVATE_ENTRY)"))
        assertFalse("the warning is static text, not a live region", warning.contains("liveRegion") || warning.contains("Notice("))
        val text = file("RemoteUiText.kt")
        for (part in listOf(
            "TalkBack", "произносить вслух каждую нажатую клавишу", "Счёт символов на экране от этого не защищает",
            "когда рядом никого нет", "только в наушниках"
        )) assertTrue("RemoteUiText.kt lacks \"$part\"", text.contains(part))
        // The keys keep their accessible labels: no hidden, cleared or replaced semantics in the keyboards.
        val keyboards = file("EmbeddedKeyboards.kt")
        assertTrue(body(keyboards, "private fun KeyRow(").contains("Text(key.toString()"))
        for (token in listOf("clearAndSetSemantics", "invisibleToUser", "hideFromAccessibility", "contentDescription")) {
            assertFalse("EmbeddedKeyboards.kt uses $token", keyboards.contains(token))
        }
    }

    /** YJ-207 MEDIUM: the owner-provisioned token scope comes before the token entry and before the catalog confirm. */
    @Test fun theYandexTokenScopeComesBeforeEntryAndCatalogConfirm() {
        val screens = file("CredentialScreens.kt")
        assertBefore(
            body(screens, "internal fun CredentialList("),
            "if (row.slot.namespace == CredentialNamespace.SCENARIOS) Block { YandexScopeLines() }",
            "CredentialRow(row, open, actions)"
        )
        assertBefore(
            body(screens, "internal fun CredentialEntry("),
            "if (entry.slot.namespace == CredentialNamespace.SCENARIOS) Block { YandexScopeLines() }",
            "CredentialKeyboard(entry.count, open, actions)"
        )
        assertBefore(body(file("ScenarioScreen.kt"), "private fun CatalogSection("), "YandexScopeLines()", "ScenarioAction.ConfirmCatalogLoad")
        val lines = body(screens, "internal fun YandexScopeLines(")
        assertTrue(lines.contains("SectionTitle(RemoteUiText.YANDEX_SCOPE_TITLE)"))
        assertTrue(lines.contains("Text(RemoteUiText.YANDEX_SCOPE)"))
        val text = file("RemoteUiText.kt")
        for (part in listOf(
            "отладочный OAuth-токен Яндекса", "с правами iot:view и iot:control", "Эти права шире трёх сценариев",
            "устройствами, группами и сценариями", "не сужают права самого токена в Яндексе",
            "не берёт вход Алисы или колонки", "не использует секрет другого приложения Яндекса", "не отзывает его в Яндексе"
        )) assertTrue("RemoteUiText.kt lacks \"$part\"", text.contains(part))
    }

    @Test fun theKeyboardBoundsAreTheReviewedOnes() {
        val keys = file("RemoteKeys.kt")
        // Both keyboards have the same digit row.
        assertEquals(2, count(keys, "const val DIGITS = \"1234567890\""))
        for (line in listOf(
            "const val MIN_CHARS = 1",
            "const val MAX_CHARS = 512",
            "val LETTER_ROWS: List<String> = listOf(\"qwertyuiop\", \"asdfghjkl\", \"zxcvbnm\")",
            "const val SYMBOLS = \"-_.\"",
            "c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-' || c == '_' || c == '.'",
            "fun keyEnabled(count: Int): Boolean = count < MAX_CHARS",
            "fun saveEnabled(count: Int): Boolean = count in MIN_CHARS..MAX_CHARS",
            // The AI draft bound is the contract bound, not a second number.
            "const val MAX_UNITS = TypedDraft.MAX_UNITS",
            "fun keyEnabled(draft: String): Boolean = draft.length < MAX_UNITS"
        )) assertEquals("RemoteKeys.kt: $line", 1, count(keys, line))
        assertFalse("a literal prompt bound", Regex("""\b(256|600)\b""").containsMatchIn(all))
        val state = file("RemoteUiState.kt")
        assertTrue(state.contains("require(count in 0..CredentialKeys.MAX_CHARS)"))
        assertTrue(state.contains("require(PromptKeys.validDraft(draft))"))
    }

    @Test fun oneThemeWithTheOwnerTextScaleAndNoSavedScroll() {
        assertEquals(1, count(all, "YaJarvisTheme(display) {"))
        assertEquals(1, Regex("""\bYaJarvisTheme\s*\(""").findAll(all).count())
        assertEquals(1, count(all, "remember(state.page) { ScrollState(0) }"))
        assertEquals(1, count(all, "BackHandler { actions.dispatch(RemoteAction.Back) }"))
        assertFalse(Regex("""\bMaterialTheme\(""").containsMatchIn(all))
        assertFalse(all.contains("Color(0x"))
        assertFalse(Regex("""\bLocalDensity\b|\bDensity\(""").containsMatchIn(all))
    }

    @Test fun resultsComeOnlyFromTheContractTypesAndTexts() {
        assertTrue(file("ExternalAiScreen.kt").contains("AiText.outcome(phase.outcome)"))
        assertTrue(file("ScenarioScreen.kt").contains("ScenarioText.outcome(outcome)"))
        // No UI-made success, preview or approval.
        for (token in listOf(
            """\bAiOutcome\.Text\(""", """\bScenarioOutcome\.Accepted\(""", """\bRequestPreview\(""",
            """\bScenarioPreview\(""", """\bApprovedTextAsk\(""", """\bScenarioApproval\(""", """\bScenarioId\.parse\(""",
            """\bModelProfile\(""", """\bCatalogResult\.Loaded\("""
        )) assertFalse("ui constructs $token", Regex(token).containsMatchIn(all))
        // The answer is plain Text: no selection, link or action.
        for (token in listOf(
            """\bSelectionContainer\b""", """\bLocalUriHandler\b""", """\bClickableText\b""", """\bLinkAnnotation\b""",
            """\bAnnotatedString\b""", """\bLinkify\b"""
        )) assertFalse("ui uses $token", Regex(token).containsMatchIn(all))
    }

    @Test fun theLaunchAndSendTapsNameTheShownRevision() {
        val scenario = file("ScenarioScreen.kt")
        assertEquals(1, count(scenario, "ScenarioAction.ConfirmLaunch(binding.slot, card.revision)"))
        assertTrue(body(scenario, "private fun LaunchCard(").contains("if (card.expired) {"))
        val ai = file("ExternalAiScreen.kt")
        assertEquals(1, count(ai, "AiAction.Send(phase.revision)"))
        assertTrue(body(ai, "private fun PreviewBlock(").contains("if (blocked == null) {"))
        assertEquals(1, count(ai, "AiAction.GrantConsent(consent.provider, consent.revision)"))
        // A catalog load needs the notice first: the load button only shows it.
        assertEquals(1, count(all, "ScenarioAction.ConfirmCatalogLoad"))
        assertTrue(body(scenario, "private fun CatalogSection(").contains("CatalogView.Notice -> Block {"))
    }

    @Test fun theDexGatePrefixOfTheConnectedModulesIsNotUsed() {
        // dex_gate.py refuses Llocal/yajarvis/connected/ in the C6 connected APK.
        assertFalse(Regex("""\blocal\.yajarvis\.connected\b""").containsMatchIn(all))
    }

    /** The stripper rejects a commented-out token and keeps a token in a string literal. */
    @Test fun fixtureCommentsAreRemovedAndStringsKept() {
        val stripped = code("val a = \"https://x\" // LaunchedEffect\n/* outer /* inner */ TextField */ val b = 'c'")
        assertFalse(stripped.contains("LaunchedEffect"))
        assertFalse(stripped.contains("TextField"))
        assertTrue(stripped.contains("\"https://x\""))
        assertTrue(stripped.contains("val b = 'c'"))
    }

    /** Kotlin text without comments. Block comments nest, as in Kotlin. String and char literals stay. */
    private fun code(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                text.startsWith("//", i) -> {
                    val end = text.indexOf('\n', i)
                    i = if (end < 0) text.length else end
                }
                text.startsWith("/*", i) -> {
                    var depth = 1
                    i += 2
                    while (i < text.length && depth > 0) {
                        when {
                            text.startsWith("/*", i) -> { depth++; i += 2 }
                            text.startsWith("*/", i) -> { depth--; i += 2 }
                            else -> i++
                        }
                    }
                    out.append(' ')
                }
                c == '"' || c == '\'' -> {
                    out.append(c)
                    i++
                    while (i < text.length && text[i] != c && text[i] != '\n') {
                        if (text[i] == '\\' && i + 1 < text.length) {
                            out.append(text, i, i + 2)
                            i += 2
                        } else {
                            out.append(text[i])
                            i++
                        }
                    }
                    if (i < text.length) {
                        out.append(text[i])
                        i++
                    }
                }
                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }

    private companion object {
        const val CONNECTED_MANIFEST = "yajarvis.connectedManifest"

        val EXPECTED_FILES = sortedSetOf(
            "CredentialScreens.kt", "EmbeddedKeyboards.kt", "ExternalAiScreen.kt", "RemoteKeys.kt", "RemoteScreen.kt",
            "RemoteUiAction.kt", "RemoteUiState.kt", "RemoteUiText.kt", "ScenarioScreen.kt"
        )

        /** Section 5 and the C8 row: no system input, clipboard, saved state or window outside the Activity. */
        val INPUT_AND_WINDOW = listOf(
            """\b\w*TextField\w*""", """\bBasicText\w*Field""", """\bKeyboardOptions\b""", """\bKeyboardActions\b""",
            """\bImeAction\b""", """\bSoftwareKeyboard\w*""", """\bInputMethod\w*""", """\bTextInputService\b""",
            """\bPlatformTextInput\w*""", """\bClipboard\w*""", """\bClipData\b""", """\brememberSaveable\b""",
            """\brememberScrollState\b""", """\bSaveable\w*""", """\bBundle\b""", """\bonSaveInstanceState\b""",
            """\bSharedPreferences\b""", """\b\w*Dialog\w*""", """\b\w*Popup\w*""", """\b\w*DropdownMenu\w*""",
            """\b\w*BottomSheet\w*""", """\bToast\b""", """\bFLAG_SECURE\b""", """\bWindowManager\b""",
            """\bsetContent\b""", """\bScreenCapture\w*"""
        )

        /** No effect that starts work, no thread, no network, no voice path, no runtime gate, no closed-seam change. */
        val AUTOMATIC_NETWORK_VOICE = listOf(
            """\bLaunchedEffect\b""", """\bSideEffect\b""", """\bDisposableEffect\b""", """\bproduceState\b""",
            """\brememberCoroutineScope\b""", """\bsnapshotFlow\b""", """\blaunch\s*\{""", """\basync\s*\{""",
            """\bThread\b""", """\b\w*Executor\w*""", """\bHandler\b""", """\bTimer\b""", """\bjava\.net\b""",
            """\bjavax\.net\b""", """\b\w*Socket\w*""", """\bRemoteTransport\b""", """\bRemoteBinding\b""",
            """\bRuntimeGates\b""", """\bRemoteEntry\b""", """\bRemoteFeatures\b""", """\bSpeech\w*""",
            """\bTranscript\w*""", """\bRecogni\w*""", """\bTextToSpeech\b""", """\bVosk\w*""", """\bWake\w*""",
            """\bAudio\w*""", """\bIntent\b""", """\bstartActivity\w*""", """\bLog\.[a-z]+\s*\(""", """\bprintln\s*\(""",
            """\bSystem\.""", """\bSystemClock\b"""
        )

        /** The credential value never becomes a String or an array in the UI; the UI never makes a TypedDraft. */
        val SECRET_PATHS = listOf(
            """\bCharArray\b""", """\btoCharArray\b""", """\bStringBuilder\b""", """\bbuildString\b""",
            """\bjoinToString\b""", """\bconcatToString\b""", """\bString\s*\(""", """\bcopyOf\w*\(""",
            """\bfromAiKeyboard\b""", """\bTypedDraft\s*\("""
        )
    }
}
