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
 *  4. the WCAG contrast of every (content role, container role) pair, computed from the mapping, not from names.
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
        assertRejected("surface without content color", mutated(",\n            contentColor = MaterialTheme.colorScheme.onBackground", ""), "Surface contentColor")
    }

    @Test fun fixtureSurfaceOutsideThemeIsRejected() {
        val source = theme.replace(Regex("""MaterialTheme\(colorScheme = YaJarvisColors\) \{\s*Surface\("""), "Surface(")
            .replace("fun YaJarvisTheme(content: @Composable () -> Unit) {", "fun YaJarvisTheme(content: @Composable () -> Unit) {\n    MaterialTheme(colorScheme = YaJarvisColors) {}")
        assertRejected("surface outside theme", source, "Surface")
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
