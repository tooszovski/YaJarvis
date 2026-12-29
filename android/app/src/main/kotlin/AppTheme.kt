package local.yajarvis.kotlin.app

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import local.yajarvis.settings.DisplayPreferences

/*
 * The one dark theme of every app screen (YJ-130).
 *
 * Likely cause of the gray text in 0.5 (not verified on a device): the screens passed the literal 0xFF102231 to
 * [Surface]. That color is not a scheme color, so the Surface probably did not derive a white content color, and
 * Text without its own color used an inherited default. The audio screen only set `background`, so it probably
 * used the default scheme `surface` and its gray `onSurface`.
 *
 * Fix: the screen color is the scheme `background` and `surface`. Every text role on the screen and on cards
 * (`onBackground`, `onSurface`, `onSurfaceVariant`) is explicit white, so descriptive text is white on every
 * surface. The values are plain hex constants: AppThemeSourceTest (module :domain) reads this file, computes the
 * WCAG contrast of each text pair and fails below the limit. Keep one `const val NAME = 0x…L` per line.
 */

/** The dark-blue screen color. Unchanged from 0.5. */
internal const val SCREEN_BLUE = 0xFF102231L

/** Normal foreground text on [SCREEN_BLUE]. */
internal const val TEXT_WHITE = 0xFFFFFFFFL

/** The mint accent: titles, headings, outlined buttons, the fill of primary buttons. Unchanged from 0.5. */
internal const val ACCENT_MINT = 0xFF68E3C6L

/** The raised card color, slightly lighter than the screen. White text is above 4.5:1 on it (checked by the test). */
internal const val CARD_BLUE = 0xFF1B3347L

/** The outline of an unselected control and an outlined button. */
internal const val OUTLINE_BLUE = 0xFF8AA4B8L

/** The error text. Light red; contrast above 4.5:1 on [SCREEN_BLUE]. */
internal const val ERROR_TEXT = 0xFFFFB4ABL

internal val YaJarvisColors = darkColorScheme(
    primary = Color(ACCENT_MINT),
    // Dark text on a mint filled button.
    onPrimary = Color(SCREEN_BLUE),
    background = Color(SCREEN_BLUE),
    onBackground = Color(TEXT_WHITE),
    surface = Color(SCREEN_BLUE),
    onSurface = Color(TEXT_WHITE),
    surfaceVariant = Color(CARD_BLUE),
    onSurfaceVariant = Color(TEXT_WHITE),
    surfaceContainerLowest = Color(SCREEN_BLUE),
    surfaceContainerLow = Color(CARD_BLUE),
    surfaceContainer = Color(CARD_BLUE),
    surfaceContainerHigh = Color(CARD_BLUE),
    surfaceContainerHighest = Color(CARD_BLUE),
    outline = Color(OUTLINE_BLUE),
    error = Color(ERROR_TEXT)
)

/*
 * One text scale for every screen (YJ-140). The owner choice "Размер текста" multiplies the system font scale once,
 * through LocalDensity, around the MaterialTheme call. So every sp of every Material role (headings, body, labels
 * of buttons, captions, large results) and every Text without a style grows by the same factor. The dp density
 * stays the system value: touch targets, paddings and control sizes do not change. No screen scales a style by
 * itself, and the theme copies no Typography, so there is no second scaling path.
 *
 * LocalSystemDensity keeps the unscaled density of the window. A nested YaJarvisTheme starts again from it, so
 * nesting never multiplies the factor twice.
 */
private val LocalSystemDensity = staticCompositionLocalOf<Density?> { null }

/** The density with the readable font scale. Factor 1 returns the same object, so "normal" keeps the 0.4 look. */
internal fun readableDensity(system: Density, display: DisplayPreferences): Density {
    val fontScale = DisplayPreferences.fontScale(system.fontScale, display.textScale)
    return if (fontScale == system.fontScale) system else Density(system.density, fontScale)
}

/**
 * Theme and full-screen surface of a screen. The Surface content color is explicit white, so each [androidx.compose.material3.Text]
 * without its own color is white. Disabled controls keep the library default disabled styling, which this file does
 * not change, so they stay distinct from enabled ones; their exact contrast is not verified.
 * [display] comes from the current settings snapshot of the Activity; its text scale applies to all text inside.
 */
@Composable
internal fun YaJarvisTheme(display: DisplayPreferences, content: @Composable () -> Unit) {
    val system = LocalSystemDensity.current ?: LocalDensity.current
    val density = remember(system, display.textScale) { readableDensity(system, display) }
    CompositionLocalProvider(LocalSystemDensity provides system, LocalDensity provides density) {
        MaterialTheme(colorScheme = YaJarvisColors) {
            Surface(
                Modifier.fillMaxSize(),
                color = MaterialTheme.colorScheme.background,
                contentColor = MaterialTheme.colorScheme.onBackground
            ) { content() }
        }
    }
}
