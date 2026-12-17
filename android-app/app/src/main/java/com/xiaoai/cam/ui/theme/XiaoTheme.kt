package com.xiaoai.cam.ui.theme

import androidx.compose.animation.core.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// Cyber-Obsidian Tactical AI Camera Palette
val ObsidianBg = Color(0xFF070B14)
val ObsidianSurface = Color(0xFF0F1626)
val ObsidianCard = Color(0xFF131C30)
val ObsidianCardAlt = Color(0xFF19243D)
val HairlineBorder = Color(0xFF233252)

val NeonCyan = Color(0xFF00E5FF)
val NeonViolet = Color(0xFF8B5CF6)
val NeonGreen = Color(0xFF00E676)
val NeonCoral = Color(0xFFFF3D71)
val NeonAmber = Color(0xFFFFB300)

val TextPrimary = Color(0xFFF1F5F9)
val TextSecondary = Color(0xFF94A3B8)

val XiaoDarkColorScheme = darkColorScheme(
    primary = NeonCyan,
    onPrimary = Color(0xFF03151E),
    primaryContainer = Color(0xFF0C2B3E),
    onPrimaryContainer = Color(0xFF9DF0FF),
    secondary = NeonViolet,
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFF1E1938),
    onSecondaryContainer = Color(0xFFDCD0FF),
    tertiary = NeonGreen,
    onTertiary = Color(0xFF031F10),
    tertiaryContainer = Color(0xFF0B2922),
    onTertiaryContainer = Color(0xFF99FFD0),
    background = ObsidianBg,
    onBackground = TextPrimary,
    surface = ObsidianSurface,
    onSurface = TextPrimary,
    surfaceVariant = ObsidianCard,
    onSurfaceVariant = TextSecondary,
    outline = HairlineBorder,
    error = NeonCoral,
    onError = Color.White
)

@Composable
fun XiaoAppTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = XiaoDarkColorScheme,
        content = content
    )
}

/**
 * Glassmorphic obsidian card with optional neon gradient border for hero/active cards.
 */
@Composable
fun GlowCard(
    modifier: Modifier = Modifier,
    highlighted: Boolean = false,
    accentBrush: Brush = Brush.linearGradient(listOf(NeonCyan.copy(alpha = 0.65f), NeonViolet.copy(alpha = 0.55f))),
    cornerRadius: Dp = 20.dp,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val shape = RoundedCornerShape(cornerRadius)
    val bgBrush = if (highlighted) {
        Brush.linearGradient(
            listOf(Color(0xFF11233D), Color(0xFF1A1838))
        )
    } else {
        Brush.linearGradient(
            listOf(ObsidianCard, Color(0xFF0F172A))
        )
    }
    val borderMod = if (highlighted) {
        Modifier.border(1.2.dp, accentBrush, shape)
    } else {
        Modifier.border(1.dp, HairlineBorder.copy(alpha = 0.85f), shape)
    }

    if (onClick != null) {
        Surface(
            onClick = onClick,
            shape = shape,
            color = Color.Transparent,
            modifier = modifier.clip(shape).background(bgBrush).then(borderMod)
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
        }
    } else {
        Box(
            modifier = modifier.clip(shape).background(bgBrush).then(borderMod)
        ) {
            CompositionLocalProvider(LocalContentColor provides TextPrimary) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
            }
        }
    }
}

/**
 * Animated breathing neon status dot (used for BLE/Wi-Fi/Recording LIVE indicators).
 */
@Composable
fun PulsingDot(
    color: Color,
    size: Dp = 8.dp,
    animate: Boolean = true
) {
    val infinite = rememberInfiniteTransition(label = "pulse")
    val alpha by if (animate) {
        infinite.animateFloat(
            initialValue = 0.35f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(900, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "dotAlpha"
        )
    } else {
        infinite.animateFloat(1f, 1f, infiniteRepeatable(tween(1000)), label = "static")
    }
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(color.copy(alpha = alpha))
    )
}

/**
 * Sleek telemetry KPI mini-tile for HomeScreen HUD.
 */
@Composable
fun MetricTile(
    label: String,
    value: String,
    accent: Color,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFF0B1220))
            .border(1.dp, accent.copy(alpha = 0.28f), RoundedCornerShape(14.dp))
            .padding(horizontal = 8.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Text(
            text = value,
            color = accent,
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1
        )
        Text(
            text = label,
            color = TextSecondary,
            fontSize = 11.sp,
            maxLines = 1
        )
    }
}

/**
 * Animated reactive audio equalizer bars for Live Simultaneous Translate studio.
 */
@Composable
fun AudioWaveformBars(
    rms: Float,
    active: Boolean,
    modifier: Modifier = Modifier
) {
    val infinite = rememberInfiniteTransition(label = "wave")
    val phase by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 6.283f,
        animationSpec = infiniteRepeatable(tween(1100, easing = LinearEasing)),
        label = "phase"
    )
    val barCount = 18
    Row(
        modifier = modifier.fillMaxWidth().height(34.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically
    ) {
        for (i in 0 until barCount) {
            val wave = kotlin.math.abs(kotlin.math.sin(phase + i * 0.48f)).toFloat()
            val level = if (active) (0.18f + (rms.coerceIn(0.05f, 1f) * 0.82f) * (0.45f + 0.55f * wave)) else 0.14f
            val barColor = if (i % 2 == 0) NeonCyan else NeonViolet
            Box(
                modifier = Modifier
                    .width(5.dp)
                    .fillMaxHeight(level.coerceIn(0.12f, 1f))
                    .clip(RoundedCornerShape(4.dp))
                    .background(if (active) barColor else HairlineBorder)
            )
        }
    }
}

/**
 * Section header with glowing icon badge.
 */
@Composable
fun SectionHeader(
    icon: ImageVector,
    title: String,
    accent: Color = NeonCyan,
    trailing: @Composable (() -> Unit)? = null
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth()
    ) {
        Box(
            modifier = Modifier
                .size(30.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(accent.copy(alpha = 0.14f))
                .border(1.dp, accent.copy(alpha = 0.35f), RoundedCornerShape(10.dp)),
            contentAlignment = Alignment.Center
        ) {
            Icon(icon, contentDescription = null, tint = accent, modifier = Modifier.size(17.dp))
        }
        Spacer(Modifier.width(10.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = TextPrimary,
            modifier = Modifier.weight(1f)
        )
        trailing?.invoke()
    }
}

/**
 * Full-width glowing gradient CTA button.
 */
@Composable
fun NeonGradientButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector? = null,
    colors: List<Color> = listOf(NeonCyan, NeonViolet)
) {
    val shape = RoundedCornerShape(14.dp)
    Button(
        onClick = onClick,
        enabled = enabled,
        colors = ButtonDefaults.buttonColors(
            containerColor = Color.Transparent,
            disabledContainerColor = HairlineBorder
        ),
        contentPadding = PaddingValues(),
        shape = shape,
        modifier = modifier
            .height(46.dp)
            .clip(shape)
            .background(
                if (enabled) Brush.horizontalGradient(colors)
                else Brush.horizontalGradient(listOf(HairlineBorder, HairlineBorder))
            )
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
            modifier = Modifier.fillMaxSize().padding(horizontal = 14.dp)
        ) {
            if (icon != null) {
                Icon(icon, contentDescription = null, tint = Color(0xFF04101C), modifier = Modifier.size(19.dp))
                Spacer(Modifier.width(6.dp))
            }
            Text(
                text = text,
                color = if (enabled) Color(0xFF04101C) else TextSecondary,
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp
            )
        }
    }
}
