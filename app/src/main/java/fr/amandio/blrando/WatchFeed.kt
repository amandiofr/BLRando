package fr.amandio.blrando

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import org.osmdroid.util.GeoPoint
import java.io.File

/**
 * Produces what the watch receives, from the tracking service (so it goes on with the phone screen off):
 *  - while the watch screen is on: a map frame every [PERIOD_MS] (or [LOW_BATT_PERIOD_MS] when the
 *    phone battery is low), and at once after a zoom change;
 *  - always: a small heartbeat without image every [BEAT_MS], so the watch can raise its alarms
 *    (link lost, GPS lost, off track, low battery) even with its screen off.
 * [WatchServer] hands them to the watch page. Debug builds also save the last ones in files/watch/, for
 * watch-preview/bridge.py.
 */
class WatchFeed(private val ctx: Context) {

    private val debug = ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

    /**
     * New message for the watch pages. "at" makes each one different: the page asks only for what it has not seen,
     * and a hiker standing still (same status for 30 s) must not look like "no link with the phone".
     */
    private fun publish(json: JSONObject) {
        val at = System.currentTimeMillis()
        val text = json.put("at", at).toString()
        val frame = json.optString("t") == "frame"
        val answer = WatchServer.Answer(at, text)
        if (frame) WatchServer.lastFrame = answer else WatchServer.lastBeat = answer
        if (debug) saveForDebug(if (frame) "frame.json" else "beat.json", text)
    }

    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("watch-render").apply { start() }
    private val worker = Handler(thread.looper)
    /** Tiles downloaded after an image was drawn without them: draw it again. */
    private val tiles = WatchTiles { main.post { requestFrame() } }
    private val renderer = WatchRenderer(tiles)
    /** Main thread only. */
    private var stopped = false
    private var busy = false
    private var pending = false

    private val loop = object : Runnable {
        override fun run() {
            if (Session.watchScreenOn) requestFrame()
            main.postDelayed(this, if (phoneBattery() in 0 until LOW_BATT) LOW_BATT_PERIOD_MS else PERIOD_MS)
        }
    }

    private val beat = object : Runnable {
        override fun run() {
            // The watch page stopped asking (watch gone, browser closed...): don't keep the GPS on for it.
            // It comes back by itself at its next request (WatchServer.wakeFeed).
            if (Session.watchConnected && System.currentTimeMillis() - WatchServer.lastPoll > GONE_MS) {
                Session.watchConnected = false
                TrackingService.sync(ctx)
            }
            publish(JSONObject().apply { put("t", "beat"); status(this) })
            main.postDelayed(this, BEAT_MS)
        }
    }

    fun start() {
        main.removeCallbacks(loop)
        main.removeCallbacks(beat)
        main.post(loop)
        main.postDelayed(beat, BEAT_MS)
    }

    fun stop() {
        main.removeCallbacks(loop)
        main.removeCallbacks(beat)
        stopped = true
        tiles.stop()
        thread.quitSafely()
    }

    private val installTime: Long = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).lastUpdateTime
    } catch (_: Exception) { 0L }

    /** Phone battery in percent, -1 if unknown. */
    private fun phoneBattery(): Int = try {
        ctx.getSystemService(android.os.BatteryManager::class.java)
            .getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
    } catch (_: Exception) { -1 }

    /** Status fields shared by frames and heartbeats. Main thread. */
    private fun status(o: JSONObject) {
        val min = Session.elapsedMs() / 60000
        o.put("rec", Session.recording)
        o.put("dist", WatchRenderer.km(Session.distanceM))
        o.put("dur", "${min / 60} h ${"%02d".format(min % 60)}")
        o.put("off", (if (Session.guiding && Session.offTrack) Session.distanceToReference?.toInt() else null) ?: JSONObject.NULL)
        o.put("guiding", Session.guiding)
        o.put("hasRef", Session.reference.isNotEmpty())
        o.put("gpsLost", Session.gpsLost())
        o.put("phoneBatt", phoneBattery())
        // Every watch still polling, with its model and battery, for the battery line of the watch menus
        val now = System.currentTimeMillis()
        o.put("watches", org.json.JSONArray().also { arr ->
            // A reloaded page gets a new id while the old one still counts for GONE_MS: for each model,
            // only the page that asked last (two watches of the same model would show as one)
            Session.watchPolls.filter { (id, t) -> id.isNotEmpty() && now - t < GONE_MS }.entries // "": adb tests
                .groupBy { Session.watchModels[it.key] ?: it.key }
                .map { (_, e) -> e.maxByOrNull { it.value }!!.key }
                .sorted().forEach { id ->
                arr.put(JSONObject().put("id", id)
                    .put("model", Session.watchModels[id] ?: "")
                    .put("batt", Session.watchBatts[id] ?: -1))
            }
        })
        // Same direction as the phone arrow: GPS course while walking, phone compass when standing still
        o.put("heading", Session.displayHeading?.let { Math.round(it) } ?: JSONObject.NULL)
        // Sun and moon for the rim marks: azimuth and altitude in degrees, moon phase 0..1 (0.5 = full)
        Session.position?.let { p ->
            val now = System.currentTimeMillis()
            val sun = Sky.sun(now, p.latitude, p.longitude)
            val moon = Sky.moon(now, p.latitude, p.longitude)
            val set = Sky.sunset(now, p.latitude, p.longitude)?.let {
                java.text.SimpleDateFormat("HH:mm", java.util.Locale.FRANCE).format(java.util.Date(it))
            }
            o.put("sun", JSONObject().put("az", Math.round(sun.azimuth)).put("alt", Math.round(sun.altitude))
                .put("set", set ?: JSONObject.NULL))
            o.put("moon", JSONObject().put("az", Math.round(moon.body.azimuth)).put("alt", Math.round(moon.body.altitude))
                .put("phase", Math.round(moon.phase * 1000) / 1000.0))
        }
        // Phone language (en, fr, de, pt): the watch page shows its texts in it (watch/i18n.js)
        o.put("lang", ctx.getString(R.string.lang_code))
        // Changes with each install of BLRando: the watch page reloads itself to get the new version
        o.put("ver", installTime)
    }

    /** From the watch: map dragged by (dx, dy) screen pixels. The view stops following the hiker. */
    fun onPan(dx: Double, dy: Double, seq: Int, watchId: String = "") {
        panSeqs[watchId] = seq // even without a position to move from: the watch must not wait for it
        val c = Session.watchCenter ?: Session.position?.let { GeoPoint(it.latitude, it.longitude) } ?: return
        Session.watchCenter = WatchRenderer.offset(c, Session.watchZoom, -dx, -dy)
        viewChanged()
    }

    /** The watch view changed: new frame, and the phone map follows. */
    private fun viewChanged() = Companion.viewChanged()

    /**
     * Last pan applied, for each watch page, echoed in frames: a watch drops its finger offset once a frame
     * includes its own last pan (one counter per watch: each watch numbers its own pans). Main thread.
     */
    private val panSeqs = HashMap<String, Int>()

    /** From the watch: bezel turned. Zooms around what the watch shows (the hiker, or the moved view). */
    fun onZoom(delta: Int) {
        Session.watchZoom = clampZoom(Session.roundZoom(Session.watchZoom + delta * Session.ZOOM_STEP))
        viewChanged()
    }

    /** Main thread: copy what the renderer needs, then render in the background. */
    fun requestFrame() {
        val pos = Session.position ?: return
        if (stopped) return
        // A frame is being drawn: draw again right after it, with the latest zoom
        if (busy) { pending = true; return }
        busy = true
        pending = false
        val here = GeoPoint(pos.latitude, pos.longitude)
        val free = Session.watchCenter
        val ends = Session.referenceEnds()
        val snap = WatchRenderer.Snapshot(
            center = free ?: here,
            zoom = Session.watchZoom,
            reference = Session.reference,
            trail = splitSegments(),
            // Moved view: the hiker is not at the center, the phone draws the position on the image
            marker = if (free != null) here else null,
            markerHeading = Session.displayHeading,
            start = ends?.first,
            finish = ends?.second,
            photos = Session.photoPois().map { it.point },
        )
        // "fit" (= free view) tells the watch: north up, no arrow at the center
        val st = JSONObject().also { status(it); it.put("fit", free != null); it.put("pans", JSONObject(panSeqs as Map<*, *>)) }
        worker.post {
            try {
                val json = renderer.frame(snap) {
                    val keys = st.keys()
                    while (keys.hasNext()) { val k = keys.next(); put(k, st.get(k)) }
                }
                publish(json)
            } catch (e: Exception) {
                Log.e("BLRando", "watch frame failed", e)
            } finally {
                main.post {
                    busy = false
                    if (pending) requestFrame()
                }
            }
        }
    }

    private fun splitSegments(): List<List<GeoPoint>> {
        val out = ArrayList<ArrayList<GeoPoint>>()
        for (tp in Session.trail) {
            if (out.isEmpty() || tp.segStart) out.add(ArrayList())
            out.last().add(tp.point)
        }
        return out
    }

    private fun saveForDebug(name: String, text: String) {
        try {
            val dir = File(ctx.filesDir, "watch").apply { mkdirs() }
            // Write then rename, so a reader never sees a half-written file
            val tmp = File(dir, "$name.tmp")
            tmp.writeText(text)
            tmp.renameTo(File(dir, name))
        } catch (e: Exception) {
            Log.w("BLRando", "cannot save watch frame: ${e.message}")
        }
    }

    companion object {
        /*
         * The shared view (Session.watchCenter / watchZoom) is kept even when no watch is connected:
         * a watch page opened later shows what the phone shows (fit or center done before it opened).
         */

        /**
         * "Englober": the whole reference track (or the trail), north up, on both devices.
         * The phone follows with its fixed zoom offset, which makes the track fill its screen too.
         */
        fun fitView(): Boolean {
            val fit = WatchRenderer.fit(listOf(Session.fitPoints())) ?: return false
            Session.watchCenter = fit.first
            Session.watchZoom = fit.second.coerceIn(3.0, MAX_ZOOM)
            viewChanged()
            return true
        }

        /** "Centrer": back to following the hiker, at the usual walking zoom, on both devices. */
        fun center() {
            Session.watchCenter = null
            Session.watchZoom = Session.CENTER_ZOOM
            Session.recenterSeq++
            viewChanged()
        }

        /** The shared view changed: new frame if a watch is connected, and the phone map follows. */
        fun viewChanged() {
            Session.watchViewSeq++
            TrackingService.feed?.requestFrame()
            Session.notifyChanged()
        }

        /** [zoom] within the limits of the bezel and of a pinch: from [MIN_ZOOM], or from the whole track if it is wider. */
        fun clampZoom(zoom: Double): Double {
            if (zoom >= MIN_ZOOM) return minOf(zoom, MAX_ZOOM)
            val whole = WatchRenderer.fit(listOf(Session.fitPoints()))?.second ?: MIN_ZOOM
            return maxOf(zoom, minOf(whole, MIN_ZOOM))
        }

        const val PERIOD_MS = 5_000L
        const val LOW_BATT_PERIOD_MS = 15_000L
        const val BEAT_MS = 10_000L
        /** No request from the watch for this long: it is gone. */
        const val GONE_MS = 120_000L
        /** Phone battery level (%) below which frames are spaced out. */
        const val LOW_BATT = 15
        const val MIN_ZOOM = 10.0
        const val MAX_ZOOM = 17.0
    }
}
