package fr.amandio.blrando

import org.osmdroid.util.GeoPoint

/** [segStart]: first point after a GPS jump, not joined to the previous one. */
class TrailPoint(val point: GeoPoint, val time: Long, val segStart: Boolean = false)

/**
 * The recorded track: which positions become points of it, and the distance walked.
 * Points are only added, never changed or removed: the phone map draws the new ones only. Nothing of Android in
 * here, so it is tested on the PC (TrailTest).
 */
class Trail {
    private class Fix(val point: GeoPoint, val accuracy: Float, val time: Long)

    private val list = ArrayList<TrailPoint>()
    val points: List<TrailPoint> get() = list
    var distanceM = 0.0
        private set

    /** Last position received, even when it added no point (standing still). */
    private var previous: Fix? = null
    /**
     * Where the track starts again after a jump. It becomes a point only once we walk on from there: in a car, each
     * position is a jump, and would otherwise leave a segment of one point.
     */
    private var newSegment: TrailPoint? = null

    fun clear() {
        list.clear()
        distanceM = 0.0
        previous = null
        newSegment = null
    }

    /** A position good enough for the track; [time]: the one of the position, in ms. */
    fun add(p: GeoPoint, accuracy: Float, time: Long) {
        val before = previous
        previous = Fix(p, accuracy, time)
        val last = newSegment ?: list.lastOrNull()
        if (last == null) {
            list.add(TrailPoint(p, time))
            return
        }
        val d = last.point.distanceToAsDouble(p)
        // The last point of the track is old after a break, and any jump then looks slow: the position just before
        // tells. Between two positions so close in time, their error counts: only what goes beyond it is a move.
        val jump = tooFast(d, last.time, time) || before != null &&
            tooFast(before.point.distanceToAsDouble(p) - maxOf(before.accuracy, accuracy), before.time, time)
        if (jump) {
            newSegment = TrailPoint(p, time, segStart = true) // the jump is not distance walked
            return
        }
        if (d < maxOf(MIN_STEP_M, accuracy / 2.0)) return
        newSegment?.let { list.add(it) }
        newSegment = null
        list.add(TrailPoint(p, time))
        distanceM += d
    }

    /** Faster than any hiker: GPS jump, car... */
    private fun tooFast(meters: Double, from: Long, to: Long) =
        meters / ((to - from).coerceAtLeast(1L) / 1000.0) > MAX_SPEED_MS

    private companion object {
        /** Minimum spacing of the points, to avoid "balls of wool" during breaks. */
        const val MIN_STEP_M = 5.0
        /** Above 30 km/h a move is a GPS jump or a vehicle, not walking (even running downhill). */
        const val MAX_SPEED_MS = 30.0 / 3.6
    }
}
