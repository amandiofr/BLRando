package fr.amandio.blrando

import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.util.LruCache
import org.osmdroid.tileprovider.modules.SqlTileWriter
import org.osmdroid.tileprovider.tilesource.OnlineTileSourceBase
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Map tiles of the watch image. They come from osmdroid's cache; missing ones are downloaded one by one on their own
 * thread, so a weak network never blocks the watch: the image is drawn without them after [WAIT_MS], and [onArrived]
 * asks for a new one as they come in.
 */
class WatchTiles(private val onArrived: () -> Unit) {

    private val source = App.OPEN_TOPO_MAP as OnlineTileSourceBase
    private val writer = SqlTileWriter()
    /** Decoded tiles, so consecutive frames don't re-read the database. */
    private val decoded = LruCache<Long, Bitmap>(48)
    /** Tiles that failed recently (no network...), not retried for [RETRY_MS]. */
    private val failed = ConcurrentHashMap<Long, Long>()
    /** The tile server refused (too many requests): nothing is asked before this time. */
    @Volatile private var pausedUntil = 0L

    private val loader = Executors.newSingleThreadExecutor()
    private val lock = ReentrantLock()
    private val idle = lock.newCondition()
    /** Still to download for the last image; replaced by each image, the view may have moved. */
    private val queue = ArrayDeque<Long>()
    private var loading = false

    /** The tiles of [wanted] that can be drawn now. Render thread only. */
    fun load(wanted: List<Long>): Map<Long, Bitmap> {
        val found = HashMap<Long, Bitmap>()
        val now = System.currentTimeMillis()
        val missing = wanted.filter { index ->
            val b = cached(index)
            if (b != null) found[index] = b
            b == null && now > pausedUntil && now - (failed[index] ?: 0L) > RETRY_MS
        }
        if (download(missing)) missing.forEach { index -> cached(index)?.let { found[index] = it } }
        return found
    }

    fun stop() {
        lock.withLock { queue.clear() }
        loader.shutdown()
    }

    private fun cached(index: Long): Bitmap? {
        decoded.get(index)?.let { return it }
        val b = (try { writer.loadTile(source, index) } catch (_: Exception) { null } as? BitmapDrawable)?.bitmap
        if (b != null) decoded.put(index, b)
        return b
    }

    /** Queues [missing] and waits a moment for them, so an image is complete at once on a good network. */
    private fun download(missing: List<Long>): Boolean = lock.withLock {
        queue.clear()
        if (missing.isEmpty()) return false
        queue.addAll(missing)
        if (!loading) {
            loading = true
            loader.execute { run() }
        }
        var left = TimeUnit.MILLISECONDS.toNanos(WAIT_MS)
        while (loading && left > 0) left = idle.awaitNanos(left)
        true
    }

    private fun run() {
        var arrived = 0
        var shownAt = System.currentTimeMillis()
        while (true) {
            val index = lock.withLock {
                queue.removeFirstOrNull().also { if (it == null) { loading = false; idle.signalAll() } }
            } ?: break
            // An image drawn during its download may have asked for it again
            if (writer.exists(source, index)) continue
            when (TilePrefetcher.download(source, writer, index)) {
                // Not in the cache all the same (storage full): not asked again at each image
                TilePrefetcher.Result.OK -> if (writer.exists(source, index)) arrived++ else failed[index] = System.currentTimeMillis()
                TilePrefetcher.Result.FAILED, TilePrefetcher.Result.OFFLINE -> failed[index] = System.currentTimeMillis()
                TilePrefetcher.Result.STOP -> {
                    pausedUntil = System.currentTimeMillis() + REFUSED_MS
                    lock.withLock { queue.clear() }
                }
            }
            val now = System.currentTimeMillis()
            if (arrived > 0 && now - shownAt > SHOW_MS) { arrived = 0; shownAt = now; onArrived() }
        }
        if (arrived > 0) onArrived()
    }

    private companion object {
        /** Longest time an image waits for its missing tiles. */
        const val WAIT_MS = 1_000L
        /** Slow network: the tiles received so far are shown this often. */
        const val SHOW_MS = 2_000L
        const val RETRY_MS = 60_000L
        const val REFUSED_MS = 600_000L
    }
}
