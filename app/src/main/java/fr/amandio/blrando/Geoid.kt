package fr.amandio.blrando

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.location.OnNmeaMessageListener
import android.location.altitude.AltitudeConverter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import org.osmdroid.util.GeoPoint
import java.util.concurrent.Executors

/**
 * Finds [Session.geoid], the height of the sea level above the WGS84 ellipsoid (about 48 m in Alsace): a GPS altitude
 * is measured from the ellipsoid, a GPX file gives altitudes above the sea.
 *
 * Android 14+ has a table for it; before, the GPS chip itself tells it (GGA sentences). It changes by a few meters
 * over 100 km: one value is enough for a hike, looked up again only after [AGAIN_M].
 */
class Geoid(private val ctx: Context) {
    private val lm = ctx.getSystemService(LocationManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val table = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE

    /** Where the value was looked up, and when it was last asked for. */
    private var foundAt: GeoPoint? = null
    private var askedAt = 0L

    private val nmea = OnNmeaMessageListener { sentence, _ -> fromNmea(sentence)?.let { Session.geoid = it } }

    @SuppressLint("MissingPermission") // called once the service has the location
    fun start() {
        if (!table) lm.addNmeaListener(nmea, main)
    }

    fun stop() {
        if (!table) lm.removeNmeaListener(nmea)
    }

    /** Main thread. The table is read on another one: it may load a file. */
    fun onFix(loc: Location) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || !loc.hasAltitude()) return
        val here = GeoPoint(loc.latitude, loc.longitude)
        foundAt?.let { if (it.distanceToAsDouble(here) < AGAIN_M) return }
        val now = SystemClock.elapsedRealtime()
        if (askedAt != 0L && now - askedAt < RETRY_MS) return
        askedAt = now
        val copy = Location(loc)
        io.execute {
            try {
                AltitudeConverter().addMslAltitudeToLocation(ctx.applicationContext, copy)
                val height = copy.altitude - copy.mslAltitudeMeters
                main.post { Session.geoid = height; foundAt = here }
            } catch (e: Exception) {
                Log.w("BLRando", "no sea level here: $e")
            }
        }
    }

    companion object {
        private const val AGAIN_M = 20_000.0
        private const val RETRY_MS = 60_000L
        private val io = Executors.newSingleThreadExecutor()

        /** Height of the sea level from a "$..GGA" sentence with a position, else null. */
        fun fromNmea(sentence: String): Double? {
            val f = sentence.split(',')
            // $GNGGA,time,lat,N,lon,E,quality,satellites,hdop,altitude,M,sea level,M,,*checksum
            if (f.size < 13 || !f[0].endsWith("GGA") || f[6].isEmpty() || f[6] == "0") return null
            return f[11].toDoubleOrNull()
        }
    }
}
