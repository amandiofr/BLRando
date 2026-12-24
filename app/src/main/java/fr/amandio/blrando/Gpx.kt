package fr.amandio.blrando

import android.util.Xml
import org.osmdroid.util.GeoPoint
import org.xmlpull.v1.XmlPullParser
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

object Gpx {

    class Track(val name: String?, val segments: List<List<GeoPoint>>, val pois: List<Poi> = emptyList())

    /**
     * Point of interest of the GPX (wpt) that BLRando shows. Convention shared with GpxManager and the
     * photo-outing tool, on Garmin symbols (sym):
     *   parking: sym contains "parking", or the name starts with "Parking"   ("Parking Area", "Parking")
     *   finish:  sym contains "flag", "finish" or "arrival"                  ("Flag, Red")
     *   photo:   sym contains "photo", "camera", "scenic", "lookout", "viewpoint"  ("Scenic Area", "Lookout")
     * in that order of priority. Other waypoints are ignored.
     */
    class Poi(val kind: Kind, val point: GeoPoint, val name: String?) {
        enum class Kind { PARKING, FINISH, PHOTO }
    }

    fun poiKind(sym: String?, name: String?): Poi.Kind? {
        val s = sym?.lowercase(Locale.ROOT) ?: ""
        fun has(vararg w: String) = w.any { s.contains(it) }
        return when {
            has("parking") || name?.startsWith("Parking", ignoreCase = true) == true -> Poi.Kind.PARKING
            has("flag", "finish", "arrival") -> Poi.Kind.FINISH
            has("photo", "camera", "scenic", "lookout", "viewpoint") -> Poi.Kind.PHOTO
            else -> null
        }
    }

    /** Reads tracks (trkseg) and routes (rte) as polylines, and the waypoints of [Poi]. [parser]: for the tests. */
    fun parse(input: InputStream, parser: XmlPullParser = Xml.newPullParser()): Track {
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(input, null)
        val segments = ArrayList<MutableList<GeoPoint>>()
        var current: MutableList<GeoPoint>? = null
        var name: String? = null
        var inPoint = false
        val pois = ArrayList<Poi>()
        // Current waypoint: position, name, symbol
        var wpt: GeoPoint? = null
        var wptName: String? = null
        var wptSym: String? = null
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            val tag = parser.name?.substringAfter(':')
            when (event) {
                XmlPullParser.START_TAG -> when (tag) {
                    "trkseg", "rte" -> current = ArrayList<GeoPoint>().also { segments.add(it) }
                    "trkpt", "rtept" -> {
                        val lat = parser.getAttributeValue(null, "lat")?.toDoubleOrNull()
                        val lon = parser.getAttributeValue(null, "lon")?.toDoubleOrNull()
                        if (lat != null && lon != null) {
                            val seg = current ?: ArrayList<GeoPoint>().also { segments.add(it); current = it }
                            seg.add(GeoPoint(lat, lon))
                        }
                        inPoint = true
                    }
                    "wpt" -> {
                        val lat = parser.getAttributeValue(null, "lat")?.toDoubleOrNull()
                        val lon = parser.getAttributeValue(null, "lon")?.toDoubleOrNull()
                        wpt = if (lat != null && lon != null) GeoPoint(lat, lon) else null
                        wptName = null; wptSym = null
                        inPoint = true
                    }
                    "sym" -> if (wpt != null) wptSym = parser.nextText().trim()
                    "name" -> when {
                        wpt != null -> wptName = parser.nextText().trim().ifEmpty { null }
                        name == null && !inPoint -> name = parser.nextText().trim().ifEmpty { null }
                    }
                }
                XmlPullParser.END_TAG -> when (tag) {
                    "wpt" -> {
                        val p = wpt
                        val kind = poiKind(wptSym, wptName)
                        if (p != null && kind != null) pois.add(Poi(kind, p, wptName))
                        wpt = null; inPoint = false
                    }
                    "trkpt", "rtept" -> inPoint = false
                    "trkseg", "rte" -> current = null
                }
            }
            event = parser.next()
        }
        return Track(name, segments.filter { it.size >= 2 }, pois)
    }

    /**
     * [geoid]: height of the sea level above the ellipsoid (see [Geoid]), to write altitudes above the sea.
     * Unknown (null): no altitude at all rather than one that is wrong by tens of meters.
     */
    fun write(out: OutputStream, name: String, points: List<TrailPoint>, geoid: Double?) {
        val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        sb.append("<gpx version=\"1.1\" creator=\"BLRando\" xmlns=\"http://www.topografix.com/GPX/1/1\">\n")
        sb.append("  <trk>\n    <name>").append(escape(name)).append("</name>\n    <trkseg>\n")
        for ((i, tp) in points.withIndex()) {
            if (tp.segStart && i > 0) sb.append("    </trkseg>\n    <trkseg>\n")
            val p = tp.point
            sb.append(String.format(Locale.US, "      <trkpt lat=\"%.7f\" lon=\"%.7f\">", p.latitude, p.longitude))
            if (geoid != null && p.altitude != 0.0) sb.append(String.format(Locale.US, "<ele>%.1f</ele>", p.altitude - geoid))
            sb.append("<time>").append(iso.format(Date(tp.time))).append("</time></trkpt>\n")
        }
        sb.append("    </trkseg>\n  </trk>\n</gpx>\n")
        out.write(sb.toString().toByteArray(Charsets.UTF_8))
    }

    private fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}
