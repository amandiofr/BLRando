package fr.amandio.blrando

import android.location.Location
import android.os.SystemClock
import org.osmdroid.util.GeoPoint
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.cos
import kotlin.math.hypot

/** [segStart]: first point after a GPS jump, not joined to the previous one. */
class TrailPoint(val point: GeoPoint, val time: Long, val segStart: Boolean = false)

/**
 * State shared by the tracking service and the UI. Two independent switches:
 *  - [guiding] ("Fil"): watch the distance to the reference track, alert when straying;
 *  - [recording] ("Enreg."): breadcrumb + counters, written to a new GPX file.
 * Everything runs on the main thread (location callbacks use the main looper).
 */
object Session {
    /** Fixes worse than this are ignored for heading, trail and off-track checks. */
    private const val MAX_ACCURACY_M = 25f
    /**
     * Up to this accuracy (gorge, dense forest) a fix still tells whether we strayed from the reference, its error
     * being held against the alert. Worse than this, it is no fix at all.
     */
    private const val MAX_GUIDE_ACCURACY_M = 100f
    /** A position older than this is not where we are: neither the first point of a trail, nor a reason to alert. */
    private const val FRESH_MS = 10_000L
    /** Minimum spacing of trail points, to avoid "balls of wool" during breaks. */
    private const val MIN_STEP_M = 5.0
    /** Above 30 km/h a move is a GPS jump or a vehicle, not walking (even running downhill). */
    private const val MAX_SPEED_MS = 30.0 / 3.6
    /** No GPS fix for this long while tracking: the GPS is considered lost. */
    const val GPS_LOST_MS = 60_000L
    /** Heading is computed over at least this distance, so GPS jitter doesn't spin the map. */
    private const val HEADING_BASE_M = 20.0
    /** Off-track alert above this distance from the reference... */
    const val OFF_TRACK_M = 50.0
    /** ...and back on track below this one (hysteresis, no flapping around the limit). */
    const val BACK_ON_TRACK_M = 30.0

    // ---- switches

    // Volatile: read by the self-update thread
    @Volatile var guiding = false
        private set
    @Volatile var recording = false
        private set
    /** Watch app open and talking to us: it needs the position, so GPS runs too. */
    var watchConnected = false
    /** The phone screen shows BLRando: Android then lets it use the location without "allow all the time". */
    var appVisible = false
    /**
     * Screen on/off of each watch page (key: id chosen by the page, see watch/link.js), and its last request.
     * Several watches can share the phone (two hikers): images are drawn while at least one screen is on.
     */
    val watchScreens = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    val watchPolls = java.util.concurrent.ConcurrentHashMap<String, Long>()
    /** Battery (%) and model (e.g. "SM-R830") of each watch page, as sent with its polls. */
    val watchBatts = java.util.concurrent.ConcurrentHashMap<String, Int>()
    val watchModels = java.util.concurrent.ConcurrentHashMap<String, String>()
    /** Number of the last message handled from each watch page (see [WatchLink]). Main thread. */
    val watchMessages = HashMap<String, Long>()

    /**
     * A watch screen is on: map images are only drawn and sent then (battery). A page counts while it keeps
     * asking (every second, see watch/link.js) and has not said its screen is off: a watch with its screen
     * off freezes its page, which then stops asking, with or without telling. No watch page: no images.
     */
    val watchScreenOn: Boolean
        get() {
            val now = System.currentTimeMillis()
            return watchPolls.any { (id, t) -> now - t < SCREEN_STALE_MS && watchScreens[id] != false }
        }

    /** A watch page that has not asked for this long has its screen off (or is gone). */
    const val SCREEN_STALE_MS = 15_000L

    /** The GPS service must run while either switch is on, or while the watch app is open. */
    val active get() = guiding || recording || watchConnected

    /** Last usable fix received by the tracking service, and when the service started listening (0 = not running). */
    var lastServiceFix = 0L
        private set
    var serviceStart = 0L
    /** Location switched off in the phone's settings. */
    var gpsOff = false

    /** The service really runs and gives the position ([active] only says that it should). */
    val tracked get() = serviceStart > 0L

    /** Tracking, but no usable GPS fix for [GPS_LOST_MS] (tunnel, gorge...), or GPS switched off. */
    fun gpsLost(now: Long = System.currentTimeMillis()): Boolean =
        active && tracked && (gpsOff || now - maxOf(lastServiceFix, serviceStart) > GPS_LOST_MS)

    /** Android refuses to run the service: nothing is on. */
    fun trackingRefused() {
        recording = false
        guiding = false
        watchConnected = false
        distanceToReference = null
        offTrack = false
        notifyChanged()
    }

    // ---- recording

    var startTime = 0L
        private set
    /** File name without extension, AAAAMMJJ_HHMM. */
    var recordName = ""
        private set
    val trail = ArrayList<TrailPoint>()
    var distanceM = 0.0
        private set
    /** The last save of the recording failed (storage full...). */
    var saveFailed = false
    /** Height of the sea level above the WGS84 ellipsoid here, null while unknown (see [Geoid]). */
    var geoid: Double? = null

    // ---- position

    var position: GeoPoint? = null
        private set
    /** Walking direction in degrees from north, null until we have moved enough. */
    var heading: Float? = null
        private set
    /** Fix behind [position]: how old and how accurate it is. */
    private var lastFix: Location? = null
    private fun freshFix(): Location? = lastFix?.takeIf {
        (SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos) / 1_000_000 < FRESH_MS
    }
    private var headingTime = 0L
    private val recent = ArrayDeque<GeoPoint>()
    /** Phone compass (true north), set by the screen while it is visible. */
    var compassHeading: Float? = null

    /**
     * Direction shown by the arrow, like Gaia GPS: the GPS course while walking,
     * the phone's compass when standing still (the phone is then in hand, pointing ahead).
     */
    val displayHeading: Float?
        get() {
            forcedHeading?.let { return it }
            val walking = heading != null && System.currentTimeMillis() - headingTime < WALKING_MS
            return if (walking) heading else compassHeading ?: heading
        }

    /** Debug builds only (DebugFixReceiver, for screenshots): a fixed arrow direction. Always null otherwise. */
    var forcedHeading: Float? = null
    private const val WALKING_MS = 15_000L

    /** Map orientation, shared by the phone screen and the watch: true = walking direction up. */
    var headingUp = false
    /**
     * Center of the watch map when it doesn't follow the hiker (moved by a finger, or "englober"),
     * north up; null = follows the hiker.
     */
    var watchCenter: GeoPoint? = null
    /** Zoom shared by the phone and the watch (phone pinch or watch bezel). */
    var watchZoom = 15.0
    /** Bezel step: a third of a zoom level, so 3 clicks = one whole level (a whole level doubles the scale). */
    const val ZOOM_STEP = 1.0 / 3

    /** Zoom rounded to the bezel step (15.3333 -> 15.333333333333334, the same value every time). */
    fun roundZoom(z: Double) = Math.round(z / ZOOM_STEP) * ZOOM_STEP
    /** Bumped each time the watch changes its view (bezel, pan, fit, center), so the phone map follows. */
    var watchViewSeq = 0
    /** Bumped by "centrer" (watch or phone): both devices follow the hiker again. */
    var recenterSeq = 0
    /** Watch zoom applied by "centrer" (the phone adds its zoom offset). */
    const val CENTER_ZOOM = 15.0

    /** What "englober" shows: the reference track, else the recorded trail. */
    fun fitPoints(): List<GeoPoint> = reference.flatten().ifEmpty { trail.map { it.point } }

    /**
     * Start of the reference track (car) and its end (checkered flag), the end being null for a loop:
     * when it comes back within [LOOP_M] of the start. Null without a reference track.
     */
    fun referenceEnds(): Pair<GeoPoint, GeoPoint?>? {
        val trackStart = reference.firstOrNull { it.isNotEmpty() }?.first() ?: return null
        val trackEnd = reference.last { it.isNotEmpty() }.last()
        // Parking and finish points of the GPX, when it has some, rather than the track ends
        val car = referencePois.firstOrNull { it.kind == Gpx.Poi.Kind.PARKING }?.point ?: trackStart
        referencePois.firstOrNull { it.kind == Gpx.Poi.Kind.FINISH }?.let { return car to it.point }
        return car to trackEnd.takeIf { trackStart.distanceToAsDouble(it) > LOOP_M && car.distanceToAsDouble(it) > LOOP_M }
    }

    /** Photo stops of the reference GPX (camera icons). */
    fun photoPois(): List<Gpx.Poi> = referencePois.filter { it.kind == Gpx.Poi.Kind.PHOTO }

    const val LOOP_M = 150.0

    // ---- reference and guiding

    var reference: List<List<GeoPoint>> = emptyList()
    var referenceName: String? = null
    /** Points of interest of the reference GPX: parking, finish, photo stops. */
    var referencePois: List<Gpx.Poi> = emptyList()
    /** Distance to the reference track, null when not guiding or unknown. */
    var distanceToReference: Double? = null
        private set
    var offTrack = false
        private set
    /** Called when [offTrack] may have changed: the service vibrates. */
    var offTrackListener: (() -> Unit)? = null

    // ---- listeners

    private val listeners = LinkedHashSet<() -> Unit>()
    fun addListener(l: () -> Unit) = listeners.add(l)
    fun removeListener(l: () -> Unit) = listeners.remove(l)
    fun notifyChanged() = listeners.toList().forEach { it() }

    fun setGuiding(on: Boolean) {
        guiding = on
        distanceToReference = null
        offTrack = false
        if (on) freshFix()?.let { checkReference(GeoPoint(it.latitude, it.longitude), it.accuracy) }
        offTrackListener?.invoke()
        notifyChanged()
    }

    fun startRecording() {
        recording = true
        startTime = System.currentTimeMillis()
        recordName = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date(startTime))
        trail.clear()
        distanceM = 0.0
        saveFailed = false
        // Not the last known position of the phone (home, hours ago...): only where we are now
        val here = position
        if (here != null && (freshFix()?.accuracy ?: Float.MAX_VALUE) <= MAX_ACCURACY_M) trail.add(TrailPoint(here, startTime))
        notifyChanged()
    }

    fun stopRecording() {
        recording = false
        notifyChanged()
    }

    /** Time since the start of the recording, breaks included. */
    fun elapsedMs(): Long = if (recording) System.currentTimeMillis() - startTime else 0L

    /** [fromService] fixes feed trail and guiding; UI fixes only move the arrow while idle. */
    fun onFix(loc: Location, fromService: Boolean) {
        if (tracked && !fromService) return
        if (fromService && loc.accuracy <= MAX_GUIDE_ACCURACY_M) lastServiceFix = System.currentTimeMillis()
        // The altitude is the GPS one, above the ellipsoid: Gpx.write turns it into an altitude above the sea
        val p = GeoPoint(loc.latitude, loc.longitude, loc.altitude)
        position = p
        lastFix = loc
        // Not with the last known position of the phone: walking direction from home to here
        if (loc.accuracy <= MAX_ACCURACY_M && freshFix() != null) {
            updateHeading(p)
            if (recording && fromService) addToTrail(p, loc.accuracy, loc.time)
        }
        if (guiding && fromService) checkReference(p, loc.accuracy)
        notifyChanged()
    }

    private fun checkReference(p: GeoPoint, accuracy: Float) {
        if (reference.isEmpty() || accuracy > MAX_GUIDE_ACCURACY_M) return
        val d = distanceToPolylines(p, reference)
        distanceToReference = d
        // An inaccurate fix changes the state only when it leaves no doubt
        val doubt = if (accuracy > MAX_ACCURACY_M) accuracy.toDouble() else 0.0
        val newOff = if (offTrack) d + doubt > BACK_ON_TRACK_M else d - doubt > OFF_TRACK_M
        if (newOff != offTrack) {
            offTrack = newOff
            offTrackListener?.invoke()
        }
    }

    private fun addToTrail(p: GeoPoint, accuracy: Float, time: Long) {
        val last = trail.lastOrNull()
        if (last == null) {
            trail.add(TrailPoint(p, time))
            return
        }
        val d = last.point.distanceToAsDouble(p)
        val dt = (time - last.time).coerceAtLeast(1L) / 1000.0
        if (d / dt > MAX_SPEED_MS) {
            // Faster than any hiker (GPS jump, car...): new segment, the jump is not distance walked
            trail.add(TrailPoint(p, time, segStart = true))
            return
        }
        if (d >= maxOf(MIN_STEP_M, accuracy / 2.0)) {
            trail.add(TrailPoint(p, time))
            distanceM += d
        }
    }

    private fun updateHeading(p: GeoPoint) {
        val moved = recent.isEmpty() || recent.last().distanceToAsDouble(p) >= 3.0
        if (!moved) return // standing still: keep the previous heading
        recent.addLast(p)
        while (recent.size > 40) recent.removeFirst()
        // Most recent point that is far enough behind us
        for (i in recent.indices.reversed()) {
            val q = recent[i]
            if (q.distanceToAsDouble(p) >= HEADING_BASE_M) {
                heading = q.bearingTo(p).toFloat()
                headingTime = System.currentTimeMillis()
                return
            }
        }
        // Not enough movement yet: keep the previous heading (frozen while standing)
    }

    /** Shortest distance in meters from [p] to the polylines (local flat projection, fine at hiking scale). */
    fun distanceToPolylines(p: GeoPoint, lines: List<List<GeoPoint>>): Double {
        val kx = 111_320.0 * cos(Math.toRadians(p.latitude))
        val ky = 110_574.0
        var best = Double.MAX_VALUE
        for (line in lines) {
            for (i in 0 until line.size - 1) {
                val ax = (line[i].longitude - p.longitude) * kx
                val ay = (line[i].latitude - p.latitude) * ky
                val bx = (line[i + 1].longitude - p.longitude) * kx
                val by = (line[i + 1].latitude - p.latitude) * ky
                val dx = bx - ax
                val dy = by - ay
                val len2 = dx * dx + dy * dy
                val t = if (len2 == 0.0) 0.0 else (-(ax * dx + ay * dy) / len2).coerceIn(0.0, 1.0)
                val d = hypot(ax + t * dx, ay + t * dy)
                if (d < best) best = d
            }
        }
        return best
    }
}
