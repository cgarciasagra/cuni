package com.memoriaos.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.ExperimentalTextApi
import com.memoriaos.R
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Identidad Cuni: índigo profundo (confianza, calma) + ámbar (memoria, calidez) + verde azulado
 * para las voces de otras personas. Paleta propia (no dinámica) para que la marca sea consistente.
 */
object Brand {
    val Amber = Color(0xFFF2B84B)
    val Ink = Color(0xFF0E1530)
    val Listening = Color(0xFF2EBD85)
    val Paused = Color(0xFF8A90A2)
    val Warning = Color(0xFFE0893A)
    // Panel principal: noche índigo con brillo violeta.
    val HeroTop = Color(0xFF151C45)
    val HeroBottom = Color(0xFF2A2F86)
    val HeroGlow = Color(0xFF7B6CFF)
    val Recording = Color(0xFFFF5A6A)
}

@OptIn(ExperimentalTextApi::class)
private fun manrope(w: Int) = Font(R.font.manrope, FontWeight(w), variationSettings = FontVariation.Settings(FontVariation.weight(w)))

/** Manrope (OFL): geométrica y cálida, con todos los acentos del castellano. */
val Manrope = FontFamily(manrope(400), manrope(500), manrope(600), manrope(700), manrope(800))

private val Light = lightColorScheme(
    primary = Color(0xFF3346C8), onPrimary = Color.White,
    primaryContainer = Color(0xFFDFE3FF), onPrimaryContainer = Color(0xFF0B1660),
    secondary = Color(0xFF8F620F), onSecondary = Color.White,
    secondaryContainer = Color(0xFFFFE6BC), onSecondaryContainer = Color(0xFF2E1E00),
    tertiary = Color(0xFF0E7C7E), onTertiary = Color.White,
    tertiaryContainer = Color(0xFFC4F0EE), onTertiaryContainer = Color(0xFF002021),
    background = Color(0xFFF4F5FA), onBackground = Color(0xFF151A26),
    surface = Color(0xFFFFFFFF), onSurface = Color(0xFF151A26),
    surfaceVariant = Color(0xFFEAECF4), onSurfaceVariant = Color(0xFF545B6E),
    surfaceContainerLowest = Color(0xFFFFFFFF), surfaceContainerLow = Color(0xFFF2F3F9),
    surfaceContainer = Color(0xFFEDEFF6), surfaceContainerHigh = Color(0xFFE7E9F2), surfaceContainerHighest = Color(0xFFE1E4EE),
    outline = Color(0xFF8A90A2), outlineVariant = Color(0xFFDADDE7),
    error = Color(0xFFBA1A1A), onError = Color.White, errorContainer = Color(0xFFFFDAD6), onErrorContainer = Color(0xFF410002),
)

private val Dark = darkColorScheme(
    primary = Color(0xFFB4BEFF), onPrimary = Color(0xFF15237A),
    primaryContainer = Color(0xFF2A3AA8), onPrimaryContainer = Color(0xFFDFE3FF),
    secondary = Color(0xFFF2C46D), onSecondary = Color(0xFF452B00),
    secondaryContainer = Color(0xFF654600), onSecondaryContainer = Color(0xFFFFE6BC),
    tertiary = Color(0xFF6ED6D3), onTertiary = Color(0xFF003738),
    tertiaryContainer = Color(0xFF00504F), onTertiaryContainer = Color(0xFFC4F0EE),
    background = Color(0xFF0D111A), onBackground = Color(0xFFE3E5EE),
    surface = Color(0xFF131826), onSurface = Color(0xFFE3E5EE),
    surfaceVariant = Color(0xFF232A3B), onSurfaceVariant = Color(0xFFB9BECE),
    surfaceContainerLowest = Color(0xFF0A0E16), surfaceContainerLow = Color(0xFF151B29),
    surfaceContainer = Color(0xFF192030), surfaceContainerHigh = Color(0xFF202838), surfaceContainerHighest = Color(0xFF283042),
    outline = Color(0xFF838A9C), outlineVariant = Color(0xFF2E3647),
    error = Color(0xFFFFB4AB), onError = Color(0xFF690005), errorContainer = Color(0xFF93000A), onErrorContainer = Color(0xFFFFDAD6),
)

private val base = Typography()
// Manrope ya es abierta: sin el espaciado extra pensado para Roboto (se veía "suelta" y cortaba botones).
private fun TextStyle.m(w: FontWeight = FontWeight.Normal, ls: Float = 0f) =
    copy(fontFamily = Manrope, fontWeight = w, letterSpacing = ls.sp)
private val MemorianType = Typography(
    displayLarge = base.displayLarge.m(FontWeight.ExtraBold, -1f),
    displayMedium = base.displayMedium.m(FontWeight.ExtraBold, -0.8f),
    displaySmall = base.displaySmall.m(FontWeight.Bold, -0.6f),
    headlineLarge = base.headlineLarge.m(FontWeight.Bold, -0.6f),
    headlineMedium = base.headlineMedium.m(FontWeight.Bold, -0.5f),
    headlineSmall = base.headlineSmall.m(FontWeight.Bold, -0.3f),
    titleLarge = base.titleLarge.m(FontWeight.Bold, -0.2f),
    titleMedium = base.titleMedium.m(FontWeight.Bold, -0.1f),
    titleSmall = base.titleSmall.m(FontWeight.Bold),
    bodyLarge = base.bodyLarge.m().copy(lineHeight = 24.sp),
    bodyMedium = base.bodyMedium.m().copy(lineHeight = 21.sp),
    bodySmall = base.bodySmall.m().copy(lineHeight = 18.sp),
    labelLarge = base.labelLarge.m(FontWeight.Bold),
    labelMedium = base.labelMedium.m(FontWeight.SemiBold),
    labelSmall = TextStyle(fontFamily = Manrope, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.5.sp, lineHeight = 15.sp),
)

private val MemorianShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(32.dp),
)

@Composable
fun MemorianTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) Dark else Light,
        typography = MemorianType,
        shapes = MemorianShapes,
        content = content,
    )
}
