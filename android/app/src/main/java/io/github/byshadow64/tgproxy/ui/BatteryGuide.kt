package io.github.byshadow64.tgproxy.ui

import android.os.Build
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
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
import io.github.byshadow64.tgproxy.R
import kotlinx.coroutines.launch

private enum class SystemGuide(val label: String, val menu: Int, val title: Int, val hint: Int) {
    MIUI("MIUI", R.string.battery_guide_miui_menu, R.string.battery_guide_miui_path, R.string.battery_guide_miui_alt),
    HYPEROS("HyperOS", R.string.battery_guide_hyperos_menu, R.string.battery_guide_hyperos_path, R.string.battery_guide_hyperos_alt),
    ONEUI("One UI", R.string.battery_guide_oneui_menu, R.string.battery_guide_oneui_path, R.string.battery_guide_oneui_alt),
}

@Composable
internal fun BatteryGuideDialog(onClose: () -> Unit, onSettings: () -> Unit) {
    var system by rememberSaveable {
        mutableStateOf(if (Build.MANUFACTURER.equals("samsung", true)) SystemGuide.ONEUI else SystemGuide.HYPEROS)
    }
    val title = stringResource(R.string.battery_guide_title)
    val resources = LocalResources.current
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        CompositionLocalProvider(LocalResources provides resources) {
            GuideContent(title, system, { system = it }, onClose, onSettings)
        }
    }
}

@Composable
private fun GuideContent(
    title: String, system: SystemGuide, select: (SystemGuide) -> Unit, onClose: () -> Unit, onSettings: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    GlassPanel(Modifier.padding(12.dp).widthIn(max = 416.dp).fillMaxWidth()
        .clip(RoundedCornerShape(24.dp)).background(colors.surface)
        .testTag("battery_guide_dialog").semantics { paneTitle = title }, radius = 24.dp) {
        Row(Modifier.padding(start = 20.dp, end = 6.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleLarge)
            val close = stringResource(R.string.battery_guide_close)
            IconButton(onClick = onClose, modifier = Modifier.testTag("battery_guide_close").semantics { contentDescription = close }) {
                Canvas(Modifier.size(16.dp)) {
                    drawLine(colors.onSurface, Offset.Zero, Offset(size.width, size.height), 2.dp.toPx(), StrokeCap.Round)
                    drawLine(colors.onSurface, Offset(size.width, 0f), Offset(0f, size.height), 2.dp.toPx(), StrokeCap.Round)
                }
            }
        }
        key(system) {
            val pager = rememberPagerState(pageCount = { 3 })
            val scope = rememberCoroutineScope()
            val step = pager.currentPage
            val scroll = rememberScrollState()
            LaunchedEffect(pager.settledPage) { scroll.scrollTo(0) }
            Column(Modifier.weight(1f, fill = false).verticalScroll(scroll).padding(horizontal = 16.dp)) {
                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp).selectableGroup()
                    .background(colors.onSurface.copy(alpha = 0.06f), CircleShape).padding(3.dp)) {
                    SystemGuide.entries.forEach { option ->
                        val active = option == system
                        Box(Modifier.weight(1f).heightIn(min = 48.dp).clip(CircleShape)
                            .then(if (active) Modifier.background(colors.primary) else Modifier)
                            .testTag("battery_guide_${option.name.lowercase()}")
                            .selectable(active, role = Role.Tab) { select(option) },
                            contentAlignment = Alignment.Center) {
                            Text(option.label, color = if (active) colors.onPrimary else colors.onSurface,
                                style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
                        }
                    }
                }
                HorizontalPager(pager, Modifier.fillMaxWidth().testTag("battery_guide_pager"),
                    pageSpacing = 16.dp, verticalAlignment = Alignment.Top) { page ->
                    BatteryGuidePage(system, page)
                }
            }
            Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { scope.launch { pager.animateScrollToPage(step - 1) } },
                    enabled = step > 0, modifier = Modifier.testTag("battery_guide_prev")) {
                    Text(stringResource(R.string.battery_guide_prev))
                }
                val progress = stringResource(R.string.battery_guide_step, step + 1)
                Row(Modifier.semantics { contentDescription = progress; liveRegion = LiveRegionMode.Polite },
                    horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    repeat(3) { index ->
                        Spacer(Modifier.size(if (index == step) 16.dp else 6.dp, 6.dp)
                            .background(if (index == step) colors.primary else colors.onSurface.copy(alpha = 0.25f), CircleShape))
                    }
                }
                if (step == 2) {
                    GlassButton(onClick = onSettings, primary = true,
                        modifier = Modifier.weight(1f).testTag("battery_guide_settings")) {
                        Text(stringResource(R.string.battery_guide_settings), textAlign = TextAlign.Center)
                    }
                } else {
                    GlassButton(onClick = { scope.launch { pager.animateScrollToPage(step + 1) } }, primary = true,
                        modifier = Modifier.weight(1f).testTag("battery_guide_next")) {
                        Text(stringResource(R.string.battery_guide_next))
                    }
                }
            }
        }
    }
}

@Composable
private fun BatteryGuidePage(system: SystemGuide, page: Int) {
    val free = stringResource(when (system) {
        SystemGuide.ONEUI -> R.string.battery_guide_samsung_free
        SystemGuide.HYPEROS -> R.string.battery_guide_hyperos_free
        SystemGuide.MIUI -> R.string.battery_guide_xiaomi_free
    })
    val title = when (page) {
        0 -> stringResource(R.string.battery_guide_open_title)
        1 -> stringResource(system.title)
        else -> stringResource(R.string.battery_guide_select, free)
    }
    val hint = when (page) {
        0 -> R.string.battery_guide_open_body
        1 -> system.hint
        else -> if (system == SystemGuide.HYPEROS) R.string.battery_guide_hyperos_final else R.string.battery_guide_final
    }
    Column(Modifier.fillMaxWidth().padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        BatteryIllustration(system, page, free)
        Text(stringResource(hint), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
    }
}

// The surrounding text carries the instructions for TalkBack. Mock controls are decorative.
@Composable
private fun BatteryIllustration(system: SystemGuide, page: Int, free: String) {
    val colors = MaterialTheme.colorScheme
    val accent = colors.primary
    val rounded = RoundedCornerShape(18.dp)
    val appInfo = stringResource(R.string.battery_guide_app_info)
    val menu = stringResource(system.menu)
    Box(Modifier.fillMaxWidth().testTag("battery_guide_step_${page + 1}").clearAndSetSemantics { }
        .clip(rounded).background(Brush.linearGradient(listOf(accent.copy(alpha = .17f),
            colors.secondary.copy(alpha = .05f), accent.copy(alpha = .12f))))
        .padding(horizontal = 14.dp, vertical = 14.dp), contentAlignment = Alignment.Center) {
        Column(Modifier.fillMaxWidth().clip(rounded).background(colors.surface)
            .border(1.dp, accent.copy(alpha = .22f), rounded).padding(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Box(Modifier.size(38.dp, 4.dp).background(colors.onSurface.copy(alpha = .18f), CircleShape))
            if (page == 0) {
                Spacer(Modifier.height(6.dp))
                if (system == SystemGuide.ONEUI) {
                    GuideRow("TG Proxy", Mark.INFO_END)
                } else {
                    GuideRow(appInfo, Mark.INFO_START)
                }
                Canvas(Modifier.size(18.dp, 8.dp)) {
                    drawPath(androidx.compose.ui.graphics.Path().apply {
                        moveTo(0f, 0f)
                        lineTo(size.width, 0f)
                        lineTo(center.x, size.height)
                        close()
                    }, accent)
                }
                Box(Modifier.size(62.dp).background(accent.copy(alpha = .10f), CircleShape)
                    .border(1.dp, accent.copy(alpha = .25f), CircleShape), contentAlignment = Alignment.Center) {
                    GuideIcon(Modifier.size(44.dp))
                }
                Text("TG Proxy", style = MaterialTheme.typography.labelMedium)
            } else {
                val heading = when {
                    page == 1 && system == SystemGuide.ONEUI -> stringResource(R.string.battery_guide_samsung_info)
                    page == 1 -> "TG Proxy"
                    system == SystemGuide.MIUI -> stringResource(R.string.battery_guide_miui_title)
                    else -> menu
                }
                Row(Modifier.fillMaxWidth().padding(6.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (system != SystemGuide.HYPEROS || page == 1) GuideIcon(Modifier.size(26.dp))
                    Text(heading, style = MaterialTheme.typography.titleSmall)
                }
                when {
                    page == 1 && system == SystemGuide.ONEUI -> {
                        GuideRow(stringResource(R.string.battery_guide_mobile))
                        GuideRow(menu, Mark.TARGET)
                        GuideRow(stringResource(R.string.battery_guide_storage))
                    }
                    page == 1 -> {
                        GuideRow(stringResource(R.string.battery_guide_notifications))
                        GuideRow(stringResource(R.string.battery_guide_permissions))
                        GuideRow(menu, Mark.TARGET)
                    }
                    system == SystemGuide.ONEUI -> {
                        GuideRow(free, Mark.RADIO_ON)
                        GuideRow(stringResource(R.string.battery_guide_optimized), Mark.RADIO_OFF)
                        GuideRow(stringResource(R.string.battery_guide_restricted), Mark.RADIO_OFF)
                    }
                    system == SystemGuide.MIUI -> {
                        GuideRow(free, Mark.CHECK)
                        GuideRow(stringResource(R.string.battery_guide_recommended))
                        GuideRow(stringResource(R.string.battery_guide_miui_less))
                        GuideRow(stringResource(R.string.battery_guide_miui_more))
                    }
                    else -> {
                        Spacer(Modifier.height(6.dp))
                        GuideIcon(Modifier.size(40.dp))
                        Text("TG Proxy", style = MaterialTheme.typography.labelMedium)
                        Spacer(Modifier.height(4.dp))
                        GuideRow(free, Mark.CHECK)
                    }
                }
            }
        }
    }
}

@Composable
private fun GuideIcon(modifier: Modifier) {
    Image(painterResource(R.drawable.tg_proxy_glass), null,
        modifier.clip(RoundedCornerShape(26)).background(androidx.compose.ui.graphics.Color(0xFF07332E)).padding(2.dp))
}

private enum class Mark { NONE, INFO_START, INFO_END, RADIO_ON, RADIO_OFF, CHECK, TARGET }

@Composable
private fun InfoSymbol() {
    val ink = MaterialTheme.colorScheme.primary
    Canvas(Modifier.size(20.dp)) {
        drawCircle(ink, radius = 9.dp.toPx(), style = Stroke(1.6.dp.toPx()))
        drawCircle(ink, radius = 1.1.dp.toPx(), center = Offset(center.x, 6.dp.toPx()))
        drawLine(ink, Offset(center.x, 9.5.dp.toPx()), Offset(center.x, 14.dp.toPx()), 2.dp.toPx(), StrokeCap.Round)
    }
}

@Composable
private fun GuideRow(label: String, mark: Mark = Mark.NONE) {
    val colors = MaterialTheme.colorScheme
    val highlight = mark != Mark.NONE && mark != Mark.RADIO_OFF
    val ink = if (highlight) colors.primary else colors.onSurface.copy(alpha = .76f)
    val shape = RoundedCornerShape(12.dp)
    Row(Modifier.fillMaxWidth().heightIn(min = 34.dp)
        .then(if (highlight) Modifier.border(1.5.dp, ink, shape).background(ink.copy(alpha = .10f), shape) else Modifier)
        .padding(horizontal = 9.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        if (mark == Mark.INFO_START) InfoSymbol()
        if (mark == Mark.RADIO_OFF || mark == Mark.RADIO_ON) {
            Canvas(Modifier.size(16.dp)) {
                drawCircle(ink, radius = 7.dp.toPx(), style = Stroke(1.5.dp.toPx()))
                if (highlight) drawCircle(ink, radius = 4.dp.toPx())
            }
        }
        Text(label, Modifier.weight(1f), color = ink, style = MaterialTheme.typography.bodySmall,
            fontWeight = if (highlight) FontWeight.Bold else FontWeight.Normal)
        if (mark == Mark.CHECK) {
            Canvas(Modifier.size(18.dp)) {
                val corner = Offset(6.dp.toPx(), 14.dp.toPx())
                drawLine(ink, Offset(1.dp.toPx(), center.y), corner, 2.dp.toPx(), StrokeCap.Round)
                drawLine(ink, corner, Offset(17.dp.toPx(), 3.dp.toPx()), 2.dp.toPx(), StrokeCap.Round)
            }
        } else if (highlight) {
            Canvas(Modifier.size(24.dp, 16.dp)) {
                val right = mark == Mark.INFO_END
                val tip = Offset(if (right) size.width else 0f, center.y)
                val tail = Offset(if (right) 0f else size.width, center.y)
                val wing = if (right) size.width - 6.dp.toPx() else 6.dp.toPx()
                drawLine(ink, tip, tail, 2.dp.toPx(), StrokeCap.Round)
                drawLine(ink, Offset(wing, 2.dp.toPx()), tip, 2.dp.toPx(), StrokeCap.Round)
                drawLine(ink, Offset(wing, size.height - 2.dp.toPx()), tip, 2.dp.toPx(), StrokeCap.Round)
            }
        }
        if (mark == Mark.INFO_END) InfoSymbol()
    }
}
