package com.rakshan.aquatank.ui.components

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.random.Random

/**
 * Damped spring that models the water surface tilting.
 * Low damping = the liquid overshoots and wobbles ("jiggly") before settling.
 */
@Stable
class SloshState {
    var tilt by mutableFloatStateOf(0f)
        private set
    var velocity by mutableFloatStateOf(0f)
        private set

    /** Where gravity wants the surface to be (keeps water level with the real ground). */
    var target = 0f

    fun kick(v: Float) {
        velocity += v
    }

    fun step(dt: Float) {
        val d = dt.coerceIn(0f, 0.05f)
        val acc = -STIFFNESS * (tilt - target) - DAMPING * velocity
        velocity += acc * d
        tilt = (tilt + velocity * d).coerceIn(-0.55f, 0.55f)
    }

    private companion object {
        const val STIFFNESS = 42f
        const val DAMPING = 2.4f
    }
}

private class Bubble(val x: Float, val seed: Float, val speed: Float, val radiusDp: Float)

@Composable
fun WaterTank(
    levelPct: Float,
    pumpOn: Boolean,
    lowPct: Int,
    modifier: Modifier = Modifier,
    /** Percent marks beside the tank. Off for the narrow side-by-side tanks. */
    showScale: Boolean = true,
) {
    val target = (levelPct / 100f).coerceIn(0f, 1f)
    val level by animateFloatAsState(target, spring(dampingRatio = 0.6f, stiffness = 30f), label = "level")
    val slosh = remember { SloshState() }
    var time by remember { mutableFloatStateOf(0f) }
    val bubbles = remember {
        List(16) {
            Bubble(
                x = 0.12f + Random.nextFloat() * 0.76f,
                seed = Random.nextFloat(),
                speed = 0.22f + Random.nextFloat() * 0.35f,
                radiusDp = 1.5f + Random.nextFloat() * 3f,
            )
        }
    }

    // Tilt / shake the phone -> water reacts.
    val context = LocalContext.current
    DisposableEffect(Unit) {
        val sm = context.getSystemService(SensorManager::class.java)
        val accel = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        var lastAx = 0f
        val listener = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) {
                val ax = e.values[0]
                val ay = e.values[1]
                val mag = sqrt(ax * ax + ay * ay)
                val weight = ((mag - 2f) / 4f).coerceIn(0f, 1f) // ignore when phone lies flat
                slosh.target = (atan2(ax, ay) * weight).coerceIn(-0.45f, 0.45f)
                val jerk = ax - lastAx
                lastAx = ax
                if (abs(jerk) > 1.5f) slosh.kick((jerk * 0.06f).coerceIn(-1.5f, 1.5f))
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        if (sm != null && accel != null) sm.registerListener(listener, accel, SensorManager.SENSOR_DELAY_GAME)
        onDispose { sm?.unregisterListener(listener) }
    }

    // Level changed -> give it a splash.
    var lastTarget by remember { mutableFloatStateOf(target) }
    LaunchedEffect(target) {
        val d = target - lastTarget
        if (abs(d) > 0.001f) {
            val dir = if (Random.nextBoolean()) 1f else -1f
            slosh.kick(dir * (0.2f + abs(d) * 4f).coerceAtMost(1.2f))
        }
        lastTarget = target
    }

    // Physics + wave clock, once per frame.
    LaunchedEffect(Unit) {
        var last = 0L
        while (true) {
            withFrameNanos { n ->
                if (last != 0L) {
                    val dt = (n - last) / 1_000_000_000f
                    slosh.step(dt)
                    time = (time + dt) % 3600f
                }
                last = n
            }
        }
    }

    // Pump running -> turbulence.
    LaunchedEffect(pumpOn) {
        while (pumpOn) {
            delay(Random.nextLong(250, 700))
            slosh.kick((Random.nextFloat() - 0.5f) * 0.35f)
        }
    }

    val isLow = levelPct <= lowPct
    val waterTop by animateColorAsState(if (isLow) Color(0xFFFFB86B) else Color(0xFF4FD1FF), tween(800), label = "wTop")
    val waterBottom by animateColorAsState(if (isLow) Color(0xFFE5484D) else Color(0xFF0A5BFF), tween(800), label = "wBottom")
    val pumpAlpha by animateFloatAsState(if (pumpOn) 1f else 0f, tween(600), label = "pump")
    val glass = MaterialTheme.colorScheme.onSurface
    val dangerLine = MaterialTheme.colorScheme.error
    val textMeasurer = rememberTextMeasurer()
    val labelStyle = MaterialTheme.typography.labelSmall.copy(color = MaterialTheme.colorScheme.onSurfaceVariant)

    Canvas(
        modifier.pointerInput(Unit) {
            detectTapGestures { off -> slosh.kick(if (off.x < size.width / 2f) -1.4f else 1.4f) }
        }
    ) {
        val w = size.width
        val h = size.height

        // Squat rooftop tank: body about as tall as it is wide, with a dome, lid and base slab.
        val pipeSpace = 18.dp.toPx()
        val baseH = 10.dp.toPx()
        val bodyW = minOf(w * (if (showScale) 0.68f else 0.8f), (h - pipeSpace - baseH) / 1.18f)
        val left = if (showScale) w * 0.08f else (w - bodyW) / 2f
        val bodyH = bodyW
        val domeH = bodyW * 0.18f
        val right = left + bodyW
        val halfW = bodyW / 2f
        val cx = left + halfW
        val total = pipeSpace + domeH + bodyH + baseH
        val domeTop = (h - total) / 2f + pipeSpace
        val shoulder = domeTop + domeH
        val bottom = shoulder + bodyH
        val curve = 7.dp.toPx() // perspective bow of the bottom edge and ribs
        val corner = 10.dp.toPx()
        val innerH = bottom - shoulder // 0% at bottom, 100% at the shoulder

        val tankPath = Path().apply {
            moveTo(left, bottom - curve - corner)
            lineTo(left, shoulder)
            arcTo(Rect(left, domeTop, right, shoulder + domeH), 180f, 180f, false)
            lineTo(right, bottom - curve - corner)
            quadraticTo(right, bottom - curve, right - corner, bottom - curve + 2.dp.toPx())
            quadraticTo(cx, bottom + curve, left + corner, bottom - curve + 2.dp.toPx())
            quadraticTo(left, bottom - curve, left, bottom - curve - corner)
            close()
        }
        fun domeY(x: Float): Float {
            val t = ((x - cx) / halfW).coerceIn(-1f, 1f)
            return shoulder - domeH * sqrt(1f - t * t)
        }
        val pipeX = cx + halfW * 0.58f
        val pipeEntry = domeY(pipeX)

        val baseY = bottom - level * innerH
        val visible = if (level > 0.004f) 1f else 0f
        val amp = (3.dp.toPx() + abs(slosh.velocity) * 16.dp.toPx() + pumpAlpha * 2.5f.dp.toPx())
            .coerceAtMost(14.dp.toPx()) * visible
        val slope = tan(slosh.tilt) * 0.7f
        val twoPi = (2 * PI).toFloat()

        fun surfaceY(x: Float, phase: Float, a: Float): Float =
            baseY + slope * (x - cx) +
                a * sin(x / w * twoPi * 1.3f + phase) +
                a * 0.45f * sin(x / w * twoPi * 3.1f - phase * 1.7f)

        val step = 4.dp.toPx()
        val shell = Color(0xFF7C8A99)

        // Concrete base slab.
        drawRoundRect(
            glass.copy(alpha = 0.16f),
            topLeft = Offset(left - 8.dp.toPx(), bottom - 3.dp.toPx()),
            size = Size(bodyW + 16.dp.toPx(), baseH + 3.dp.toPx()),
            cornerRadius = CornerRadius(3.dp.toPx())
        )

        // Outlet pipe with valve, bottom left.
        val outY = bottom - curve - 20.dp.toPx()
        drawRoundRect(
            shell.copy(alpha = 0.8f),
            topLeft = Offset(left - 14.dp.toPx(), outY),
            size = Size(16.dp.toPx(), 7.dp.toPx()),
            cornerRadius = CornerRadius(2.dp.toPx())
        )
        drawCircle(shell, radius = 4.dp.toPx(), center = Offset(left - 8.dp.toPx(), outY - 2.dp.toPx()))

        // Tank shell (translucent so the water shows).
        drawPath(tankPath, color = shell.copy(alpha = 0.10f))

        clipPath(tankPath) {
            // Back wave (darker, offset).
            drawPath(
                wavePath(left, right, bottom + curve, step) { x -> surfaceY(x, time * 2.1f + 1.4f, amp * 0.8f) },
                brush = Brush.verticalGradient(
                    listOf(waterTop.copy(alpha = 0.45f), waterBottom.copy(alpha = 0.65f)),
                    startY = baseY - 24.dp.toPx(), endY = bottom
                )
            )
            // Front wave.
            drawPath(
                wavePath(left, right, bottom + curve, step) { x -> surfaceY(x, time * 2.9f, amp) },
                brush = Brush.verticalGradient(listOf(waterTop, waterBottom), startY = baseY, endY = bottom)
            )

            // Bubbles while pumping.
            if (pumpAlpha > 0.01f && visible > 0f) {
                bubbles.forEach { b ->
                    val p = (time * b.speed + b.seed) % 1f
                    val y = bottom - p * (bottom - baseY)
                    val x = left + (right - left) * b.x + sin(time * 3f + b.seed * 10f) * 4.dp.toPx()
                    if (y > baseY + 8.dp.toPx()) {
                        drawCircle(
                            Color.White.copy(alpha = 0.55f * pumpAlpha * (1f - p * 0.6f)),
                            radius = b.radiusDp.dp.toPx(),
                            center = Offset(x, y)
                        )
                    }
                }
            }

            // Incoming stream from the inlet pipe.
            if (pumpAlpha > 0.01f) {
                val streamW = 6.dp.toPx()
                val wobble = sin(time * 18f) * 1.2f.dp.toPx()
                val surf = surfaceY(pipeX, time * 2.9f, amp)
                drawRect(
                    brush = Brush.verticalGradient(
                        listOf(waterTop.copy(alpha = 0.95f * pumpAlpha), waterTop.copy(alpha = 0.55f * pumpAlpha)),
                        startY = pipeEntry, endY = surf
                    ),
                    topLeft = Offset(pipeX - streamW / 2 + wobble, pipeEntry),
                    size = Size(streamW, (surf - pipeEntry).coerceAtLeast(0f))
                )
                repeat(3) { i ->
                    val ph = (time * 2.5f + i / 3f) % 1f
                    drawCircle(
                        Color.White.copy(alpha = 0.5f * pumpAlpha * (1f - ph)),
                        radius = (3f + ph * 9f).dp.toPx(),
                        center = Offset(pipeX, surf),
                        style = Stroke(1.5f.dp.toPx())
                    )
                }
            }

            // Cylindrical shading: darker edges, soft highlight left of centre.
            drawRect(
                Brush.horizontalGradient(
                    0f to Color.Black.copy(alpha = 0.22f),
                    0.18f to Color.Transparent,
                    0.32f to Color.White.copy(alpha = 0.16f),
                    0.45f to Color.Transparent,
                    0.85f to Color.Transparent,
                    1f to Color.Black.copy(alpha = 0.26f),
                    startX = left, endX = right
                ),
                topLeft = Offset(left, domeTop),
                size = Size(bodyW, bottom + curve - domeTop)
            )

            // Horizontal ribs, bowed for perspective.
            listOf(0.22f, 0.5f, 0.78f).forEach { f ->
                val ry = shoulder + bodyH * f
                val dark = Path().apply {
                    moveTo(left, ry - curve * 0.5f)
                    quadraticTo(cx, ry + curve * 1.2f, right, ry - curve * 0.5f)
                }
                val lightY = ry + 2.5f.dp.toPx()
                val light = Path().apply {
                    moveTo(left, lightY - curve * 0.5f)
                    quadraticTo(cx, lightY + curve * 1.2f, right, lightY - curve * 0.5f)
                }
                drawPath(dark, shell.copy(alpha = 0.55f), style = Stroke(2.5f.dp.toPx()))
                drawPath(light, Color.White.copy(alpha = 0.18f), style = Stroke(1.dp.toPx()))
            }
            // Seam where the dome meets the body.
            drawPath(
                Path().apply {
                    moveTo(left, shoulder)
                    quadraticTo(cx, shoulder + curve * 1.4f, right, shoulder)
                },
                shell.copy(alpha = 0.5f), style = Stroke(1.5f.dp.toPx())
            )
        }

        // Low-level marker.
        val ly = bottom - lowPct / 100f * innerH
        drawLine(
            dangerLine.copy(alpha = 0.6f), Offset(left + 4.dp.toPx(), ly), Offset(right - 4.dp.toPx(), ly),
            strokeWidth = 1.dp.toPx(),
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 10f))
        )

        // Outline.
        drawPath(tankPath, color = shell.copy(alpha = 0.9f), style = Stroke(2.dp.toPx()))

        // Lid: small cylinder on top of the dome.
        val lidW = bodyW * 0.3f
        val lidH = 9.dp.toPx()
        val lidTop = domeTop - lidH + 2.dp.toPx()
        drawRoundRect(
            Brush.horizontalGradient(listOf(shell, shell.copy(alpha = 0.6f), shell), startX = cx - lidW / 2, endX = cx + lidW / 2),
            topLeft = Offset(cx - lidW / 2, lidTop),
            size = Size(lidW, lidH),
            cornerRadius = CornerRadius(3.dp.toPx())
        )
        drawOval(shell.copy(alpha = 0.5f), topLeft = Offset(cx - lidW / 2, lidTop - 3.dp.toPx()), size = Size(lidW, 6.dp.toPx()))

        // Inlet pipe: comes in from the right, elbows down into the dome.
        val pipeW = 8.dp.toPx()
        val elbowY = domeTop - pipeSpace + pipeW / 2 + 2.dp.toPx()
        val pipeColor = shell.copy(alpha = 0.85f)
        drawLine(pipeColor, Offset(pipeX, elbowY), Offset(pipeX, pipeEntry + 2.dp.toPx()), pipeW)
        drawLine(pipeColor, Offset(pipeX, elbowY), Offset(w, elbowY), pipeW)
        drawCircle(pipeColor, radius = pipeW * 0.75f, center = Offset(pipeX, elbowY))

        // Scale on the right.
        if (showScale) listOf(0, 25, 50, 75, 100).forEach { p ->
            val y = bottom - p / 100f * innerH
            drawLine(glass.copy(alpha = 0.3f), Offset(right + 4.dp.toPx(), y), Offset(right + 11.dp.toPx(), y), 1.5f.dp.toPx())
            val layout = textMeasurer.measure("$p%", labelStyle)
            val ty = (y - layout.size.height / 2f).coerceIn(0f, h - layout.size.height)
            drawText(layout, topLeft = Offset(right + 14.dp.toPx(), ty))
        }
    }
}

private inline fun wavePath(left: Float, right: Float, bottom: Float, step: Float, y: (Float) -> Float): Path =
    Path().apply {
        moveTo(left, bottom)
        var x = left
        while (x < right) {
            lineTo(x, y(x))
            x += step
        }
        lineTo(right, y(right))
        lineTo(right, bottom)
        close()
    }
