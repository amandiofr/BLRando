package fr.amandio.blrando

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.osmdroid.util.GeoPoint

/** Positions given in meters to the north of a start, times in seconds. */
class TrailTest {
    private val trail = Trail()

    private fun at(north: Double, t: Double, accuracy: Float = 5f) =
        trail.add(GeoPoint(48.5 + north / METERS_PER_DEGREE, 7.7), accuracy, T0 + (t * 1000).toLong())

    @Test fun walking() {
        for (s in 0..100) at(s * 1.4, s.toDouble())
        assertEquals(140.0, trail.distanceM, 6.0)
        assertTrue(trail.points.none { it.segStart })
        assertTrue(trail.points.size in 15..29) // one point every 5 m at least
    }

    @Test fun standingStillAddsNothing() {
        for (s in 0..600) at(if (s % 2 == 0) 0.0 else 2.0, s.toDouble())
        assertEquals(1, trail.points.size)
        assertEquals(0.0, trail.distanceM, 0.0)
    }

    @Test fun jumpAfterABreakIsNotWalked() {
        for (s in 0..50) at(s * 1.4, s.toDouble())
        val walked = trail.distanceM
        for (s in 51..350) at(70.0, s.toDouble()) // 5 min break
        at(370.0, 351.0)                          // the GPS jumps 300 m away
        at(370.0, 352.0)
        at(70.0, 353.0)                           // and comes back
        assertEquals(walked, trail.distanceM, 5.0)
        for (s in 354..404) at(70 + (s - 353) * 1.4, s.toDouble())
        assertEquals(walked + 70, trail.distanceM, 12.0)
        // The far away point is not on the track
        assertTrue(trail.points.all { it.point.latitude < 48.5 + 200 / METERS_PER_DEGREE })
    }

    /** Under trees, the position moves back and forth by 10 m from one second to the next: not a jump. */
    @Test fun inaccuratePositionsDoNotCutTheTrack() {
        for (s in 0..200) at(s * 1.4 + if (s % 2 == 0) 9.0 else 0.0, s.toDouble(), accuracy = 20f)
        assertEquals(280.0, trail.distanceM, 25.0)
        assertEquals(0, trail.points.count { it.segStart })
    }

    @Test fun driveHomeLeavesNoPoints() {
        for (s in 0..50) at(s * 1.4, s.toDouble())
        val points = trail.points.size
        val walked = trail.distanceM
        for (s in 51..3650) at(70 + (s - 50) * 20.0, s.toDouble()) // one hour at 72 km/h
        assertEquals(points, trail.points.size)
        assertEquals(walked, trail.distanceM, 0.0)
        // Walking again: one new segment, from where the car stopped
        val stop = 70 + 3600 * 20.0
        for (s in 3651..3700) at(stop + (s - 3650) * 1.4, s.toDouble())
        assertEquals(1, trail.points.count { it.segStart })
        assertEquals(walked + 70, trail.distanceM, 8.0)
    }

    /** The first positions come close together: no jump there. */
    @Test fun startIsOneSegment() {
        at(0.0, 0.0)
        at(1.5, 0.9)
        for (s in 2..30) at(s * 1.4, s.toDouble())
        assertFalse(trail.points.any { it.segStart })
        assertEquals(T0, trail.points[0].time)
    }

    @Test fun clear() {
        for (s in 0..50) at(s * 1.4, s.toDouble())
        trail.clear()
        assertTrue(trail.points.isEmpty())
        at(5000.0, 51.0) // far from the previous recording: a start, not a jump
        assertFalse(trail.points.single().segStart)
    }

    private companion object {
        const val METERS_PER_DEGREE = 111_319.5 // osmdroid's Earth
        const val T0 = 1_766_570_400_000L
    }
}
