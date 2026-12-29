package local.yajarvis.kotlin.app

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color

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

/**
 * Theme and full-screen surface of a screen. The Surface content color is explicit white, so each [androidx.compose.material3.Text]
 * without its own color is white. Disabled controls keep the library default disabled styling, which this file does
 * not change, so they stay distinct from enabled ones; their exact contrast is not verified.
 */
@Composable
internal fun YaJarvisTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = YaJarvisColors) {
        Surface(
            Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
            contentColor = MaterialTheme.colorScheme.onBackground
        ) { content() }
    }
}
