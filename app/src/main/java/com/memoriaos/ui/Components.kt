package com.memoriaos.ui

import androidx.annotation.DrawableRes
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.luminance
import com.memoriaos.ui.theme.Brand
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Encabezado de pantalla grande, estilo app nativa premium. */
@Composable
fun ScreenHeader(title: String, subtitle: String? = null, trailing: @Composable (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.onBackground)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        trailing?.invoke()
    }
}

@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(text.uppercase(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(start = 4.dp, top = 18.dp, bottom = 10.dp))
}

/** Tarjeta base: en claro, superficie blanca con sombra suave; en oscuro, borde sutil (las sombras no se ven). */
@Composable
fun MCard(modifier: Modifier = Modifier, onClick: (() -> Unit)? = null, color: Color = MaterialTheme.colorScheme.surface,
          padding: Dp = 18.dp, content: @Composable ColumnScope.() -> Unit) {
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.3f
    val border = if (dark || color != MaterialTheme.colorScheme.surface) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (dark) 1f else 0.6f)) else null
    val elevation = if (dark || color != MaterialTheme.colorScheme.surface) 0.dp else 2.dp
    if (onClick != null) Surface(onClick = onClick, modifier = modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = color, border = border, shadowElevation = elevation) {
        Column(Modifier.padding(padding), content = content)
    } else Surface(modifier = modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = color, border = border, shadowElevation = elevation) {
        Column(Modifier.padding(padding), content = content)
    }
}

/** Onda de voz en vivo: barras que respiran mientras se escucha; quietas en pausa. */
@Composable
fun LiveWave(active: Boolean, color: Color, modifier: Modifier = Modifier, bars: Int = 28) {
    val t = rememberInfiniteTransition(label = "wave")
    val p by t.animateFloat(0f, (2 * Math.PI).toFloat(), infiniteRepeatable(tween(1600, easing = LinearEasing), RepeatMode.Restart), label = "w")
    Canvas(modifier) {
        val w = size.width / (bars * 2f)
        for (i in 0 until bars) {
            val x = w * (2 * i + 1)
            val env = kotlin.math.sin(Math.PI * (i + 0.5) / bars).toFloat()
            val amp = if (active) (0.25f + 0.75f * ((kotlin.math.sin(p * 1.0 + i * 0.55) * kotlin.math.sin(p * 0.5 + i * 0.23) + 1) / 2).toFloat()) * env
                else 0.08f + 0.04f * env
            val h = size.height * amp.coerceIn(0.06f, 1f)
            drawRoundRect(color.copy(alpha = if (active) 0.55f + 0.45f * env else 0.35f), topLeft = Offset(x - w * 0.5f, (size.height - h) / 2),
                size = Size(w, h), cornerRadius = CornerRadius(w / 2, w / 2))
        }
    }
}

/** Panel principal con degradé nocturno. */
@Composable
fun HeroCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Box(modifier.fillMaxWidth().clip(MaterialTheme.shapes.extraLarge)
        .background(Brush.linearGradient(listOf(Brand.HeroTop, Brand.HeroBottom)))
        .drawBehind {
            drawCircle(Brush.radialGradient(listOf(Brand.HeroGlow.copy(alpha = 0.45f), Color.Transparent),
                center = Offset(size.width * 0.9f, 0f), radius = size.width * 0.75f), radius = size.width * 0.75f, center = Offset(size.width * 0.9f, 0f))
        }) {
        Column(Modifier.padding(22.dp), content = content)
    }
}

/** Acceso rápido: ícono de color, título y una línea de ayuda. */
@Composable
fun QuickAction(title: String, hint: String, @DrawableRes res: Int? = null, vector: ImageVector? = null, tint: Color,
                modifier: Modifier = Modifier, onClick: () -> Unit) {
    Surface(onClick = onClick, modifier = modifier, shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface,
        shadowElevation = if (MaterialTheme.colorScheme.background.luminance() < 0.3f) 0.dp else 1.dp,
        border = if (MaterialTheme.colorScheme.background.luminance() < 0.3f) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant) else null) {
        Column(Modifier.padding(14.dp)) {
            IconBadge(res, vector, tint = tint, size = 38.dp)
            Spacer(Modifier.height(10.dp))
            Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** Barra de progreso redondeada y animada, con porcentaje y tiempo restante. */
@Composable
fun ProgressLine(fraction: Float, label: String, detail: String, color: Color = MaterialTheme.colorScheme.primary, indeterminate: Boolean = false) {
    val anim by androidx.compose.animation.core.animateFloatAsState(fraction.coerceIn(0f, 1f), tween(600), label = "pl")
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
            Text(detail, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.height(8.dp))
        if (indeterminate) androidx.compose.material3.LinearProgressIndicator(Modifier.fillMaxWidth().height(8.dp).clip(CircleShape), color = color,
            trackColor = color.copy(alpha = 0.15f))
        else androidx.compose.material3.LinearProgressIndicator(progress = { anim }, modifier = Modifier.fillMaxWidth().height(8.dp).clip(CircleShape),
            color = color, trackColor = color.copy(alpha = 0.15f), gapSize = 0.dp, drawStopIndicator = {})
    }
}

/** Indicador de escucha: punto con anillos que respiran mientras el micrófono está activo. */
@Composable
fun StatusOrb(color: Color, animated: Boolean, size: Dp = 56.dp) {
    val t = rememberInfiniteTransition(label = "orb")
    val p by t.animateFloat(0f, 1f, infiniteRepeatable(tween(2200, easing = LinearEasing), RepeatMode.Restart), label = "p")
    Box(Modifier.size(size).drawBehind {
        if (animated) for (k in 0..1) {
            val phase = (p + k * 0.5f) % 1f
            drawCircle(color.copy(alpha = 0.28f * (1f - phase)), radius = this.size.minDimension / 2f * (0.45f + 0.55f * phase))
        }
        drawCircle(color.copy(alpha = 0.18f), radius = this.size.minDimension * 0.3f)
        drawCircle(color, radius = this.size.minDimension * 0.17f)
    })
}

private val avatarPalette = listOf(
    Color(0xFF3346C8), Color(0xFF0E7C7E), Color(0xFF8F620F), Color(0xFF8E3FA8), Color(0xFFB2443A), Color(0xFF2F7D32),
)

@Composable
fun Avatar(name: String, size: Dp = 40.dp) {
    val initials = name.split(' ').filter { it.isNotBlank() }.take(2).joinToString("") { it.first().uppercase() }.ifBlank { "?" }
    val c = avatarPalette[Math.floorMod(name.hashCode(), avatarPalette.size)]
    Box(Modifier.size(size).clip(CircleShape).background(c.copy(alpha = 0.15f)), contentAlignment = Alignment.Center) {
        Text(initials, color = c, style = if (size >= 40.dp) MaterialTheme.typography.titleSmall else MaterialTheme.typography.labelSmall)
    }
}

@Composable
fun Pill(text: String, container: Color, content: Color, modifier: Modifier = Modifier) {
    Surface(color = container, contentColor = content, shape = CircleShape, modifier = modifier) {
        Text(text, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
fun StatTile(value: String, label: String, modifier: Modifier = Modifier, accent: Color = MaterialTheme.colorScheme.primary) {
    Surface(modifier = modifier, shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Text(value, style = MaterialTheme.typography.headlineSmall, color = accent)
            Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
        }
    }
}

@Composable
fun IconBadge(@DrawableRes res: Int? = null, vector: ImageVector? = null, tint: Color = MaterialTheme.colorScheme.primary, size: Dp = 40.dp) {
    Box(Modifier.size(size).clip(MaterialTheme.shapes.small).background(tint.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
        when {
            res != null -> Icon(painterResource(res), null, tint = tint, modifier = Modifier.size(size * 0.5f))
            vector != null -> Icon(vector, null, tint = tint, modifier = Modifier.size(size * 0.5f))
        }
    }
}

@Composable
fun EmptyState(@DrawableRes res: Int? = null, vector: ImageVector? = null, title: String, body: String) {
    Column(Modifier.fillMaxWidth().padding(vertical = 48.dp, horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        IconBadge(res, vector, size = 64.dp)
        Spacer(Modifier.height(16.dp))
        Text(title, style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(6.dp))
        Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center)
    }
}

/** Fila de ajuste: ícono, título, descripción y control a la derecha. */
@Composable
fun SettingRow(title: String, description: String? = null, @DrawableRes res: Int? = null, vector: ImageVector? = null,
               onClick: (() -> Unit)? = null, trailing: @Composable (() -> Unit)? = null) {
    val content: @Composable () -> Unit = {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            if (res != null || vector != null) { IconBadge(res, vector, size = 36.dp); Spacer(Modifier.width(14.dp)) }
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                if (description != null) Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (trailing != null) { Spacer(Modifier.width(12.dp)); trailing() }
        }
    }
    if (onClick != null) Surface(onClick = onClick, color = Color.Transparent) { content() } else content()
}

/** Grupo de filas dentro de una tarjeta con separadores finos. */
@Composable
fun SettingGroup(content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(verticalArrangement = Arrangement.spacedBy(0.dp), content = content)
    }
}
