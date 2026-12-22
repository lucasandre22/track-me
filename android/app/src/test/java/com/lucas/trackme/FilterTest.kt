package com.lucas.trackme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FilterTest {
    /** s = seconds, north = metres north of the start. */
    private fun fix(s: Int, north: Double, acc: Float = 10f, gps: Boolean = true) =
        Filter.Fix(s * 1000L, -25.0 + north / 111195, -49.0, acc, gps)

    @Test fun stillPhoneKeepsSendingEveryTwoMinutes() {
        val f = Filter(10f)
        assertEquals(listOf(0, 120, 240, 360), (0..400 step 10).filter { f.keep(fix(it, 0.0)) })
    }

    @Test fun stillAfterThreeMinutesAndMovingAgainOnceAway() {
        val f = Filter(10f)
        (0..170 step 10).forEach { f.keep(fix(it, (it % 20).toDouble())) }  // GPS jitter
        assertFalse(f.still)
        f.keep(fix(180, 0.0)); assertTrue(f.still)
        assertTrue(f.keep(fix(480, 60.0))); assertFalse(f.still)
    }

    @Test fun sensorWakeRestartsTheStillClock() {
        val f = Filter(10f)
        f.keep(fix(0, 0.0)); f.keep(fix(200, 0.0)); assertTrue(f.still)
        f.wake(); assertFalse(f.still)
        f.keep(fix(210, 0.0)); assertFalse(f.still)
    }

    @Test fun drivingIsNeverStillAndHonoursTheModeDistance() {
        val f = Filter(50f)
        val kept = (0..600 step 10).filter { val k = f.keep(fix(it, it * 3.0)); assertFalse(f.still); k }  // 3 m/s
        assertEquals(20, kept[1])
        assertTrue(kept.zipWithNext().all { (a, b) -> b - a == 20 })
    }

    @Test fun coarseFixOnlyWhenNothingElseForTwoMinutes() {
        val f = Filter(10f)
        f.keep(fix(0, 0.0))
        assertFalse(f.keep(fix(30, 200.0, acc = 500f)))
        assertTrue(f.keep(fix(130, 200.0, acc = 500f)))
    }

    @Test fun impossibleJumpIsDroppedForNetworkButNotGps() {
        val f = Filter(10f)
        f.keep(fix(0, 0.0))
        assertFalse(f.keep(fix(10, 5000.0, acc = 30f, gps = false)))
        assertTrue(f.keep(fix(20, 1500.0)))  // 270 km/h by GPS: a plane, not an error
    }
}
