package fr.amandio.blrando

import android.content.Context
import android.content.pm.ApplicationInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Executors

/**
 * Link with the watch over Wi-Fi: the watch's web browser opens http://<phone>:PORT.
 * Only through the phone's own hotspot: on a shared Wi-Fi (home, office, hotel) anyone could
 * otherwise see the map with our position and start or stop the recording.
 *
 *   GET /                  -> home page, kept by the watch browser (AppCache) to find the phone again
 *   GET /blrando.appcache  -> its AppCache manifest
 *   GET /w                 -> redirect to the watch interface
 *   GET /watch/<file>      -> watch interface (index.html, style.css, main.js, link.js), bundled as assets
 *   GET /frame, /beat      -> last map frame / last heartbeat (JSON, see WatchFeed); 204 when the page has it already
 *                             (?seen=<its "at">): a frame is large, and asked for every second
 *   GET /msg?b=<base64>    -> message from the watch (JSON), handled by WatchLink
 */
object WatchServer {
    const val PORT = 8765
    private const val TAG = "BLRando"

    /** What a watch page gets; [at] tells one from the next (0 = nothing yet). */
    class Answer(val at: Long, json: String) {
        val body = json.toByteArray()
    }
    @Volatile var lastFrame = Answer(0, "{}")
    @Volatile var lastBeat = Answer(0, "{}")

    private var server: ServerSocket? = null
    private val pool = Executors.newFixedThreadPool(12) // several watches polling every second
    private val main = Handler(Looper.getMainLooper())

    @Synchronized
    fun start(ctx: Context) {
        if (server != null) return
        val app = ctx.applicationContext
        val s = try { ServerSocket(PORT) } catch (e: Exception) { Log.e(TAG, "watch server: ${e.message}"); return }
        server = s
        Thread({
            while (!s.isClosed) {
                val sock = try { s.accept() } catch (e: Exception) {
                    // Too many open files, network change...: it passes, the watch must find us again after
                    Log.w(TAG, "watch server: ${e.message}")
                    Thread.sleep(500)
                    continue
                }
                val origin = originOf(app, sock)
                if (origin == Origin.REFUSED) { try { sock.close() } catch (_: Exception) {}; continue }
                pool.execute { handle(app, sock, origin) }
            }
            synchronized(this) { if (server === s) server = null } // the next start() opens a new one
        }, "watch-server").apply { isDaemon = true; start() }
        Log.i(TAG, "watch server on ${url(app) ?: "?"}")
    }

    /**
     * Is this network interface the phone's hotspot, by its name? Yes for Samsung's (ap_br_swlan0, swlan0) and Android's
     * own names (ap_br_wlan1, softap0). No for wlan0 (a Wi-Fi we joined) and rmnet (mobile data). Null for wlan1 and
     * the next ones: the hotspot of some phones, or a second Wi-Fi we joined.
     */
    internal fun isHotspotName(name: String): Boolean? = when {
        name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("softap") -> true
        Regex("wlan[1-9]").matches(name) -> null
        else -> false
    }

    private fun isHotspot(ctx: Context, name: String) = isHotspotName(name) ?: !joined(ctx, name)

    /** The interface is a Wi-Fi we joined: Android got an address or a way out from it. In doubt, yes. */
    @Suppress("DEPRECATION") // allNetworks: its replacement only tells the networks to come
    private fun joined(ctx: Context, name: String): Boolean = try {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        cm.allNetworks.any { network ->
            val link = cm.getLinkProperties(network)
            link?.interfaceName == name && (link.dhcpServerAddress != null || link.routes.any { it.isDefaultRoute } ||
                cm.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) != false)
        }
    } catch (e: Exception) {
        Log.w(TAG, "network $name: $e")
        true
    }

    private enum class Origin { HOTSPOT, THIS_PHONE, REFUSED }

    /**
     * Who asks: a device connected to the hotspot, or this phone itself at its hotspot address. The second one is a
     * watch too: while it is connected to the phone by Bluetooth, its requests don't use its Wi-Fi, Samsung's watch
     * app makes them for it. [handle] then checks that it is one ([isWatchBrowser]).
     * Debug builds also accept loopback: adb forward (tests from the PC) arrives that way.
     */
    private fun originOf(ctx: Context, sock: Socket): Origin {
        val local = sock.localAddress ?: return Origin.REFUSED
        val remote = sock.inetAddress ?: return Origin.REFUSED
        fun interfaceOf(a: InetAddress) = try { NetworkInterface.getByInetAddress(a)?.name } catch (_: Exception) { null }
        if (local.isLoopbackAddress) {
            val debug = ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
            return if (debug) Origin.HOTSPOT else Origin.REFUSED
        }
        if (interfaceOf(local)?.let { isHotspot(ctx, it) } != true) return Origin.REFUSED
        return if (interfaceOf(remote) != null) Origin.THIS_PHONE else Origin.HOTSPOT
    }

    /**
     * Browser of a Samsung watch. Keeps this phone's other apps away from our position, which they could read here
     * without the location permission; one that pretends to be a watch would still get it.
     */
    internal fun isWatchBrowser(userAgent: String) = Regex("Tizen|SM-R\\d{3}").containsMatchIn(userAgent)

    /** Address to type in the watch browser, null while the hotspot is off. */
    fun url(ctx: Context): String? {
        val ip = NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && isHotspot(ctx, it.name) }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .map { it.hostAddress }
            .firstOrNull { it.startsWith("192.168.") || it.startsWith("10.") || it.startsWith("172.") }
            ?: return null
        // The home page: short to type, and the watch browser can bookmark it
        return "http://$ip:$PORT"
    }

    private fun handle(ctx: Context, sock: Socket, origin: Origin) {
        sock.use { s ->
            try {
                s.soTimeout = 10_000
                val input = BufferedInputStream(s.getInputStream())
                val requestLine = readLine(input) ?: return
                var userAgent = ""
                while (true) {
                    val l = readLine(input) ?: break
                    if (l.isEmpty()) break
                    if (l.startsWith("User-Agent:", ignoreCase = true)) userAgent = l
                }
                if (origin == Origin.THIS_PHONE && !isWatchBrowser(userAgent)) {
                    Log.w(TAG, "watch server: app of this phone refused ($userAgent)")
                    return
                }
                val path = requestLine.split(" ").getOrNull(1) ?: "/"
                val (route, query) = path.split("?", limit = 2).let { it[0] to it.getOrNull(1) }
                val out = s.getOutputStream()
                if (route == "/frame" || route == "/beat") noteWatch(pageId(query), query, userAgent)
                when {
                    // Home: a plain page the watch browser can bookmark, with a button to the map
                    route == "/" -> home(ctx, out)
                    route == "/blrando.appcache" -> manifest(ctx, out)
                    // The kept home page looks for the phone with it, from its old address (CORS)
                    route == "/ping" -> send(out, 200, "text/plain", "BLRando".toByteArray(), cors = true)
                    route == "/w" || route == "/w/" -> redirect(out, "/watch/index.html")
                    route == "/frame" -> { wakeFeed(ctx, pageId(query), screenOn(query)); answer(out, query, lastFrame) }
                    route == "/beat" -> { wakeFeed(ctx, pageId(query), screenOn(query)); answer(out, query, lastBeat) }
                    route == "/msg" -> {
                        val b = param(query, "b")
                        if (b != null) {
                            val json = JSONObject(String(Base64.decode(URLDecoder.decode(b, "UTF-8"), Base64.DEFAULT)))
                            main.post { WatchLink.onMessage(ctx, json) }
                        }
                        send(out, 204, "text/plain", ByteArray(0))
                    }
                    route.startsWith("/watch/") -> asset(ctx, out, route.removePrefix("/watch/"))
                    else -> send(out, 404, "text/plain", "not found".toByteArray())
                }
            } catch (e: Exception) {
                Log.w(TAG, "watch server request: ${e.message}")
            }
        }
    }

    @Volatile private var lastWake = 0L
    /** Last time the watch asked for /frame or /beat. */
    @Volatile var lastPoll = 0L

    /**
     * The watch is polling but nothing feeds it (BLRando was reinstalled or killed while the watch
     * page stayed open, so its "hello" is long gone): act as if it had just said hello.
     * [screenOn] comes with each poll: a "screen" message lost on the way would otherwise freeze the map for good.
     */
    private fun wakeFeed(ctx: Context, id: String, screenOn: Boolean?) {
        val now = System.currentTimeMillis()
        lastPoll = now
        val asleep = !Session.watchScreenOn
        if (screenOn != null) Session.watchScreens[id] = screenOn
        Session.watchPolls[id] = now
        // The first watch screen back on (its page asks again): a new map at once, not at the next tick
        if (asleep && Session.watchScreenOn) TrackingService.feed?.let { feed -> main.post { feed.requestFrame() } }
        if (TrackingService.feed != null) return
        if (now - lastWake < 10_000) return
        lastWake = now
        main.post { WatchLink.onMessage(ctx, JSONObject().put("t", "hello").put("id", id)) }
    }

    /** Battery sent with the poll, and the watch model read from the browser's User-Agent (SM-R800...). */
    private fun noteWatch(id: String, query: String?, userAgent: String) {
        param(query, "batt")?.toIntOrNull()?.takeIf { it in 0..100 }?.let { Session.watchBatts[id] = it }
        Regex("SM-[A-Z]\\d{3}").find(userAgent)?.value?.let { Session.watchModels[id] = it }
    }

    /** "id" parameter of a poll (/frame?id=...): which watch page asks; "" for old pages. */
    private fun pageId(query: String?): String = param(query, "id")?.take(32) ?: ""

    /** "on" parameter of a poll: the watch page is on screen; null for old pages. */
    private fun screenOn(query: String?): Boolean? = param(query, "on")?.let { it == "1" }

    private fun param(query: String?, name: String): String? =
        query?.split("&")?.firstOrNull { it.startsWith("$name=") }?.substring(name.length + 1)

    private fun answer(out: OutputStream, query: String?, a: Answer) {
        val seen = a.at != 0L && param(query, "seen")?.toLongOrNull() == a.at
        send(out, if (seen) 204 else 200, "application/json", if (seen) ByteArray(0) else a.body)
    }

    private fun asset(ctx: Context, out: OutputStream, name: String) {
        if (name.contains("..") || name.isEmpty()) return send(out, 404, "text/plain", ByteArray(0))
        val bytes = try { ctx.assets.open("watch/$name").use { it.readBytes() } } catch (_: Exception) {
            return send(out, 404, "text/plain", "not found".toByteArray())
        }
        val type = when (name.substringAfterLast('.')) {
            "html" -> "text/html; charset=utf-8"
            "css" -> "text/css; charset=utf-8"
            "js" -> "application/javascript; charset=utf-8"
            "png" -> "image/png"
            "jpg" -> "image/jpeg"
            else -> "application/octet-stream"
        }
        send(out, 200, type, bytes)
    }

    /** Home page with its texts in the phone's language (some go into JavaScript strings: no double quote). */
    private fun home(ctx: Context, out: OutputStream) {
        fun text(id: Int) = ctx.getString(id).replace("\\", "").replace("\"", "'").replace("<", "")
        val html = ctx.assets.open("watch/home.html").use { it.readBytes() }.toString(Charsets.UTF_8)
            .replace("{{open_map}}", text(R.string.home_open_map))
            .replace("{{bookmark}}", text(R.string.home_bookmark))
            .replace("{{searching}}", text(R.string.home_searching))
            .replace("{{not_found}}", text(R.string.home_not_found))
        // Not "no-store": the watch browser must be allowed to keep it in its AppCache
        send(out, 200, "text/html; charset=utf-8", html.toByteArray(), "no-cache")
    }

    /**
     * AppCache manifest of the home page. It changes with each install of BLRando and with the
     * language, so the watch then takes the new page; everything else still comes from the network.
     */
    private fun manifest(ctx: Context, out: OutputStream) {
        val installed = try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).lastUpdateTime } catch (_: Exception) { 0L }
        val lang = ctx.resources.configuration.locales[0].toLanguageTag()
        val body = "CACHE MANIFEST\n# $installed $lang\nNETWORK:\n*\n"
        send(out, 200, "text/cache-manifest", body.toByteArray(), "no-cache")
    }

    private fun redirect(out: OutputStream, to: String) {
        out.write("HTTP/1.1 302 Found\r\nLocation: $to\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
        out.flush()
    }

    private fun send(out: OutputStream, code: Int, type: String, body: ByteArray, cache: String = "no-store", cors: Boolean = false) {
        val status = when (code) { 200 -> "OK"; 204 -> "No Content"; else -> "Not Found" }
        out.write(("HTTP/1.1 $code $status\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
            "Cache-Control: $cache\r\n" + (if (cors) "Access-Control-Allow-Origin: *\r\n" else "") + "Connection: close\r\n\r\n").toByteArray())
        out.write(body)
        out.flush()
    }

    private fun readLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c == -1) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
            if (sb.length > 8192) return sb.toString()
        }
    }
}
