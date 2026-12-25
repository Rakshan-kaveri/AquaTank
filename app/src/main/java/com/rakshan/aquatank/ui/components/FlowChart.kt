package com.rakshan.aquatank.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import com.rakshan.aquatank.data.FlowAnalysis
import com.rakshan.aquatank.data.FlowBucket
import com.rakshan.aquatank.data.LevelHistory
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

val InflowColor = Color(0xFF14B8A6)
val OutflowColor = Color(0xFFF59E0B)

fun litresText(l: Float): String = "%,d L".format(Locale.US, l.roundToInt())

/** Seconds per bar: hours for a day, bigger steps for longer windows. */
fun flowBucketS(rangeH: Int): Long = when {
    rangeH <= 24 -> 3600L
    rangeH <= 72 -> 6 * 3600L
    else -> 24 * 3600L
}

fun flowBuckets(h: LevelHistory, litresPerCm: Float, fromS: Long, toS: Long, bucketS: Long): List<FlowBucket> =
    FlowAnalysis.buckets(h, litresPerCm, fromS, toS, bucketS, ZoneId.systemDefault().rules.getOffset(Instant.ofEpochSecond(toS)).totalSeconds.toLong())

/** Litres that came in (up) and went out (down) per hour or per day. Tap a bar to read it. */
@Composable
fun FlowChart(buckets: List<FlowBucket>, bucketS: Long, modifier: Modifier = Modifier) {
    var picked by remember(buckets.size, bucketS) { mutableStateOf<Int?>(null) }
    val grid = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)
    val highlight = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
    val tm = rememberTextMeasurer()
    val label = MaterialTheme.typography.labelSmall.copy(color = MaterialTheme.colorScheme.onSurfaceVariant)
    val totalIn = buckets.sumOf { it.inL.toDouble() }.toFloat()
    val totalOut = buckets.sumOf { it.outL.toDouble() }.toFloat()

    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            FlowTotal("In", totalIn, InflowColor)
            FlowTotal("Out", totalOut, OutflowColor)
        }
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(170.dp)
                .pointerInput(buckets.size, bucketS) {
                    detectTapGestures { o ->
                        if (buckets.isNotEmpty()) {
                            val i = (o.x / size.width * buckets.size).toInt().coerceIn(0, buckets.lastIndex)
                            picked = if (picked == i) null else i
                        }
                    }
                }
        ) {
            if (buckets.isEmpty()) return@Canvas
            val padB = 18.dp.toPx()
            val ch = size.height - padB
            val top = buckets.maxOf { it.inL }.coerceAtLeast(1f)
            val low = buckets.maxOf { it.outL }.coerceAtLeast(1f)
            val zero = ch * (top / (top + low)).coerceIn(0.15f, 0.85f)
            val scale = minOf(zero / top, (ch - zero) / low)
            val slot = size.width / buckets.size
            val gap = (slot * 0.22f).coerceAtMost(6.dp.toPx())
            val r = CornerRadius(3.dp.toPx())
            picked?.let { drawRect(highlight, Offset(it * slot, 0f), Size(slot, ch)) }
            buckets.forEachIndexed { i, b ->
                val x = i * slot + gap / 2
                val hIn = b.inL * scale
                val hOut = b.outL * scale
                if (hIn > 0.5f) drawRoundRect(InflowColor, Offset(x, zero - hIn), Size(slot - gap, hIn), r)
                if (hOut > 0.5f) drawRoundRect(OutflowColor, Offset(x, zero), Size(slot - gap, hOut), r)
            }
            drawLine(grid, Offset(0f, zero), Offset(size.width, zero), 1.dp.toPx())
            // time labels, as many as fit
            val fmt = if (bucketS < 6 * 3600L) hourFmt else dayFmt
            var end = -1f
            buckets.forEachIndexed { i, b ->
                if (bucketS == 6 * 3600L && i > 0 && dayFmt.at(b.startT) == dayFmt.at(buckets[i - 1].startT)) return@forEachIndexed
                val l = tm.measure(fmt.at(b.startT), label)
                val x = i * slot
                if (x > end + 10.dp.toPx() && x + l.size.width <= size.width) {
                    drawText(l, topLeft = Offset(x, size.height - l.size.height))
                    end = x + l.size.width
                }
            }
        }
        val p = picked?.let { buckets.getOrNull(it) }
        Text(
            if (p == null) "Tap a bar to read it. Shows net change: water used while it fills makes the fill look smaller."
            else "${whenFmt.at(p.startT)} – ${(if (bucketS >= 86400L) dayFmt else hourFmt).at(p.endT)}: ${litresText(p.inL)} in, ${litresText(p.outL)} out",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private val hourFmt = DateTimeFormatter.ofPattern("h a", Locale.US)
private val dayFmt = DateTimeFormatter.ofPattern("d MMM", Locale.US)
private val whenFmt = DateTimeFormatter.ofPattern("d MMM, h a", Locale.US)
private fun DateTimeFormatter.at(t: Long): String = format(Instant.ofEpochSecond(t).atZone(ZoneId.systemDefault()))

@Composable
private fun FlowTotal(name: String, litres: Float, color: Color) {
    Column {
        Text(name, style = MaterialTheme.typography.labelMedium, color = color, fontWeight = FontWeight.SemiBold)
        Text(litresText(litres), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
    }
}
