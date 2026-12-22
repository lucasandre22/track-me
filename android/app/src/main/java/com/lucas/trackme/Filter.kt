package com.lucas.trackme

import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Decides which fixes are worth sending and whether the phone is standing still. Pure, so it runs in unit tests. */
class Filter(private val minMove: Float) {
    class Fix(val ms: Long, val lat: Double, val lon: Double, val acc: Float, val gps: Boolean)

    private var kept: Fix? = null
    private var anchor: Fix? = null  // where the current standstill began
    var still = false
        private set

    fun keep(f: Fix): Boolean {
        val k = kept
        val since = if (k == null) Long.MAX_VALUE else f.ms - k.ms
        if (f.acc > 100 && since < HEARTBEAT) return false
        val moved = if (k == null) 0.0 else dist(k, f)
        // Wi-Fi/cell positions can land kilometres off; GPS is trusted at any speed
        if (k != null && !f.gps && moved > f.acc && moved / (since.coerceAtLeast(1) / 1000.0) > MAX_MPS) return false
        val a = anchor
        if (a == null || dist(a, f) > STILL_M + (if (f.gps) 0f else f.acc)) { anchor = f; still = false }
        else still = f.ms - a.ms >= STILL_MS
        if (k != null && moved < minMove && since < HEARTBEAT) return false
        kept = f
        return true
    }

    /** The motion sensor fired: the phone has to stand still for the full time again. */
    fun wake() { anchor = null; still = false }

    companion object {
        const val HEARTBEAT = 120_000L
        const val STILL_MS = 180_000L
        const val STILL_M = 50f
        const val MAX_MPS = 200 / 3.6

        fun dist(a: Fix, b: Fix): Double {
            val r = Math.PI / 180
            val h = sin((b.lat - a.lat) * r / 2).let { it * it } +
                cos(a.lat * r) * cos(b.lat * r) * sin((b.lon - a.lon) * r / 2).let { it * it }
            return 12742000 * asin(sqrt(h))
        }
    }
}
