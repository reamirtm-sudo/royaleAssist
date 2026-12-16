package com.macle.royaleassist.ui

import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** RoyaleAssist 2.0 visual system: midnight surfaces, electric violet and mint highlights. */
object Royal {
    val Night = Color(0xFF090B12)
    val Navy = Color(0xFF141827)
    val Slate = Color(0xFF293149)
    val Gold = Color(0xFF9B8CFF)
    val Parchment = Color(0xFFF5F4FF)
    val Mist = Color(0xFFA3ABC0)
    val Elixir = Color(0xFF63E6C5)
    val Danger = Color(0xFFFF718B)
    val SurfaceRaised = Color(0xFF1B2133)
    val Border = Color(0xFF303951)
}

private val Heavy = FontFamily.SansSerif

val RoyalTypography = Typography(
    headlineSmall = TextStyle(fontFamily = Heavy, fontWeight = FontWeight.Black, fontSize = 27.sp, lineHeight = 32.sp, letterSpacing = (-0.7).sp),
    titleMedium = TextStyle(fontFamily = Heavy, fontWeight = FontWeight.Bold, fontSize = 17.sp, lineHeight = 22.sp),
    bodyMedium = TextStyle(fontFamily = Heavy, fontWeight = FontWeight.Normal, fontSize = 14.sp, lineHeight = 20.sp),
    bodySmall = TextStyle(fontFamily = Heavy, fontWeight = FontWeight.Normal, fontSize = 12.sp, lineHeight = 17.sp),
    labelLarge = TextStyle(fontFamily = Heavy, fontWeight = FontWeight.Bold, fontSize = 13.sp),
    labelSmall = TextStyle(fontFamily = Heavy, fontWeight = FontWeight.SemiBold, fontSize = 10.sp, lineHeight = 14.sp, letterSpacing = 0.8.sp),
)

@Composable
fun RoyalTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Royal.Gold,
            onPrimary = Royal.Night,
            secondary = Royal.Elixir,
            background = Royal.Night,
            onBackground = Royal.Parchment,
            surface = Royal.Navy,
            onSurface = Royal.Parchment,
            surfaceVariant = Royal.Slate,
            onSurfaceVariant = Royal.Mist,
            error = Royal.Danger,
        ),
        typography = RoyalTypography,
    ) {
        CompositionLocalProvider(LocalContentColor provides Royal.Parchment, content = content)
    }
}
