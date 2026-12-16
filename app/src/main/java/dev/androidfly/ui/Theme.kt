package dev.androidfly.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.unit.dp

internal val primary = Color(0xFF4955D8)
internal val midnight = Color(0xFF1A2041)
internal val mint = Color(0xFF59DFC1)

private val light = lightColorScheme(
    primary = primary, onPrimary = Color.White,
    primaryContainer = Color(0xFFEAEDFF), onPrimaryContainer = Color(0xFF373FAB),
    background = Color(0xFFF5F7FE), onBackground = midnight,
    surface = Color.White, onSurface = midnight,
    surfaceVariant = Color(0xFFF0F2FA), onSurfaceVariant = Color(0xFF606986),
    outline = Color(0xFF8991A9), outlineVariant = Color(0xFFE1E6F2),
    secondary = Color(0xFF0D7764), secondaryContainer = Color(0xFFDCF6EE),
    onSecondaryContainer = Color(0xFF0D6254),
    error = Color(0xFFB53549), errorContainer = Color(0xFFFFEBEF),
)
private val dark = darkColorScheme(
    primary = Color(0xFFBAC3FF), onPrimary = Color(0xFF202877),
    primaryContainer = Color(0xFF323B73), onPrimaryContainer = Color(0xFFDDE1FF),
    background = Color(0xFF111323), onBackground = Color(0xFFF0F2FF),
    surface = Color(0xFF1C2034), onSurface = Color(0xFFF0F2FF),
    surfaceVariant = Color(0xFF272B42), onSurfaceVariant = Color(0xFFB6BED9),
    outline = Color(0xFF8C93AB), outlineVariant = Color(0xFF34394E),
    secondary = mint, secondaryContainer = Color(0xFF16473E), onSecondaryContainer = Color(0xFF98EDDA),
    error = Color(0xFFFFB1BD), errorContainer = Color(0xFF51293A),
)

@Composable
fun FlyTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) dark else light,
        shapes = Shapes(small = RoundedCornerShape(12.dp), medium = RoundedCornerShape(18.dp), large = RoundedCornerShape(24.dp)),
        content = { CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onBackground, content = content) },
    )
}

/** Folded paper plane shared by the launcher, the assistant and the floating controls. */
@Composable
internal fun Plane(modifier: Modifier, white: Boolean = false) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        fun facet(vararg points: Pair<Float, Float>): Path = Path().apply {
            moveTo(points.first().first * w, points.first().second * h)
            points.drop(1).forEach { (x, y) -> lineTo(x * w, y * h) }
            close()
        }
        val tip = .955f to .05f
        drawPath(facet(.32f to .48f, tip, .41f to .82f), if (white) Color(0xFFB0C1FF) else Color(0xFF3444BC))
        drawPath(facet(.41f to .82f, .5f to .52f, .65f to .62f), if (white) Color(0xFF819AEB) else Color(0xFF203196))
        drawPath(facet(.02f to .356f, tip, .32f to .51f),
            Brush.linearGradient(if (white) listOf(Color.White, Color.White) else listOf(Color(0xFF90B9FF), Color(0xFF5266EE))))
        drawPath(facet(.46f to .546f, tip, .716f to .921f),
            Brush.linearGradient(if (white) listOf(Color.White, Color(0xFFDBE6FF)) else listOf(Color(0xFF7088FF), Color(0xFF3647CB)),
                start = Offset(w * .72f, 0f), end = Offset(w * .63f, h)))
    }
}
