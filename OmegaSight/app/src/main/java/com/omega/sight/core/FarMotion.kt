package com.omega.sight.core

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * "Far mode": finds very small and slow things that move on their own, at the full resolution of the capture. MotionDetector works on a
 * small picture where something far away is less than one pixel and fades into the average; this class keeps the sharp one.
 *
 * How it keeps false alarms down while the threshold is that low:
 *  - the camera movement is measured again at this resolution (a finer GlobalMotion, started from the coarse answer), so the old frames
 *    can be laid over the new one to a fraction of a pixel;
 *  - a pixel counts only when the NEW frame differs from two older frames (1 and 3 frames back) by clearly more than the noise, with the
 *    same sign. Noise has to hit twice in the same place; a mover is new in both comparisons;
 *  - next to a sharp edge the threshold rises, because a tiny leftover error in the alignment shows up there first;
 *  - the Tracker still asks for three sightings in a row before anything is aimed at.
 *
 * The slow look: something that creeps (a fraction of a pixel per frame) has hardly moved against the frame before or three frames back.
 * While the camera has been still, the same test is also run against frames far back (up to [MAXLOOK]: the longer the camera has been
 * still, the farther back, so the slower the thing that can be seen). The camera has to be still because the old frame is laid over the
 * new one without any measurement error to hide behind; it is tried every second frame and its answer is kept in between, which keeps
 * the cost down.
 *
 * A single pixel is at the noise floor of any screen capture, so this can only report one when it differs strongly from what is
 * around it; it cannot be promised.
 */
class FarMotion(val w: Int, val h: Int) {
    private val ring = Array(R) { Gray(w, h) }
    private var cur = -1
    private var stored = 0
    private val gm = GlobalMotion(w, h)

    // how the picture moved from k frames ago to the newest frame: shift (tx, ty) and zoom s
    private val mt = FloatArray(R)
    private val mty = FloatArray(R)
    private val ms = FloatArray(R)
    private var valid = 0

    private val dA = ByteArray(w * h)
    private val dB = ByteArray(w * h)

    // the older frames laid over the newest one
    private val wA = ByteArray(w * h)
    private val wB = ByteArray(w * h)
    private val mask = ByteArray(w * h)
    private val str = ByteArray(w * h)
    private val tmp = ByteArray(w * h)
    private val stack = IntArray(w * h)
    private val hist = IntArray(256)

    // the textured pixels around a blob (for explained())
    private val locIdx = IntArray(4000)
    private val locGx = FloatArray(4000)
    private val locGy = FloatArray(4000)


    private var gmReady = false

    // The flow of the picture between two frames as a small model, X and Y running from -1 to 1 over the screen:
    //   u = p0 + p1 X + p2 Y + p3 XY + p4 X^2 + p5 Y^2      (how far a pixel moved to the right)
    //   v = p6 + p7 X + p8 Y + p9 XY + p10 X^2 + p11 Y^2    (and downwards)
    // Shift and zoom are p0, p6 and p1, p8. The rest is what a walking camera adds: the ground near the bottom of the screen moves more
    // than the far wall (a zoom that depends on the row, and a flow that grows with the square of the distance below the horizon: the
    // plane of the ground), and what a wide lens adds to a turn (the edges move more than the middle).
    // [steps][s] is the model of the step from s frames ago to s-1 frames ago, laid out in the coordinates of the newer one; the way back
    // k frames is these laid one after the other (worked out per tile in warpDiff: adding the numbers up would be wrong where the flow is big)
    private val steps = Array(R) { FloatArray(NP) }
    private val theta = FloatArray(NP)
    private var backX = 0f
    private var backY = 0f
    private val fitIdx = IntArray(FIT_MAX)
    private val fitGx = FloatArray(FIT_MAX)
    private val fitGy = FloatArray(FIT_MAX)
    private val nm = DoubleArray(NP * NP)
    private val nv = DoubleArray(NP)
    private val jr = DoubleArray(NP)
    private val madHist = IntArray(101)

    // what the richer model leaves over in each part of the picture (the edges of a screen are where it is off first)
    private val cellHist = IntArray(CX * CY * CB)
    private val cellAcc = IntArray(CB)
    private val cellMad = FloatArray(CX * CY)

    /** what is left of the camera fit after the richer model (pixels); the camera fit's own when the richer model was not needed */
    private var madEff = 0f
    private var tick = 0
    private var slowLast: List<Det> = emptyList()

    // the measured drift of the newest frame against the frame kA and kB back, for the slow look
    private val shA = FloatArray(2)
    private val shB = FloatArray(2)

    // the sharp pixels the drift is read from
    private val smIdx = IntArray(60000)
    private val smGx = FloatArray(60000)
    private val smGy = FloatArray(60000)
    private var smN = 0

    /** the camera movement measured at this resolution in the last call */
    var egoFine: Ego = Ego.none(w, h)
        private set

    /** noise level (luma steps) and flagged pixels of the last call, for the diagnostics screen */
    var lastSigma = 0f
        private set
    var lastFlagged = 0
        private set

    /** the richer flow model (a walking or running camera) was fitted and used in the last call, and what it left over (pixels) */
    var modelUsed = false
        private set
    val modelLeftOver: Float get() = madEff

    /** how many frames back the slow look went in the last call (0 = it did not run: the camera was moving) */
    var slowLook = 0
        private set

    /** the drift measured over the slow look (pixels), for the diagnostics */
    val slowDrift: Float get() = hypot(shB[0], shB[1])
    val slowDriftNear: Float get() = hypot(shA[0], shA[1])

    fun reset() {
        cur = -1
        stored = 0
        valid = 0
        slowLast = emptyList()
        gmReady = false
        for (m in steps) java.util.Arrays.fill(m, 0f)
        gm.reset()
    }

    /**
     * @param frame the newest luma frame at full capture size (copied, the caller may reuse it)
     * @param hint what the coarse GlobalMotion measured, and the size ratio fine/coarse
     * @param hud optional full-size mask of fixed screen furniture
     * @param roi optional [x0, y0, x1, y1) region to search in (fine pixels), null = everything
     * @param sensitivity 0..1
     * @param minArea the smallest blob to report, in pixels (1 = even a single pixel)
     * @return detections in pixels of this frame size
     */
    fun process(frame: Gray, hint: Ego?, hintScale: Float, hud: ByteArray?, roi: IntArray?, sensitivity: Float, minArea: Int): List<Det> {
        val prevIdx = cur
        cur = (cur + 1) % R
        System.arraycopy(frame.d, 0, ring[cur].d, 0, w * h)
        if (stored < R) stored++
        lastFlagged = 0
        slowLook = 0
        if (prevIdx < 0) return emptyList()

        if (hint != null && hint.valid) gm.hint(hint.tx * hintScale, hint.ty * hintScale)
        val ego = gm.estimate(ring[prevIdx], ring[cur], hud, gmReady)
        gmReady = true
        egoFine = ego
        if (!ego.valid) {
            valid = 0
            slowLast = emptyList()
            return emptyList()
        }
        for (k in R - 1 downTo 2) {
            val sPrev = ms[k - 1]
            mt[k] = (1f + ego.s) * mt[k - 1] + ego.tx
            mty[k] = (1f + ego.s) * mty[k - 1] + ego.ty
            ms[k] = (1f + sPrev) * (1f + ego.s) - 1f
        }
        mt[1] = ego.tx
        mty[1] = ego.ty
        ms[1] = ego.s
        // the richer flow model of this step, and its sums over the last k steps
        modelFromEgo(ego, theta)
        madEff = ego.mad
        var refined = false
        if (ego.mad >= FIT_MAD || abs(ego.s) > FIT_ZOOM) refined = refineModel(ring[prevIdx], hud, theta)
        modelUsed = refined
        val oldest = steps[R - 1]
        for (k in R - 1 downTo 2) steps[k] = steps[k - 1]
        steps[1] = oldest
        System.arraycopy(theta, 0, oldest, 0, NP)
        valid = min(valid + 1, R - 1)
        val avail = min(valid, stored - 1)
        if (avail < 2) return emptyList()
        // a whipping camera blurs everything; nothing reliable then
        if (ego.speed > 0.10f * w || abs(ego.s) > 0.10f) {
            slowLast = emptyList()
            return emptyList()
        }

        val x0 = max(2, roi?.get(0) ?: 2)
        val y0 = max(2, roi?.get(1) ?: 2)
        val x1 = min(w - 2, roi?.get(2) ?: (w - 2))
        val y1 = min(h - 2, roi?.get(3) ?: (h - 2))
        if (x1 - x0 < 8 || y1 - y0 < 8) return emptyList()
        val sens = sensitivity.coerceIn(0f, 1f)

        // the short look: the frame before and three frames back
        val kB = if (avail >= 3) 3 else 2
        val near = detect(1, kB, x0, y0, x1, y1, sens, minArea, hud, ego, false, refined)
        val out = ArrayList<Det>(near)

        // the slow look: how far back has the camera been still? (the movements added up are a rough gate only: they pile up small errors)
        var still = 0
        val lim = min(avail, MAXLOOK)
        for (k in 1..lim) {
            if (hypot(mt[k], mty[k]) > STILL_PX || abs(ms[k]) > STILL_S) break
            still = k
        }
        if (still >= MINLOOK) {
            slowLook = still
            tick++
            if ((tick and 1) == 0) {
                // two looks, the second twice as far back as the first: a thing that creeps shows up in both, growing
                pickSamples(x0, y0, x1, y1, hud)
                var kb = still
                var ok = drift(kb, shB)
                if (!ok && kb >= 2 * MINLOOK) {
                    // the camera was moving a while ago: only the recent part is still
                    kb /= 2
                    ok = drift(kb, shB)
                }
                val ka = max(MINLOOK / 2, kb / 2)
                slowLast = if (ok && drift(ka, shA)) {
                    detect(ka, kb, x0, y0, x1, y1, sens, minArea, hud, ego, true)
                } else {
                    emptyList()
                }
            }
            for (d in slowLast) {
                // the same thing that the short look already found
                var dup = false
                for (n in near) {
                    if (n.box.inflated(1.5f).contains(d.box.cx, d.box.cy)) {
                        dup = true
                        break
                    }
                }
                if (!dup) out.add(d)
            }
        } else {
            slowLast = emptyList()
        }
        out.sortByDescending { it.score }
        return if (out.size > 24) out.subList(0, 24).toList() else out
    }

    /**
     * Finds the pixels that are new in the newest frame against both the frame [kA] back and the frame [kB] back, and joins them into
     * blobs. [slow] = the camera has been still for all that time: the thresholds near sharp edges can then be low, because there is no
     * alignment error to guard against, and that is what lets a creeping edge (a fraction of a pixel in several frames) through.
     */
    private fun detect(kA: Int, kB: Int, x0: Int, y0: Int, x1: Int, y1: Int, sens: Float, minArea: Int, hud: ByteArray?, ego: Ego, slow: Boolean, model: Boolean = false): List<Det> {
        val newest = ring[cur]
        // one pixel wider than the search area: the gradients below look at the neighbours
        if (slow) {
            warpDiff(newest, ring[(cur - kA + R) % R], shA[0], shA[1], 0f, 0, dA, wA, x0 - 1, y0 - 1, x1 + 1, y1 + 1)
            warpDiff(newest, ring[(cur - kB + R) % R], shB[0], shB[1], 0f, 0, dB, wB, x0 - 1, y0 - 1, x1 + 1, y1 + 1)
        } else if (model) {
            warpDiff(newest, ring[(cur - kA + R) % R], 0f, 0f, 0f, kA, dA, wA, x0 - 1, y0 - 1, x1 + 1, y1 + 1)
            warpDiff(newest, ring[(cur - kB + R) % R], 0f, 0f, 0f, kB, dB, wB, x0 - 1, y0 - 1, x1 + 1, y1 + 1)
        } else {
            warpDiff(newest, ring[(cur - kA + R) % R], mt[kA], mty[kA], ms[kA], 0, dA, wA, x0 - 1, y0 - 1, x1 + 1, y1 + 1)
            warpDiff(newest, ring[(cur - kB + R) % R], mt[kB], mty[kB], ms[kB], 0, dB, wB, x0 - 1, y0 - 1, x1 + 1, y1 + 1)
        }

        val sigA = noise(dA, x0, y0, x1, y1)
        val sigB = noise(dB, x0, y0, x1, y1)
        if (!slow) lastSigma = 0.5f * (sigA + sigB)
        val kS = 6.5f + (4.0f - 6.5f) * sens
        val absMin = 16f + (9f - 16f) * sens
        val baseA = max(absMin, kS * sigA)
        val baseB = max(absMin, kS * sigB)
        // next to a sharp edge a tiny alignment error shows up first, so the threshold rises there; the gradient counted is the smaller of
        // the newest frame's and the old frame's, so the leading edge of a mover (new in the newest frame only) does not raise it
        val cA: Float
        val cB: Float
        // where the alignment is off by more (the picture's edges while walking), the allowance for it is bigger there
        val mapped = !slow && model
        if (mapped) measureLeftOver(x0, y0, x1, y1, ego.mad)
        val mulA = 0.8f
        val mulB = 2f * (1f + 0.4f * (kB - 1))
        if (slow) {
            cA = SLOW_EDGE
            cB = SLOW_EDGE
        } else {
            val delta = 0.15f + 0.35f * min(1f, madEff)
            cA = mulA * delta
            cB = mulB * delta
        }

        // pixels that are new in the newest frame against both older ones
        java.util.Arrays.fill(mask, 0)
        val c = newest.d
        var flagged = 0
        for (y in y0 until y1) {
            val row = y * w
            val cellRow = (y * CY / h) * CX
            for (x in x0 until x1) {
                val i = row + x
                val a = dA[i].toInt()
                val b = dB[i].toInt()
                val aa = if (a < 0) -a else a
                val ab = if (b < 0) -b else b
                if (aa <= baseA || ab <= baseB) continue
                if ((a xor b) < 0) continue
                if (hud != null && hud[i].toInt() != 0) continue
                val gC = grad(c, i)
                val tA: Float
                val tB: Float
                if (mapped) {
                    val e = cellMad[cellRow + x * CX / w]
                    val shC = sharp(c, i, gC)
                    tA = baseA + (MAP_A0 + MAP_A1 * e) * min(shC, sharp(wA, i, grad(wA, i)))
                    tB = baseB + (MAP_B0 + MAP_B1 * e * kB) * min(shC, sharp(wB, i, grad(wB, i)))
                } else {
                    tA = baseA + cA * min(gC, grad(wA, i))
                    tB = baseB + cB * min(gC, grad(wB, i))
                }
                if (aa > tA && ab > tB) {
                    mask[i] = 1
                    str[i] = (min(aa / tA, ab / tB) * 32f).coerceIn(1f, 255f).toInt().toByte()
                    flagged++
                }
            }
        }
        val roiArea = (x1 - x0) * (y1 - y0)
        // most of the picture "new": the alignment failed or the scene cut; nothing to report
        if (flagged == 0 || flagged > 0.02f * roiArea) {
            if (!slow) lastFlagged = flagged
            return emptyList()
        }
        if (!slow) lastFlagged = flagged
        // a camera that walks (the picture zooms, or no shift and zoom fits it): the rim of the picture is the least certain; a plain turn is not
        val walking = mapped && (abs(ego.s) > RIM_ZOOM || ego.mad > RIM_MAD)
        val blobs = label(x0, y0, x1, y1, minArea, if (walking) BAND_AREA else 0, if (walking) WALK_MEAN else 0f)
        // The camera is walking or running: things at different distances move by different amounts, so the one shift and zoom does not
        // lay the old frame over the new one everywhere, and static edges come out as "new" where it is off. Such a blob moves exactly
        // like its static surroundings do against the laid-over old frame; a real mover does not.
        if (!slow && madEff >= TOL_MAD && blobs.isNotEmpty()) {
            val kept = ArrayList<Det>(blobs.size)
            for (d in blobs) if (!explained(d.box, baseA, x0, y0, x1, y1)) kept.add(d)
            return kept
        }
        return blobs
    }

    /** the flow model that the camera fit (shift and zoom) stands for */
    private fun modelFromEgo(e: Ego, p: FloatArray) {
        java.util.Arrays.fill(p, 0f)
        p[0] = e.tx
        p[1] = e.s * (w / 2f)
        p[6] = e.ty
        p[8] = e.s * (h / 2f)
    }

    /**
     * Fits the richer flow model to the pixels (a few Gauss-Newton steps from the camera fit, on a few thousand sharp pixels, the
     * ones that disagree wildly given no weight). Used when the camera fit leaves a lot over (a walking or running camera). Sets
     * [madEff] to what is left. Returns false (and leaves [p] alone) when the fit is not trustworthy.
     */
    private fun refineModel(older: Gray, hud: ByteArray?, p: FloatArray): Boolean {
        val c = ring[cur].d
        var n = 0
        var y = 3
        var seen = 0
        while (y < h - 3) {
            var x = 3
            while (x < w - 3) {
                val i = y * w + x
                val gx = 0.5f * ((c[i + 1].toInt() and 255) - (c[i - 1].toInt() and 255))
                val gy = 0.5f * ((c[i + w].toInt() and 255) - (c[i - w].toInt() and 255))
                if (gx * gx + gy * gy >= 16f && (hud == null || hud[i].toInt() == 0)) {
                    // reservoir-like even thinning: keep every m-th candidate once the list is full
                    seen++
                    if (n < FIT_MAX) {
                        fitIdx[n++] = i
                    } else if (seen % 4 == 0) {
                        fitIdx[(seen / 4) % FIT_MAX] = i
                    }
                }
                x += 3
            }
            y += 3
        }
        for (j in 0 until n) {
            val i = fitIdx[j]
            fitGx[j] = 0.5f * ((c[i + 1].toInt() and 255) - (c[i - 1].toInt() and 255))
            fitGy[j] = 0.5f * ((c[i + w].toInt() and 255) - (c[i - w].toInt() and 255))
        }
        if (n < 300) return false
        val q0 = p.copyOf()
        val hw = w / 2.0
        val hh = h / 2.0
        var lastUsed = 0
        for (iter in 0 until 3) {
            val cut = if (iter == 0) 60.0 else if (iter == 1) 40.0 else 30.0
            java.util.Arrays.fill(nm, 0.0)
            java.util.Arrays.fill(nv, 0.0)
            var used = 0
            for (j in 0 until n) {
                val i = fitIdx[j]
                val py = i / w
                val px = i - py * w
                val fx = (px - hw) / hw
                val fy = (py - hh) / hh
                val u = flowU(p, fx, fy)
                val v = flowV(p, fx, fy)
                val su = (px - u).toFloat()
                val sv = (py - v).toFloat()
                if (su < 2f || sv < 2f || su > w - 3f || sv > h - 3f) continue
                val r = (c[i].toInt() and 255) - older.sample(su, sv)
                val z = r / cut
                if (z > 1.0 || z < -1.0) continue
                val q = (1.0 - z * z) * (1.0 - z * z)
                val gx = fitGx[j].toDouble()
                val gy = fitGy[j].toDouble()
                val xy = fx * fy
                val xx = fx * fx
                val yy = fy * fy
                jr[0] = gx
                jr[1] = gx * fx
                jr[2] = gx * fy
                jr[3] = gx * xy
                jr[4] = gx * xx
                jr[5] = gx * yy
                jr[6] = gy
                jr[7] = gy * fx
                jr[8] = gy * fy
                jr[9] = gy * xy
                jr[10] = gy * xx
                jr[11] = gy * yy
                for (a in 0 until NP) {
                    val qa = q * jr[a]
                    nv[a] += qa * r
                    for (b in a until NP) nm[a * NP + b] += qa * jr[b]
                }
                used++
            }
            lastUsed = used
            if (used < 200) {
                System.arraycopy(q0, 0, p, 0, NP)
                return false
            }
            var tr = 0.0
            for (a in 0 until NP) {
                tr += nm[a * NP + a]
                for (b in 0 until a) nm[a * NP + b] = nm[b * NP + a]
            }
            // a little ridge keeps the solve alive, and the terms that bend the flow quiet, on a picture with little structure
            for (a in 0 until NP) nm[a * NP + a] += (if (a % 6 >= 3) 2e-4 else 1e-6) * tr / NP
            if (!solveN()) {
                System.arraycopy(q0, 0, p, 0, NP)
                return false
            }
            var step = 0.0
            for (a in 0 until NP) {
                p[a] = (p[a] + nv[a]).toFloat()
                step = max(step, abs(nv[a]))
            }
            if (step < 0.004) break
        }
        // what the fit may not do: wander off from the camera fit by more than a few pixels
        for (a in 0 until NP) {
            if (!(abs(p[a] - q0[a]) < (if (a == 0 || a == 6) 4f else 6f))) {
                System.arraycopy(q0, 0, p, 0, NP)
                return false
            }
        }
        // what is left, in pixels: the median of (leftover / sharpness) over the sharp pixels
        java.util.Arrays.fill(madHist, 0)
        var m = 0
        for (j in 0 until n) {
            val g = Math.hypot(fitGx[j].toDouble(), fitGy[j].toDouble())
            if (g < 20.0) continue
            val i = fitIdx[j]
            val py = i / w
            val px = i - py * w
            val fx = (px - hw) / hw
            val fy = (py - hh) / hh
            val su = (px - flowU(p, fx, fy)).toFloat()
            val sv = (py - flowV(p, fx, fy)).toFloat()
            if (su < 2f || sv < 2f || su > w - 3f || sv > h - 3f) continue
            val r = abs((c[i].toInt() and 255) - older.sample(su, sv))
            madHist[min(100, (r / g / 0.02).toInt())]++
            m++
        }
        if (m >= 30) {
            var acc = 0
            var b = 0
            while (b < 100) {
                acc += madHist[b]
                if (acc * 2 >= m) break
                b++
            }
            madEff = 1.4826f * 0.02f * (b + 0.5f)
        }
        return lastUsed >= 200
    }

    /** how far the flow model [p] moves a pixel at (fx, fy) to the right, and downwards (pixels) */
    private fun flowU(p: FloatArray, fx: Double, fy: Double): Double =
        p[0] + p[1] * fx + p[2] * fy + p[3] * fx * fy + p[4] * fx * fx + p[5] * fy * fy

    private fun flowV(p: FloatArray, fx: Double, fy: Double): Double =
        p[6] + p[7] * fx + p[8] * fy + p[9] * fx * fy + p[10] * fx * fx + p[11] * fy * fy

    /** solves nm * x = -nv for x ([NP] unknowns, Gauss with partial pivoting); the answer is left in nv; false when singular */
    private fun solveN(): Boolean {
        for (i in 0 until NP) nv[i] = -nv[i]
        for (col in 0 until NP) {
            var piv = col
            for (r in col + 1 until NP) if (abs(nm[r * NP + col]) > abs(nm[piv * NP + col])) piv = r
            if (abs(nm[piv * NP + col]) < 1e-12) return false
            if (piv != col) {
                for (k in 0 until NP) {
                    val t = nm[col * NP + k]
                    nm[col * NP + k] = nm[piv * NP + k]
                    nm[piv * NP + k] = t
                }
                val t = nv[col]
                nv[col] = nv[piv]
                nv[piv] = t
            }
            for (r in col + 1 until NP) {
                val f = nm[r * NP + col] / nm[col * NP + col]
                if (f == 0.0) continue
                for (k in col until NP) nm[r * NP + k] -= f * nm[col * NP + k]
                nv[r] -= f * nv[col]
            }
        }
        for (r in NP - 1 downTo 0) {
            var sum = nv[r]
            for (k in r + 1 until NP) sum -= nm[r * NP + k] * nv[k]
            nv[r] = sum / nm[r * NP + r]
        }
        return true
    }

    /**
     * The sharpest pixels of the newest frame (a few thousand of them, spread over the search area), with their gradients: all the drift
     * measurements of one slow look read their shift from these, which costs next to nothing.
     */
    private fun pickSamples(x0: Int, y0: Int, x1: Int, y1: Int, hud: ByteArray?) {
        val c = ring[cur].d
        val stride = if ((x1 - x0).toLong() * (y1 - y0) > 400_000L) 5 else 4
        var n = 0
        var y = max(y0, 3)
        val ye = min(y1, h - 3)
        val xs = max(x0, 3)
        val xe = min(x1, w - 3)
        while (y < ye) {
            var x = xs
            while (x < xe) {
                val i = y * w + x
                val gx = 0.5f * ((c[i + 1].toInt() and 255) - (c[i - 1].toInt() and 255))
                val gy = 0.5f * ((c[i + w].toInt() and 255) - (c[i - w].toInt() and 255))
                val g2 = gx * gx + gy * gy
                // sharp but not the very sharpest: the sharpest edges on a screen are mostly things that move (a bright body on a dark
                // ground), which are the last that should have a say in where the camera is
                if (g2 >= 100f && g2 <= 2500f && (hud == null || hud[i].toInt() == 0) && n < smIdx.size) {
                    smIdx[n] = i
                    smGx[n] = gx
                    smGy[n] = gy
                    n++
                }
                x += stride
            }
            y += stride
        }
        // thin out to what is needed, evenly
        if (n > SAMPLES) {
            var m = 0
            for (j in 0 until SAMPLES) {
                val src = (j.toLong() * n / SAMPLES).toInt()
                smIdx[m] = smIdx[src]
                smGx[m] = smGx[src]
                smGy[m] = smGy[src]
                m++
            }
            n = m
        }
        smN = n
    }

    /**
     * How far the newest frame has drifted against the frame [k] back, measured straight from the pixels (a few Gauss-Newton steps that
     * start from "no drift"). Something that crept in that time is far off in this comparison and gets no say, so, unlike the sum of the
     * frame-to-frame answers (which a creeper pulls along a little each time, and a big one a lot), this does not pile up an error.
     * @return false when the picture moved more than a pixel: the slow look is not for a moving camera
     */
    private fun drift(k: Int, out: FloatArray): Boolean {
        val older = ring[(cur - k + R) % R]
        val c = ring[cur].d
        var tx = 0.0
        var ty = 0.0
        var measured = false
        for (iter in 0 until 4) {
            // the first steps are lenient, the last ones strict: what is a little off is still used until the fit is close; what is far off
            // (a body that crept) gets no weight at all
            val cut = if (iter == 0) 60.0 else if (iter == 1) 40.0 else if (iter == 2) 30.0 else 24.0
            var a00 = 0.0
            var a01 = 0.0
            var a11 = 0.0
            var b0 = 0.0
            var b1 = 0.0
            var used = 0
            for (j in 0 until smN) {
                val i = smIdx[j]
                val y = i / w
                val x = i - y * w
                val u = (x - tx).toFloat()
                val v = (y - ty).toFloat()
                if (u < 2f || v < 2f || u > w - 3f || v > h - 3f) continue
                val gx = smGx[j]
                val gy = smGy[j]
                val r = (c[i].toInt() and 255) - older.sample(u, v)
                val z = r / cut
                if (z > 1.0 || z < -1.0) continue
                val q = (1.0 - z * z) * (1.0 - z * z)
                a00 += q * gx * gx
                a01 += q * gx * gy
                a11 += q * gy * gy
                b0 += q * gx * r
                b1 += q * gy * r
                used++
            }
            val det = a00 * a11 - a01 * a01
            // too little sharpness to read a shift from: then a shift cannot hurt either
            if (used < 40 || det < 1e-3 * (a00 + a11) * (a00 + a11)) break
            measured = true
            val dx = -(a11 * b0 - a01 * b1) / det
            val dy = -(a00 * b1 - a01 * b0) / det
            tx += dx.coerceIn(-0.6, 0.6)
            ty += dy.coerceIn(-0.6, 0.6)
            if (abs(dx) < 0.004 && abs(dy) < 0.004) break
        }
        if (!measured) {
            out[0] = 0f
            out[1] = 0f
            return true
        }
        if (hypot(tx, ty) > DRIFT_MAX) return false
        out[0] = tx.toFloat()
        out[1] = ty.toFloat()
        return true
    }

    /**
     * Is this blob only a static edge that the laid-over old frame has misplaced? The way the surroundings of the blob (a ring of
     * textured pixels around it, the blob itself left out) moved against the old frame is measured, a few Gauss-Newton steps from "no
     * movement", and then the flagged pixels of the blob are compared again with the old frame moved by that much. When most of them
     * vanish, the blob moved like the ground around it: it was the camera's doing (depth: the near ground moves more than the far wall),
     * not a body's. A thing that moves on its own by less than a third of a pixel more than its surroundings cannot be told apart this
     * way (nor by anything else while the camera is moving); standing still, the slow look sees it.
     */
    private fun explained(box: Box, baseA: Float, rx0: Int, ry0: Int, rx1: Int, ry1: Int): Boolean {
        val c = ring[cur].d
        val pad = max(14, (0.6f * max(box.w, box.h)).toInt())
        val xs = max(rx0 + 2, box.l.toInt() - pad)
        val xe = min(rx1 - 3, box.r.toInt() + pad)
        val ys = max(ry0 + 2, box.t.toInt() - pad)
        val ye = min(ry1 - 3, box.b.toInt() + pad)
        if (xe - xs < 16 || ye - ys < 16) return false
        val bl = box.l.toInt() - 2
        val br = box.r.toInt() + 2
        val bt = box.t.toInt() - 2
        val bb = box.b.toInt() + 2
        var n = 0
        var y = ys
        while (y < ye) {
            var x = xs
            while (x < xe) {
                if (!(x in bl..br && y in bt..bb)) {
                    val i = y * w + x
                    val gx = 0.5f * ((c[i + 1].toInt() and 255) - (c[i - 1].toInt() and 255))
                    val gy = 0.5f * ((c[i + w].toInt() and 255) - (c[i - w].toInt() and 255))
                    if (gx * gx + gy * gy >= 36f && n < locIdx.size) {
                        locIdx[n] = i
                        locGx[n] = gx
                        locGy[n] = gy
                        n++
                    }
                }
                x += 2
            }
            y += 2
        }
        // too little texture around to tell how the surroundings moved
        if (n < 12) return false
        var dx = 0.0
        var dy = 0.0
        var measured = false
        for (iter in 0 until 5) {
            val cut = if (iter < 2) 60.0 else 36.0
            var a00 = 0.0
            var a01 = 0.0
            var a11 = 0.0
            var b0 = 0.0
            var b1 = 0.0
            var used = 0
            for (j in 0 until n) {
                val i = locIdx[j]
                val py = i / w
                val px = i - py * w
                val r = (c[i].toInt() and 255) - sampleWarped(wA, (px - dx).toFloat(), (py - dy).toFloat(), rx0, ry0, rx1, ry1)
                if (r.isNaN()) continue
                val z = r / cut
                if (z > 1.0 || z < -1.0) continue
                val q = (1.0 - z * z) * (1.0 - z * z)
                val gx = locGx[j]
                val gy = locGy[j]
                a00 += q * gx * gx
                a01 += q * gx * gy
                a11 += q * gy * gy
                b0 += q * gx * r
                b1 += q * gy * r
                used++
            }
            val det = a00 * a11 - a01 * a01
            if (used < 10 || det < 1e-3 * (a00 + a11) * (a00 + a11)) break
            measured = true
            val ddx = -(a11 * b0 - a01 * b1) / det
            val ddy = -(a00 * b1 - a01 * b0) / det
            dx += ddx.coerceIn(-1.0, 1.0)
            dy += ddy.coerceIn(-1.0, 1.0)
            if (abs(ddx) < 0.01 && abs(ddy) < 0.01) break
        }
        if (!measured || (abs(dx) < 0.05 && abs(dy) < 0.05)) return false
        // look at the blob again with the old frame moved by what the surroundings moved
        var flagged = 0
        var remain = 0
        for (yy in max(ry0 + 2, box.t.toInt() - 1)..min(ry1 - 3, box.b.toInt() + 1)) {
            for (xx in max(rx0 + 2, box.l.toInt() - 1)..min(rx1 - 3, box.r.toInt() + 1)) {
                val i = yy * w + xx
                if (mask[i].toInt() == 0) continue
                flagged++
                val p = sampleWarped(wA, (xx - dx).toFloat(), (yy - dy).toFloat(), rx0, ry0, rx1, ry1)
                if (p.isNaN()) {
                    remain++
                    continue
                }
                val gx = 0.5f * ((c[i + 1].toInt() and 255) - (c[i - 1].toInt() and 255))
                val gy = 0.5f * ((c[i + w].toInt() and 255) - (c[i - w].toInt() and 255))
                val d = (c[i].toInt() and 255) - p
                if (abs(d) > baseA + 0.3f * (abs(gx) + abs(gy)) * 0.5f) remain++
            }
        }
        return flagged > 0 && remain * 2 < flagged
    }

    /** the laid-over old frame at a fractional place, or NaN when that is outside what was worked out */
    private fun sampleWarped(a: ByteArray, x: Float, y: Float, rx0: Int, ry0: Int, rx1: Int, ry1: Int): Float {
        val ix = floor(x).toInt()
        val iy = floor(y).toInt()
        if (ix < rx0 - 1 || iy < ry0 - 1 || ix + 1 > rx1 || iy + 1 > ry1) return Float.NaN
        val fx = x - ix
        val fy = y - iy
        val q = iy * w + ix
        val a0 = (a[q].toInt() and 255) * (1f - fx) + (a[q + 1].toInt() and 255) * fx
        val a1 = (a[q + w].toInt() and 255) * (1f - fx) + (a[q + w + 1].toInt() and 255) * fx
        return a0 * (1f - fy) + a1 * fy
    }

    /** joins the flagged pixels into bodies: grow by one pixel, then label the 8-connected groups */
    private fun label(x0: Int, y0: Int, x1: Int, y1: Int, minArea: Int, bandArea: Int, minMean: Float): List<Det> {
        java.util.Arrays.fill(tmp, 0)
        for (y in y0 until y1) {
            val row = y * w
            for (x in x0 until x1) {
                if (mask[row + x].toInt() == 0) continue
                for (j in -1..1) for (k in -1..1) tmp[row + x + j * w + k] = 1
            }
        }
        val maxArea = (0.003f * w * h).toInt()
        val out = ArrayList<Det>()
        for (y in y0 - 1 until y1 + 1) {
            for (x in x0 - 1 until x1 + 1) {
                val seed = y * w + x
                if (tmp[seed].toInt() != 1) continue
                var sp = 0
                stack[sp++] = seed
                tmp[seed] = 2
                var minX = Int.MAX_VALUE
                var maxX = -1
                var minY = Int.MAX_VALUE
                var maxY = -1
                var area = 0
                var sw = 0f
                var sxw = 0f
                var syw = 0f
                while (sp > 0) {
                    val i = stack[--sp]
                    val py = i / w
                    val px = i - py * w
                    if (mask[i].toInt() != 0) {
                        area++
                        val wgt = (str[i].toInt() and 255).toFloat()
                        sw += wgt
                        sxw += wgt * px
                        syw += wgt * py
                        if (px < minX) minX = px
                        if (px > maxX) maxX = px
                        if (py < minY) minY = py
                        if (py > maxY) maxY = py
                    }
                    for (j in -1..1) for (k in -1..1) {
                        val nx = px + k
                        val ny = py + j
                        if (nx < 1 || ny < 1 || nx >= w - 1 || ny >= h - 1) continue
                        val ni = ny * w + nx
                        if (tmp[ni].toInt() == 1) {
                            tmp[ni] = 2
                            stack[sp++] = ni
                        }
                    }
                }
                if (area < minArea || area > maxArea || sw <= 0f) continue
                val bw = (maxX - minX + 1).toFloat()
                val bh = (maxY - minY + 1).toFloat()
                val cx = sxw / sw + 0.5f
                val cy = syw / sw + 0.5f
                // a walking camera: the rim of the picture (where the flow model is off the most, and new things come into view) takes
                // only bodies of some size
                if (area < bandArea && (cx < BAND_X * w || cx > (1f - BAND_X) * w || cy < BAND_TOP * h || cy > (1f - BAND_BOTTOM) * h)) continue
                val meanS = (sw / area) / 32f
                // a walking camera: the alignment is uncertain, so a blob has to clearly exceed its thresholds, not just clear them
                if (meanS < minMean) continue
                // a lone pixel with no support around it has to stand out clearly; noise tails only just clear the threshold
                if (area == 1 && meanS < 1.3f) continue
                val score = (0.25f + 0.30f * min(1f, area / 6f) + 0.45f * min(1f, (meanS - 1f) / 2f)).coerceIn(0.2f, 1f)
                out.add(Det(Box.ofCenter(cx, cy, max(1f, bw), max(1f, bh)), score, Kind.MOTION))
            }
        }
        out.sortByDescending { it.score }
        return if (out.size > 24) out.subList(0, 24).toList() else out
    }

    /** newest minus the older frame laid over it (the old frame shifted by what the camera did); signed, clipped to +-127 */
    private fun warpDiff(newest: Gray, older: Gray, tx: Float, ty: Float, s: Float, nSteps: Int, out: ByteArray, warped: ByteArray, x0: Int, y0: Int, x1: Int, y1: Int) {
        val cx = w / 2f
        val cy = h / 2f
        val inv = 1f / (1f + s)
        // where the flow bends (a model of the walking camera) the tiles are small, so that the offset at a tile's middle is right for all of it
        val tile = if (nSteps > 0) TILE_MODEL else T
        val c = newest.d
        val p = older.d
        var ya = y0
        while (ya < y1) {
            val yb = min(y1, ya + tile)
            var xa = x0
            while (xa < x1) {
                val xb = min(x1, xa + tile)
                // where the content of this tile was in the older frame, measured at the tile's middle
                val xm = (xa + xb) * 0.5f
                val ym = (ya + yb) * 0.5f
                val ox: Float
                val oy: Float
                if (nSteps == 0) {
                    ox = (cx + (xm - cx - tx) * inv) - xm
                    oy = (cy + (ym - cy - ty) * inv) - ym
                } else {
                    backTo(nSteps, xm, ym)
                    ox = backX
                    oy = backY
                }
                var ix = floor(ox).toInt()
                var iy = floor(oy).toInt()
                var fxq = ((ox - ix) * 256f).toInt().coerceIn(0, 256)
                var fyq = ((oy - iy) * 256f).toInt().coerceIn(0, 256)
                // within a sixty-fourth of a pixel of the pixel grid (a camera that stands still): no interpolation, which neither blurs
                // the old frame nor costs time
                if (fxq <= SNAP) fxq = 0 else if (fxq >= 256 - SNAP) {
                    fxq = 0
                    ix++
                }
                if (fyq <= SNAP) fyq = 0 else if (fyq >= 256 - SNAP) {
                    fyq = 0
                    iy++
                }
                val inside = xa + ix >= 0 && xb + ix + 1 < w && ya + iy >= 0 && yb + iy + 1 < h
                if (fxq == 0 && fyq == 0 && inside) {
                    for (y in ya until yb) {
                        val row = y * w
                        val qrow = (y + iy) * w + ix
                        for (x in xa until xb) {
                            val i = row + x
                            val pb = p[qrow + x]
                            warped[i] = pb
                            val d = (c[i].toInt() and 255) - (pb.toInt() and 255)
                            out[i] = (if (d > 127) 127 else if (d < -127) -127 else d).toByte()
                        }
                    }
                } else {
                    val w00 = (256 - fxq) * (256 - fyq)
                    val w01 = fxq * (256 - fyq)
                    val w10 = (256 - fxq) * fyq
                    val w11 = fxq * fyq
                    val moreX = if (fxq > 0) 1 else 0
                    val moreY = if (fyq > 0) 1 else 0
                    for (y in ya until yb) {
                        val row = y * w
                        for (x in xa until xb) {
                            val i = row + x
                            val pv: Int
                            if (inside) {
                                val q = (y + iy) * w + x + ix
                                pv = ((p[q].toInt() and 255) * w00 + (p[q + 1].toInt() and 255) * w01 +
                                    (p[q + w].toInt() and 255) * w10 + (p[q + w + 1].toInt() and 255) * w11 + 32768) shr 16
                            } else {
                                val sx = x + ix
                                val sy = y + iy
                                if (sx < 0 || sy < 0 || sx + moreX > w - 1 || sy + moreY > h - 1) {
                                    // the strip that the camera has just brought in at the edge: the older frame has nothing to compare
                                    // with there, so nothing is said about it
                                    warped[i] = c[i]
                                    out[i] = 0
                                    continue
                                }
                                pv = (older.at(sx, sy) * w00 + older.at(sx + 1, sy) * w01 +
                                    older.at(sx, sy + 1) * w10 + older.at(sx + 1, sy + 1) * w11 + 32768) shr 16
                            }
                            warped[i] = pv.toByte()
                            val d = (c[i].toInt() and 255) - pv
                            out[i] = (if (d > 127) 127 else if (d < -127) -127 else d).toByte()
                        }
                    }
                }
                xa = xb
            }
            ya = yb
        }
    }

    /**
     * Where the richer flow model is used: how well the old frame lies over the new one at the static edges, part by part of the picture.
     * For the edges of the picture that are in both frames (so the smaller of the two sharpnesses is high) the leftover relative to the
     * sharpness says how far off the alignment is there; the 95th percentile of it is kept for each part. The edges of a screen are
     * where a flow model is off first, and a thin bright line is where a small misalignment shows most.
     */
    private fun measureLeftOver(x0: Int, y0: Int, x1: Int, y1: Int, fitMad: Float) {
        val c = ring[cur].d
        java.util.Arrays.fill(cellHist, 0)
        var y = y0 + 1
        while (y < y1 - 1) {
            val cellRow = (y * CY / h) * CX
            val row = y * w
            var x = x0 + 1
            while (x < x1 - 1) {
                val i = row + x
                val gC = grad(c, i)
                val shC = sharp(c, i, gC)
                if (shC >= LO_SHARP) {
                    val shW = sharp(wA, i, grad(wA, i))
                    val sh = if (shC < shW) shC else shW
                    if (sh >= LO_SHARP) {
                        val d = dA[i].toInt()
                        val r = (if (d < 0) -d else d) / sh
                        cellHist[(cellRow + x * CX / w) * CB + min(CB - 1, (r / LO_BIN).toInt())]++
                    }
                }
                x += 3
            }
            y += 2
        }
        for (gy in 0 until CY) {
            for (gx in 0 until CX) {
                var total = 0
                val own = (gy * CX + gx) * CB
                for (b in 0 until CB) total += cellHist[own + b]
                var base = -1
                if (total >= LO_OWN) {
                    base = own
                    java.util.Arrays.fill(cellAcc, 0)
                    for (b in 0 until CB) cellAcc[b] = cellHist[own + b]
                } else {
                    // too few sharp edges in this part alone: together with the parts next to it
                    java.util.Arrays.fill(cellAcc, 0)
                    total = 0
                    for (dy in -1..1) {
                        val yy = gy + dy
                        if (yy < 0 || yy >= CY) continue
                        for (dx in -1..1) {
                            val xx = gx + dx
                            if (xx < 0 || xx >= CX) continue
                            val nb = (yy * CX + xx) * CB
                            for (b in 0 until CB) {
                                cellAcc[b] += cellHist[nb + b]
                                total += cellHist[nb + b]
                            }
                        }
                    }
                    if (total >= LO_NEAR) base = 0
                }
                var v = LO_DEFAULT
                if (base >= 0) {
                    var acc = 0
                    var b = 0
                    while (b < CB - 1) {
                        acc += cellAcc[b]
                        if (acc * 100 >= total * 95) break
                        b++
                    }
                    v = LO_BIN * (b + 0.5f)
                }
                // where there are too few sharp edges to measure it (or it is measured low by chance), what is expected from how far the
                // picture is from moving as one: the model is nearly right in the middle and off the most at the edges
                val fx = (gx + 0.5f) / CX * 2f - 1f
                val fy = (gy + 0.5f) / CY * 2f - 1f
                val prior = fitMad * (PRIOR_C + PRIOR_E * 0.5f * (fx * fx + fy * fy))
                cellMad[gy * CX + gx] = min(LO_MAX, max(v, prior))
            }
        }
    }

    /**
     * How sharp the picture is at pixel [i] in the way that matters for the alignment: the average step across the pixel on both axes
     * ([g], the same as [grad]), or half the biggest step to a neighbour when that is more (a thin bright line has no step across its
     * middle pixel, but a small misalignment moves all of it).
     */
    private fun sharp(d: ByteArray, i: Int, g: Float): Float {
        val v = d[i].toInt() and 255
        val a = abs(v - (d[i - 1].toInt() and 255))
        val b = abs(v - (d[i + 1].toInt() and 255))
        val c = abs(v - (d[i - w].toInt() and 255))
        val e = abs(v - (d[i + w].toInt() and 255))
        val m = 0.5f * max(max(a, b), max(c, e))
        return if (m > g) m else g
    }

    /**
     * Where the content of the newest frame at (x, y) was [n] frames ago, as an offset from (x, y) left in [backX], [backY]: the steps of
     * the flow model laid one after the other, each read at the place the one before it ended up.
     */
    private fun backTo(n: Int, x: Float, y: Float) {
        val hw = w / 2.0
        val hh = h / 2.0
        var px = x.toDouble()
        var py = y.toDouble()
        for (k in 1..n) {
            val p = steps[k]
            val fx = (px - hw) / hw
            val fy = (py - hh) / hh
            val du = flowU(p, fx, fy)
            val dv = flowV(p, fx, fy)
            px -= du
            py -= dv
        }
        backX = (px - x).toFloat()
        backY = (py - y).toFloat()
    }

    /** how sharp the picture is at pixel [i]: average step to the neighbours on both axes */
    private fun grad(d: ByteArray, i: Int): Float {
        val gx = abs((d[i + 1].toInt() and 255) - (d[i - 1].toInt() and 255))
        val gy = abs((d[i + w].toInt() and 255) - (d[i - w].toInt() and 255))
        return (gx + gy) * 0.5f
    }

    /**
     * the noise of a difference image: 1.4826 x the median of the absolute values. A big search area is sampled (every third pixel of
     * every second row), which is plenty for a median and saves most of the time.
     */
    private fun noise(d: ByteArray, x0: Int, y0: Int, x1: Int, y1: Int): Float {
        java.util.Arrays.fill(hist, 0)
        var n = 0
        val sparse = (x1 - x0).toLong() * (y1 - y0) > 40_000L
        val sx = if (sparse) 3 else 1
        val sy = if (sparse) 2 else 1
        var y = y0
        while (y < y1) {
            val row = y * w
            var x = x0
            while (x < x1) {
                val v = d[row + x].toInt()
                hist[if (v < 0) -v else v]++
                n++
                x += sx
            }
            y += sy
        }
        var acc = 0
        var m = 0
        while (m < 127) {
            acc += hist[m]
            if (acc * 2 >= n) break
            m++
        }
        return max(1f, 1.4826f * m)
    }

    companion object {
        /** the frames kept: the newest and the older ones the slow look goes back to */
        private const val R = 25

        /** the farthest the slow look goes back (frames) */
        const val MAXLOOK = R - 1

        /** the slow look needs the camera to have been still at least this many frames */
        private const val MINLOOK = 8

        /** "still", as far as the movements added up say (pixels, zoom): a rough gate, the real drift is measured */
        private const val STILL_PX = 4.0f
        private const val STILL_S = 0.01f

        /** the number of sharp pixels the drift is read from */
        private const val SAMPLES = 4000

        /** the slow look is used only when the measured drift over the look is smaller than this (pixels) */
        private const val DRIFT_MAX = 1.0f

        /** the edge allowance of the slow look: share of the local sharpness that is not counted as a movement */
        private const val SLOW_EDGE = 0.12f

        /** a camera fit that leaves more than this (pixels) over, or a zoom of more than this per frame: the richer flow model is fitted */
        private const val FIT_MAD = 0.4f
        private const val FIT_ZOOM = 0.002f

        /** the number of pixels the richer flow model is fitted on */
        private const val FIT_MAX = 3000

        /** the number of numbers of the flow model (six for the way to the right, six for the way down) */
        private const val NP = 12

        /**
         * Where the richer flow model is used, a static edge is expected to be off by [e] pixels (the 90th percentile of what the model
         * leaves over in that part of the picture), so a pixel next to an edge of sharpness g has to differ by (A0 + A1 e) g from the
         * frame before, and by (B0 + B1 e k) g from the frame k back, before it counts as new.
         */
        private const val MAP_A0 = 0.12f
        private const val MAP_A1 = 0.5f
        private const val MAP_B0 = 0.3f
        private const val MAP_B1 = 1.0f

        /** while the camera walks or runs a blob has to exceed its thresholds by this factor on average (a mover on a plain background does by far; edges that are just off do not) */
        private const val WALK_MEAN = 1.8f

        /** the rim rule below is for a walking or running camera: the picture zooms by more than this per frame, or what the shift-and-zoom fit leaves over is more than this (pixels) */
        private const val RIM_ZOOM = 0.0025f
        private const val RIM_MAD = 0.5f

        /** with the richer flow model: in the rim of the picture (left and right, top, bottom: shares of the size) only blobs of this many pixels count */
        private const val BAND_AREA = 6
        private const val BAND_X = 0.045f
        private const val BAND_TOP = 0.03f
        private const val BAND_BOTTOM = 0.06f

        /** the picture is divided into CX x CY parts to see where the flow model is off; the leftovers are counted in CB steps */
        private const val CX = 12
        private const val CY = 9
        private const val CB = 60
        private const val LO_BIN = 0.04f

        /** only edges at least this sharp are looked at; a part of the picture with at least LO_OWN of them is judged alone, with LO_NEAR with its neighbours */
        private const val LO_SHARP = 14f
        private const val LO_OWN = 40
        private const val LO_NEAR = 24

        /** what is assumed where there are no sharp edges at all (a stray alarm needs an edge), and the most that is ever assumed */
        private const val LO_DEFAULT = 0.12f
        private const val LO_MAX = 2.0f

        /** the misalignment expected at the middle and at the corners of the picture, as shares of what the plain shift-and-zoom fit leaves over */
        private const val PRIOR_C = 0.10f
        private const val PRIOR_E = 0.55f

        /** a camera fit that leaves more than this (pixels) over: the blobs are checked against the movement of their surroundings */
        private const val TOL_MAD = 0.3f

        /** the alignment is worked out per tile of this many pixels */
        private const val T = 16
        private const val TILE_MODEL = 8

        /** closer than this (in 256ths of a pixel) to the pixel grid counts as on it */
        private const val SNAP = 4
    }
}
