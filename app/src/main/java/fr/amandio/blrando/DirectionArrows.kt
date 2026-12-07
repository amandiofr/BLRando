package fr.amandio.blrando

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path

/**
 * White chevrons along a line, every [step] pixels, pointing the way it goes: the direction to
 * walk the reference track (a loop has no flag). Used by the phone map and the watch image.
 *
 * The direction is taken over ±[window] pixels around each chevron, not from the GPX segment it
 * falls on: dense tracks have 1-2 px segments whose angle is noise.
 */
class DirectionArrows(
    /** Half-height of the chevron, in pixels. */
    h: Float,
    strokeWidth: Float,
    private val step: Float,
    private val window: Float,
) {
    // Pointed (narrow opening) and centered on the line, so it reads as an arrow in any direction
    private val chevron = Path().apply { moveTo(-h * 1.1f, -h); lineTo(h * 0.9f, 0f); lineTo(-h * 1.1f, h) }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; style = Paint.Style.STROKE; this.strokeWidth = strokeWidth
        strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }

    /**
     * Draws the chevrons of one line given in canvas pixels ([xs], [ys]); [keep] filters by
     * position (only those near the visible area).
     */
    fun draw(c: Canvas, xs: DoubleArray, ys: DoubleArray, keep: (Double, Double) -> Boolean = { _, _ -> true }) {
        val n = xs.size
        if (n < 2) return
        val along = DoubleArray(n) // distance from the start at each point
        for (i in 1 until n) along[i] = along[i - 1] + Math.hypot(xs[i] - xs[i - 1], ys[i] - ys[i - 1])
        val total = along[n - 1]
        if (total < step / 2) return
        var j = 0 // segment of the last chevron: start the search from there
        fun at(d: Double, out: DoubleArray): Int {
            var k = j
            while (k < n - 2 && along[k + 1] < d) k++
            while (k > 0 && along[k] > d) k--
            val len = along[k + 1] - along[k]
            val f = if (len > 0) (d - along[k]) / len else 0.0
            out[0] = xs[k] + (xs[k + 1] - xs[k]) * f
            out[1] = ys[k] + (ys[k + 1] - ys[k]) * f
            return k
        }
        val p = DoubleArray(2); val a = DoubleArray(2); val b = DoubleArray(2)
        var d = step / 2.0
        while (d < total) {
            j = at(d, p)
            if (keep(p[0], p[1])) {
                at((d - window).coerceAtLeast(0.0), a)
                at((d + window).coerceAtMost(total), b)
                if (a[0] != b[0] || a[1] != b[1]) {
                    c.save()
                    c.translate(p[0].toFloat(), p[1].toFloat())
                    c.rotate(Math.toDegrees(Math.atan2(b[1] - a[1], b[0] - a[0])).toFloat())
                    c.drawPath(chevron, paint)
                    c.restore()
                }
            }
            d += step
        }
    }
}
