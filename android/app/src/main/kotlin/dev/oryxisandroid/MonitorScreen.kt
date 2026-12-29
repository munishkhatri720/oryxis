package dev.oryxisandroid

import android.text.format.Formatter
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import uniffi.oryxis_mobile.Space
import uniffi.oryxis_mobile.Vitals

// Checked against each other, and the cards, for the colour blind.
private val firstLine = Color(0xFF3FA57F)
private val secondLine = Color(0xFFC77F35)

@Composable
fun MonitorScreen(monitor: Monitor, ui: UiState, onBack: () -> Unit) {
    val status by monitor.status.collectAsStateWithLifecycle()
    val samples by monitor.samples.collectAsStateWithLifecycle()
    LifecycleStartEffect(monitor) {
        monitor.visible.value = true
        onStopOrDispose { monitor.visible.value = false }
    }
    Form(R.string.monitor, ui, onBack) {
        Text(monitor.host.label, style = MaterialTheme.typography.titleMedium)
        when (val now = status) {
            is Tab.Status.Ended -> {
                Text(now.error ?: stringResource(R.string.connection_lost), color = MaterialTheme.colorScheme.error)
                TextButton(monitor::reconnect) { Text(stringResource(R.string.reconnect)) }
            }
            else -> if (samples.isEmpty()) {
                Row(Modifier, Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                    Text(stringResource(R.string.connecting, monitor.host.hostname))
                }
            }
        }
        // What was last seen stays readable when the connection is lost.
        samples.lastOrNull()?.let { Numbers(it, samples) }
    }
}

@Composable
private fun Numbers(now: Vitals, samples: List<Vitals>) {
    val context = LocalContext.current
    val size = { bytes: ULong -> Formatter.formatShortFileSize(context, bytes.toLong().coerceAtLeast(0)) }
    // The first sample has no rates yet: that is not the server's doing.
    val measuring = samples.size < 2
    val silent = stringResource(R.string.not_told)
    val waiting = stringResource(R.string.measuring)

    Tile(stringResource(R.string.processor), now.cpuPercent?.let(::percent)) {
        val line = samples.mapNotNull { it.cpuPercent }
        if (now.cpuPercent == null) Note(if (measuring) waiting else silent) else Graph(100f, line to firstLine)
        now.load?.let { Note(stringResource(R.string.load, it.one, it.five, it.fifteen)) }
    }
    val memory = now.memory
    Tile(stringResource(R.string.memory), memory?.let { percent(it.share * 100) }) {
        if (memory == null) {
            Note(silent)
        } else {
            Graph(100f, samples.mapNotNull { s -> s.memory?.let { it.share * 100 } } to firstLine)
            Note(stringResource(R.string.used_of, size(memory.used), size(memory.total)))
            val swap = now.swap
            Note(
                if (swap == null) stringResource(R.string.no_swap)
                else stringResource(R.string.swap, size(swap.used), size(swap.total)),
            )
        }
    }
    val network = now.network
    Tile(stringResource(R.string.network), null) {
        if (network == null) {
            Note(if (measuring) waiting else silent)
        } else {
            val received = samples.mapNotNull { it.network?.received?.toFloat() }
            val sent = samples.mapNotNull { it.network?.sent?.toFloat() }
            Graph(maxOf(received.max(), sent.max(), 1f), received to firstLine, sent to secondLine)
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Rate(firstLine, stringResource(R.string.received, size(network.received)))
                Rate(secondLine, stringResource(R.string.sent, size(network.sent)))
            }
        }
    }
    Tile(stringResource(R.string.disks), null) {
        if (now.disks.isEmpty()) Note(silent)
        now.disks.forEach { Meter(it.mount, it.space.share, stringResource(R.string.used_of, size(it.space.used), size(it.space.total))) }
    }
    if (now.gpus.isNotEmpty()) {
        Tile(stringResource(R.string.graphics), null) {
            now.gpus.forEach { gpu ->
                val memoryUsed = gpu.memory?.let { stringResource(R.string.used_of, size(it.used), size(it.total)) }
                val note = listOfNotNull(percent(gpu.percent), memoryUsed, gpu.celsius?.let { "$it °C" })
                Meter(gpu.name ?: stringResource(R.string.graphics), gpu.percent / 100, note.joinToString(", "))
            }
        }
    }
    val minutes = now.uptimeSeconds?.let { (it / 60u).coerceAtMost(Int.MAX_VALUE.toULong()).toInt() }
    val (days, hours) = (minutes ?: 0) / 1440 to (minutes ?: 0) / 60 % 24
    val running = if (days > 0) stringResource(R.string.days_hours, days, hours)
    else stringResource(R.string.hours_minutes, hours, (minutes ?: 0) % 60)
    Tile(stringResource(R.string.uptime), minutes?.let { running }) { if (minutes == null) Note(silent) }
}

private val Space.share get() = if (total == 0uL) 0f else (used.toDouble() / total.toDouble()).toFloat().coerceIn(0f, 1f)

private fun percent(value: Float) = "%.0f %%".format(value)

@Composable
private fun Tile(name: String, headline: String?, content: @Composable ColumnScope.() -> Unit) = Card(Modifier.fillMaxWidth()) {
    Column(Modifier.padding(16.dp), Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(name, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            headline?.let { Text(it, style = MaterialTheme.typography.headlineSmall) }
        }
        content()
    }
}

@Composable
private fun Note(text: String) =
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)

@Composable
private fun Rate(color: Color, text: String) = Row(Modifier, Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
    Box(Modifier.size(8.dp).background(color, CircleShape))
    Note(text)
}

@Composable
private fun Meter(name: String, share: Float, note: String) = Column(Modifier, Arrangement.spacedBy(4.dp)) {
    Row(Modifier, Arrangement.spacedBy(12.dp)) {
        Text(name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
        Note(note)
    }
    LinearProgressIndicator({ share.coerceIn(0f, 1f) }, Modifier.fillMaxWidth(), color = firstLine, drawStopIndicator = {})
}

/** Lines from 0 to [top]. The newest point is at the right edge. */
@Composable
private fun Graph(top: Float, vararg lines: Pair<List<Float>, Color>) {
    val rule = MaterialTheme.colorScheme.outlineVariant
    Canvas(Modifier.fillMaxWidth().height(56.dp)) {
        val stroke = 2.dp.toPx()
        // Whole strokes at the very top and bottom.
        val y = { value: Float -> stroke / 2 + (size.height - stroke) * (1 - (value / top).coerceIn(0f, 1f)) }
        drawLine(rule, Offset(0f, y(0f)), Offset(size.width, y(0f)), 1.dp.toPx())
        for ((values, color) in lines) {
            val step = (size.width - stroke) / (Monitor.KEPT - 1)
            val x = { i: Int -> size.width - stroke / 2 - (values.lastIndex - i) * step }
            if (values.size == 1) {
                drawCircle(color, stroke, Offset(x(0) - stroke / 2, y(values[0])))
                continue
            }
            val path = Path()
            values.forEachIndexed { i, value -> if (i == 0) path.moveTo(x(i), y(value)) else path.lineTo(x(i), y(value)) }
            drawPath(path, color, style = Stroke(stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}
