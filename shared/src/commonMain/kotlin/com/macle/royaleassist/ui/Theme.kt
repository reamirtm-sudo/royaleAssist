package com.macle.royaleassist.ui

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.material3.lightColorScheme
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
    val Night = Color(0xFF0C0E11)
    val Navy = Color(0xFF14171C)
    val Slate = Color(0xFF262B33)
    val Gold = Color(0xFF4ADE80)
    val Parchment = Color(0xFFF5F7FA)
    val Mist = Color(0xFF9AA3AF)
    val Elixir = Color(0xFFE879F9)
    val Danger = Color(0xFFFF718B)
    val SurfaceRaised = Color(0xFF1A1E24)
    val Border = Color(0xFF2C323B)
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

/** The settings screens: large type on white, grey tiles, one blue accent. Dark on the Overlay tab. */
object Site {
    var dark by mutableStateOf(false)
    val Night get() = if (dark) Color(0xFF000000) else Color(0xFFFFFFFF)
    val Navy get() = if (dark) Color(0xFF161617) else Color(0xFFF5F5F7)
    val Slate get() = if (dark) Color(0xFF39393D) else Color(0xFFD2D2D7)
    val Gold get() = if (dark) Color(0xFF2997FF) else Color(0xFF0071E3)
    val Parchment get() = if (dark) Color(0xFFF5F5F7) else Color(0xFF1D1D1F)
    val Mist get() = if (dark) Color(0xFF86868B) else Color(0xFF6E6E73)
    val Elixir get() = Gold
    val Danger get() = Color(0xFFD70015)
    val Border get() = if (dark) Color(0xFF2C2C2E) else Color(0xFFE8E8ED)
    val SurfaceRaised get() = if (dark) Color(0xFF1C1C1E) else Color(0xFFFFFFFF)
}

@Composable
fun SiteTheme(content: @Composable () -> Unit) {
    val base = if (Site.dark) darkColorScheme() else lightColorScheme()
    MaterialTheme(
        colorScheme = base.copy(
            primary = Site.Gold,
            onPrimary = Color.White,
            background = Site.Night,
            onBackground = Site.Parchment,
            surface = Site.Navy,
            onSurface = Site.Parchment,
            onSurfaceVariant = Site.Mist,
        ),
        typography = RoyalTypography,
    ) {
        CompositionLocalProvider(LocalContentColor provides Site.Parchment, content = content)
    }
}
