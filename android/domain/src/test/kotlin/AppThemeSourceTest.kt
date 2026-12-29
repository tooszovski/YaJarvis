package local.yajarvis.session

import java.io.File
import kotlin.math.pow
import org.junit.Assert.*
import org.junit.Test

/**
 * Contrast contract of the app theme (YJ-130, YJ-139). `:app` has no host test source set, so this test reads the
 * sources. android/domain/build.gradle.kts passes the app source directory in the system property [APP_SOURCES] and
 * declares it as a test input.
 *
 * All checks run on AppTheme.kt with comments removed, so a comment cannot satisfy an assertion. The checks bind:
 *  1. the `YaJarvisColors` darkColorScheme role mappings (background/surface/cards/on-roles);
 *  2. the executable `MaterialTheme(colorScheme = YaJarvisColors)` call in `YaJarvisTheme`;
 *  3. the root `Surface` mapping (`background` color, `onBackground` content color) inside that call;
 *  4. the WCAG contrast of every (content role, container role) pair, computed from the mapping, not from names;
 *  5. YJ-140: the one text scale. `YaJarvisTheme(display, content)` wraps the MaterialTheme call in one
 *     CompositionLocalProvider of LocalDensity, whose font scale is the unscaled system font scale multiplied once
 *     by `DisplayPreferences.fontScale`. No Typography copy and no style scaling exist (no second path), and every
 *     screen passes the display of the current snapshot (`everyScreenUsesTheOneThemeTextScale`).
 *
 * Limits: this is a source check, not a Compose run. It does not see runtime overrides in screens (the screen scan
 * only rejects own schemes, `MaterialTheme(` and `Color(0x`), disabled-state alpha, or WebView content.
 */
class AppThemeSourceTest {
    private val directory: File by lazy {
        val dir = File(requireNotNull(System.getProperty(APP_SOURCES)) { "Gradle must set $APP_SOURCES" })
        assertEquals("kotlin", dir.name)
        assertTrue("app sources not found at ${dir.absolutePath}", dir.isDirectory)
        dir
    }
    private val theme: String by lazy { File(directory, "AppTheme.kt").readText() }

    // ---- Source helpers -------------------------------------------------------------------------------------

    /** Removes block (KDoc) and line comments. AppTheme.kt has no string literal that contains a comment marker. */
    private fun stripComments(source: String) =
        source.replace(Regex("""/\*[\s\S]*?\*/"""), " ").replace(Regex("""//[^\n]*"""), "")

    /** The text between the bracket at [open] and its matching close bracket, or null. */
    private fun balanced(s: String, open: Int, left: Char, right: Char): String? {
        var depth = 0
        for (i in open until s.length) {
            if (s[i] == left) depth++
            if (s[i] == right) {
                depth--
                if (depth == 0) return s.substring(open + 1, i)
            }
        }
        return null
    }

    private fun squash(s: String) = s.replace(Regex("""\s+"""), " ").trim()

    // ---- Colors ---------------------------------------------------------------------------------------------

    private fun constants(code: String): Map<String, Long> =
        Regex("""const val (\w+) = 0x([0-9A-Fa-f]{8})L""").findAll(code).associate { it.groupValues[1] to it.groupValues[2].toLong(16) }

    private fun color(name: String): Long =
        requireNotNull(constants(stripComments(theme))[name]) { "AppTheme.kt has no constant $name" }

    private fun channel(value: Long, shift: Int): Double {
        val c = ((value shr shift) and 0xFF) / 255.0
        return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    }

    private fun luminance(value: Long) =
        0.2126 * channel(value, 16) + 0.7152 * channel(value, 8) + 0.0722 * channel(value, 0)

    private fun contrast(a: Long, b: Long): Double {
        val (hi, lo) = luminance(a).let { x -> luminance(b).let { y -> maxOf(x, y) to minOf(x, y) } }
        return (hi + 0.05) / (lo + 0.05)
    }

    // ---- The theme contract, as a list of violations --------------------------------------------------------

    private val requiredRoles = mapOf(
        "primary" to "ACCENT_MINT",
        "onPrimary" to "SCREEN_BLUE",
        "background" to "SCREEN_BLUE",
        "onBackground" to "TEXT_WHITE",
        "surface" to "SCREEN_BLUE",
        "onSurface" to "TEXT_WHITE",
        "surfaceVariant" to "CARD_BLUE",
        "onSurfaceVariant" to "TEXT_WHITE",
        "surfaceContainerLowest" to "SCREEN_BLUE",
        "surfaceContainerLow" to "CARD_BLUE",
        "surfaceContainer" to "CARD_BLUE",
        "surfaceContainerHigh" to "CARD_BLUE",
        "surfaceContainerHighest" to "CARD_BLUE"
    )
    private val cardRoles = listOf("surfaceVariant", "surfaceContainerLow", "surfaceContainer", "surfaceContainerHigh", "surfaceContainerHighest")

    /** All violations of the theme contract in [source] (the text of AppTheme.kt). Empty means the contract holds. */
    private fun violations(source: String): List<String> {
        val code = stripComments(source)
        val out = mutableListOf<String>()
        val consts = constants(code)

        // 1. The scheme and its role mappings.
        val declarations = Regex("""\bval YaJarvisColors\s*=\s*darkColorScheme\(""").findAll(code).toList()
        if (declarations.size != 1) return out + "expected one executable `val YaJarvisColors = darkColorScheme(`, found ${declarations.size}"
        val argText = balanced(code, declarations[0].range.last, '(', ')') ?: return out + "darkColorScheme( is not closed"
        val roles = linkedMapOf<String, String>()
        for (arg in argText.split(',').map { squash(it) }.filter { it.isNotEmpty() }) {
            val m = Regex("""^(\w+) = Color\((\w+)\)$""").find(arg)
            if (m == null) { out += "scheme argument is not `role = Color(CONSTANT)`: $arg"; continue }
            if (roles.put(m.groupValues[1], m.groupValues[2]) != null) out += "role ${m.groupValues[1]} is set twice"
        }
        for ((role, constant) in requiredRoles) {
            if (roles[role] != constant) out += "$role must be Color($constant), is ${roles[role]?.let { "Color($it)" } ?: "missing"}"
        }
        for ((role, constant) in roles) {
            if (Regex("""on[A-Z]\w*""").matches(role) && role != "onPrimary" && constant != "TEXT_WHITE") out += "$role must be TEXT_WHITE, is $constant"
            if (constant !in consts) out += "$role uses undefined constant $constant"
        }
        if ("TEXT_SECONDARY" in code) out += "a secondary text constant is back"
        for ((name, value) in mapOf("SCREEN_BLUE" to 0xFF102231L, "ACCENT_MINT" to 0xFF68E3C6L, "TEXT_WHITE" to 0xFFFFFFFFL)) {
            if (consts[name] != value) out += "$name must be 0x${value.toString(16).uppercase()}L"
        }

        // 2. The effective theme: one MaterialTheme call in YaJarvisTheme, bound to YaJarvisColors.
        val functions = Regex("""\bfun YaJarvisTheme\(""").findAll(code).toList()
        if (functions.size != 1) return out + "expected one `fun YaJarvisTheme(`, found ${functions.size}"
        val paramsEnd = functions[0].range.last + (balanced(code, functions[0].range.last, '(', ')')?.length ?: return out + "YaJarvisTheme( is not closed") + 1
        val bodyOpen = code.indexOf('{', paramsEnd)
        val body = if (bodyOpen < 0) null else balanced(code, bodyOpen, '{', '}')
        if (body == null) return out + "YaJarvisTheme has no block body"

        val themeCalls = Regex("""\bMaterialTheme\(""").findAll(body).toList()
        if (themeCalls.size != 1) return out + "YaJarvisTheme must call MaterialTheme( once, found ${themeCalls.size}"
        val themeOpen = themeCalls[0].range.last
        val themeArgs = balanced(body, themeOpen, '(', ')') ?: return out + "MaterialTheme( is not closed"
        if (squash(themeArgs) != "colorScheme = YaJarvisColors") out += "MaterialTheme must be called with only colorScheme = YaJarvisColors, is: ${squash(themeArgs)}"
        val afterTheme = themeOpen + themeArgs.length + 2
        val lambdaOpen = body.indexOf('{', afterTheme)
        if (lambdaOpen < 0 || body.substring(afterTheme, lambdaOpen).isNotBlank()) return out + "MaterialTheme(...) must be followed by its content lambda"
        val themeLambda = balanced(body, lambdaOpen, '{', '}') ?: return out + "MaterialTheme lambda is not closed"

        // 3. The root Surface sits inside that lambda and maps background / onBackground.
        val surfaceCalls = Regex("""\bSurface\(""").findAll(body).toList()
        if (surfaceCalls.size != 1) return out + "YaJarvisTheme must call Surface( once, found ${surfaceCalls.size}"
        val surfaceOpen = surfaceCalls[0].range.last
        if (surfaceOpen !in lambdaOpen..(lambdaOpen + themeLambda.length)) return out + "Surface( is not inside the MaterialTheme lambda"
        val surfaceArgs = squash(balanced(body, surfaceOpen, '(', ')') ?: return out + "Surface( is not closed")
        if (!Regex("""(^|,) ?color = MaterialTheme\.colorScheme\.background ?(,|$)""").containsMatchIn(surfaceArgs)) out += "Surface color must be MaterialTheme.colorScheme.background: $surfaceArgs"
        if (!Regex("""(^|,) ?contentColor = MaterialTheme\.colorScheme\.onBackground ?(,|$)""").containsMatchIn(surfaceArgs)) out += "Surface contentColor must be MaterialTheme.colorScheme.onBackground: $surfaceArgs"
        val surfaceLambdaOpen = body.indexOf('{', surfaceOpen)
        val surfaceLambda = if (surfaceLambdaOpen < 0) null else balanced(body, surfaceLambdaOpen, '{', '}')
        if (surfaceLambda == null || !Regex("""\bcontent\(\)""").containsMatchIn(surfaceLambda)) out += "the Surface lambda must call content()"

        // 5. YJ-140: one text scale for every screen. The theme takes the display of the snapshot and multiplies
        //    the unscaled system font scale once, through LocalDensity, around the MaterialTheme call.
        val params = squash(balanced(code, functions[0].range.last, '(', ')').orEmpty())
        if (params != "display: DisplayPreferences, content: @Composable () -> Unit") out += "YaJarvisTheme must take (display: DisplayPreferences, content), is: $params"
        val flatBody = squash(body)
        if (!flatBody.contains("val system = LocalSystemDensity.current ?: LocalDensity.current")) out += "the base density must be the unscaled system density (LocalSystemDensity, then LocalDensity)"
        if (!flatBody.contains("val density = remember(system, display.textScale) { readableDensity(system, display) }")) out += "the theme density must be readableDensity(system, display)"
        val providers = Regex("""\bCompositionLocalProvider\(""").findAll(body).toList()
        if (providers.size != 1) {
            out += "YaJarvisTheme must call CompositionLocalProvider( once, found ${providers.size}"
        } else {
            val providerOpen = providers[0].range.last
            val providerArgs = balanced(body, providerOpen, '(', ')')
            if (providerArgs == null) {
                out += "CompositionLocalProvider( is not closed"
            } else {
                if (squash(providerArgs) != "LocalSystemDensity provides system, LocalDensity provides density") out += "the text scale provider must provide only LocalSystemDensity and LocalDensity: ${squash(providerArgs)}"
                val providerLambdaOpen = body.indexOf('{', providerOpen + providerArgs.length + 1)
                val providerLambda = if (providerLambdaOpen < 0) null else balanced(body, providerLambdaOpen, '{', '}')
                if (providerLambda == null || themeOpen !in providerLambdaOpen..(providerLambdaOpen + providerLambda.length)) out += "MaterialTheme( is not inside the text scale provider"
            }
        }
        val flatCode = squash(code)
        val readable = Regex("""\bfun readableDensity\(system: Density, display: DisplayPreferences\): Density \{""").find(flatCode)
        if (readable == null) {
            out += "fun readableDensity(system: Density, display: DisplayPreferences): Density is missing"
        } else {
            val readableBody = balanced(flatCode, readable.range.last, '{', '}')?.let { squash(it) }
            val expected = "val fontScale = DisplayPreferences.fontScale(system.fontScale, display.textScale) " +
                "return if (fontScale == system.fontScale) system else Density(system.density, fontScale)"
            if (readableBody != expected) out += "readableDensity must multiply the system font scale once: $readableBody"
        }
        if (Regex("""\bLocalDensity provides\b""").findAll(code).count() != 1) out += "LocalDensity must be provided exactly once"
        for (word in listOf("Typography(", "typography =", "fontSize", ".scaled(", "TextStyle")) {
            if (word in code) out += "AppTheme.kt has a second text scaling path: $word"
        }

        // 4. Contrast of every content/container pair, resolved through the mapping.
        fun value(role: String): Long? = roles[role]?.let { consts[it] }
        fun check(name: String, fg: String, bg: String, min: Double) {
            val f = value(fg)
            val b = value(bg)
            if (f == null || b == null) { out += "$name: role $fg or $bg is unresolved"; return }
            val ratio = contrast(f, b)
            if (ratio < min) out += "$name: $fg on $bg is %.2f:1, needs $min".format(ratio)
        }
        check("screen text", "onBackground", "background", 15.0)
        check("surface text", "onSurface", "surface", 15.0)
        check("variant text on screen", "onSurfaceVariant", "background", 4.5)
        for (card in cardRoles) {
            check("card text", "onSurface", card, 4.5)
            check("card description", "onSurfaceVariant", card, 4.5)
            check("accent on card", "primary", card, 4.5)
        }
        check("accent on screen", "primary", "background", 4.5)
        check("button text", "onPrimary", "primary", 4.5)
        check("error text", "error", "background", 4.5)
        check("outline", "outline", "background", 3.0)
        return out
    }

    // ---- Tests ----------------------------------------------------------------------------------------------

    @Test fun effectiveThemeBindsPaletteAndRootSurface() {
        assertEquals(emptyList<String>(), violations(theme))
    }

    @Test fun paletteConstantsAreTheProductionValues() {
        assertEquals(0xFF102231L, color("SCREEN_BLUE"))
        assertEquals(0xFF68E3C6L, color("ACCENT_MINT"))
        assertEquals(0xFFFFFFFFL, color("TEXT_WHITE"))
        assertEquals(0xFF1B3347L, color("CARD_BLUE"))
    }

    // Negative fixtures: each broken copy of the real source must be rejected.

    private fun mutated(from: String, to: String): String {
        assertTrue("fixture anchor not found: $from", theme.contains(from))
        return theme.replace(from, to)
    }

    private fun assertRejected(message: String, source: String, expect: String) {
        val found = violations(source)
        assertTrue("$message: expected a violation containing '$expect', got $found", found.any { expect in it })
    }

    @Test fun fixtureDefaultSchemeInsteadOfYaJarvisColorsIsRejected() {
        assertRejected("default scheme", mutated("MaterialTheme(colorScheme = YaJarvisColors)", "MaterialTheme()"), "colorScheme = YaJarvisColors")
        assertRejected("light scheme", mutated("MaterialTheme(colorScheme = YaJarvisColors)", "MaterialTheme(colorScheme = lightColorScheme())"), "colorScheme = YaJarvisColors")
    }

    @Test fun fixtureCommentedOutBindingIsRejected() {
        val source = mutated("MaterialTheme(colorScheme = YaJarvisColors) {", "MaterialTheme() { // MaterialTheme(colorScheme = YaJarvisColors)\n/* MaterialTheme(colorScheme = YaJarvisColors) */")
        assertRejected("comment binding", source, "colorScheme = YaJarvisColors")
    }

    @Test fun fixtureSurfaceMappingChangesAreRejected() {
        assertRejected("surface color", mutated("color = MaterialTheme.colorScheme.background", "color = MaterialTheme.colorScheme.surface"), "Surface color")
        assertRejected("surface content color", mutated("contentColor = MaterialTheme.colorScheme.onBackground", "contentColor = MaterialTheme.colorScheme.onSurfaceVariant"), "Surface contentColor")
        assertRejected("surface without content color", mutated(",\n                contentColor = MaterialTheme.colorScheme.onBackground", ""), "Surface contentColor")
    }

    @Test fun fixtureSurfaceOutsideThemeIsRejected() {
        val signature = "fun YaJarvisTheme(display: DisplayPreferences, content: @Composable () -> Unit) {"
        assertTrue("fixture anchor not found: $signature", theme.contains(signature))
        val source = theme.replace(Regex("""MaterialTheme\(colorScheme = YaJarvisColors\) \{\s*Surface\("""), "Surface(")
            .replace(signature, "$signature\n    MaterialTheme(colorScheme = YaJarvisColors) {}")
        assertRejected("surface outside theme", source, "Surface")
    }

    // YJ-140: each broken text scale binding must be rejected.

    @Test fun fixtureThemeWithoutTextScaleIsRejected() {
        assertRejected("no display", mutated("fun YaJarvisTheme(display: DisplayPreferences, content: @Composable () -> Unit)", "fun YaJarvisTheme(content: @Composable () -> Unit)"), "must take")
        assertRejected("no provider", mutated("CompositionLocalProvider(LocalSystemDensity provides system, LocalDensity provides density) {", "run {"), "CompositionLocalProvider( once")
        assertRejected("fixed scale", mutated("readableDensity(system, display) }", "Density(system.density, system.fontScale * 1.5f) }"), "readableDensity(system, display)")
        val outside = theme.replace(Regex("""CompositionLocalProvider\(LocalSystemDensity provides system, LocalDensity provides density\) \{\s*MaterialTheme\("""), "MaterialTheme(")
            .replace("        ) { content() }\n        }\n    }\n}", "        ) { content() }\n        }\n    CompositionLocalProvider(LocalSystemDensity provides system, LocalDensity provides density) {}\n}")
        assertNotEquals("fixture changed the source", theme, outside)
        assertRejected("provider outside", outside, "not inside the text scale provider")
    }

    @Test fun fixtureDoubleTextScaleIsRejected() {
        assertRejected("factor twice", mutated("Density(system.density, fontScale)", "Density(system.density, fontScale * display.textScale)"), "multiply the system font scale once")
        assertRejected("scaled base", mutated("val system = LocalSystemDensity.current ?: LocalDensity.current", "val system = LocalDensity.current"), "unscaled system density")
        assertRejected("typography path", mutated("MaterialTheme(colorScheme = YaJarvisColors)", "MaterialTheme(colorScheme = YaJarvisColors, typography = Typography())"), "colorScheme = YaJarvisColors")
        assertRejected("second provider", theme + "\n@Composable internal fun Other(c: @Composable () -> Unit) { CompositionLocalProvider(LocalDensity provides Density(2f, 2f)) { c() } }\n", "provided exactly once")
    }

    /**
     * YJ-140: every screen gets the display of the current snapshot through [YaJarvisTheme], and no screen scales
     * a text style or a density by itself. MainActivity reads the display once per composition from settingsView,
     * which each native write, panel reply and panel close assigns again, so no screen keeps a stale size.
     */
    @Test fun everyScreenUsesTheOneThemeTextScale() {
        val sources = directory.listFiles { f -> f.extension == "kt" }.orEmpty().filter { it.name != "AppTheme.kt" }
        val allowed = Regex("""^YaJarvisTheme\((display|DisplayPreferences\.of\(snapshot\))\) \{""")
        val calls = mutableMapOf<String, Int>()
        for (file in sources) {
            val text = stripComments(file.readText())
            for (call in Regex("""\bYaJarvisTheme\b""").findAll(text)) {
                val tail = text.substring(call.range.first, minOf(text.length, call.range.first + 64))
                assertTrue("${file.name}: YaJarvisTheme must get the display of the current snapshot: $tail", allowed.containsMatchIn(tail))
                calls[file.name] = (calls[file.name] ?: 0) + 1
            }
            assertFalse("${file.name} provides a density", Regex("""\bLocalDensity\s+provides\b""").containsMatchIn(text))
            assertFalse("${file.name} builds a density", Regex("""\bDensity\(""").containsMatchIn(text))
            for (word in listOf(".scaled(", "fun TextStyle.", "Typography(", "fontSize", "fontScale", "textScale", "LocalTextStyle")) {
                assertFalse("${file.name} scales text by itself: $word", text.contains(word))
            }
        }
        assertEquals("command and audio, settings and panel frame, remote screen",
            mapOf("MainActivity.kt" to 2, "SettingsScreen.kt" to 2, "RemoteCapabilities.kt" to 1), calls)

        val main = stripComments(File(directory, "MainActivity.kt").readText())
        fun count(part: String) = Regex(Regex.escape(part)).findAll(main).count()
        assertEquals("one display read for all screens", 1, count("CommandDisplay.of(settingsView)"))
        val read = main.indexOf("val display = CommandDisplay.of(settingsView)")
        assertTrue("the read is in the composition", read > main.indexOf("setContent {") && read < main.indexOf("if (settingsScreen) {", main.indexOf("setContent {")))
        assertFalse("no remembered copy of the display", Regex("""remember\w*\s*\([^)]*\)\s*\{\s*CommandDisplay""").containsMatchIn(main))
        assertTrue(main.contains("PanelScreen(open, now, display)"))
        assertTrue(main.contains("display = display)"))
        assertTrue(main.contains("::leaveAudio, display)"))
        assertEquals("onCreate, panel reply, open, native write and panel close read the store again",
            5, count("settingsView = settingsRepository.current()"))
        val settings = stripComments(File(directory, "SettingsScreen.kt").readText())
        assertTrue("the settings screen uses the size of the snapshot it shows", settings.contains("YaJarvisTheme(DisplayPreferences.of(snapshot)) {"))
        assertTrue(settings.contains("internal fun PanelScreen(panel: LocalPanel, now: Long, display: CommandDisplay, close: () -> Unit)"))
    }

    @Test fun fixtureCardAndBackgroundMappingChangesAreRejected() {
        assertRejected("background", mutated("background = Color(SCREEN_BLUE)", "background = Color(CARD_BLUE)"), "background must be")
        assertRejected("card", mutated("surfaceVariant = Color(CARD_BLUE)", "surfaceVariant = Color(ACCENT_MINT)"), "surfaceVariant must be")
        assertRejected("container", mutated("surfaceContainer = Color(CARD_BLUE)", "surfaceContainer = Color(OUTLINE_BLUE)"), "surfaceContainer must be")
    }

    @Test fun fixtureNonWhiteRolesAreRejected() {
        for (role in listOf("onBackground", "onSurface", "onSurfaceVariant")) {
            assertRejected("$role gray", mutated("$role = Color(TEXT_WHITE)", "$role = Color(OUTLINE_BLUE)"), "$role must be")
        }
        assertRejected("extra gray role", mutated("outline = Color(OUTLINE_BLUE),", "outline = Color(OUTLINE_BLUE),\n    onSecondary = Color(OUTLINE_BLUE),"), "onSecondary must be TEXT_WHITE")
        assertRejected("unset role", mutated("    onSurface = Color(TEXT_WHITE),\n", ""), "onSurface must be")
        assertRejected("secondary constant", theme + "\ninternal const val TEXT_SECONDARY = 0xFFD6E2ECL\n", "secondary text constant")
    }

    @Test fun fixtureLowContrastPaletteIsRejected() {
        assertRejected("white text", mutated("const val TEXT_WHITE = 0xFFFFFFFFL", "const val TEXT_WHITE = 0xFF8AA4B8L"), "TEXT_WHITE must be")
        assertRejected("card too light", mutated("const val CARD_BLUE = 0xFF1B3347L", "const val CARD_BLUE = 0xFFE0E0E0L"), "on surfaceContainer")
    }

    @Test fun noScreenBuildsItsOwnSchemeOrScreenColor() {
        val sources = directory.listFiles { f -> f.extension == "kt" }.orEmpty().filter { it.name != "AppTheme.kt" }
        assertTrue(sources.any { it.name == "MainActivity.kt" })
        for (file in sources) {
            val text = stripComments(file.readText())
            assertFalse("${file.name} builds a color scheme", text.contains("darkColorScheme(") || text.contains("lightColorScheme("))
            assertFalse("${file.name} calls MaterialTheme(", Regex("""\bMaterialTheme\(""").containsMatchIn(text))
            assertFalse("${file.name} has a literal color", text.contains("Color(0x"))
        }
        for (name in listOf("MainActivity.kt", "SettingsScreen.kt", "RemoteCapabilities.kt")) {
            val text = stripComments(File(directory, name).readText())
            assertTrue("$name does not use the theme", Regex("""\bYaJarvisTheme\s*[({]""").containsMatchIn(text))
        }
    }

    private companion object {
        const val APP_SOURCES = "yajarvis.appSources"
    }
}
