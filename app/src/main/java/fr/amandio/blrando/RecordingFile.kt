package fr.amandio.blrando

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.util.concurrent.Executors

/**
 * GPX file of a recording: Download/BLRando/AAAAMMJJ_HHMM.gpx, rewritten as the track grows.
 *
 * Rewriting a file empties it first: a phone that dies at that moment would leave nothing. So each version first
 * goes to a copy in the app's storage, written aside then renamed (one of the two is always complete). The copy is
 * deleted once the last version is in the Download folder: a copy found later is a recording that was cut short, or
 * could not be saved, and [recover] puts it in the Download folder.
 *
 * All the files are handled by one thread, in the order of the calls.
 */
object RecordingFile {
    private const val TAG = "BLRando"
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    private fun dir(ctx: Context) = File(ctx.filesDir, "recordings").apply { mkdirs() }

    /**
     * Saves [trail] under [name]; [last]: the recording is over. [onResult] (main thread) gets the file in the
     * Download folder, or null when it could not be written (storage full...): what was saved before is kept.
     */
    fun save(ctx: Context, name: String, trail: List<TrailPoint>, geoid: Double?, last: Boolean, onResult: (Uri?) -> Unit) {
        val app = ctx.applicationContext
        val points = ArrayList(trail) // the trail goes on growing on the main thread
        io.execute {
            val uri = try {
                val bytes = ByteArrayOutputStream().also { Gpx.write(it, name, points, geoid) }.toByteArray()
                // Fails when the storage is full: the file in Download is then left as it was
                replace(File(dir(app), "$name.gpx"), bytes)
                publish(app, name, bytes, last)
            } catch (e: Exception) {
                Log.e(TAG, "cannot save the recording", e)
                null
            }
            main.post { onResult(uri) }
        }
    }

    /** Puts in the Download folder the recordings that did not get there (app killed, storage full). */
    fun recover(ctx: Context) {
        val app = ctx.applicationContext
        val current = Session.recordName.takeIf { Session.recording }
        io.execute {
            dir(app).listFiles { f -> f.name.endsWith(".gpx") }?.forEach { copy ->
                val name = copy.name.removeSuffix(".gpx")
                if (name != current) try {
                    publish(app, name, copy.readBytes(), last = true)
                    Log.i(TAG, "recording $name recovered")
                } catch (e: Exception) {
                    Log.e(TAG, "cannot recover the recording $name", e)
                }
            }
        }
    }

    /** Writes the whole [file] aside, then puts it in place: it is never seen half-written. */
    private fun replace(file: File, bytes: ByteArray) {
        val tmp = File(file.path + ".tmp")
        try {
            FileOutputStream(tmp).use { it.write(bytes); it.fd.sync() }
            if (!tmp.renameTo(file)) throw java.io.IOException("cannot rename ${tmp.name}")
        } finally {
            tmp.delete()
        }
    }

    private fun publish(ctx: Context, name: String, bytes: ByteArray, last: Boolean): Uri {
        // Address of the file created in Download for this recording, kept in case the app is killed
        val link = File(dir(ctx), "$name.uri")
        var uri = if (link.exists()) Uri.parse(link.readText()) else null
        if (uri == null || !put(ctx, uri, bytes)) {
            uri = create(ctx, name)
            replace(link, uri.toString().toByteArray())
            if (!put(ctx, uri, bytes)) throw FileNotFoundException("$uri")
        }
        if (last) {
            File(dir(ctx), "$name.gpx").delete()
            link.delete()
        }
        return uri
    }

    /** False when the file no longer exists (deleted by the user during the recording). */
    private fun put(ctx: Context, uri: Uri, bytes: ByteArray): Boolean {
        val file = try {
            ctx.contentResolver.openFileDescriptor(uri, "wt")
        } catch (e: FileNotFoundException) {
            null
        } catch (e: SecurityException) {
            null // not ours any more
        } ?: return false
        file.use { f -> FileOutputStream(f.fileDescriptor).use { it.write(bytes); it.fd.sync() } }
        return true
    }

    private fun create(ctx: Context, name: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, "$name.gpx")
            put(MediaStore.Downloads.MIME_TYPE, "application/gpx+xml")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/BLRando")
        }
        return ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw java.io.IOException("cannot create $name.gpx in Download")
    }
}
