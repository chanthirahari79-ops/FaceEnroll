package com.example.faceenroll

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * Semi-transparent "holographic" head that shows, for the current capture step, how to turn / tilt, how big the face
 * should be and where it goes. It loops smoothly: pause -> ease to the target pose -> hold -> ease back.
 * It is drawn inside the same circle as GuideOverlay (centre = 45% of the height, radius = 36% of the width).
 *
 * Angle convention matches ML Kit: yaw > 0 turns the nose toward the RIGHT of the screen, pitch > 0 = looking up.
 * The front-camera preview is mirrored, so the hologram behaves like a mirror image of the user.
 */

private const val DEG = (PI / 180.0).toFloat()
private const val TWO_PI = (2.0 * PI).toFloat()
private val HOLO = Color(0xFF4DD0E1)
private val HOLO_OK = Color(0xFF69F0AE)

// Head shape: slightly narrower chin, ellipsoid wireframe. Units: half head height = 1.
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
    drawLine(color, Offset(tip.x - dx * len + px * len * 0.8f, tip.y - dy * len + py * len * 0.8f), tip, 6f, StrokeCap.Round)
    drawLine(color, Offset(tip.x - dx * len - px * len * 0.8f, tip.y - dy * len - py * len * 0.8f), tip, 6f, StrokeCap.Round)
}

@Composable
fun HologramFace(step: Int, g: Guide, modifier: Modifier = Modifier) {
    val tr = rememberInfiniteTransition(label = "holo")
    val t by tr.animateFloat(0f, 1f, infiniteRepeatable(tween(3800, easing = LinearEasing), RepeatMode.Restart), label = "pose")
    val scan by tr.animateFloat(0f, 1f, infiniteRepeatable(tween(2400, easing = LinearEasing), RepeatMode.Restart), label = "scan")
    val lock by animateFloatAsState(if (g.ok) 1f else 0f, tween(300), label = "lock") // pose matched: hold at target, turn green
    val target = targetPose(step)
    val color = if (g.ok) HOLO_OK else HOLO

    Canvas(modifier) {
        val c = Offset(size.width / 2f, size.height * 0.45f)
        val ring = size.width * 0.36f
        val pulse = if (target.yaw == 0f && target.pitch == 0f) 1f + 0.02f * sin(t * TWO_PI * 2f) else 1f
        val sc = ring * 0.80f * pulse // head height = 80% of the ring: the distance the checker accepts (62-98%)

        val p = profile(t)
        val k = p + (1f - p) * lock
        val rot = Rot(target.yaw * k, target.pitch * k)
        val smile = target.smile * k
        val scanY = 1f - 2f * scan // sweeps top (1) to bottom (-1)

        fun sx(x: Float) = c.x + x * sc
        fun sy(y: Float) = c.y - y * sc

        // soft glow behind the head
        drawCircle(Brush.radialGradient(listOf(color.copy(alpha = 0.16f), Color.Transparent), c, sc * 1.15f), sc * 1.15f, c)

        fun seg(ax: Float, ay: Float, az: Float, bx: Float, by: Float, bz: Float, width: Float) {
            val depth = ((az + bz) / 2f + 1f) / 2f // 0 back .. 1 front
            val glow = max(0f, 1f - abs((ay + by) / 2f - scanY) / 0.12f)
            val a = (0.12f + 0.42f * depth + 0.35f * glow).coerceAtMost(0.85f)
            drawLine(color.copy(alpha = a), Offset(sx(ax), sy(ay)), Offset(sx(bx), sy(by)), width + 1.5f * glow, StrokeCap.Round)
        }

        // wireframe: meridians + parallels
        var px = 0f; var py = 0f; var pz = 0f
        for (m in 0 until 8) {
            val phi = m * TWO_PI / 8f
            for (i in 0..18) {
                val th = (-90f + i * 10f) * DEG
                val y0 = RY * sin(th)
                rot.set(RX * cos(th) * sin(phi) * taper(y0), y0, RZ * cos(th) * cos(phi))
                if (i > 0) seg(px, py, pz, rot.x, rot.y, rot.z, 2f)
                px = rot.x; py = rot.y; pz = rot.z
            }
        }
        for (j in -3..3) {
            val th = j * 20f * DEG
            val y0 = RY * sin(th)
            for (i in 0..24) {
                val phi = i * TWO_PI / 24f
                rot.set(RX * cos(th) * sin(phi) * taper(y0), y0, RZ * cos(th) * cos(phi))
                if (i > 0) seg(px, py, pz, rot.x, rot.y, rot.z, 2f)
                px = rot.x; py = rot.y; pz = rot.z
            }
        }

        // features (only drawn while facing the viewer)
        fun feat(x: Float, y: Float, lift: Float = 0f): Boolean { rot.set(x, y, surfaceZ(x, y) + lift); return rot.z > 0.05f }
        val fc = color.copy(alpha = 0.8f)
        for (side in intArrayOf(-1, 1)) {
            if (feat(side * 0.30f, 0.22f)) {
                val r = sc * 0.075f * (0.4f + 0.6f * rot.z)
                drawCircle(fc, r, Offset(sx(rot.x), sy(rot.y)), style = Stroke(3f))
                drawCircle(fc, r * 0.35f, Offset(sx(rot.x), sy(rot.y)))
            }
        }
        // nose: bridge -> tip, then nostrils
        feat(0f, 0.2f); val bx = rot.x; val by = rot.y; val bz = rot.z
        feat(0f, -0.14f, 0.17f); val tx = rot.x; val ty = rot.y; val tz = rot.z
        if (tz > 0.05f) {
            seg(bx, by, bz, tx, ty, tz, 3f)
            for (side in intArrayOf(-1, 1)) { feat(side * 0.10f, -0.12f, 0.07f); seg(tx, ty, tz, rot.x, rot.y, rot.z, 3f) }
        }
        // mouth: curves upward at the ends when smiling
        var mx = 0f; var my = 0f; var mz = 0f; var have = false
        for (i in 0..8) {
            val u = -1f + i * 0.25f
            val x = u * 0.24f
            val y = -0.45f + smile * (0.09f * u * u - 0.02f)
            if (feat(x, y, 0.02f)) { if (have) seg(mx, my, mz, rot.x, rot.y, rot.z, 3.5f); mx = rot.x; my = rot.y; mz = rot.z; have = true } else have = false
        }

        // motion cue: chevrons that travel in the direction to move the head
        val q = (t * 3f) % 1f
        val cue = Color.White
        val showCue = k < 0.98f || lock < 0.5f
        if (showCue && target.yaw != 0f) {
            val dir = if (target.yaw > 0f) 1f else -1f
            for (i in 0 until 3) {
                val f = (i + q) / 3f
                chevron(Offset(c.x + dir * (sc * 0.95f + f * sc * 0.45f), c.y), dir, 0f, sc * 0.09f, cue.copy(alpha = 0.75f * (1f - f)))
            }
        }
        if (showCue && target.pitch != 0f) {
            val dir = if (target.pitch > 0f) -1f else 1f // screen y grows downward
            for (i in 0 until 3) {
                val f = (i + q) / 3f
                chevron(Offset(c.x, c.y + dir * (sc * 1.05f + f * sc * 0.4f)), 0f, dir, sc * 0.09f, cue.copy(alpha = 0.75f * (1f - f)))
            }
        }

        // distance cue: arrows around the ring. Too far -> arrows grow outward; too close -> point inward.
        if (g.distance != 0) {
            val out = g.distance < 0
            val wobble = (0.5f + 0.5f * sin(t * TWO_PI * 3f)) * ring * 0.06f
            for (d in listOf(Offset(1f, 1f), Offset(-1f, 1f), Offset(1f, -1f), Offset(-1f, -1f))) {
                val n = sqrt(2f); val ux = d.x / n; val uy = d.y / n
                val base = ring * 1.13f + (if (out) wobble else -wobble)
                chevron(Offset(c.x + ux * base, c.y + uy * base), if (out) ux else -ux, if (out) uy else -uy, ring * 0.06f, Color(0xFFFFB74D))
            }
        }

        // placement cue: dot on the detected face with a dashed line to the circle centre
        if (g.hasFace && !g.checks.centered) {
            val f = Offset(g.fx, g.fy)
            drawLine(Color(0xFFFFB74D), f, c, 3f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(14f, 10f)))
            drawCircle(Color(0xFFFFB74D), 12f, f)
            drawCircle(Color(0xFFFFB74D), min(sc * 0.12f, 30f), c, style = Stroke(3f))
        }
    }
}
