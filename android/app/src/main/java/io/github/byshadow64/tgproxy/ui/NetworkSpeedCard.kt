package io.github.byshadow64.tgproxy.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.byshadow64.tgproxy.R
import io.github.byshadow64.tgproxy.TRAFFIC_HISTORY_SIZE
import io.github.byshadow64.tgproxy.ui.theme.GlassPalette
import io.github.byshadow64.tgproxy.ui.theme.LocalGlass
import java.text.NumberFormat
import java.util.Locale

@Composable
internal fun NetworkSpeedCard(metrics: UiMetrics, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()
    val count = remember(locale, metrics.activeConnections) {
        NumberFormat.getIntegerInstance(locale).format(metrics.activeConnections.coerceAtLeast(0))
    }
    val (upload, download) = remember(metrics.trafficHistory) {
        val samples = metrics.trafficHistory.takeLast(TRAFFIC_HISTORY_SIZE)
        samples.map(TrafficRate::sentBytesPerSecond) to samples.map(TrafficRate::receivedBytesPerSecond)
    }
    // Both graphs use the same scale within the displayed time window.
    val peak = maxOf(1L, upload.maxOrNull() ?: 0L, download.maxOrNull() ?: 0L)

    GlassPanel(
        modifier = modifier.fillMaxWidth().testTag("network_speed"),
        radius = 22.dp,
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.CenterVertically) {
                Speedometer(colors.primary)
                Text(
                    stringResource(R.string.ui_speed_title),
                    modifier = Modifier.semantics { heading() },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            BoxWithConstraints {
                val send: @Composable (Modifier) -> Unit = {
                    SpeedPanel(it, true, upload, metrics.bytesSent, peak, colors.secondary)
                }
                val receive: @Composable (Modifier) -> Unit = {
                    SpeedPanel(it, false, download, metrics.bytesReceived, peak, LocalGlass.current.download)
                }
                if (maxWidth < 270.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)) {
                    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        receive(Modifier.fillMaxWidth())
                        send(Modifier.fillMaxWidth())
                    }
                } else {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                        receive(Modifier.weight(1f))
                        send(Modifier.weight(1f))
                    }
                }
            }
            HorizontalDivider(color = colors.outline.copy(alpha = 0.22f))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(stringResource(R.string.ui_active_connections), style = MaterialTheme.typography.titleSmall)
                    Text(
                        stringResource(R.string.ui_route_counts, metrics.directConnections, metrics.helperConnections),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
                Text(count, style = MaterialTheme.typography.headlineSmall, color = colors.onSurface,
                    modifier = Modifier.testTag("active_connections"))
            }
        }
    }
}

@Composable
private fun SpeedPanel(
    modifier: Modifier,
    upload: Boolean,
    samples: List<Long>,
    total: Long,
    peak: Long,
    color: Color,
) {
    val colors = MaterialTheme.colorScheme
    val direction = if (upload) "upload" else "download"
    val (rateValue, rateUnit) = trafficAmount(samples.lastOrNull() ?: 0L)
    val (totalValue, totalUnit) = trafficAmount(total)
    val unit = stringResource(R.string.ui_speed_per_second, rateUnit)
    val unitStyle = MaterialTheme.typography.titleSmall
    val body = MaterialTheme.typography.labelMedium
    val dark = colors.background.luminance() < 0.42f
    Column(modifier.testTag("${direction}_speed"), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            DirectionArrow(upload, color)
            Text(
                stringResource(if (upload) R.string.ui_speed_upload else R.string.ui_speed_download),
                style = body,
                color = colors.onSurfaceVariant,
            )
        }
        BasicText(
            buildAnnotatedString {
                append(rateValue)
                withStyle(SpanStyle(color = colors.onSurfaceVariant, fontSize = unitStyle.fontSize)) {
                    append(" ")
                    append(unit)
                }
            },
            modifier = Modifier.testTag("${direction}_rate"),
            style = MaterialTheme.typography.headlineSmall.copy(
                fontFeatureSettings = "tnum", fontWeight = FontWeight.Bold, color = colors.onSurface,
            ),
            maxLines = 1,
            autoSize = TextAutoSize.StepBased(minFontSize = 14.sp, maxFontSize = 24.sp, stepSize = 1.sp),
        )
        Text(
            stringResource(R.string.ui_speed_total, totalValue, totalUnit),
            modifier = Modifier.testTag("${direction}_total"),
            style = body,
            color = colors.onSurfaceVariant,
        )
        TrafficGraph(samples, peak, color, dark, Modifier.fillMaxWidth().height(32.dp))
    }
}

@Composable
private fun TrafficGraph(samples: List<Long>, peak: Long, color: Color, dark: Boolean, modifier: Modifier) {
    Canvas(modifier) {
        val baseline = (size.height - 6.dp.toPx()).coerceAtLeast(0f)
        val baselineColor = color.copy(alpha = if (dark) 0.54f else GlassPalette.GRAPH_BASELINE_ALPHA)
        val width = (size.width - 6.dp.toPx()).coerceAtLeast(0f)
        if (samples.none { it > 0L }) {
            drawLine(baselineColor, Offset(0f, baseline), Offset(width, baseline), strokeWidth = 1.dp.toPx())
            drawCircle(baselineColor, 2.dp.toPx(), Offset(width, baseline))
            return@Canvas
        }
        val step = width / (TRAFFIC_HISTORY_SIZE - 1)
        val leading = TRAFFIC_HISTORY_SIZE - samples.size
        val plotHeight = (baseline - 4.dp.toPx()).coerceAtLeast(0f)
        fun pointY(index: Int): Float {
            val sample = samples.getOrElse(index - leading) { 0L }
            return baseline - (sample.coerceIn(0L, peak) / peak.toDouble()).toFloat() * plotHeight
        }
        val line = Path().apply {
            var lastY = pointY(0)
            moveTo(0f, lastY)
            for (index in 1 until TRAFFIC_HISTORY_SIZE) {
                val y = pointY(index)
                val x = index * step
                val middle = x - step / 2f
                cubicTo(middle, lastY, middle, y, x, y)
                lastY = y
            }
        }
        val fill = Path().apply {
            addPath(line)
            lineTo(width, size.height)
            lineTo(0f, size.height)
            close()
        }
        drawPath(fill, Brush.verticalGradient(listOf(color.copy(alpha = if (dark) 0.26f else 0.18f),
            color.copy(alpha = 0f))))
        drawPath(line, color, style = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round))
        drawCircle(color, 2.5.dp.toPx(), Offset(width, pointY(TRAFFIC_HISTORY_SIZE - 1)))
    }
}

@Composable
private fun trafficAmount(bytes: Long): Pair<String, String> {
    val safe = bytes.coerceAtLeast(0L)
    val shift = when {
        safe >= (1L shl 30) -> 30
        safe >= (1L shl 20) -> 20
        safe >= (1L shl 10) -> 10
        else -> 0
    }
    val unit = when (shift) {
        30 -> R.string.ui_gib_unit
        20 -> R.string.ui_mib_unit
        10 -> R.string.ui_kib_unit
        else -> R.string.ui_bytes_unit
    }
    val locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()
    val formatter = remember(locale, shift) {
        NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = if (shift == 0) 0 else 1 }
    }
    return formatter.format(safe / (1L shl shift).toDouble()) to stringResource(unit)
}

@Composable
private fun Speedometer(color: Color) {
    Canvas(Modifier.size(21.dp)) {
        val stroke = 1.65.dp.toPx()
        drawArc(
            color, startAngle = 180f, sweepAngle = 180f, useCenter = false,
            topLeft = Offset(size.width * 0.13f, size.height * 0.25f),
            size = Size(size.width * 0.74f, size.height * 0.74f),
            style = Stroke(stroke, cap = StrokeCap.Round),
        )
        drawLine(
            color, Offset(size.width * 0.5f, size.height * 0.62f),
            Offset(size.width * 0.67f, size.height * 0.42f), stroke, StrokeCap.Round,
        )
        drawCircle(color, radius = stroke * 0.65f, center = Offset(size.width * 0.5f, size.height * 0.62f))
    }
}

@Composable
private fun DirectionArrow(upload: Boolean, color: Color) {
    Canvas(Modifier.size(15.dp)) {
        val stroke = 1.35.dp.toPx()
        val tipY = size.height * if (upload) 0.2f else 0.8f
        val tailY = size.height - tipY
        val wingY = size.height * if (upload) 0.46f else 0.54f
        val tip = Offset(size.width * 0.5f, tipY)
        drawLine(color, tip, Offset(tip.x, tailY), stroke, StrokeCap.Round)
        drawLine(color, tip, Offset(size.width * 0.24f, wingY), stroke, StrokeCap.Round)
        drawLine(color, tip, Offset(size.width * 0.76f, wingY), stroke, StrokeCap.Round)
    }
}
