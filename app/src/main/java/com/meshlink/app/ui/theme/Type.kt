package com.meshlink.app.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

private fun text(size: Int, line: Int, weight: FontWeight = FontWeight.Normal, spacing: Double = 0.0) = TextStyle(
    fontFamily = FontFamily.SansSerif, fontWeight = weight,
    fontSize = size.sp, lineHeight = line.sp, letterSpacing = spacing.sp
)
val Typography = Typography(
    headlineLarge = text(32, 40, FontWeight.Bold, -0.6),
    headlineMedium = text(28, 36, FontWeight.Bold, -0.4),
    headlineSmall = text(23, 30, FontWeight.Bold, -0.3),
    titleLarge = text(21, 28, FontWeight.SemiBold, -0.2),
    titleMedium = text(16, 23, FontWeight.SemiBold, -0.1),
    titleSmall = text(14, 20, FontWeight.SemiBold),
    bodyLarge = text(16, 24),
    bodyMedium = text(14, 20),
    bodySmall = text(12, 18),
    labelLarge = text(14, 20, FontWeight.SemiBold, 0.1),
    labelMedium = text(12, 16, FontWeight.Medium, 0.15),
    labelSmall = text(11, 16, FontWeight.Medium, 0.2)
)
