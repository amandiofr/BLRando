package fr.amandio.blrando

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioAttributes
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log

/**
 * Keeps GPS running with the screen off while the lifebuoy or the recording is on, or a watch is connected:
 * feeds [Session], vibrates when straying from the reference or when the GPS is lost, saves the recording.
 */
class TrackingService : Service(), LocationListener {

    private val handler = Handler(Looper.getMainLooper())
    private val lm by lazy { getSystemService(LocationManager::class.java) }
    private val geoid by lazy { Geoid(this) }
    private var listening = false

    /** Watch frames, produced while the service runs (screen off included). */
    private var watchFeed: WatchFeed? = null

    /** With the lifebuoy on, the phone must not doze off: without any GPS fix, nothing else would wake it up to alert. */
    private val awake by lazy {
        getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BLRando:lifebuoy").apply { setReferenceCounted(false) }
    }

    /** Saves the recording regularly, so a crash or a killed app loses at most [FLUSH_MS] of track. */
    private val flusher = object : Runnable {
        /** Recording and number of points of the last save: during a break, there is nothing new to write. */
        private var saved = 0L to 0

        override fun run() {
            val now = Session.startTime to Session.trail.size
            if (Session.recording && (now != saved || Session.saveFailed)) {
                saved = now
                saveRecording(this@TrackingService, last = false)
            }
            handler.postDelayed(this, FLUSH_MS)
        }
    }

    private val gpsWatchdog = object : Runnable {
        override fun run() {
            checkGps()
            handler.postDelayed(this, GPS_CHECK_MS)
        }
    }

    private val reminder = object : Runnable {
        override fun run() {
            vibrate(this@TrackingService, OFF_PATTERN)
            updateNotification() // the distance has changed
            handler.postDelayed(this, REMIND_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = this
        watchFeed = WatchFeed(this).also { it.start(); feed = it }
        WatchServer.start(this)
        Session.offTrackListener = { checkOffTrack() }
        handler.postDelayed(flusher, FLUSH_MS)
        handler.postDelayed(gpsWatchdog, GPS_CHECK_MS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            startForeground(NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            listen()
        } catch (e: Exception) {
            // Last guard only: [sync] doesn't start the service without the permissions it needs
            Log.e(TAG, "cannot track", e)
            refuse(this)
            stopSelf()
            return START_NOT_STICKY
        }
        if (Session.active) refresh() else stopSelf()
        return START_NOT_STICKY
    }

    @SuppressLint("MissingPermission") // checked by [sync]
    private fun listen() {
        if (listening) return
        lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper())
        geoid.start()
        listening = true
        Session.gpsOff = !lm.isProviderEnabled(LocationManager.GPS_PROVIDER)
        Session.serviceStart = System.currentTimeMillis()
        Session.notifyChanged() // the screen stops its own GPS updates
    }

    /** One of the switches changed. */
    @SuppressLint("WakelockTimeout") // released with the lifebuoy
    private fun refresh() {
        if (Session.guiding) awake.acquire() else if (awake.isHeld) awake.release()
        checkOffTrack()
        checkGps()
        updateNotification()
    }

    override fun onLocationChanged(location: Location) {
        geoid.onFix(location)
        Session.onFix(location, fromService = true)
        checkGps()
    }

    override fun onProviderDisabled(provider: String) = gpsSwitched(off = true)
    override fun onProviderEnabled(provider: String) = gpsSwitched(off = false)

    private fun gpsSwitched(off: Boolean) {
        Session.gpsOff = off
        checkGps()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (Session.recording) saveRecording(this, last = false)
        watchFeed?.stop()
        if (feed === watchFeed) feed = null
        watchFeed = null
        lm.removeUpdates(this)
        geoid.stop()
        listening = false
        if (awake.isHeld) awake.release()
        if (running === this) running = null
        Session.offTrackListener = null
        Session.serviceStart = 0L
        Session.notifyChanged() // the screen takes over the GPS updates
        super.onDestroy()
    }

    // ------------------------------------------------------------ alerts and notification

    /** The off-track alert is running (vibrations every [REMIND_MS]). */
    private var offAlert = false

    /**
     * Starts or stops the off-track alert. Called at each change, and when the service starts: the lifebuoy may have
     * been switched on when already away from the track.
     */
    private fun checkOffTrack() {
        val off = Session.guiding && Session.offTrack
        if (off == offAlert) return
        offAlert = off
        handler.removeCallbacks(reminder)
        if (off) reminder.run() else if (Session.guiding) vibrate(this, BACK_PATTERN)
        updateNotification()
    }

    /** The GPS is lost, as last shown (notification, screen). */
    private var gpsLost = false
    /** When the lost-GPS alert last vibrated, 0 = no alert: the GPS is fine, or the lifebuoy is off. */
    private var gpsAlertAt = 0L

    /**
     * Without position the lifebuoy sees nothing: its user must know, also when it is switched on with the GPS
     * already lost.
     */
    private fun checkGps() {
        val now = SystemClock.elapsedRealtime()
        val lost = Session.gpsLost()
        if (lost && Session.guiding) {
            if (gpsAlertAt == 0L || now - gpsAlertAt >= GPS_REMIND_MS) {
                gpsAlertAt = now
                vibrate(this, GPS_PATTERN)
            }
        } else if (gpsAlertAt != 0L) {
            gpsAlertAt = 0L
            if (Session.guiding) vibrate(this, BACK_PATTERN)
        }
        if (lost == gpsLost) return
        gpsLost = lost
        updateNotification()
        Session.notifyChanged()
    }

    private fun updateNotification() {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val parts = ArrayList<String>()
        if (Session.recording) parts.add(getString(if (Session.saveFailed) R.string.save_failed else R.string.notif_recording))
        if (Session.guiding) parts.add(
            if (Session.offTrack) getString(R.string.off_track, Session.distanceToReference?.toInt()?.toString() ?: "?")
            else getString(R.string.notif_buoy)
        )
        if (Session.gpsLost()) parts.add(getString(R.string.gps_lost))
        return Notification.Builder(this, App.CHANNEL)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle("BLRando")
            .setContentText(parts.joinToString(" · ").ifEmpty { getString(if (Session.watchConnected) R.string.notif_watch else R.string.notif_location) })
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp(this, 0))
            .build()
    }

    companion object {
        /** The running service's watch feed (for the bezel zoom and debug), null when stopped. */
        @Volatile var feed: WatchFeed? = null
            private set
        private var running: TrackingService? = null

        private const val TAG = "BLRando"
        private const val NOTIF_ID = 1
        private const val NOTIF_PROBLEM = 2
        private const val FLUSH_MS = 30_000L
        private const val REMIND_MS = 60_000L
        private const val GPS_CHECK_MS = 5_000L
        /** A gorge or a tunnel can last: repeated, but not as often as "off track". */
        private const val GPS_REMIND_MS = 300_000L
        /** Three long pulses: you left the track. */
        private val OFF_PATTERN = longArrayOf(0, 700, 300, 700, 300, 700)
        /** Five short pulses: the GPS is lost, or the recording cannot be saved. */
        private val GPS_PATTERN = longArrayOf(0, 200, 150, 200, 150, 200, 150, 200, 150, 200)
        /** One short pulse: back to normal. */
        private val BACK_PATTERN = longArrayOf(0, 200)

        /**
         * Starts, refreshes or stops the service to match [Session.active].
         * Returns false when Android would not let it run (watch command while the app is not on screen, without
         * "allow all the time" location or battery exemption): everything is then switched off and the user is told.
         */
        fun sync(ctx: Context): Boolean {
            val intent = Intent(ctx, TrackingService::class.java)
            if (!Session.active) {
                running = null // being stopped: switched on again right now, it needs a new start
                ctx.stopService(intent)
                return true
            }
            running?.let { it.refresh(); return true }
            // Checked before starting: once started, a service that cannot use the location crashes the app
            if (!mayTrack(ctx)) {
                Log.w(TAG, "tracking refused: location not allowed, or only while the app is on screen")
                refuse(ctx)
                return false
            }
            return try {
                ctx.startForegroundService(intent)
                true
            } catch (e: Exception) {
                Log.e(TAG, "cannot start tracking from the background", e)
                refuse(ctx)
                false
            }
        }

        private fun mayTrack(ctx: Context): Boolean {
            fun granted(p: String) = ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
            return granted(Manifest.permission.ACCESS_FINE_LOCATION) &&
                (Session.appVisible || granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
        }

        private fun refuse(ctx: Context) {
            if (Session.recording) saveRecording(ctx, last = true)
            Session.trackingRefused()
            // Open BLRando once on the phone: it asks for the permissions for watch-started tracking
            tellProblem(ctx, R.string.watch_cannot_start)
        }

        /** Notification about something to settle on the phone; it opens BLRando. */
        private fun tellProblem(ctx: Context, text: Int) {
            val n = Notification.Builder(ctx, App.CHANNEL)
                .setSmallIcon(R.drawable.ic_notif)
                .setContentTitle("BLRando")
                .setContentText(ctx.getString(text))
                .setContentIntent(openApp(ctx, 1))
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
                .build()
            ctx.getSystemService(NotificationManager::class.java).notify(NOTIF_PROBLEM, n)
        }

        private fun openApp(ctx: Context, requestCode: Int): PendingIntent = PendingIntent.getActivity(
            ctx, requestCode, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE,
        )

        // -------------------------------------------------------- recording

        /**
         * Stops the recording and writes its file. [onSaved] gets the file, or null when it could not be written: the
         * trail then stays in memory, to try again ([saveAgain]). Not called when nothing was walked (no file then).
         */
        fun stopRecording(ctx: Context, onSaved: (Uri?) -> Unit = {}) {
            if (!Session.recording) return
            Session.stopRecording()
            saveRecording(ctx, last = true, onSaved)
            sync(ctx)
        }

        fun saveAgain(ctx: Context, onSaved: (Uri?) -> Unit) = saveRecording(ctx, last = true, onSaved)

        /** Writes the trail to its GPX file; [last]: the recording is over. Main thread. */
        private fun saveRecording(ctx: Context, last: Boolean, onSaved: (Uri?) -> Unit = {}) {
            if (Session.trail.size < 2) return // nothing walked: no empty file in Downloads
            val app = ctx.applicationContext
            val name = Session.recordName
            RecordingFile.save(app, name, Session.trail, Session.geoid, last) { uri ->
                val failed = uri == null
                if (name == Session.recordName) {
                    if (failed && !Session.saveFailed) vibrate(app, GPS_PATTERN)
                    if (failed && last && !Session.appVisible) tellProblem(app, R.string.save_failed)
                    if (failed != Session.saveFailed) {
                        Session.saveFailed = failed
                        running?.updateNotification()
                        Session.notifyChanged()
                    }
                }
                onSaved(uri)
            }
        }

        // -------------------------------------------------------- vibration

        /** As an alarm: in battery saver, Android mutes the other vibrations. */
        private fun vibrate(ctx: Context, pattern: LongArray) {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                ctx.getSystemService(VibratorManager::class.java).defaultVibrator
            else @Suppress("DEPRECATION") ctx.getSystemService(Vibrator::class.java)
            val effect = VibrationEffect.createWaveform(pattern, -1)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                vibrator.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM))
            } else @Suppress("DEPRECATION") vibrator.vibrate(
                effect, AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build(),
            )
        }
    }
}
