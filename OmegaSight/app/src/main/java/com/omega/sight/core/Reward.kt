package com.omega.sight.core

import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.tanh

/**
 * The optional smart reward system (off until the owner switches it on): it learns, from what actually worked, which kind of thing
 * is worth aiming at first, and it only changes the ORDER in which the followed things are preferred. It never removes a target and
 * never makes the app see anything new: a small, big, slow, fast, near or far thing is still found and still aimed at when it is
 * the best there is.
 *
 * What counts as "worked" (nothing here knows whether a shot killed anything: the game's own numbers are never read):
 *  - a WIN: a followed thing stayed under the crosshair for a moment (0.3 s), whoever put the crosshair there, the owner's own
 *    thumb or the app. If it then disappears while it was still under the crosshair, that counts double (it looks like it was hit);
 *  - a LOSS: the app itself chased a thing for more than a second and the crosshair never stayed on it (or the chase safety net
 *    had to stop the chase).
 *
 * The model is a plain choice model (a conditional logit): every event says "among the things in view, this was the one that
 * worked" (a loss says the opposite). Its inputs are only what a thing LOOKS like (kind, size, shape, red glow, own speed, a head
 * found on it...), never where it is: it learns the look of what works, not "what is near the crosshair" (the picker already knows
 * about distance). Out comes a small bonus per thing, centred over the things in view and bounded to +-[MAX_BONUS] times the
 * owner's strength setting, which the picker adds to its own score. Until [MIN_EVENTS] events taught something the bonus is nil.
 *
 * Everything stays in the app's own folder: no network, none of the owner's training files or pictures are read.
 */
class Reward {
    /** what one call of [observe] saw happen; the strongest one of the frame */
    enum class Outcome { NONE, LOSS, WIN, STRONG_WIN }

    private val w = FloatArray(F)
    private val scratch = FloatArray(F)

    /** events that taught something (a win or a loss with at least two things in view) */
    var events = 0
        private set

    /** things that stayed under the crosshair (counted even when nothing else was in view) */
    var wins = 0
        private set

    /** chases that did not end on the target */
    var losses = 0
        private set

    /** wins that disappeared while still under the crosshair */
    var vanished = 0
        private set

    val ready: Boolean get() = events >= MIN_EVENTS

    fun reset() {
        java.util.Arrays.fill(w, 0f)
        events = 0
        wins = 0
        losses = 0
        vanished = 0
        dropWatch()
    }

    /** forget what is being watched at this moment (the tracks were reset, the game went away); what was learnt stays */
    fun dropWatch() {
        seen.clear()
        endEpisode(false, learn = false)
    }

    // ------------------------------------------------------------------ the look of a thing

    /** what a thing looks like, as numbers of about the same size. Nothing about where it is. */
    fun features(t: Track, frameH: Float, out: FloatArray = FloatArray(F)): FloatArray {
        java.util.Arrays.fill(out, 0f)
        val fh = max(frameH, 1f)
        when (t.kind) {
            Kind.HEAD -> out[0] = 1f
            Kind.GLOW -> out[1] = 1f
            Kind.BODY -> out[2] = 1f
            Kind.MOTION -> out[3] = 1f
        }
        val h = max(t.box.h, 1f)
        val wd = max(t.box.w, 1f)
        sizeBumps(h / fh, out, I_SIZE)
        out[I_ASPECT] = (ln(wd / h) / 0.7f).coerceIn(-2f, 2f)
        out[I_GLOW] = min(t.glowSeen, 3) / 3f
        out[I_HEAD] = if (t.head != null) 1f else 0f
        val v = hypot(t.vx, t.vy) / fh
        out[I_SPEED] = min(2f, ln(1f + 3f * v))
        out[I_MODEL] = if (t.viaModel) 1f else 0f
        out[I_AGE] = min(t.hits, 20) / 20f
        return out
    }

    /**
     * The size of a thing (its height as a share of the picture's height) as four soft buckets, tiny / small / medium / large
     * (about 3%, 8%, 22% and 64% of the height): a bump of each, so the learner can like any one size band, not only "bigger" or
     * "smaller", and learns it fast because the buckets do not depend on each other.
     */
    private fun sizeBumps(share: Float, out: FloatArray, at: Int) {
        val s = ((ln(max(share, 1e-4f)) + 3f) / 1.5f).coerceIn(-2f, 3f)
        for (k in 0 until SIZES) {
            val d = (s - SIZE_AT[k]) / 0.45f
            out[at + k] = exp(-0.5f * d * d)
        }
    }

    private fun dot(x: FloatArray): Float {
        var s = 0f
        for (j in 0 until F) s += w[j] * x[j]
        return s
    }

    // ------------------------------------------------------------------ the bonus the picker adds

    /**
     * A bonus for each of the [tracks] (by id), to be added to the picker's score; null when there is nothing to say (switched off by
     * a zero strength, not enough learnt yet, or fewer than two things to choose between).
     */
    fun bonuses(tracks: List<Track>, strength: Float, frameH: Float): Map<Int, Float>? {
        if (!ready || strength <= 0.001f || tracks.size < 2) return null
        val u = FloatArray(tracks.size)
        var mean = 0f
        for ((i, t) in tracks.withIndex()) {
            u[i] = dot(features(t, frameH, scratch))
            mean += u[i]
        }
        mean /= tracks.size
        val k = MAX_BONUS * strength.coerceIn(0f, 1f)
        val out = HashMap<Int, Float>(tracks.size * 2)
        for ((i, t) in tracks.withIndex()) out[t.id] = k * tanh((u[i] - mean) / SCALE)
        return out
    }

    // ------------------------------------------------------------------ watching what works

    private class Seen {
        /** seconds under the crosshair during this stay */
        var on = 0f

        /** seconds since it was last under the crosshair */
        var off = 0f
        var won = false

        /** it has been away from the crosshair at some time: a thing that was under the crosshair from its very first frame (a part of the
         *  screen itself, a red dot sight) did not "arrive" there, so it is no success */
        var arrived = false

        /** what it looked like when it was held, kept for the case that it disappears */
        var x: FloatArray? = null
    }

    private val seen = HashMap<Int, Seen>()

    // the app's own chase of one target, and what the picture looked like when it was chosen
    private var epId = -1
    private var epCands = ArrayList<FloatArray>()
    private var epChosen = -1
    private var epActive = 0f
    private var epIdle = 0f
    private var epWon = false

    /**
     * Call once per frame, with the followed things of that frame.
     * @param pick what the picker chose (null = nothing)
     * @param aimActive the finger was told to move toward the pick in this frame, and the camera mapping is known (a chase that cannot
     *   work yet says nothing about the target)
     * @param tripped the chase safety net stopped a chase in this frame (same condition)
     */
    fun observe(tracks: List<Track>, pick: Pick?, cross: Vec2, frameH: Float, aimActive: Boolean, tripped: Boolean, dt: Float): Outcome {
        val d = dt.coerceIn(0.001f, 0.25f)
        val fh = max(frameH, 1f)
        var out = Outcome.NONE
        val live = HashSet<Int>(tracks.size * 2)

        // 1. who is under the crosshair, and for how long
        for (tr in tracks) {
            live.add(tr.id)
            val s = seen.getOrPut(tr.id) { Seen() }
            if (onCrosshair(tr, cross, fh)) {
                s.on += d
                s.off = 0f
            } else {
                s.off += d
                if (hypot(tr.box.cx - cross.x, tr.box.cy - cross.y) > AWAY * fh) s.arrived = true
                if (s.off > REARM) {
                    s.on = 0f
                    s.won = false
                    s.arrived = true
                }
            }
            if (!s.won && s.arrived && s.on >= HOLD) {
                s.won = true
                s.x = features(tr, fh, FloatArray(F))
                wins++
                learnAmong(tracks, tr.id, 1f, 1f, fh)
                out = stronger(out, Outcome.WIN)
            }
        }

        // 2. things that are gone: one that disappears while it was held under the crosshair looks like it was hit
        val it = seen.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.key in live) continue
            val s = e.value
            val x = s.x
            if (s.won && s.off < GONE_WITHIN && x != null) {
                vanished++
                val c = ArrayList<FloatArray>(tracks.size + 1)
                c.add(x)
                for (t in tracks) c.add(features(t, fh, FloatArray(F)))
                learnFeatures(c, 0, 1f, STRONG_WEIGHT)
                out = stronger(out, Outcome.STRONG_WIN)
            }
            it.remove()
        }

        // 3. the app's own chase
        if (tripped) {
            out = stronger(out, endEpisode(true))
        } else if (aimActive && pick != null) {
            if (pick.track.id != epId) {
                out = stronger(out, endEpisode(false))
                startEpisode(pick.track, tracks, fh)
            }
            epActive += d
            epIdle = 0f
            if (seen[pick.track.id]?.won == true) epWon = true
        } else if (epId >= 0) {
            epIdle += d
            if (epIdle > IDLE_END) out = stronger(out, endEpisode(false))
        }
        return out
    }

    private fun stronger(a: Outcome, b: Outcome) = if (b.ordinal > a.ordinal) b else a

    private fun onCrosshair(t: Track, cross: Vec2, fh: Float): Boolean {
        if (t.box.inflated(1.2f).contains(cross.x, cross.y)) return true
        return hypot(t.box.cx - cross.x, t.box.cy - cross.y) < 0.04f * fh
    }

    private fun startEpisode(chosen: Track, tracks: List<Track>, fh: Float) {
        epCands = ArrayList(tracks.size)
        epChosen = -1
        for ((i, t) in tracks.withIndex()) {
            epCands.add(features(t, fh, FloatArray(F)))
            if (t.id == chosen.id) epChosen = i
        }
        epId = chosen.id
        epActive = 0f
        epIdle = 0f
        epWon = seen[chosen.id]?.won == true
    }

    private fun endEpisode(forced: Boolean, learn: Boolean = true): Outcome {
        var o = Outcome.NONE
        if (learn && epId >= 0 && !epWon && (forced || epActive >= LOSS_SECS)) {
            losses++
            learnFeatures(epCands, epChosen, -1f, LOSS_WEIGHT)
            o = Outcome.LOSS
        }
        epId = -1
        epCands = ArrayList()
        epChosen = -1
        epActive = 0f
        epIdle = 0f
        epWon = false
        return o
    }

    // ------------------------------------------------------------------ learning

    private fun learnAmong(tracks: List<Track>, chosenId: Int, sign: Float, weight: Float, fh: Float) {
        if (tracks.size < 2) return
        val c = ArrayList<FloatArray>(tracks.size)
        var at = -1
        for ((i, t) in tracks.withIndex()) {
            c.add(features(t, fh, FloatArray(F)))
            if (t.id == chosenId) at = i
        }
        learnFeatures(c, at, sign, weight)
    }

    /**
     * One step of the choice model: [chosen] is the one that worked (sign +1) or the one that did not (sign -1) among [cands]. False
     * when there was nothing to choose between, so nothing could be learnt.
     */
    fun learnFeatures(cands: List<FloatArray>, chosen: Int, sign: Float, weight: Float): Boolean {
        val m = cands.size
        if (m < 2 || chosen < 0 || chosen >= m) return false
        val p = FloatArray(m)
        var top = -1e9f
        for (i in 0 until m) {
            p[i] = dot(cands[i])
            if (p[i] > top) top = p[i]
        }
        var z = 0f
        for (i in 0 until m) {
            p[i] = exp(p[i] - top)
            z += p[i]
        }
        val lr = max(LR_MIN, LR0 / (1f + 0.04f * events)) * weight
        for (j in 0 until F) {
            var ex = 0f
            for (i in 0 until m) ex += p[i] / z * cands[i][j]
            val g = sign * (cands[chosen][j] - ex)
            w[j] = ((1f - lr * L2) * w[j] + lr * g).coerceIn(-W_MAX, W_MAX)
        }
        events++
        return true
    }

    // ------------------------------------------------------------------ what it learnt, in words

    /** a short sentence for the owner: what the learner leans to (Egyptian Arabic) */
    fun describe(): String {
        if (events < 3) return "لسه مفيش ميل واضح"
        val parts = ArrayList<String>()
        val kinds = floatArrayOf(w[0], w[1], w[2], w[3])
        val names = arrayOf("الرأس", "الوهج الأحمر", "الجسم", "الحركة بس")
        val mean = kinds.average().toFloat()
        var hi = 0
        var lo = 0
        for (i in 1..3) {
            if (kinds[i] > kinds[hi]) hi = i
            if (kinds[i] < kinds[lo]) lo = i
        }
        if (kinds[hi] - mean > 0.3f) parts.add("بيقدّم " + names[hi])
        if (mean - kinds[lo] > 0.3f) parts.add("بيأخّر " + names[lo])
        // the size it likes: small (4% of the picture's height), medium (12%), large (30%)
        val sizes = floatArrayOf(0.04f, 0.12f, 0.30f)
        val u = FloatArray(3)
        val bump = FloatArray(SIZES)
        for (i in 0 until 3) {
            sizeBumps(sizes[i], bump, 0)
            var x = 0f
            for (k in 0 until SIZES) x += w[I_SIZE + k] * bump[k]
            u[i] = x
        }
        var best = 0
        var low = 0
        for (i in 1 until 3) {
            if (u[i] > u[best]) best = i
            if (u[i] < u[low]) low = i
        }
        if (u[best] - u[low] > 0.35f) parts.add("بيميل للحجم " + arrayOf("الصغير", "المتوسط", "الكبير")[best])
        if (w[I_GLOW] > 0.4f) parts.add("اللي عليه وهج")
        if (w[I_SPEED] > 0.4f) parts.add("اللي بيتحرك") else if (w[I_SPEED] < -0.4f) parts.add("اللي واقف")
        return if (parts.isEmpty()) "لسه مفيش ميل واضح" else parts.joinToString(" · ")
    }

    // ------------------------------------------------------------------ remembering

    /** one short line for the app's own preferences file */
    fun encode(): String {
        val sb = StringBuilder("R1;")
        sb.append(events).append(';').append(wins).append(';').append(losses).append(';').append(vanished).append(';')
        for (j in 0 until F) {
            if (j > 0) sb.append(',')
            sb.append(String.format(Locale.US, "%.4f", w[j]))
        }
        return sb.toString()
    }

    companion object {
        private const val SIZES = 4
        private val SIZE_AT = floatArrayOf(-0.4f, 0.3f, 1.0f, 1.7f)
        private const val I_SIZE = 4
        private const val I_ASPECT = I_SIZE + SIZES
        private const val I_GLOW = I_ASPECT + 1
        private const val I_HEAD = I_GLOW + 1
        private const val I_SPEED = I_HEAD + 1
        private const val I_MODEL = I_SPEED + 1
        private const val I_AGE = I_MODEL + 1

        /** the number of look features, see [features]: 4 kinds, 4 size buckets, and 6 more */
        const val F = I_AGE + 1

        /** how long a thing has to stay under the crosshair to count as a win (s) */
        const val HOLD = 0.3f

        /** a thing that has left the crosshair for this long has to be held again to count again (s) */
        const val REARM = 1.5f

        /** a thing counts as having been away from the crosshair when it was this far from it (share of the picture's height) */
        private const val AWAY = 0.08f

        /** a thing that disappears within this time of having been under the crosshair counts double (s) */
        const val GONE_WITHIN = 0.25f

        /** the app has chased one thing this long without the crosshair staying on it: a loss (s) */
        const val LOSS_SECS = 1.2f

        /** a chase that has not moved the finger for this long is over (s) */
        const val IDLE_END = 0.6f

        /** the bonus is nil until this many events taught something */
        const val MIN_EVENTS = 12

        /** the largest bonus, in the picker's score units (a near-or-far difference of a quarter of the picture height is about 0.5) */
        const val MAX_BONUS = 0.25f
        private const val SCALE = 1.0f
        private const val LR0 = 0.5f
        private const val LR_MIN = 0.05f
        private const val L2 = 0.05f
        private const val W_MAX = 3f
        private const val LOSS_WEIGHT = 0.5f
        private const val STRONG_WEIGHT = 1.0f

        /** the other way round of [encode]; null for anything that is not a state this version wrote */
        fun decode(s: String?): Reward? {
            if (s == null) return null
            val p = s.split(';')
            if (p.size != 6 || p[0] != "R1") return null
            return try {
                val r = Reward()
                r.events = p[1].toInt()
                r.wins = p[2].toInt()
                r.losses = p[3].toInt()
                r.vanished = p[4].toInt()
                if (r.events < 0 || r.wins < 0 || r.losses < 0 || r.vanished < 0) return null
                if (r.events > 10_000_000 || r.wins > 10_000_000 || r.losses > 10_000_000 || r.vanished > 10_000_000) return null
                val v = p[5].split(',')
                if (v.size != F) return null
                for (j in 0 until F) {
                    val x = v[j].toFloat()
                    if (x.isNaN() || x.isInfinite() || abs(x) > W_MAX) return null
                    r.w[j] = x
                }
                r
            } catch (_: NumberFormatException) {
                null
            }
        }
    }
}
