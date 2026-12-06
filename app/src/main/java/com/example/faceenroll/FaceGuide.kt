package com.example.faceenroll

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * Holographic coach for the capture screen. For the current step it shows:
 *  - a semi-transparent head (solid outline, ears, brows, eyes, nose, mouth) sitting on fixed shoulders, so a turn or
 *    tilt reads as "head moves, body stays";
 *  - fixed dotted start lines plus a bright face centre line / eye line that swing away from them, so the amount of
 *    turn or tilt is easy to see (the head outline itself barely changes when turning);
 *  - a caption that follows the animation (face forward -> turn slowly -> hold still -> back to centre);
 *  - live "Turn" and "Tilt" meters: the white dot is YOUR head, the green zone is what the checker accepts.
 *
 * Angle convention matches ML Kit: yaw > 0 turns the nose toward the RIGHT of the screen, pitch > 0 = looking up.
 * The front-camera preview is mirrored, so the hologram behaves like a mirror image of the user.
 */

private const val DEG = (PI / 180.0).toFloat()
private const val TWO_PI = (2.0 * PI).toFloat()
private val HOLO = Color(0xFF4DD0E1)
private val HOLO_OK = Color(0xFF69F0AE)
private val WARN = Color(0xFFFFB74D)

// Head shape: slightly narrower chin. Units: half head height = 1.
private const val RX = 0.74f
private const val RY = 1.0f
private const val RZ = 0.82f

private fun smooth(x: Float) = x * x * (3f - 2f * x)

/** 0 -> 1 -> 0 profile over one loop (t in 0..1). Starts and ends at 0 so the loop has no jump. */
private fun profile(t: Float): Float = when {
    t < 0.12f -> 0f
    t < 0.42f -> smooth((t - 0.12f) / 0.30f)
    t < 0.72f -> 1f
    t < 0.94f -> 1f - smooth((t - 0.72f) / 0.22f)
    else -> 0f
}

/** 0 = start, 1 = moving, 2 = hold, 3 = back to centre. */
private fun phaseOf(t: Float) = when {
    t < 0.12f -> 0
    t < 0.42f -> 1
    t < 0.72f -> 2
    else -> 3
}

private class Pose(val yaw: Float, val pitch: Float, val smile: Float)

/** Middle of the accepted range of the step, so the hologram shows a pose the checker will accept. */
private fun targetPose(step: Int): Pose {
    val s = STEPS[step]
    val yawMid = (s.yaw.start + s.yaw.endInclusive) / 2f
    val dir = if (s.oppositeSide) -1f else 1f
    val yaw = if (yawMid > 5f) yawMid * dir else 0f
    val pitchMid = (s.pitch.start + s.pitch.endInclusive) / 2f
    return Pose(yaw, if (abs(pitchMid) > 5f) pitchMid else 0f, if (s.needsSmile) 1f else 0f)
}

private fun caption(step: Int, phase: Int, tp: Pose): String {
    val s = STEPS[step]
    return when {
        s.cue.isNotEmpty() -> s.cue
        tp.smile > 0f -> listOf("Relax your face", "Smile gently", "Hold the smile", "Relax")[phase]
        tp.yaw != 0f -> listOf("Face forward", "Turn slowly ${if (tp.yaw > 0f) "→" else "←"}", "Hold still", "Back to centre")[phase]
        tp.pitch != 0f -> listOf("Face forward", "Look ${if (tp.pitch > 0f) "up ↑" else "down ↓"} slowly", "Hold still", "Back to centre")[phase]
        else -> "Look straight at the camera"
    }
}

/** Rotates a head-space point (x right, y up, z toward the viewer) by yaw then pitch. Reused to avoid allocations. */
private class Rot(yawDeg: Float, pitchDeg: Float) {
    private val cy = cos(yawDeg * DEG); private val sy = sin(yawDeg * DEG)
    private val cp = cos(pitchDeg * DEG); private val sp = sin(pitchDeg * DEG)
    var x = 0f; var y = 0f; var z = 0f
    fun set(px: Float, py: Float, pz: Float) {
        val x1 = px * cy + pz * sy
        val z1 = -px * sy + pz * cy
        x = x1
        y = py * cp + z1 * sp
        z = -py * sp + z1 * cp
    }
}

private fun taper(y: Float) = if (y < 0f) 1f + 0.22f * y else 1f

/** z of the head surface at (x, y), 0 outside the silhouette. */
private fun surfaceZ(x: Float, y: Float): Float {
    val xn = x / (RX * taper(y)); val yn = y / RY
    return RZ * sqrt(max(0f, 1f - xn * xn - yn * yn))
}

private fun DrawScope.chevron(tip: Offset, dx: Float, dy: Float, len: Float, color: Color) {
    val px = -dy; val py = dx
    drawLine(color, Offset(tip.x - dx * len + px * len * 0.8f, tip.y - dy * len + py * len * 0.8f), tip, 7f, StrokeCap.Round)
    drawLine(color, Offset(tip.x - dx * len - px * len * 0.8f, tip.y - dy * len - py * len * 0.8f), tip, 7f, StrokeCap.Round)
}

@Composable
fun HologramGuide(step: Int, g: Guide, modifier: Modifier = Modifier) {
    val tr = rememberInfiniteTransition(label = "holo")
    val t by tr.animateFloat(0f, 1f, infiniteRepeatable(tween(4200, easing = LinearEasing), RepeatMode.Restart), label = "pose")
    val scan by tr.animateFloat(0f, 1f, infiniteRepeatable(tween(2600, easing = LinearEasing), RepeatMode.Restart), label = "scan")
    val lock by animateFloatAsState(if (g.ok) 1f else 0f, tween(300), label = "lock") // pose matched: hold at target, turn green
    val target = remember(step) { targetPose(step) }
    val phase by remember(step) { derivedStateOf { phaseOf(t) } } // recompose only when the phase changes, not every frame
    val color = if (g.ok) HOLO_OK else HOLO

    Box(modifier) {
        Canvas(Modifier.fillMaxSize()) {
            val c = Offset(size.width / 2f, size.height * 0.45f)
            val ring = size.width * 0.36f
            val sc = ring * 0.80f // head height = 80% of the ring: the middle of the distance the checker accepts (50-110%)
            val p = profile(t)
            val k = p + (1f - p) * lock
            val rot = Rot(target.yaw * k, target.pitch * k)
            val smile = target.smile * k
            val scanY = 1f - 2f * scan // sweeps top (1) to bottom (-1)
            val moving = t in 0.10f..0.44f

            fun sx(x: Float) = c.x + x * sc
            fun sy(y: Float) = c.y - y * sc

            // 1. fixed neck + shoulders: the body that does not move, so the head's movement is obvious
            val body = Path().apply {
                moveTo(c.x - sc * 1.6f, c.y + sc * 2.4f)
                cubicTo(c.x - sc * 1.5f, c.y + sc * 1.5f, c.x - sc * 0.9f, c.y + sc * 1.35f, c.x - sc * 0.38f, c.y + sc * 1.2f)
                lineTo(c.x - sc * 0.30f, c.y + sc * 0.8f)
                lineTo(c.x + sc * 0.30f, c.y + sc * 0.8f)
                lineTo(c.x + sc * 0.38f, c.y + sc * 1.2f)
                cubicTo(c.x + sc * 0.9f, c.y + sc * 1.35f, c.x + sc * 1.5f, c.y + sc * 1.5f, c.x + sc * 1.6f, c.y + sc * 2.4f)
            }
            drawPath(body, color.copy(alpha = 0.30f), style = Stroke(3f, cap = StrokeCap.Round, join = StrokeJoin.Round))
            val bodyFill = Path().apply { addPath(body); lineTo(c.x - sc * 1.6f, c.y + sc * 2.4f); close() }
            drawPath(bodyFill, color.copy(alpha = 0.07f))

            // soft glow
            drawCircle(Brush.radialGradient(listOf(color.copy(alpha = 0.14f), Color.Transparent), c, sc * 1.2f), sc * 1.2f, c)

            // 3. solid head silhouette: left/right extremes of each latitude ring, filled and outlined
            val rightX = FloatArray(37); val rightY = FloatArray(37); val leftX = FloatArray(37); val leftY = FloatArray(37)
            for (i in 0..36) {
                val th = (-90f + i * 5f) * DEG
                val y0 = RY * sin(th)
                var minX = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE; var minY = 0f; var maxY = 0f
                for (j in 0 until 24) {
                    val phi = j * TWO_PI / 24f
                    rot.set(RX * cos(th) * sin(phi) * taper(y0), y0, RZ * cos(th) * cos(phi))
                    if (rot.x < minX) { minX = rot.x; minY = rot.y }
                    if (rot.x > maxX) { maxX = rot.x; maxY = rot.y }
                }
                rightX[i] = maxX; rightY[i] = maxY; leftX[i] = minX; leftY[i] = minY
            }
            val head = Path().apply {
                moveTo(sx(rightX[0]), sy(rightY[0]))
                for (i in 1..36) lineTo(sx(rightX[i]), sy(rightY[i]))
                for (i in 36 downTo 0) lineTo(sx(leftX[i]), sy(leftY[i]))
                close()
            }
            drawPath(head, color.copy(alpha = 0.11f))
            drawPath(head, color.copy(alpha = 0.70f), style = Stroke(4f, join = StrokeJoin.Round))

            // 3b. fixed dotted start lines (straight-ahead position). A turning head's silhouette barely changes, so these
            // give the eye something to measure the face centre line against.
            if (target.yaw != 0f || target.pitch != 0f) {
                val dash = PathEffect.dashPathEffect(floatArrayOf(10f, 12f))
                val gc = Color.White.copy(alpha = 0.55f)
                if (target.yaw != 0f) drawLine(gc, Offset(c.x, c.y - sc), Offset(c.x, c.y + sc), 3f, pathEffect = dash)
                if (target.pitch != 0f) drawLine(gc, Offset(c.x - RX * sc, c.y - 0.22f * sc), Offset(c.x + RX * sc, c.y - 0.22f * sc), 3f, pathEffect = dash)
            }

            fun seg(ax: Float, ay: Float, az: Float, bx: Float, by: Float, bz: Float, width: Float, base: Float) {
                val depth = ((az + bz) / 2f + 1f) / 2f // 0 back .. 1 front
                val glow = max(0f, 1f - abs((ay + by) / 2f - scanY) / 0.12f)
                val a = (base * (0.35f + 0.65f * depth) + 0.35f * glow).coerceAtMost(0.85f)
                drawLine(color.copy(alpha = a), Offset(sx(ax), sy(ay)), Offset(sx(bx), sy(by)), width + 1.5f * glow, StrokeCap.Round)
            }

            // 4. light grid (kept faint so the face features stand out): 6 meridians + 5 parallels
            var px = 0f; var py = 0f; var pz = 0f
            for (m in 0 until 6) {
                val phi = m * TWO_PI / 6f
                for (i in 0..18) {
                    val th = (-90f + i * 10f) * DEG
                    val y0 = RY * sin(th)
                    rot.set(RX * cos(th) * sin(phi) * taper(y0), y0, RZ * cos(th) * cos(phi))
                    if (i > 0) seg(px, py, pz, rot.x, rot.y, rot.z, 1.5f, 0.45f)
                    px = rot.x; py = rot.y; pz = rot.z
                }
            }
            for (j in -2..2) {
                val th = j * 28f * DEG
                val y0 = RY * sin(th)
                for (i in 0..24) {
                    val phi = i * TWO_PI / 24f
                    rot.set(RX * cos(th) * sin(phi) * taper(y0), y0, RZ * cos(th) * cos(phi))
                    if (i > 0) seg(px, py, pz, rot.x, rot.y, rot.z, 1.5f, 0.45f)
                    px = rot.x; py = rot.y; pz = rot.z
                }
            }

            // 5. features: ears, brows, eyes, nose, mouth
            fun feat(x: Float, y: Float, lift: Float = 0f): Boolean { rot.set(x, y, surfaceZ(x, y) + lift); return rot.z > 0.05f }
            val fc = color.copy(alpha = 0.9f)
            for (side in intArrayOf(-1, 1)) { // ears sit on the sides of the head, so they show how far it has turned
                rot.set(side * (RX + 0.05f), 0.02f, 0f)
                val a = (0.30f + 0.5f * rot.z).coerceIn(0.12f, 0.8f)
                drawOval(color.copy(alpha = a), Offset(sx(rot.x) - sc * 0.05f, sy(rot.y) - sc * 0.13f), Size(sc * 0.10f, sc * 0.26f), style = Stroke(3f))
            }
            // face centre line (forehead to chin) and eye line: they swing away from the dotted start lines as the head moves
            var hx = 0f; var hy = 0f; var hv = false
            for (i in 0..16) {
                if (feat(0f, -0.92f + i * 0.115f, 0.005f)) {
                    if (hv) drawLine(Color.White.copy(alpha = 0.60f), Offset(sx(hx), sy(hy)), Offset(sx(rot.x), sy(rot.y)), 3.5f, StrokeCap.Round)
                    hx = rot.x; hy = rot.y; hv = true
                } else hv = false
            }
            hv = false
            for (i in 0..12) {
                if (feat(-0.62f + i * 0.103f, 0.22f, 0.005f)) {
                    if (hv) drawLine(Color.White.copy(alpha = 0.40f), Offset(sx(hx), sy(hy)), Offset(sx(rot.x), sy(rot.y)), 3f, StrokeCap.Round)
                    hx = rot.x; hy = rot.y; hv = true
                } else hv = false
            }
            for (side in intArrayOf(-1, 1)) {
                var have = false; var bx = 0f; var by = 0f; var bz = 0f
                for (i in 0..3) { // eyebrow
                    if (feat(side * (0.16f + i * 0.09f), 0.38f + (if (i > 1) 0.02f * (i - 1) else 0f), 0.01f)) {
                        if (have) seg(bx, by, bz, rot.x, rot.y, rot.z, 3.5f, 0.85f)
                        bx = rot.x; by = rot.y; bz = rot.z; have = true
                    } else have = false
                }
                if (feat(side * 0.30f, 0.22f)) { // eye
                    val r = sc * 0.085f * (0.4f + 0.6f * rot.z)
                    drawCircle(fc, r, Offset(sx(rot.x), sy(rot.y)), style = Stroke(3.5f))
                    drawCircle(fc, r * 0.4f, Offset(sx(rot.x), sy(rot.y)))
                }
            }
            feat(0f, 0.2f); val nbx = rot.x; val nby = rot.y; val nbz = rot.z
            feat(0f, -0.14f, 0.17f); val ntx = rot.x; val nty = rot.y; val ntz = rot.z
            if (ntz > 0.05f) {
                seg(nbx, nby, nbz, ntx, nty, ntz, 3.5f, 0.85f)
                for (side in intArrayOf(-1, 1)) { feat(side * 0.10f, -0.12f, 0.07f); seg(ntx, nty, ntz, rot.x, rot.y, rot.z, 3.5f, 0.85f) }
            }
            var mx = 0f; var my = 0f; var mz = 0f; var have = false
            for (i in 0..8) { // mouth curves upward at the ends when smiling
                val u = -1f + i * 0.25f
                if (feat(u * 0.24f, -0.45f + smile * (0.09f * u * u - 0.02f), 0.02f)) {
                    if (have) seg(mx, my, mz, rot.x, rot.y, rot.z, 4f, 0.9f)
                    mx = rot.x; my = rot.y; mz = rot.z; have = true
                } else have = false
            }

            // 6. direction chevrons, only while the head is moving
            if (moving) {
                val q = ((t - 0.10f) / 0.34f * 1.5f) % 1f
                if (target.yaw != 0f) {
                    val dir = if (target.yaw > 0f) 1f else -1f
                    for (i in 0 until 3) {
                        val f = (i + q) / 3f
                        chevron(Offset(c.x + dir * (sc * 0.95f + f * sc * 0.5f), c.y), dir, 0f, sc * 0.10f, Color.White.copy(alpha = 0.85f * (1f - f)))
                    }
                }
                if (target.pitch != 0f) {
                    val dir = if (target.pitch > 0f) -1f else 1f // screen y grows downward
                    for (i in 0 until 3) {
                        val f = (i + q) / 3f
                        chevron(Offset(c.x + sc * 0.95f, c.y + dir * (sc * 0.15f + f * sc * 0.5f)), 0f, dir, sc * 0.10f, Color.White.copy(alpha = 0.85f * (1f - f)))
                    }
                }
            }

            // 7. distance cue: arrows around the ring. Too far -> arrows grow outward; too close -> point inward.
            if (g.distance != 0) {
                val out = g.distance < 0
                val wobble = (0.5f + 0.5f * sin(t * TWO_PI * 4f)) * ring * 0.06f
                val n = sqrt(2f)
                for (d in listOf(Offset(1f, 1f), Offset(-1f, 1f), Offset(1f, -1f), Offset(-1f, -1f))) {
                    val ux = d.x / n; val uy = d.y / n
                    val base = ring * 1.13f + (if (out) wobble else -wobble)
                    chevron(Offset(c.x + ux * base, c.y + uy * base), if (out) ux else -ux, if (out) uy else -uy, ring * 0.06f, WARN)
                }
            }

            // 8. placement cue: dot on the detected face with a dashed line to the circle centre
            if (g.hasFace && !g.checks.centered) {
                val f = Offset(g.fx, g.fy)
                drawLine(WARN, f, c, 3f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(14f, 10f)))
                drawCircle(WARN, 12f, f)
                drawCircle(WARN, min(sc * 0.12f, 30f), c, style = Stroke(3f))
            }
        }

        // caption + live meters, on the dimmed area above the circle
        Column(
            Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            CaptionChip(caption(step, phase, target))
            val s = STEPS[step]
            AngleMeter("Turn", { min(abs(g.yaw), 35f) }, { g.hasFace }, 0f, 35f, s.yaw)
            AngleMeter("Tilt", { g.pitch.coerceIn(-25f, 25f) }, { g.hasFace }, -25f, 25f, s.pitch)
        }
    }
}

@Composable
private fun CaptionChip(text: String) {
    Surface(color = Color(0xB3000000), shape = RoundedCornerShape(50)) {
        Text(text, color = Color.White, style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
    }
}

/** Live angle bar: green zone = accepted by the checker, dot = your head (green when inside the zone). */
@Composable
private fun AngleMeter(
    label: String, value: () -> Float, show: () -> Boolean,
    min: Float, max: Float, zone: ClosedFloatingPointRange<Float>,
) {
    Row(Modifier.fillMaxWidth(0.82f), verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = Color.White, style = MaterialTheme.typography.labelMedium, modifier = Modifier.width(40.dp))
        Canvas(Modifier.weight(1f).height(16.dp)) {
            val h = size.height; val w = size.width
            fun x(v: Float) = ((v - min) / (max - min)).coerceIn(0f, 1f) * w
            drawRoundRect(Color(0x66FFFFFF), Offset(0f, h * 0.3f), Size(w, h * 0.4f), CornerRadius(h * 0.2f))
            drawRoundRect(Color(0xE066BB6A), Offset(x(zone.start), h * 0.3f), Size(x(zone.endInclusive) - x(zone.start), h * 0.4f), CornerRadius(h * 0.2f))
            if (show()) {
                val v = value()
                drawCircle(if (v in zone) Color(0xFF69F0AE) else Color.White, h * 0.45f, Offset(x(v), h / 2f))
            }
        }
    }
}

/** One dot per photo: green = done, large = current, grey = to do. */
@Composable
fun StepDots(current: Int, total: Int, modifier: Modifier = Modifier) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        for (i in 0 until total) {
            val now = i == current
            val col = when {
                i < current -> Color(0xFF2E7D32)
                now -> MaterialTheme.colorScheme.primary
                else -> MaterialTheme.colorScheme.outlineVariant
            }
            Box(Modifier.size(if (now) 14.dp else 10.dp).background(col, CircleShape))
        }
    }
}
