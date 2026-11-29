package com.omega.sight.core

/**
 * Tells a picture that is (nearly) all black from a dark game scene. Some games forbid screen capture; then what the capture delivers
 * is black, and the app would see nothing and say nothing. This only notices it, so the app can say it openly. It never tries to get
 * around the protection: a game that forbids capture cannot be helped by this app, and it is not meant to be.
 */
object BlackCheck {
    /** a pixel brighter than this counts as "something is drawn" */
    const val LIT = 36

    /** below this share of lit pixels the picture is called black (a status dot or a few letters over black is still black) */
    const val SHARE = 0.012f

    fun mostlyBlack(g: Gray): Boolean {
        val n = g.w * g.h
        if (n <= 0) return false
        var lit = 0
        for (i in 0 until n) if ((g.d[i].toInt() and 255) > LIT) lit++
        return lit < n * SHARE
    }
}
