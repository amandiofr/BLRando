package fr.amandio.blrando

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.osmdroid.util.GeoPoint
import java.time.Instant
import kotlin.math.abs

/** Small rules that need no phone. */
class RulesTest {
    @After fun noTrack() { Session.reference = emptyList() }

    @Test fun versions() {
        assertTrue(AppUpdater.isNewerVersion("1.2.10", "1.2.9"))
        assertTrue(AppUpdater.isNewerVersion("1.3", "1.2.9"))
        assertFalse(AppUpdater.isNewerVersion("1.2.7", "1.2.7"))
        assertFalse(AppUpdater.isNewerVersion("1.2", "1.2.0"))
        assertFalse(AppUpdater.isNewerVersion("1.2.6", "1.2.7"))
    }

    @Test fun hotspotInterfaces() {
        for (name in listOf("ap_br_swlan0", "swlan0", "ap0", "ap_br_wlan1", "softap0")) assertEquals(name, true, WatchServer.isHotspotName(name))
        // Never a Wi-Fi we joined, mobile data, a VPN, this phone itself
        for (name in listOf("wlan0", "rmnet_data1", "tun0", "lo", "eth0", "p2p-wlan0-0")) assertEquals(name, false, WatchServer.isHotspotName(name))
        // To be checked with Android
        for (name in listOf("wlan1", "wlan2")) assertNull(name, WatchServer.isHotspotName(name))
    }

    /** A watch connected by Bluetooth asks through the phone: only its browser tells it from the phone's apps. */
    @Test fun watchBrowsers() {
        assertTrue(WatchServer.isWatchBrowser("User-Agent: Mozilla/5.0 (Linux; Tizen 5.5; SAMSUNG SM-R800) AppleWebKit/537.36"))
        assertTrue(WatchServer.isWatchBrowser("User-Agent: Mozilla/5.0 (Linux; Tizen 4.0) AppleWebKit/537.36"))
        assertFalse(WatchServer.isWatchBrowser("User-Agent: Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 Chrome/140.0.0.0 Mobile"))
        assertFalse(WatchServer.isWatchBrowser("User-Agent: Dalvik/2.1.0 (Linux; U; Android 16; SM-S931U1 Build/BP2A)"))
        assertFalse(WatchServer.isWatchBrowser(""))
    }

    /** A track [km] wide, from west to east. */
    private fun load(km: Double) { Session.reference = listOf(listOf(GeoPoint(48.5, 7.0), GeoPoint(48.5, 7.0 + km / 73.8))) }

    @Test fun zoomLimits() {
        assertEquals(17.0, WatchFeed.clampZoom(18.3), 0.0)
        assertEquals(13.0, WatchFeed.clampZoom(13.0), 0.0)
        assertEquals(10.0, WatchFeed.clampZoom(8.0), 0.0) // no track
        load(8.0)
        assertEquals(10.0, WatchFeed.clampZoom(8.0), 0.0)
        // The whole track needs a wider view than the usual limit: "zoom -" must not zoom in
        load(60.0)
        val whole = WatchRenderer.fit(Session.reference)!!.second
        assertTrue("$whole", whole < 9.0)
        assertEquals(whole, WatchFeed.clampZoom(whole - Session.ZOOM_STEP), 0.0)
        assertEquals(whole + Session.ZOOM_STEP, WatchFeed.clampZoom(whole + Session.ZOOM_STEP), 1e-9)
    }

    @Test fun distanceToTheTrack() {
        load(8.0)
        assertEquals(111.0, Session.distanceToPolylines(GeoPoint(48.501, 7.05), Session.reference), 1.0)
        assertEquals(0.0, Session.distanceToPolylines(GeoPoint(48.5, 7.05), Session.reference), 0.1)
    }

    @Test fun seaLevelFromTheGps() {
        assertEquals(47.9, Geoid.fromNmea("\$GNGGA,101112.00,4835.0,N,00744.0,E,1,12,0.8,151.8,M,47.9,M,,*5A")!!, 0.0)
        assertNull(Geoid.fromNmea("\$GNGGA,101112.00,,,,,0,00,,,M,,M,,*5A")) // no position yet
        assertNull(Geoid.fromNmea("\$GNRMC,101112.00,A,4835.0,N,00744.0,E,0.1,,241226,,,A*5A"))
    }

    @Test fun sunAndMoon() {
        // Strasbourg, 24 December 2026: sunset at 16:38 (UTC+1), full moon in the night before
        val noon = Instant.parse("2026-12-24T11:30:00Z").toEpochMilli()
        val sunset = Sky.sunset(noon, 48.58, 7.75)!!
        assertTrue(abs(sunset - Instant.parse("2026-12-24T15:38:00Z").toEpochMilli()) < 4 * 60_000)
        assertEquals(180.0, Sky.sun(noon, 48.58, 7.75).azimuth, 3.0)
        assertEquals(0.5, Sky.moon(Instant.parse("2026-12-24T01:28:00Z").toEpochMilli(), 48.58, 7.75).phase, 0.02)
        assertNull(Sky.sunset(noon, 80.0, 7.75)) // polar night
    }
}
