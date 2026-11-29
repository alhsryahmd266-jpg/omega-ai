package com.omega.sight

import com.omega.sight.core.*
import java.util.Random
import kotlin.math.abs
import kotlin.math.max

/**
 * The optional smart reward system: off by default, learns only from what worked (a thing that stayed under the crosshair, a chase
 * that did not end on its target), prefers the looks that worked by a small bounded amount, never removes a target, never looks at
 * where a thing is, and remembers what it learnt in one short line.
 */
object RewardTests {
    private const val H = 86f
    private const val W = 192f
    private val cross = Vec2(W / 2f, H / 2f)
    private const val DT = 1f / 30f

    private fun track(id: Int, kind: Kind, cx: Float, cy: Float, h: Float, aspect: Float = 1f, hits: Int = 10, glow: Int = 0, vx: Float = 0f): Track {
        val t = Track(id, Box.ofCenter(cx, cy, h * aspect, h), kind, 0.8f)
        t.hits = hits
        t.glowSeen = glow
        t.vx = vx
        return t
    }

    private fun place(t: Track, x: Float, y: Float) {
        t.box = Box.ofCenter(x, y, t.box.w, t.box.h)
    }

    /** the thing was away from the crosshair for a moment and then comes onto it (a success has to be an arrival) */
    private fun arrive(r: Reward, list: List<Track>, t: Track) {
        place(t, 150f, 60f)
        for (f in 0 until 3) r.observe(list, null, cross, H, false, false, DT)
        place(t, cross.x, cross.y)
    }

    fun run() {
        defaults()
        features()
        learnsALook()
        learnsASize()
        bounded()
        neverOutweighsDistance()
        ignoresPlace()
        persistence()
        holdsAndWins()
        vanishing()
        chases()
        robustness()
    }

    private fun defaults() {
        val t = Tuning()
        T.check("reward: off until the owner switches it on", !t.reward)
        T.check("reward: the strength setting is a share between 0 and 1", t.rewardStrength in 0f..1f)
        // without a bonus (or with an empty one) the picker chooses exactly as before
        val a = track(1, Kind.BODY, 60f, 40f, 30f)
        val b = track(2, Kind.MOTION, 150f, 50f, 10f)
        val p0 = TargetPicker().pick(listOf(a, b), cross, H, t, 0.05f)
        val p1 = TargetPicker().pick(listOf(a, b), cross, H, t, 0.05f, null)
        val p2 = TargetPicker().pick(listOf(a, b), cross, H, t, 0.05f, emptyMap())
        T.check("reward: no bonus = the same pick", p0?.track?.id == p1?.track?.id && p1?.track?.id == p2?.track?.id)
        T.check("reward: a fresh learner has nothing to say", Reward().bonuses(listOf(a, b), 1f, H) == null)
        T.check("reward: a fresh learner says it has not learnt a leaning", Reward().describe().contains("لسه"))
    }

    private fun features() {
        val r = Reward()
        val weird = listOf(
            track(1, Kind.GLOW, 0f, 0f, 0f),
            track(2, Kind.BODY, 5f, 5f, 1e6f, aspect = 1e-6f),
            track(3, Kind.MOTION, 5f, 5f, 0.001f, aspect = 1e6f, hits = -5, glow = 99, vx = 900f),
            track(4, Kind.HEAD, 5f, 5f, 40f, hits = 1000),
        )
        var ok = true
        for (t in weird) for (fh in floatArrayOf(86f, 0f, -3f, 1e6f)) {
            val x = r.features(t, fh)
            for (v in x) if (v.isNaN() || v.isInfinite() || abs(v) > 2.01f) ok = false
        }
        T.check("reward: the look numbers are finite and small for any box", ok)
        val a = r.features(track(1, Kind.GLOW, 10f, 10f, 8f, glow = 3), H)
        val b = r.features(track(1, Kind.GLOW, 150f, 70f, 8f, glow = 3), H)
        T.check("reward: the same look at another place gives the same numbers", a.contentEquals(b))
    }

    /** A learner that has seen [n] events in which [pick] was the one that worked among the three looks below. */
    private fun trained(n: Int, pick: Int, seed: Long = 1): Reward {
        val r = Reward()
        val rnd = Random(seed)
        for (e in 0 until n) {
            val cands = ArrayList<FloatArray>()
            val looks = listOf(
                track(1, Kind.GLOW, 0f, 0f, 8f, glow = 3),
                track(2, Kind.MOTION, 0f, 0f, 8f),
                track(3, Kind.BODY, 0f, 0f, 26f, aspect = 0.45f),
            ).shuffled(rnd)
            var at = -1
            for ((i, t) in looks.withIndex()) {
                cands.add(r.features(t, H))
                if (t.id == pick) at = i
            }
            r.learnFeatures(cands, at, 1f, 1f)
        }
        return r
    }

    private fun learnsALook() {
        val few = trained(8, 1)
        val t1 = track(1, Kind.GLOW, 30f, 20f, 8f, glow = 3)
        val t2 = track(2, Kind.MOTION, 120f, 60f, 8f)
        val t3 = track(3, Kind.BODY, 90f, 40f, 26f, aspect = 0.45f)
        val all = listOf(t1, t2, t3)
        T.check("reward: nothing changes before enough events (8 of ${Reward.MIN_EVENTS})", few.bonuses(all, 1f, H) == null)
        val r = trained(40, 1)
        T.check("reward: ready after enough events", r.ready)
        val b = r.bonuses(all, 1f, H)
        T.check("reward: there is a bonus once ready", b != null)
        if (b != null) {
            T.note("reward: bonuses after 40 events that favoured the red glow: glow %.3f, motion %.3f, body %.3f".format(b[1], b[2], b[3]))
            T.check("reward: the look that worked gets the highest bonus", b[1]!! > b[2]!! && b[1]!! > b[3]!!)
            T.check("reward: and a clear one (at least 0.12 above the others)", b[1]!! - max(b[2]!!, b[3]!!) >= 0.12f)
            T.check("reward: the leaning is said in words", r.describe().contains("وهج")) { r.describe() }
        }
        T.check("reward: strength 0 = it learns but changes nothing", r.bonuses(all, 0f, H) == null)
        val half = r.bonuses(all, 0.5f, H)
        if (b != null && half != null) T.check("reward: half the strength gives half the bonus", abs(half[1]!! * 2f - b[1]!!) < 1e-4f)
        T.check("reward: a lone thing has nothing to be compared with", r.bonuses(listOf(t1), 1f, H) == null)
        // the other look is preferred by another owner
        val r2 = trained(40, 3)
        val b2 = r2.bonuses(all, 1f, H)
        T.check("reward: another taste gives another order", b2 != null && b2[3]!! > b2[1]!! && b2[3]!! > b2[2]!!)
        // forgetting
        r.reset()
        T.check("reward: forgetting clears what was learnt", !r.ready && r.events == 0 && r.bonuses(all, 1f, H) == null)
    }

    /** Small, medium and big are all kept: the learner may prefer one size, but none is ever pushed out by more than the bound. */
    private fun learnsASize() {
        val r = Reward()
        val rnd = Random(3)
        val small = 0.04f * H
        val medium = 0.12f * H
        val big = 0.30f * H
        for (e in 0 until 200) {
            val looks = listOf(small, medium, big).map { track(it.toInt(), Kind.BODY, 0f, 0f, it, aspect = 0.45f) }.shuffled(rnd)
            val cands = looks.map { r.features(it, H) }
            r.learnFeatures(cands, looks.indexOfFirst { it.id == medium.toInt() }, 1f, 1f)
        }
        val ts = track(1, Kind.BODY, 30f, 40f, small, aspect = 0.45f)
        val tm = track(2, Kind.BODY, 90f, 40f, medium, aspect = 0.45f)
        val tb = track(3, Kind.BODY, 150f, 40f, big, aspect = 0.45f)
        val b = r.bonuses(listOf(ts, tm, tb), 1f, H)!!
        T.note("reward: bonuses after 200 events that favoured the medium size: small %.3f, medium %.3f, big %.3f".format(b[1], b[2], b[3]))
        T.check("reward: it can prefer the medium size", b[2]!! > b[1]!! && b[2]!! > b[3]!!)
        T.check("reward: and says which size in words", r.describe().contains("المتوسط")) { r.describe() }
        T.check("reward: no size is pushed out by more than the bound", b.values.all { abs(it) <= Reward.MAX_BONUS + 1e-6f })
        // the three together with one more look: every one of them keeps a bonus within the bound
        T.check("reward: the bound is a quarter of a score unit", Reward.MAX_BONUS <= 0.25f)
    }

    private fun bounded() {
        val r = Reward()
        val rnd = Random(9)
        var worst = 0f
        var finite = true
        for (e in 0 until 3000) {
            val n = 2 + rnd.nextInt(6)
            val looks = (0 until n).map {
                track(
                    it + 1, Kind.values()[rnd.nextInt(4)], rnd.nextFloat() * W, rnd.nextFloat() * H, 1f + rnd.nextFloat() * 60f,
                    aspect = 0.2f + rnd.nextFloat() * 3f, hits = rnd.nextInt(30), glow = rnd.nextInt(5), vx = (rnd.nextFloat() - 0.5f) * 1800f,
                )
            }
            val cands = looks.map { r.features(it, H) }
            r.learnFeatures(cands, rnd.nextInt(n), if (rnd.nextBoolean()) 1f else -1f, if (rnd.nextBoolean()) 1f else 0.5f)
            val b = r.bonuses(looks, 1f, H) ?: continue
            for (v in b.values) {
                if (v.isNaN() || v.isInfinite()) finite = false
                worst = max(worst, abs(v))
            }
        }
        T.check("reward: 3000 random events never give a bonus outside the bound (largest %.3f)".format(worst), worst <= Reward.MAX_BONUS + 1e-6f)
        T.check("reward: and never a number that is not finite", finite && Reward.decode(r.encode()) != null)
    }

    /** A bonus is a tie-breaker: a thing much nearer to the crosshair is still chosen over a preferred one far away. */
    private fun neverOutweighsDistance() {
        // the owner's successes were the plain moving things, not the red glow
        val r = trained(80, 2)
        val glowT = track(1, Kind.GLOW, 0f, 0f, 8f, glow = 3)
        val moveT = track(2, Kind.MOTION, 0f, 0f, 8f)
        val t = Tuning(fov = 1.2f)
        // equal distance: without the bonus the glow wins (the picker likes it a little more); with it the learnt look wins
        glowT.box = Box.ofCenter(cross.x + 30f, cross.y, 8f, 8f)
        moveT.box = Box.ofCenter(cross.x - 30f, cross.y, 8f, 8f)
        val plain = TargetPicker().pick(listOf(glowT, moveT), cross, H, t, 0f)
        var b = r.bonuses(listOf(glowT, moveT), 1f, H)
        var p = TargetPicker().pick(listOf(glowT, moveT), cross, H, t, 0f, b)
        T.check("reward: without it the glow wins a tie", plain?.track?.id == 1)
        T.check("reward: with it the look that worked wins a tie", p?.track?.id == 2)
        // the glow is 30 pixels (0.35 of the picture height) nearer: it keeps winning
        glowT.box = Box.ofCenter(cross.x + 20f, cross.y, 8f, 8f)
        moveT.box = Box.ofCenter(cross.x - 50f, cross.y, 8f, 8f)
        b = r.bonuses(listOf(glowT, moveT), 1f, H)
        p = TargetPicker().pick(listOf(glowT, moveT), cross, H, t, 0f, b)
        T.check("reward: a much nearer thing is still chosen over a preferred far one", p?.track?.id == 1)
    }

    private fun ignoresPlace() {
        val r = trained(40, 1)
        val a = listOf(track(1, Kind.GLOW, 10f, 10f, 8f, glow = 3), track(2, Kind.MOTION, 20f, 20f, 8f), track(3, Kind.BODY, 30f, 30f, 26f, aspect = 0.45f))
        val b = listOf(track(1, Kind.GLOW, 180f, 80f, 8f, glow = 3), track(2, Kind.MOTION, 100f, 5f, 8f), track(3, Kind.BODY, 5f, 70f, 26f, aspect = 0.45f))
        val x = r.bonuses(a, 1f, H)!!
        val y = r.bonuses(b, 1f, H)!!
        T.check("reward: the bonus does not depend on where the things are", (1..3).all { abs(x[it]!! - y[it]!!) < 1e-6f })
    }

    private fun persistence() {
        val r = trained(40, 1)
        val s = r.encode()
        val d = Reward.decode(s)
        T.check("reward: what was learnt is remembered", d != null)
        if (d != null) {
            val all = listOf(track(1, Kind.GLOW, 30f, 20f, 8f, glow = 3), track(2, Kind.MOTION, 120f, 60f, 8f), track(3, Kind.BODY, 90f, 40f, 26f, aspect = 0.45f))
            val x = r.bonuses(all, 1f, H)!!
            val y = d.bonuses(all, 1f, H)!!
            T.check("reward: the remembered learner gives the same bonuses", (1..3).all { abs(x[it]!! - y[it]!!) < 2e-3f })
            T.check("reward: and the same counts", d.events == r.events && d.wins == r.wins && d.losses == r.losses)
        }
        fun line(version: String, events: String, values: List<String>) = "$version;$events;2;3;4;" + values.joinToString(",")
        val zeros = List(Reward.F) { "0" }
        val bad = listOf(
            "", "R1", "R1;1;2;3;4", line("R2", "1", zeros), line("R1", "1", zeros.drop(1)), line("R1", "1", zeros + "0"),
            line("R1", "x", zeros), line("R1", "1", List(Reward.F) { "NaN" }), line("R1", "1", List(Reward.F) { "99" }),
            line("R1", "-1", zeros), line("R1", "1", zeros.dropLast(1) + "abc"),
        )
        T.check("reward: a good line is read", Reward.decode(line("R1", "1", zeros)) != null)
        T.check("reward: a line that is not its own is refused", bad.all { Reward.decode(it) == null }) { bad.filter { Reward.decode(it) != null }.joinToString() }
        T.check("reward: nothing saved = nothing", Reward.decode(null) == null)
    }

    /** the crosshair held on a thing: a win once, again only after it has left for a while and come back */
    private fun holdsAndWins() {
        val r = Reward()
        val on = track(1, Kind.BODY, cross.x, cross.y, 26f, aspect = 0.45f)
        val other = track(2, Kind.MOTION, 30f, 20f, 8f)
        val list = listOf(on, other)
        arrive(r, list, on)
        // 0.2 s under the crosshair is not enough
        for (f in 0 until 6) r.observe(list, null, cross, H, false, false, DT)
        T.check("reward: 0.2 s on a thing is not a win", r.wins == 0)
        // 0.5 s is
        var out = Reward.Outcome.NONE
        for (f in 0 until 9) {
            val o = r.observe(list, null, cross, H, false, false, DT)
            if (o.ordinal > out.ordinal) out = o
        }
        T.check("reward: held for 0.3 s is a win", r.wins == 1 && out == Reward.Outcome.WIN)
        T.check("reward: a win with another thing in view teaches something", r.events == 1)
        // two more seconds on it: still one
        for (f in 0 until 60) r.observe(list, null, cross, H, false, false, DT)
        T.check("reward: staying on it does not count again", r.wins == 1)
        // away for 2 s, back for 0.5 s: a second win
        on.box = Box.ofCenter(150f, 60f, 12f, 26f)
        for (f in 0 until 60) r.observe(list, null, cross, H, false, false, DT)
        on.box = Box.ofCenter(cross.x, cross.y, 12f, 26f)
        for (f in 0 until 15) r.observe(list, null, cross, H, false, false, DT)
        T.check("reward: held again after having left is another win", r.wins == 2)
        T.check("reward: the owner's own aim never counts as a lost chase", r.losses == 0)
        // a lone thing: a win is counted, nothing can be learnt from it
        val r2 = Reward()
        arrive(r2, listOf(on), on)
        for (f in 0 until 15) r2.observe(listOf(on), null, cross, H, false, false, DT)
        T.check("reward: a win with nothing else in view is counted but teaches nothing", r2.wins == 1 && r2.events == 0)
        // a thing that was under the crosshair from its very first frame never arrived (a red dot sight, a part of the screen): no success
        val r3 = Reward()
        val fixed = track(5, Kind.GLOW, cross.x, cross.y, 4f, glow = 3)
        for (f in 0 until 300) r3.observe(listOf(fixed, other), null, cross, H, false, false, DT)
        T.check("reward: a thing that was on the crosshair from the start is no success", r3.wins == 0 && r3.events == 0)
    }

    private fun vanishing() {
        val on = track(1, Kind.BODY, cross.x, cross.y, 26f, aspect = 0.45f)
        val other = track(2, Kind.MOTION, 30f, 20f, 8f)
        // gone while still under the crosshair after it was held: counts double
        var r = Reward()
        arrive(r, listOf(on, other), on)
        for (f in 0 until 15) r.observe(listOf(on, other), null, cross, H, false, false, DT)
        val e0 = r.events
        val o = r.observe(listOf(other), null, cross, H, false, false, DT)
        T.check("reward: gone while held looks like a hit", o == Reward.Outcome.STRONG_WIN && r.vanished == 1)
        T.check("reward: and teaches once more", r.events == e0 + 1)
        // with a third thing in view it does teach
        r = Reward()
        val third = track(3, Kind.GLOW, 100f, 50f, 6f, glow = 2)
        arrive(r, listOf(on, other, third), on)
        for (f in 0 until 15) r.observe(listOf(on, other, third), null, cross, H, false, false, DT)
        val e1 = r.events
        r.observe(listOf(other, third), null, cross, H, false, false, DT)
        T.check("reward: a vanished win with others in view teaches again", r.events == e1 + 1 && r.vanished == 1)
        // it left the crosshair a second ago and then disappeared: not a hit
        r = Reward()
        arrive(r, listOf(on, other), on)
        for (f in 0 until 15) r.observe(listOf(on, other), null, cross, H, false, false, DT)
        T.check("reward: (it was a win first)", r.wins == 1)
        on.box = Box.ofCenter(150f, 60f, 12f, 26f)
        for (f in 0 until 30) r.observe(listOf(on, other), null, cross, H, false, false, DT)
        r.observe(listOf(other), null, cross, H, false, false, DT)
        T.check("reward: gone after it had left the crosshair is not a hit", r.vanished == 0)
        on.box = Box.ofCenter(cross.x, cross.y, 12f, 26f)
        // a thing that flickers under the crosshair for 0.1 s is nothing (a hit marker, a muzzle flash)
        r = Reward()
        val flash = track(9, Kind.MOTION, cross.x, cross.y, 6f)
        arrive(r, listOf(flash, other), flash)
        for (f in 0 until 3) r.observe(listOf(flash, other), null, cross, H, false, false, DT)
        r.observe(listOf(other), null, cross, H, false, false, DT)
        T.check("reward: a flash under the crosshair is neither a win nor a hit", r.wins == 0 && r.vanished == 0)
    }

    private fun chases() {
        val far = track(1, Kind.MOTION, 30f, 20f, 8f)
        val other = track(2, Kind.BODY, 150f, 60f, 26f, aspect = 0.45f)
        val list = listOf(far, other)
        val pick = Pick(far, Vec2(far.box.cx, far.box.cy), 80f)
        // chased for 1.5 s and never reached, then the finger rests: a loss
        var r = Reward()
        var out = Reward.Outcome.NONE
        for (f in 0 until 45) r.observe(list, pick, cross, H, true, false, DT)
        for (f in 0 until 30) {
            val o = r.observe(list, null, cross, H, false, false, DT)
            if (o.ordinal > out.ordinal) out = o
        }
        T.check("reward: a chase of 1.5 s that never reached the target is a loss", r.losses == 1 && out == Reward.Outcome.LOSS)
        T.check("reward: a loss with others in view teaches", r.events == 1)
        // chased for 0.8 s only: not enough to say anything
        r = Reward()
        for (f in 0 until 24) r.observe(list, pick, cross, H, true, false, DT)
        for (f in 0 until 30) r.observe(list, null, cross, H, false, false, DT)
        T.check("reward: a short chase is not a loss", r.losses == 0)
        // the safety net stopped the chase: a loss at once
        r = Reward()
        for (f in 0 until 20) r.observe(list, pick, cross, H, true, false, DT)
        val o = r.observe(list, pick, cross, H, true, true, DT)
        T.check("reward: a chase stopped by the safety net is a loss", r.losses == 1 && o == Reward.Outcome.LOSS)
        // a chase that did reach the target and hold it is not a loss
        r = Reward()
        val reached = track(3, Kind.BODY, 150f, 60f, 26f, aspect = 0.45f)
        val pickR = Pick(reached, Vec2(reached.box.cx, reached.box.cy), 0f)
        val list2 = listOf(reached, other)
        // the chase is on from the first frame; the crosshair gets to the target after 0.5 s and stays on it
        for (f in 0 until 15) r.observe(list2, pickR, cross, H, true, false, DT)
        place(reached, cross.x, cross.y)
        for (f in 0 until 60) r.observe(list2, pickR, cross, H, true, false, DT)
        for (f in 0 until 30) r.observe(list2, null, cross, H, false, false, DT)
        T.check("reward: a chase that reached and held the target is a win, not a loss", r.losses == 0 && r.wins == 1)
        // a finger that was not told to move (aimActive false: nothing to aim at yet, or the camera mapping is not known) teaches nothing
        r = Reward()
        for (f in 0 until 90) r.observe(list, pick, cross, H, false, false, DT)
        for (f in 0 until 30) r.observe(list, null, cross, H, false, false, DT)
        T.check("reward: a chase that was not active is not a loss", r.losses == 0)
        // after losses the look that failed is worth less than before (a learner that has only just become ready, so it is not saturated)
        val rr = trained(14, 1)
        val look1 = track(1, Kind.GLOW, 30f, 20f, 8f, glow = 3)
        val look2 = track(2, Kind.MOTION, 120f, 60f, 8f)
        val look3 = track(3, Kind.BODY, 90f, 40f, 26f, aspect = 0.45f)
        val before = rr.bonuses(listOf(look1, look2, look3), 1f, H)!![1]!!
        for (e in 0 until 60) rr.learnFeatures(listOf(rr.features(look1, H), rr.features(look2, H), rr.features(look3, H)), 0, -1f, 0.5f)
        val after = rr.bonuses(listOf(look1, look2, look3), 1f, H)!![1]!!
        T.check("reward: a look that keeps failing loses its bonus (%.3f -> %.3f)".format(before, after), after < before - 0.05f)
    }

    private fun robustness() {
        // a long random run of frames: tracks come and go, the finger works now and then; nothing may fail or grow without end
        val r = Reward()
        val rnd = Random(4)
        val live = HashMap<Int, Track>()
        var nextId = 1
        var worst = 0f
        val t0 = System.nanoTime()
        var frames = 0
        for (f in 0 until 20000) {
            if (live.size < 8 && rnd.nextInt(10) == 0) {
                val id = nextId++
                live[id] = track(id, Kind.values()[rnd.nextInt(4)], rnd.nextFloat() * W, rnd.nextFloat() * H, 3f + rnd.nextFloat() * 40f, aspect = 0.3f + rnd.nextFloat() * 1.5f)
            }
            val it = live.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (rnd.nextInt(120) == 0) it.remove()
                else if (rnd.nextInt(40) == 0) e.value.box = Box.ofCenter(if (rnd.nextBoolean()) cross.x else rnd.nextFloat() * W, if (rnd.nextBoolean()) cross.y else rnd.nextFloat() * H, e.value.box.w, e.value.box.h)
            }
            val list = live.values.toList()
            val pick = if (list.isNotEmpty() && rnd.nextInt(3) > 0) Pick(list[rnd.nextInt(list.size)], cross, 10f) else null
            r.observe(list, pick, cross, H, pick != null && rnd.nextBoolean(), rnd.nextInt(500) == 0, DT)
            val b = r.bonuses(list, 0.7f, H)
            if (b != null) for (v in b.values) worst = max(worst, abs(v))
            frames++
            if (f % 5000 == 4999) r.dropWatch()
        }
        val ms = (System.nanoTime() - t0) / 1e6 / frames
        T.note("reward: 20000 random frames: %d wins, %d losses, %d events, %.4f ms per frame (this machine, JVM)".format(r.wins, r.losses, r.events, ms))
        T.check("reward: a long random run keeps the bonus within its bound", worst <= Reward.MAX_BONUS * 0.7f + 1e-6f)
        T.check("reward: and what it learnt can still be written down", Reward.decode(r.encode()) != null)
        T.check("reward: the work per frame is small (under 1 ms)", ms < 1.0)
    }
}
