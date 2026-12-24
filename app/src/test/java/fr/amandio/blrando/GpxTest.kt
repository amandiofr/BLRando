package fr.amandio.blrando

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.kxml2.io.KXmlParser
import org.osmdroid.util.GeoPoint
import java.io.ByteArrayOutputStream

class GpxTest {
    private fun parse(xml: String) = Gpx.parse(xml.byteInputStream(), KXmlParser())

    private fun write(points: List<TrailPoint>, geoid: Double?) =
        ByteArrayOutputStream().also { Gpx.write(it, "A & B <1>", points, geoid) }.toString("UTF-8")

    private val walk = listOf(
        TrailPoint(GeoPoint(48.5, 7.7, 200.0), 0),
        TrailPoint(GeoPoint(48.501, 7.701, 210.0), 60_000),
        TrailPoint(GeoPoint(48.6, 7.8, 220.0), 120_000, segStart = true),
        TrailPoint(GeoPoint(48.601, 7.801, 0.0), 180_000),
    )

    @Test fun writtenFileCanBeReadAgain() {
        val track = parse(write(walk, geoid = 48.0))
        assertEquals("A & B <1>", track.name)
        assertEquals(listOf(2, 2), track.segments.map { it.size })
        assertEquals(48.601, track.segments[1][1].latitude, 1e-7)
        assertEquals(7.801, track.segments[1][1].longitude, 1e-7)
    }

    @Test fun altitudesAreAboveTheSea() {
        val xml = write(walk, geoid = 48.0)
        assertTrue(xml.contains("<ele>152.0</ele>"))
        assertEquals(3, Regex("<ele>").findAll(xml).count()) // the last point has none
        assertTrue(xml.contains("<time>1970-01-01T00:01:00Z</time>"))
        assertFalse(write(walk, geoid = null).contains("<ele>"))
    }

    @Test fun routesAndPointsOfInterest() {
        val track = parse("""<?xml version="1.0"?><gpx>
            <wpt lat="48.1" lon="7.1"><name>Parking du col</name><sym>Dot</sym></wpt>
            <wpt lat="48.2" lon="7.2"><name>Rocher</name><sym>Scenic Area</sym></wpt>
            <wpt lat="48.3" lon="7.3"><name>Source</name><sym>Water</sym></wpt>
            <rte><name>Tour</name><rtept lat="48.1" lon="7.1"/><rtept lat="48.2" lon="7.2"/></rte></gpx>""")
        assertEquals("Tour", track.name)
        assertEquals(1, track.segments.size)
        assertEquals(listOf(Gpx.Poi.Kind.PARKING, Gpx.Poi.Kind.PHOTO), track.pois.map { it.kind })
    }

    @Test fun fileWithoutTrack() {
        val track = parse("<gpx><trk><trkseg><trkpt lat='48' lon='7'/></trkseg></trk></gpx>")
        assertTrue(track.segments.isEmpty())
        assertNull(track.name)
    }
}
