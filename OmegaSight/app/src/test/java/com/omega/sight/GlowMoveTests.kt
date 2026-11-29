package com.omega.sight

import com.omega.sight.core.*
import java.util.Random
import kotlin.math.PI
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin

/**
 * The glowing red eye while the player walks, runs or whips the camera round. The glow is found by its colour, picture by picture, so
 * the way the camera moves does not matter to it, except that the picture smears when the camera is fast (motion blur): the second
 * part says how far that holds. The world behind is textured and grey, with a bot that walks across it and carries the glow.
 */
object GlowMoveTests {
    private const val W = 640
    private const val H = 288

    fun run() {
        walking(false)
        walking(true)
        blur()
    }

    /** the picture of a camera that walks (or runs) forward, as in the range tests, with a bot standing and walking in the world */
    private fun walking(run: Boolean) {
        val world = World(W + 420, H + 120, 5)
        val rnd = Random(3)
        val cx = W / 2f
        val cy = H / 2f
        val det = GlowDetector(W, H)
        val tracker = Tracker()
        val ego0 = Ego(0f, 0f, 0f, cx, cy, 0.1f, 1f, true)
        var hits = 0
        var evaluated = 0
        var strays = 0
        var followed = 0
        var firstId = -1
        var sameId = 0
        for (t in 0 until 40) {
            val bob = (if (run) 8f else 3.2f) * sin(2.0 * PI * t / (if (run) 22.0 else 32.0)).toFloat()
            val sway = (if (run) 4f else 1.6f) * sin(2.0 * PI * t / (if (run) 44.0 else 64.0)).toFloat()
            val z = (if (run) 0.008f else 0.003f) * t
            val ox = 60f + sway
            val oy = 40f + bob
            val im = GlowTests.Rgba(W, H)
            for (y in 0 until H) {
                val near = 1f + 2f * max(0f, (y - cy) / (H - cy))
                val k = 1f / (1f + z * near)
                for (x in 0 until W) {
                    val v = world.sample(ox + cx + (x - cx) * k, oy + cy + (y - cy) * k) + 1.5f * rnd.nextGaussian().toFloat()
                    val g = v.coerceIn(0f, 255f).toInt()
                    im.set(x, y, g, (g * 0.95f).toInt(), (g * 0.9f).toInt())
                }
            }
            val mag = 1f + z
            val bx = cx + (360f + 2f * t - ox - cx) * mag
            val by = cy + (180f - oy - cy) * mag
            GlowTests.body(im, bx.toInt(), by.toInt(), (14 * mag).toInt(), (28 * mag).toInt(), rnd)
            val ex = bx - 0.5f
            val ey = by - 9f * mag
            GlowTests.glow(im, ex, ey, 3.0f * mag)
            val dets = det.detect(im.d, W * 4, null, 0.6f)
            val tracks = tracker.update(dets, ego0, 1f / 30f, W, H)
            if (t >= 3) {
                evaluated++
                val tol = 3f + mag
                if (dets.any { it.kind == Kind.GLOW && hypot(it.box.cx - ex, it.box.cy - ey) <= tol }) hits++
                strays += dets.count { hypot(it.box.cx - ex, it.box.cy - ey) > tol }
            }
            if (t >= 6) {
                val tr = tracks.firstOrNull { hypot(it.box.cx - ex, it.box.cy - ey) <= 4f + 2f * mag }
                if (tr != null) {
                    followed++
                    if (firstId < 0) firstId = tr.id
                    if (tr.id == firstId) sameId++
                }
            }
        }
        val label = if (run) "running" else "walking"
        T.note("red glow of a bot, camera %s: found in %d/%d pictures, %d reports elsewhere, followed by one track in %d/%d".format(label, hits, evaluated, strays, sameId, 34))
        T.check("red glow: found in nearly every picture while $label ($hits/$evaluated)", hits >= (evaluated * 0.95f).toInt())
        T.check("red glow: no false lights in the textured world while $label ($strays)", strays <= 1)
        T.check("red glow: followed by one track while $label ($sameId/34)", followed >= 31 && sameId >= 31)
    }

    /** the picture smeared sideways by [len] pixels (the camera was fast during the exposure) */
    private fun smear(im: GlowTests.Rgba, len: Int): GlowTests.Rgba {
        if (len <= 1) return im
        val out = GlowTests.Rgba(im.w, im.h)
        val half = len / 2
        for (y in 0 until im.h) for (x in 0 until im.w) {
            var r = 0
            var g = 0
            var b = 0
            var n = 0
            for (k in -half..(len - 1 - half)) {
                val xx = x + k
                if (xx < 0 || xx >= im.w) continue
                val c = im.rgb(xx, y)
                r += c[0]; g += c[1]; b += c[2]; n++
            }
            out.set(x, y, r / n, g / n, b / n)
        }
        return out
    }

    /** how fast the camera may whip before the glow's colour is smeared away: the honest edge of the colour method */
    private fun blur() {
        val w = 320
        val h = 180
        val det = GlowDetector(w, h)
        val rates = StringBuilder()
        val found = HashMap<String, Int>()
        for (radius in listOf(3f, 6f)) {
            for (len in listOf(1, 3, 5, 7, 9, 15)) {
                var hits = 0
                for (seed in 0 until 10) {
                    val rnd = Random(500L + seed)
                    val im = GlowTests.Rgba(w, h)
                    for (y in 0 until h) for (x in 0 until w) {
                        val n = (rnd.nextGaussian() * 5).toInt()
                        im.set(x, y, 32 + n, 27 + n, 24 + n)
                    }
                    GlowTests.body(im, 160, 100, 44, 70, rnd)
                    GlowTests.glow(im, 158.5f, 88.5f, radius)
                    val dets = det.detect(smear(im, len).d, w * 4, null, 0.6f)
                    if (dets.any { it.kind == Kind.GLOW && hypot(it.box.cx - 158.5f, it.box.cy - 88.5f) <= 1.5f + len / 2f }) hits++
                }
                found["$radius/$len"] = hits
                rates.append("r%.0f/smear %d px: %d/10  ".format(radius, len, hits))
            }
            rates.append("\n      ")
        }
        T.note("red glow 6 px / 12 px across, picture smeared sideways (the game's own motion blur): " + rates.toString().trim())
        T.note("so with the game's own motion blur switched on, a fast camera whip smears the glow's colour away: best to switch that blur off in the game")
        T.check("red glow: sharp pictures, 6 px glow (${found["3.0/1"]}/10) and 12 px glow (${found["6.0/1"]}/10)", (found["3.0/1"] ?: 0) >= 10 && (found["6.0/1"] ?: 0) >= 10)
        T.check("red glow: found when the picture is smeared by 3 px (6 px glow: ${found["3.0/3"]}/10)", (found["3.0/3"] ?: 0) >= 9)
        T.check("red glow: a bigger one holds up to a 5 px smear (12 px glow: ${found["6.0/5"]}/10)", (found["6.0/5"] ?: 0) >= 9)
    }
}
