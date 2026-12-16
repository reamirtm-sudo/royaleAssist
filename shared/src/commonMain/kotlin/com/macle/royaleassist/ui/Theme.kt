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

/** Modern dark arena palette: deep graphite surfaces, ice-blue actions and violet player accents. */
object Royal {
    val Night = Color(0xFF080B14)
    val Navy = Color(0xFF121A2A)
    val Slate = Color(0xFF26364E)
    val Gold = Color(0xFF72E4F4)
    val Parchment = Color(0xFFF3F6FB)
    val Mist = Color(0xFF9AAAC1)
    val Elixir = Color(0xFFB9A5FF)
    val Danger = Color(0xFFFF7185)
}

private val Heavy = FontFamily.SansSerif

val RoyalTypography = Typography(
    headlineSmall = TextStyle(fontFamily = Heavy, fontWeight = FontWeight.Black, fontSize = 24.sp, lineHeight = 29.sp, letterSpacing = (-0.4).sp),
    titleMedium = TextStyle(fontFamily = Heavy, fontWeight = FontWeight.Bold, fontSize = 16.sp, lineHeight = 21.sp),
    bodyMedium = TextStyle(fontFamily = Heavy, fontWeight = FontWeight.Normal, fontSize = 14.sp, lineHeight = 20.sp),
    bodySmall = TextStyle(fontFamily = Heavy, fontWeight = FontWeight.Normal, fontSize = 12.sp, lineHeight = 17.sp),
    labelLarge = TextStyle(fontFamily = Heavy, fontWeight = FontWeight.Bold, fontSize = 13.sp),
    labelSmall = TextStyle(fontFamily = Heavy, fontWeight = FontWeight.Medium, fontSize = 10.sp, lineHeight = 14.sp, letterSpacing = 0.35.sp),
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
