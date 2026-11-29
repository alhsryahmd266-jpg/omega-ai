package com.omega.sight

import com.omega.sight.core.*
import java.util.Random
import kotlin.math.PI
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * How wide is the range of things the motion eyes can see? A body of every size from one pixel to a big part of the screen, moving at
 * every speed from a creep to a dash, with the camera still and with the camera turning. The numbers are the share of the frames in
 * which something was reported where the body was (the coarse motion detector and the sharp far mode together, as the engine uses
 * them), and how many reports were somewhere else.
 */
object RangeTests {
    private const val W = 480
    private const val H = 216
    private const val K = 4

    /** how the camera moves: it stands, it turns, it walks forward, it runs forward */
    enum class Mode(val label: String) {
        STILL("camera still"),
        TURN("camera turning"),
        WALK("walking forward"),
        RUN("running forward"),
    }

    class Cell(val size: Float, val speed: Float, val mode: Mode, val rate: Float, val stray: Int, val evaluated: Int, val strayCoarse: Int = 0, val strayFar: Int = 0)

    /**
     * The picture of a camera that walks (or runs) forward: everything grows about the middle, the ground below the horizon grows more
     * the nearer it is (the bottom of the screen), and the steps sway the camera up and down and a little sideways. [t] = frame number.
     * Returns the camera position and the magnification, so the body can be put where it belongs.
     */
    private class Walk(val ox: Float, val oy: Float, val z: Float)

    private fun walkAt(mode: Mode, t: Int): Walk {
        val run = mode == Mode.RUN
        val bob = (if (run) 3.0f else 1.2f) * sin(2.0 * PI * t / (if (run) 22.0 else 32.0)).toFloat()
        val sway = (if (run) 1.5f else 0.6f) * sin(2.0 * PI * t / (if (run) 44.0 else 64.0)).toFloat()
        return Walk(60f + sway, 40f + bob, (if (run) 0.008f else 0.003f) * t)
    }

    /** how much more the ground at the bottom of the screen grows than the middle (2 = three times); 0 = a flat picture that only zooms */
    var parallax = 2f

    private fun walkFrame(world: World, w: Walk, rnd: Random): Gray {
        val out = Gray(W, H)
        val cx = W / 2f
        val cy = H / 2f
        for (y in 0 until H) {
            // the ground below the middle is nearer, so it grows up to three times as fast at the bottom
            val near = 1f + parallax * max(0f, (y - cy) / (H - cy))
            val k = 1f / (1f + w.z * near)
            for (x in 0 until W) {
                var v = world.sample(w.ox + cx + (x - cx) * k, w.oy + cy + (y - cy) * k)
                v += 1.5f * rnd.nextGaussian().toFloat()
                out.d[y * W + x] = v.coerceIn(0f, 255f).toInt().toByte()
            }
        }
        return out
    }

    private fun down(src: Gray, out: Gray) {
        val cw = src.w / K
        val ch = src.h / K
        for (y in 0 until ch) for (x in 0 until cw) {
            var s = 0
            for (j in 0 until K) for (i in 0 until K) s += src.d[(y * K + j) * src.w + x * K + i].toInt() and 255
            out.d[y * cw + x] = (s / (K * K)).toByte()
        }
    }

    /**
     * One body of [size] fine pixels, moving at [speed] fine px per frame against the world (to the right), value [value]. The camera
     * does what [mode] says: stands, turns by (2.3, 0.7) fine px per frame, or walks / runs forward.
     */
    fun cell(size: Float, speed: Float, mode: Mode, value: Float = 250f, seed: Long = 5): Cell {
        val world = World(W + 420, H + 120, seed)
        val rnd = Random(seed)
        val fm = FarMotion(W, H)
        val md = MotionDetector(W / K, H / K)
        val gm = GlobalMotion(W / K, H / K)
        var prevC = Gray(W / K, H / K)
        var curC = Gray(W / K, H / K)
        val pan = mode == Mode.TURN
        val walking = mode == Mode.WALK || mode == Mode.RUN
        val camX = if (pan) 2.3f else 0f
        val camY = if (pan) 0.7f else 0f
        // a creeper with the camera still is looked at for long: the slow look goes back up to 24 frames and needs them to exist
        val creeper = speed < 1f && mode == Mode.STILL
        val frames = if (creeper) 58 else min(26, 6 + ((W - 120f) / max(speed, 0.5f)).toInt())
        val first = if (creeper) 30 else 6
        var evaluated = 0
        var hits = 0
        var stray = 0
        var strayC = 0
        var strayF = 0
        for (t in 0 until frames) {
            val cur: Gray
            val x: Float
            val y: Float
            val sz: Float
            if (walking) {
                val w = walkAt(mode, t)
                cur = walkFrame(world, w, rnd)
                // the body stands in the world at (40 + speed t + 60, 100 + 40) and is seen through the same camera
                val wx = 60f + 40f + speed * t
                val wy = 40f + 100f
                val mag = 1f + w.z
                sz = size * mag
                x = W / 2f + (wx - w.ox - W / 2f) * mag - sz / 2f
                y = H / 2f + (wy - w.oy - H / 2f) * mag - sz / 2f
            } else {
                cur = world.frame(W, H, 60f + camX * t, 40f + camY * t, 0f, 1.5f, rnd)
                // the body's place on the screen: it moves by (speed - camera) against the picture
                x = 40f + (speed - camX) * t
                y = 100f - camY * t
                sz = size
            }
            paintRect(cur, x, y, x + sz, y + sz, value)
            down(cur, curC)
            val dets = ArrayList<Det>()
            val coarse = ArrayList<Det>()
            var ego = Ego.none(W / K, H / K)
            if (t > 0) {
                ego = gm.estimate(prevC, curC)
                for (d in md.detect(prevC, curC, ego, null, 0.6f, 0.35f)) {
                    coarse.add(Det(Box(d.box.l * K, d.box.t * K, d.box.r * K, d.box.b * K), d.score, d.kind))
                }
            }
            val far = fm.process(cur, if (ego.valid) ego else null, K.toFloat(), null, null, 0.6f, 1)
            dets.addAll(coarse)
            dets.addAll(far)
            val cx = x + sz / 2
            val cy = y + sz / 2
            // judged only while the body is on the screen
            if (t >= first && cx >= 8f && cx <= W - 8f && cy >= 8f && cy <= H - 8f) {
                evaluated++
                val gate = max(4f, sz * 0.8f + speed * 1.6f)
                if (dets.any { hypot(it.box.cx - cx, it.box.cy - cy) <= gate }) hits++
                stray += dets.count { hypot(it.box.cx - cx, it.box.cy - cy) > gate * 1.5f + 6f }
                strayC += coarse.count { hypot(it.box.cx - cx, it.box.cy - cy) > gate * 1.5f + 6f }
                strayF += far.count { hypot(it.box.cx - cx, it.box.cy - cy) > gate * 1.5f + 6f }
            }
            val sw = prevC
            prevC = curC
            curC = sw
        }
        return Cell(size, speed, mode, if (evaluated == 0) 0f else hits.toFloat() / evaluated, stray, evaluated, strayC, strayF)
    }

    val sizes = floatArrayOf(1f, 2f, 4f, 8f, 24f, 80f)
    val speeds = floatArrayOf(0.05f, 0.1f, 0.2f, 1f, 4f, 15f, 40f)

    private val walkSizes = floatArrayOf(2f, 8f, 24f, 80f)
    private val walkSpeeds = floatArrayOf(0.2f, 1f, 4f, 15f)

    fun run() {
        val grid = HashMap<String, Cell>()
        for (mode in listOf(Mode.STILL, Mode.TURN)) {
            val sb = StringBuilder()
            sb.append(String.format("%-17s", mode.label))
            sb.append("speed px/frame:  ")
            for (v in speeds) sb.append(String.format("%6.2f ", v))
            T.note(sb.toString())
            for (s in sizes) {
                val row = StringBuilder(String.format("      size %3.0f px:           ", s))
                for (v in speeds) {
                    val c = cell(s, v, mode)
                    grid["$s/$v/$mode"] = c
                    row.append(String.format("%3.0f%%/%-2d ", c.rate * 100f, c.stray))
                }
                T.note(row.toString())
            }
        }
        for (mode in listOf(Mode.WALK, Mode.RUN)) {
            val sb = StringBuilder()
            sb.append(String.format("%-17s", mode.label))
            sb.append("speed px/frame:  ")
            for (v in walkSpeeds) sb.append(String.format("%6.2f ", v))
            T.note(sb.toString())
            for (s in walkSizes) {
                val row = StringBuilder(String.format("      size %3.0f px:           ", s))
                for (v in walkSpeeds) {
                    val c = cell(s, v, mode)
                    grid["$s/$v/$mode"] = c
                    row.append(String.format("%3.0f%%/%d+%d ", c.rate * 100f, c.strayCoarse, c.strayFar))
                }
                T.note(row.toString())
            }
        }
        report(grid)
    }

    private fun report(grid: Map<String, Cell>) {
        fun rate(s: Float, v: Float, m: Mode) = grid["$s/$v/$m"]!!.rate
        fun pct(s: Float, v: Float, m: Mode) = (rate(s, v, m) * 100).toInt()
        // the middle of the range must work; the edges are reported above
        for (m in listOf(Mode.STILL, Mode.TURN)) {
            T.check("range: a 8 px body at 4 px/frame is seen, ${m.label} (${pct(8f, 4f, m)}%)", rate(8f, 4f, m) >= 0.8f)
            T.check("range: a 24 px body at 1 px/frame is seen, ${m.label} (${pct(24f, 1f, m)}%)", rate(24f, 1f, m) >= 0.8f)
        }
        // the creepers, camera still: the slow look
        T.check("range: a 4 px body creeping at 0.2 px/frame is seen, camera still (${pct(4f, 0.2f, Mode.STILL)}%)", rate(4f, 0.2f, Mode.STILL) >= 0.8f)
        T.check("range: a 8 px body creeping at 0.1 px/frame is seen, camera still (${pct(8f, 0.1f, Mode.STILL)}%)", rate(8f, 0.1f, Mode.STILL) >= 0.8f)
        T.check("range: a 24 px body creeping at 0.1 px/frame is seen, camera still (${pct(24f, 0.1f, Mode.STILL)}%)", rate(24f, 0.1f, Mode.STILL) >= 0.8f)
        // the small and the big, camera still, at a walking pace
        T.check("range: a 2 px body at 1 px/frame is seen, camera still (${pct(2f, 1f, Mode.STILL)}%)", rate(2f, 1f, Mode.STILL) >= 0.8f)
        T.check("range: a 80 px body at 4 px/frame is seen, camera still (${pct(80f, 4f, Mode.STILL)}%)", rate(80f, 4f, Mode.STILL) >= 0.8f)
        // the fast ones, camera still
        T.check("range: a 8 px body at 15 px/frame is seen, camera still (${pct(8f, 15f, Mode.STILL)}%)", rate(8f, 15f, Mode.STILL) >= 0.8f)
        // the player walks or runs while aiming
        for (m in listOf(Mode.WALK, Mode.RUN)) {
            T.check("range: a 8 px body at 4 px/frame is seen, ${m.label} (${pct(8f, 4f, m)}%)", rate(8f, 4f, m) >= 0.8f)
            T.check("range: a 24 px body at 4 px/frame is seen, ${m.label} (${pct(24f, 4f, m)}%)", rate(24f, 4f, m) >= 0.8f)
            T.check("range: a 24 px body at 1 px/frame is seen, ${m.label} (${pct(24f, 1f, m)}%)", rate(24f, 1f, m) >= 0.7f)
        }
    }
}
