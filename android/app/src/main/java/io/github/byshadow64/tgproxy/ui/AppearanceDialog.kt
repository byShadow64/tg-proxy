package io.github.byshadow64.tgproxy.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.byshadow64.tgproxy.LauncherIcons
import io.github.byshadow64.tgproxy.R
import io.github.byshadow64.tgproxy.ui.theme.Appearance
import io.github.byshadow64.tgproxy.ui.theme.GlassStyle
import io.github.byshadow64.tgproxy.ui.theme.ThemeMode
import io.github.byshadow64.tgproxy.ui.theme.TgProxyTheme
import io.github.byshadow64.tgproxy.ui.theme.palette

@Composable
internal fun AppearanceButton(onClick: () -> Unit) {
    val title = stringResource(R.string.appearance_title)
    val ink = MaterialTheme.colorScheme.primary
    IconButton(onClick, Modifier.testTag("appearance_open").semantics { contentDescription = title }) {
        Canvas(Modifier.size(40.dp).glassSurface(radius = 20.dp).padding(9.dp)) {
            val u = size.width / 24f
            val outline = Path().apply {
                moveTo(12f * u, 2f * u)
                cubicTo(6f * u, 2f * u, 2f * u, 6.5f * u, 2f * u, 12f * u)
                cubicTo(2f * u, 18f * u, 6.8f * u, 22f * u, 12f * u, 22f * u)
                cubicTo(16.6f * u, 22f * u, 11f * u, 15f * u, 16f * u, 15f * u)
                lineTo(18f * u, 15f * u)
                cubicTo(25f * u, 15f * u, 22f * u, 2f * u, 12f * u, 2f * u)
                close()
            }
            drawPath(outline, ink, style = Stroke(1.75f * u))
            drawCircle(ink, 1.4f * u, Offset(6.4f * u, 12.5f * u))
            drawCircle(ink, 1.4f * u, Offset(8.5f * u, 8f * u))
            drawCircle(ink, 1.4f * u, Offset(13.3f * u, 6.5f * u))
            drawCircle(ink, 1.4f * u, Offset(17.5f * u, 9.5f * u))
        }
    }
}

@Composable
internal fun AppearanceDialog(
    current: Appearance,
    status: ProxyStatus,
    port: Int?,
    onApply: (Appearance) -> Boolean,
    dismiss: () -> Unit,
) {
    // Only the three public choices survive rotation. A preview never changes launcher components.
    var theme by rememberSaveable { mutableStateOf(current.theme) }
    var style by rememberSaveable { mutableStateOf(current.style) }
    var icon by rememberSaveable { mutableStateOf(current.icon) }
    var failed by rememberSaveable { mutableStateOf(false) }
    val draft = Appearance(theme, style, icon)
    val resources = LocalResources.current
    val title = stringResource(R.string.appearance_title)
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        CompositionLocalProvider(LocalResources provides resources) {
            TgProxyTheme(draft) {
                val colors = MaterialTheme.colorScheme
                val shape = RoundedCornerShape(26.dp)
                Column(Modifier.padding(12.dp).widthIn(max = 456.dp).fillMaxWidth()
                    .clip(shape).glassAtmosphere().border(0.8.dp, colors.outline.copy(alpha = 0.27f), shape)
                    .testTag("appearance_dialog").semantics { paneTitle = title }) {
                    Row(Modifier.padding(start = 16.dp, end = 6.dp, top = 6.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(title, Modifier.weight(1f).semantics { heading() }, color = colors.onBackground,
                            style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        val cancel = stringResource(R.string.ui_cancel)
                        IconButton(dismiss, Modifier.testTag("appearance_cancel").semantics { contentDescription = cancel }) {
                            Canvas(Modifier.size(16.dp)) {
                                drawLine(colors.onBackground, Offset.Zero, Offset(size.width, size.height), 2.dp.toPx(), StrokeCap.Round)
                                drawLine(colors.onBackground, Offset(size.width, 0f), Offset(0f, size.height), 2.dp.toPx(), StrokeCap.Round)
                            }
                        }
                    }
                    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        StatusPreview(status, port)
                        ThemePicker(theme) { theme = it }
                        StylePicker(style, icons = false) { style = it }
                        StylePicker(icon, icons = true) { icon = it; failed = false }
                        if (icon != current.icon) {
                            Text(stringResource(R.string.appearance_icon_pending), style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant)
                        }
                    }
                    if (failed) {
                        Text(stringResource(R.string.appearance_icon_error), color = colors.error,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
                                .semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall)
                    }
                    Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        TextButton(onClick = {
                            theme = ThemeMode.SYSTEM
                            style = GlassStyle.EMERALD
                            icon = GlassStyle.EMERALD
                            failed = false
                        }, modifier = Modifier.testTag("appearance_reset").weight(1f)) {
                            Text(stringResource(R.string.appearance_reset), textAlign = TextAlign.Center)
                        }
                        GlassButton(onClick = {
                            if (onApply(draft)) dismiss() else failed = true
                        }, modifier = Modifier.testTag("appearance_done").weight(1.4f), primary = true) {
                            Text(stringResource(R.string.appearance_done), fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusPreview(status: ProxyStatus, port: Int?) {
    val colors = MaterialTheme.colorScheme
    val accent = if (status == ProxyStatus.ERROR) colors.error else colors.primary
    Row(Modifier.fillMaxWidth().glassSurface(radius = 18.dp, tint = accent).padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(9.dp).background(accent, CircleShape))
        Column(Modifier.weight(1f)) {
            Text(stringResource(statusTitles(status).first), color = colors.onSurface,
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            if (status == ProxyStatus.RUNNING && port != null) {
                Text(stringResource(R.string.ui_endpoint, port.toString()), color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall)
            }
        }
        GlassPlane(accent, Modifier.size(48.dp))
    }
}

@Composable
private fun PickerHeading(text: String) {
    Text(text, Modifier.semantics { heading() }.padding(bottom = 6.dp), color = MaterialTheme.colorScheme.onBackground,
        style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
}

@Composable
private fun ThemePicker(theme: ThemeMode, select: (ThemeMode) -> Unit) {
    Column {
        PickerHeading(stringResource(R.string.appearance_theme))
        BoxWithConstraints(Modifier.fillMaxWidth().glassSurface(radius = 18.dp, inset = true)
            .padding(3.dp).selectableGroup()) {
            val cell: @Composable (ThemeMode, Modifier) -> Unit = { mode, modifier ->
                val active = mode == theme
                Box(modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(15.dp))
                    .then(if (active) Modifier.glassSurface(radius = 15.dp, primaryAction = true) else Modifier)
                    .testTag("appearance_theme_${mode.id}").selectable(active, role = Role.RadioButton) { select(mode) },
                    contentAlignment = Alignment.Center) {
                    Text(stringResource(mode.title), style = MaterialTheme.typography.labelLarge,
                        color = if (active) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium, textAlign = TextAlign.Center)
                }
            }
            if (maxWidth < 252.dp * LocalDensity.current.fontScale) {
                Column { ThemeMode.entries.forEach { cell(it, Modifier.fillMaxWidth()) } }
            } else {
                Row { ThemeMode.entries.forEach { cell(it, Modifier.weight(1f)) } }
            }
        }
    }
}

@Composable
private fun StylePicker(value: GlassStyle, icons: Boolean, select: (GlassStyle) -> Unit) {
    val title = stringResource(if (icons) R.string.appearance_icon else R.string.appearance_style)
    val group = if (icons) "icon" else "style"
    val colors = MaterialTheme.colorScheme
    Column {
        PickerHeading(title)
        BoxWithConstraints(Modifier.fillMaxWidth().selectableGroup()) {
            val columns = if (maxWidth < 256.dp * LocalDensity.current.fontScale) 2 else 4
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                GlassStyle.entries.chunked(columns).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        row.forEach { style ->
                            val selected = style == value
                            Column(Modifier.weight(1f).clip(RoundedCornerShape(14.dp))
                                .testTag("appearance_${group}_${style.id}")
                                .selectable(selected, role = Role.RadioButton) { select(style) },
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                val shape = RoundedCornerShape(14.dp)
                                val line = if (selected) colors.primary else colors.outline.copy(alpha = 0.44f)
                                val size = if (icons) Modifier.size(60.dp) else Modifier.fillMaxWidth().height(60.dp)
                                Box(size.clip(shape).border(if (selected) 2.dp else 1.dp, line, shape), contentAlignment = Alignment.Center) {
                                    if (icons) {
                                        LauncherPreview(style, Modifier.matchParentSize())
                                    } else {
                                        val glass = style.palette(dark = colors.background.luminance() < 0.42f)
                                        val sky = Brush.linearGradient(listOf(glass.colors.surface,
                                            glass.colors.primaryContainer, glass.lens))
                                        Box(Modifier.matchParentSize().background(sky))
                                        GlassPlane(glass.colors.primary, Modifier.size(39.dp))
                                    }
                                    if (selected) {
                                        // The G is always in the top-right corner of the artwork, even in RTL.
                                        val corner = if (icons) AbsoluteAlignment.TopLeft else Alignment.TopEnd
                                        SelectionMark(Modifier.align(corner).padding(3.dp))
                                    }
                                }
                                Text(stringResource(style.title), color = if (selected) colors.primary else colors.onBackground,
                                    style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun LauncherPreview(style: GlassStyle, modifier: Modifier) {
    Image(painterResource(LauncherIcons.preview(style.id)), null,
        modifier.clip(RoundedCornerShape(26)).background(style.palette(dark = true).colors.background).padding(3.dp))
}

@Composable
private fun SelectionMark(modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    Canvas(modifier.size(18.dp).background(colors.primary, CircleShape).border(1.dp, colors.onPrimary, CircleShape)) {
        val joint = Offset(size.width * 0.42f, size.height * 0.65f)
        drawLine(colors.onPrimary, Offset(size.width * 0.25f, size.height * 0.49f), joint, 2.dp.toPx(), StrokeCap.Round)
        drawLine(colors.onPrimary, joint, Offset(size.width * 0.75f, size.height * 0.34f), 2.dp.toPx(), StrokeCap.Round)
    }
}

@Composable
internal fun GlassPlane(accent: Color, modifier: Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val light = lerp(accent, Color.White, 0.64f)
        val shadow = lerp(accent, Color.Black, 0.46f)
        val tip = Offset(w * 0.96f, h * 0.06f)
        val fold = Offset(w * 0.36f, h * 0.58f)
        val tail = Offset(w * 0.39f, h * 0.89f)
        val inner = Offset(w * 0.48f, h * 0.66f)
        fun wing(a: Offset, b: Offset, from: Color, to: Color) {
            val path = Path().apply {
                moveTo(a.x, a.y)
                lineTo(tip.x, tip.y)
                lineTo(b.x, b.y)
                close()
            }
            drawPath(path, Brush.linearGradient(listOf(from, to), tip, b))
        }
        wing(Offset(w * 0.02f, h * 0.46f), fold, accent, light)
        wing(fold, tail, shadow, accent)
        wing(tail, Offset(w * 0.64f, h * 0.71f), accent, shadow)
        wing(inner, Offset(w * 0.74f, h * 0.94f), accent, lerp(accent, shadow, 0.34f))
    }
}
