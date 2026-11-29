package com.omega.sight

import com.omega.sight.core.*
import java.util.Random
import kotlin.math.hypot
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.sin

/**
 * The same eyes at the size a phone really gives them (1280 x 576): most of the other tests run on small pictures, where the fast
 * paths of the shift measurement (a sparse set of the sharpest pixels instead of all of them) are not used.
 */
object BigFrameTests {
    private const val W = 1280
    private const val H = 576

    fun run() {
        shiftAccuracy()
        farModeAtFullSize()
        farModeWalking(false)
        farModeWalking(true)
    }

    /** The picture shift read off two full-size frames is right to a few hundredths of a pixel, for whole and fractional pans. */
    private fun shiftAccuracy() {
        val world = World(W + 420, H + 120, 5)
        val rnd = Random(5)
        val gm = GlobalMotion(W, H)
        var worst = 0f
        var sum = 0f
        var n = 0
        var invalid = 0
        for ((px, py) in listOf(6.1f to 1.9f, 0.37f to -0.62f, -3.5f to 2.25f, 11.7f to -4.4f)) {
            gm.reset()
            var prev = world.frame(W, H, 80f, 60f, 0f, 1.5f, rnd)
            for (t in 1..6) {
                val cur = world.frame(W, H, 80f + px * t, 60f + py * t, 0f, 1.5f, rnd)
                val e = gm.estimate(prev, cur)
                // the very first pair has no earlier shift to start the search from (the engine gives it the one of the coarse level), so
                // a fast pan can be read wrong there; from the second pair on it is a plain measurement
                if (t < 2) {
                    prev = cur
                    continue
                }
                if (!e.valid) {
                    invalid++
                } else {
                    // the camera moves right/down by (px, py): the picture moves the other way
                    val err = hypot(e.tx + px, e.ty + py)
                    worst = max(worst, err)
                    sum += err
                    n++
                }
                prev = cur
            }
        }
        val mean = if (n > 0) sum / n else 99f
        T.note("shift of a 1280x576 picture: mean error %.3f px, worst %.3f px over %d measurements".format(mean, worst, n))
        T.check("full size: every pan is measured", invalid == 0) { "$invalid of ${n + invalid} not valid" }
        T.check("full size: the picture shift is right to 0.06 px on average", mean <= 0.06f) { "mean %.3f".format(mean) }
        T.check("full size: the picture shift is never off by more than 0.2 px", worst <= 0.2f) { "worst %.3f".format(worst) }
    }

    /** A small body is found at full size, with the camera still and with the camera turning, and not much else. */
    private fun farModeAtFullSize() {
        val world = World(W + 420, H + 120, 5)
        for (pan in listOf(false, true)) {
            val rnd = Random(7)
            val fm = FarMotion(W, H)
            val camX = if (pan) 6.1f else 0f
            val camY = if (pan) 1.9f else 0f
            val size = 6f
            val speed = 2f
            var hits = 0
            var strays = 0
            var evaluated = 0
            var invalidAt = 0
            for (t in 0 until 20) {
                val cur = world.frame(W, H, 80f + camX * t, 60f + camY * t, 0f, 1.5f, rnd)
                val x = 300f + (speed - camX) * t
                val y = 300f - camY * t
                paintRect(cur, x, y, x + size, y + size, 250f)
                val dets = fm.process(cur, null, 1f, null, null, 0.6f, 1)
                if (t >= 6) {
                    evaluated++
                    if (!fm.egoFine.valid) invalidAt++
                    val bx = x + size / 2
                    val by = y + size / 2
                    val gate = max(8f, size * 0.8f + speed * 1.6f) * 1.5f + 6f
                    if (dets.any { hypot(it.box.cx - bx, it.box.cy - by) <= gate }) hits++
                    strays += dets.count { hypot(it.box.cx - bx, it.box.cy - by) > gate }
                }
            }
            val label = if (pan) "camera turning" else "camera still"
            T.note("full size, a 6 px body at 2 px/frame, %s: seen in %d/%d frames, %d reports elsewhere".format(label, hits, evaluated, strays))
            T.check("full size: a 6 px body is seen, $label", hits >= (evaluated * 0.9f).toInt()) { "$hits/$evaluated" }
            T.check("full size: few reports elsewhere, $label", strays <= 3) { "$strays" }
            T.check("full size: the camera is measured in every frame, $label", invalidAt == 0) { "$invalidAt frames" }
        }
    }

    /**
     * A camera that walks (or runs) forward at full size: everything grows about the middle, the ground at the bottom grows up to three
     * times as fast as the middle, and the steps sway the picture. A 6 px body walks across the world at 2 px per frame.
     */
    private fun farModeWalking(run: Boolean) {
        val world = World(W + 420, H + 120, 5)
        val rnd = Random(7)
        val fm = FarMotion(W, H)
        val cx = W / 2f
        val cy = H / 2f
        val size = 6f
        val speed = 2f
        var hits = 0
        var evaluated = 0
        var strays = 0
        var modelFrames = 0
        var ms = 0.0
        for (t in 0 until 20) {
            val bob = (if (run) 8f else 3.2f) * sin(2.0 * PI * t / (if (run) 22.0 else 32.0)).toFloat()
            val sway = (if (run) 4f else 1.6f) * sin(2.0 * PI * t / (if (run) 44.0 else 64.0)).toFloat()
            val z = (if (run) 0.008f else 0.003f) * t
            val ox = 60f + sway
            val oy = 40f + bob
            val cur = Gray(W, H)
            for (y in 0 until H) {
                val near = 1f + 2f * max(0f, (y - cy) / (H - cy))
                val k = 1f / (1f + z * near)
                for (x in 0 until W) {
                    val v = world.sample(ox + cx + (x - cx) * k, oy + cy + (y - cy) * k) + 1.5f * rnd.nextGaussian().toFloat()
                    cur.d[y * W + x] = v.coerceIn(0f, 255f).toInt().toByte()
                }
            }
            val mag = 1f + z
            val sz = size * mag
            val bx = cx + (300f + speed * t - ox - cx) * mag - sz / 2f
            val by = cy + (300f - oy - cy) * mag - sz / 2f
            paintRect(cur, bx, by, bx + sz, by + sz, 250f)
            val t0 = System.nanoTime()
            val dets = fm.process(cur, null, 1f, null, null, 0.6f, 1)
            val dt = (System.nanoTime() - t0) / 1e6
            if (t >= 6) {
                evaluated++
                ms += dt
                if (fm.modelUsed) modelFrames++
                val mx = bx + sz / 2
                val my = by + sz / 2
                val gate = max(8f, sz * 0.8f + speed * 1.6f) * 1.5f + 6f
                if (dets.any { hypot(it.box.cx - mx, it.box.cy - my) <= gate }) hits++
                strays += dets.count { hypot(it.box.cx - mx, it.box.cy - my) > gate }
            }
        }
        val label = if (run) "running" else "walking"
        T.note("full size, %s, a 6 px body at 2 px/frame: seen in %d/%d frames, %d reports elsewhere, the richer flow model in %d frames, %.1f ms per frame (this machine, JVM)".format(label, hits, evaluated, strays, modelFrames, ms / max(1, evaluated)))
        T.check("full size: a 6 px body is seen while $label", hits >= (evaluated * 0.85f).toInt()) { "$hits/$evaluated" }
        T.check("full size: few reports elsewhere while $label", strays <= 4) { "$strays" }
    }
}
