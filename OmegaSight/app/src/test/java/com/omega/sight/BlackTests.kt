package com.omega.sight

import com.omega.sight.core.BlackCheck
import com.omega.sight.core.Gray
import java.util.Random

/** a black picture (a game that forbids screen capture) against a dark but real game scene */
object BlackTests {
    private const val W = 192
    private const val H = 86

    fun run() {
        val rnd = Random(11)

        val black = Gray(W, H)
        T.check("black: an all-black picture is black", BlackCheck.mostlyBlack(black))

        // the app's own status dot is drawn over the capture: a few bright pixels on black are still a black picture
        val dot = Gray(W, H)
        for (y in 2 until 6) for (x in 90 until 106) dot.d[y * W + x] = 230.toByte()
        T.check("black: black with the status dot on it is still black", BlackCheck.mostlyBlack(dot))

        // a little noise from the screen is black too
        val noise = Gray(W, H)
        for (i in noise.d.indices) noise.d[i] = rnd.nextInt(9).toByte()
        T.check("black: faint noise is black", BlackCheck.mostlyBlack(noise))

        // a night scene: dark sky and ground, lit windows (about 4 %), a bright health bar and a few letters
        val night = Gray(W, H)
        for (i in night.d.indices) night.d[i] = (10 + rnd.nextInt(10)).toByte()
        var lit = 0
        while (lit < W * H * 4 / 100) {
            val x = rnd.nextInt(W)
            val y = rnd.nextInt(H)
            night.d[y * W + x] = (150 + rnd.nextInt(80)).toByte()
            lit++
        }
        T.check("black: a dark night scene with lit windows is not black", !BlackCheck.mostlyBlack(night))

        // a loading screen: black with a logo (3 % of the picture)
        val loading = Gray(W, H)
        for (y in 30 until 54) for (x in 78 until 114) if ((x + y) % 3 != 0) loading.d[y * W + x] = 200.toByte()
        T.check("black: a loading screen with a logo is not black", !BlackCheck.mostlyBlack(loading))

        // a dim scene all over (no pure black, nothing bright)
        val dim = Gray(W, H)
        for (i in dim.d.indices) dim.d[i] = (40 + rnd.nextInt(8)).toByte()
        T.check("black: a dim grey scene is not black", !BlackCheck.mostlyBlack(dim))

        T.check("black: an empty picture is not called black", !BlackCheck.mostlyBlack(Gray(0, 0)))
    }
}
