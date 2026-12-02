package io.github.watchsync

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.glass.GlassCard
import top.yukonga.miuix.kmp.glass.GlassCardDefaults
import top.yukonga.miuix.kmp.glass.GlassNavigationBar
import top.yukonga.miuix.kmp.glass.GlassNavigationItem
import top.yukonga.miuix.kmp.material.GlassShape
import top.yukonga.miuix.kmp.theme.MiuixTheme

private val cardRadius = 24.dp
private val cardShape = GlassShape(cardRadius)

internal data class WatchConnection(val title: String, val detail: String, val connected: Boolean = false)

@Composable
internal fun watchGlassBackground(): Color =
    if (MiuixTheme.colorScheme.background.luminance() < 0.5f) Color(0xFF111924) else Color(0xFFEFF4FB)

internal fun Modifier.watchGlassBackdrop(base: Color): Modifier = drawWithCache {
    val dark = base.luminance() < 0.5f
    val upper = Brush.radialGradient(
        colors = listOf(if (dark) Color(0xFF294969) else Color(0xFFC9DDF8), Color.Transparent),
        center = Offset(size.width * 0.92f, size.height * 0.15f),
        radius = (size.maxDimension * 0.66f).coerceAtLeast(1f),
    )
    val lower = Brush.radialGradient(
        colors = listOf(if (dark) Color(0xFF203B4A) else Color(0xFFD5EBF0), Color.Transparent),
        center = Offset(size.width * 0.02f, size.height * 0.91f),
        radius = (size.maxDimension * 0.57f).coerceAtLeast(1f),
    )
    onDrawBehind {
        drawRect(base)
        drawRect(upper)
        drawRect(lower)
    }
}

@Composable
internal fun GlassSettingsCard(
    modifier: Modifier = Modifier,
    emphasized: Boolean = false,
    padding: PaddingValues = PaddingValues(0.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    val scheme = MiuixTheme.colorScheme
    val dark = scheme.background.luminance() < 0.5f
    val fill = when {
        dark && emphasized -> Color(0xE61F2B41)
        dark -> Color(0xDB202B3B)
        emphasized -> Color(0xCFFAFEFF)
        else -> Color(0xDDFBFDFF)
    }
    val rim = remember(dark) {
        Brush.linearGradient(
            if (dark) listOf(Color(0x39E1F0FF), Color(0x0AFFFFFF), Color(0x226B94BC))
            else listOf(Color.White, Color(0x58FFFFFF), Color(0x504987B5)),
        )
    }
    GlassCard(
        modifier = modifier.border(1.dp, rim, cardShape),
        cornerRadius = cardRadius,
        insideMargin = padding,
        colors = GlassCardDefaults.colors(color = fill, contentColor = scheme.onSurface),
        content = content,
    )
}

@Composable
internal fun ConnectionCard(connection: WatchConnection, message: String?, onCheck: () -> Unit) {
    val colors = MiuixTheme.colorScheme
    val dark = colors.background.luminance() < 0.5f
    val accent = if (connection.connected) {
        if (dark) Color(0xFF9DE5CB) else Color(0xFF096449)
    } else if (dark) Color(0xFFB2D5FF) else Color(0xFF235E99)
    GlassSettingsCard(
        modifier = Modifier.widthIn(max = 600.dp).fillMaxWidth(),
        emphasized = true,
        padding = PaddingValues(20.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier.size(50.dp)
                        .background(accent.copy(alpha = if (dark) 0.15f else 0.11f), RoundedCornerShape(17.dp))
                        .border(1.dp, accent.copy(alpha = 0.22f), RoundedCornerShape(17.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = ImageVector.vectorResource(
                            if (connection.connected) R.drawable.ic_status else R.drawable.ic_watch_outline,
                        ),
                        contentDescription = null,
                        modifier = Modifier.size(26.dp),
                        tint = accent,
                    )
                }
                Column(
                    modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = connection.title,
                        color = colors.onSurface,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 22.sp,
                        lineHeight = 28.sp,
                    )
                    Text(
                        text = connection.detail,
                        color = colors.onSurfaceVariantSummary,
                        fontSize = 14.sp,
                        lineHeight = 21.sp,
                    )
                }
            }
            TextButton(
                text = stringResource(R.string.check_setup),
                onClick = onCheck,
                minHeight = 48.dp,
                colors = ButtonDefaults.textButtonColors(
                    color = accent.copy(alpha = if (dark) 0.14f else 0.10f),
                    textColor = accent,
                ),
            )
            if (message != null) {
                Text(
                    text = message,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    color = colors.onSurfaceVariantSummary,
                )
            }
        }
    }
}

@Composable
internal fun WatchGlassNavigation(backdrop: Backdrop?, selected: Int, onSelected: (Int) -> Unit) {
    val status = ImageVector.vectorResource(R.drawable.ic_status)
    val sync = ImageVector.vectorResource(R.drawable.ic_sync)
    val health = ImageVector.vectorResource(R.drawable.ic_health)
    val statusLabel = stringResource(R.string.tab_status)
    val syncLabel = stringResource(R.string.tab_sync)
    val healthLabel = stringResource(R.string.health)
    val items = remember(status, sync, health, statusLabel, syncLabel, healthLabel) {
        listOf(
            GlassNavigationItem(status, contentDescription = statusLabel),
            GlassNavigationItem(sync, contentDescription = syncLabel),
            GlassNavigationItem(health, contentDescription = healthLabel),
        )
    }
    Box(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        GlassNavigationBar(
            items = items,
            selectedIndex = selected,
            onSelect = onSelected,
            backdrop = backdrop,
            modifier = Modifier.widthIn(max = 280.dp),
            height = 60.dp,
            selectedColor = MiuixTheme.colorScheme.primary,
            unselectedColor = MiuixTheme.colorScheme.onSurface,
        )
    }
}
