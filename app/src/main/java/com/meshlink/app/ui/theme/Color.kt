package com.meshlink.app.ui.theme

import androidx.compose.foundation.BorderStroke
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.abs

// Semantic aliases keep all existing screens, dialogs and badges on the active Material palette.
val MeshBackground: Color @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme.background
val MeshSurface: Color @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme.surface
val MeshSurfaceVariant: Color @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme.surfaceVariant
val MeshCyanPrimary: Color @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme.primary
val MeshCyanContainer: Color @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme.primaryContainer
val MeshGreenAccent: Color @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme.secondary
val MeshGreenContainer: Color @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme.secondaryContainer
val MeshPurpleAccent: Color @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme.tertiary
val MeshAmberWarning: Color @Composable @ReadOnlyComposable get() = if (MaterialTheme.colorScheme.background.luminance() < 0.5f) Color(0xFFFFC86B) else Color(0xFF805500)
val MeshRedError: Color @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme.error
val TextPrimary: Color @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme.onSurface
val TextSecondary: Color @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme.onSurfaceVariant
val TextTertiary: Color @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme.onSurfaceVariant
val CodeLogBackground: Color @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme.background

@Composable
@ReadOnlyComposable
fun isMeshDark(): Boolean = MaterialTheme.colorScheme.background.luminance() < 0.5f

@Composable
fun meshGlassBorder(emphasized: Boolean = false, width: Dp = 1.dp): BorderStroke {
    val scheme = MaterialTheme.colorScheme
    val color = if (emphasized) scheme.primary.copy(alpha = if (isMeshDark()) 0.45f else 0.35f)
    else scheme.outlineVariant.copy(alpha = if (isMeshDark()) 0.55f else 0.70f)
    return BorderStroke(width, color)
}

@Composable
fun meshHeroBrush(): Brush {
    val scheme = MaterialTheme.colorScheme
    val dark = isMeshDark()
    return Brush.linearGradient(
        colors = if (dark) listOf(
            Color(0xFF102733),
            Color(0xFF131D2E),
            Color(0xFF1B1936)
        ) else listOf(
            scheme.primaryContainer.copy(alpha = 0.55f),
            scheme.surfaceVariant.copy(alpha = 0.85f),
            scheme.tertiaryContainer.copy(alpha = 0.45f)
        ),
        start = Offset(0f, 0f),
        end = Offset(900f, 500f)
    )
}

@Composable
fun meshOutgoingBubbleBrush(): Brush {
    val scheme = MaterialTheme.colorScheme
    val dark = isMeshDark()
    return Brush.linearGradient(
        colors = if (dark) listOf(
            Color(0xFF113F42),
            Color(0xFF133347)
        ) else listOf(
            scheme.primaryContainer,
            scheme.secondaryContainer.copy(alpha = 0.72f)
        ),
        start = Offset(0f, 0f),
        end = Offset(600f, 400f)
    )
}

@Composable
fun meshAvatarColors(name: String, group: Boolean): Triple<Brush, Color, Color> {
    val dark = isMeshDark()
    if (group) {
        return if (dark) Triple(
            Brush.linearGradient(listOf(Color(0xFF33266E), Color(0xFF1C3F5E))),
            Color(0xFFEDE7FF),
            Color(0xFF9F88FF).copy(alpha = 0.45f)
        ) else Triple(
            Brush.linearGradient(listOf(Color(0xFFE3D7FF), Color(0xFFC7E9FF))),
            Color(0xFF231157),
            Color(0xFF53428A).copy(alpha = 0.30f)
        )
    }
    val idx = abs(name.trim().lowercase().hashCode()) % 5
    return if (dark) when (idx) {
        0 -> Triple(Brush.linearGradient(listOf(Color(0xFF0E494B), Color(0xFF153450))), Color(0xFFC9FBF5), Color(0xFF4BE3D4).copy(alpha = 0.42f))
        1 -> Triple(Brush.linearGradient(listOf(Color(0xFF144734), Color(0xFF0F3B42))), Color(0xFFC9F9DF), Color(0xFF5CE6A8).copy(alpha = 0.42f))
        2 -> Triple(Brush.linearGradient(listOf(Color(0xFF2E2559), Color(0xFF1A3556))), Color(0xFFEAE3FF), Color(0xFFBBA8FF).copy(alpha = 0.42f))
        3 -> Triple(Brush.linearGradient(listOf(Color(0xFF183B59), Color(0xFF292754))), Color(0xFFD6ECFF), Color(0xFF7CC4FF).copy(alpha = 0.42f))
        else -> Triple(Brush.linearGradient(listOf(Color(0xFF3E2447), Color(0xFF1D2D50))), Color(0xFFF9DDF7), Color(0xFFF0A3E8).copy(alpha = 0.42f))
    } else when (idx) {
        0 -> Triple(Brush.linearGradient(listOf(Color(0xFFB7F2EB), Color(0xFFCDE9FF))), Color(0xFF002B29), Color(0xFF006866).copy(alpha = 0.28f))
        1 -> Triple(Brush.linearGradient(listOf(Color(0xFFBDF3D6), Color(0xFFC6F0EB))), Color(0xFF002916), Color(0xFF146A46).copy(alpha = 0.28f))
        2 -> Triple(Brush.linearGradient(listOf(Color(0xFFE4DBFF), Color(0xFFD3E5FF))), Color(0xFF211057), Color(0xFF53428A).copy(alpha = 0.28f))
        3 -> Triple(Brush.linearGradient(listOf(Color(0xFFCBE6FF), Color(0xFFDEE0FF))), Color(0xFF0B2847), Color(0xFF1F5D8C).copy(alpha = 0.28f))
        else -> Triple(Brush.linearGradient(listOf(Color(0xFFF6D9F3), Color(0xFFE3DCFF))), Color(0xFF3D1242), Color(0xFF7A3582).copy(alpha = 0.28f))
    }
}
