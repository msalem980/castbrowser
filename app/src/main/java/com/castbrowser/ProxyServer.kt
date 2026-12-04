package com.castbrowser

import android.content.Context
import android.util.Log
import android.webkit.CookieManager
import com.google.android.gms.net.CronetProviderInstaller
import org.chromium.net.CronetEngine
import fi.iki.elonen.NanoHTTPD
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Headers a video host expects. WebView often doesn't tell us which Referer the player sent,
 * so this holds several likely values (the player frame, its origin, the page, none) and the
 * relay uses whichever one the host accepts, then sticks with it.
 */
class RequestContext(
    referers: List<String?>,
    val userAgent: String,
    /** Origin of the page frame that plays the video; the browser fetches through that frame. */
    val frameOrigin: String? = null,
) {
    /** Set once the host has refused direct requests but accepted the browser's. */
    @Volatile var useBrowser = false

    val candidates: List<String?> = buildList {
        // Browsers send only "https://site/" as the Referer to other sites (the default
        // strict-origin-when-cross-origin policy), so try that form first, then the full URL.
        for (r in referers) {
            if (r.isNullOrBlank()) continue
            originOf(r)?.let { add("$it/") }
            add(r)
        }
        add(null)
    }.distinct()

    @Volatile var working = 0

    companion object {
        fun originOf(url: String?): String? =
            try { url?.let { URL(it).let { u -> "${u.protocol}://${u.authority}" } } } catch (e: Exception) { null }
    }
}

/**
 * A small HTTP server on the phone. The TV (and the local player) fetch video through it, so that:
 *  - the request carries the site's Referer, Origin, User-Agent and cookies (no more gray screen),
 *  - every response has CORS headers (the Cast receiver needs them for HLS),
 *  - HLS playlists are rewritten so every segment also goes through here,
 *  - segments disguised as images get the right content type (and fake PNG headers removed),
 *  - subtitles are converted to WebVTT, the only text format the Default Media Receiver reads.
 */
class ProxyServer private constructor(port: Int) : NanoHTTPD(port) {

    enum class Role { PLAYLIST, SEGMENT, KEY, INIT, FILE }

    class Upstream(val conn: HttpURLConnection, val finalUrl: String)

    class BrowserResponse(val status: Int, val contentType: String?, val contentRange: String?, val finalUrl: String?, val body: ByteArray)

    interface BrowserFetcher {
        /** Blocks (never call on the main thread). Null when no frame of [frameOrigin] is available. */
        fun fetch(frameOrigin: String?, url: String, range: String?, timeoutMs: Long): BrowserResponse?
    }

    /** One response, from the network or from the browser. */
    private class Fetched(
        val code: Int,
        val contentType: String,
        val finalUrl: String,
        val contentRange: String?,
        val acceptRanges: String?,
        val length: Long,
        val stream: InputStream,
        val close: () -> Unit,
    )

    private class SubEntry(val url: String?, val ctx: RequestContext?, @Volatile var vtt: String?)

    private class RawStatus(private val code: Int) : NanoHTTPD.Response.IStatus {
        override fun getDescription(): String = "$code " + when (code) {
            200 -> "OK"; 206 -> "Partial Content"; 403 -> "Forbidden"; 404 -> "Not Found"
            416 -> "Range Not Satisfiable"; else -> "Status"
        }
        override fun getRequestStatus(): Int = code
    }

    private val log = java.util.ArrayDeque<String>()

    /** The last requests the relay made to video hosts, for the error dialog. */
    fun recentLog(): String = synchronized(log) { log.joinToString("\n") }

    private fun record(code: Int, via: String, referer: String?, url: String) {
        val u = try { URL(url) } catch (e: Exception) { null }
        val path = u?.path?.let { if (it.length > 40) "…" + it.takeLast(40) else it } ?: url.take(60)
        val time = java.text.SimpleDateFormat("HH:mm:ss", Locale.US).format(java.util.Date())
        val line = "$time  $code  $via  ref=${referer ?: "none"}\n    ${u?.host}$path"
        synchronized(log) {
            log.addLast(line)
            while (log.size > 25) log.removeFirst()
        }
    }

    /** A line about a request the page's own player made. */
    fun logPage(status: Int, kind: String, url: String) = record(status, "page $kind", null, url)

    // Playlists and keys exactly as the page's player received them, by URL.
    private val captured = ConcurrentHashMap<String, Pair<ByteArray, String>>()

    fun capture(url: String, body: ByteArray, contentType: String) {
        captured[url] = body to contentType
        if (captured.size > 200) captured.keys.firstOrNull()?.let { captured.remove(it) }
    }

    private val contexts = ConcurrentHashMap<String, RequestContext>()
    private val subs = ConcurrentHashMap<Int, SubEntry>()
    private val subIds = AtomicInteger(1)

    companion object {
        private val REFUSED = setOf(401, 403, 404, 410)

        const val DEFAULT_UA =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

        @Volatile private var shared: ProxyServer? = null

        /** Lets the relay ask the page itself (the video player's frame) to download something. */
        @Volatile var browserFetcher: BrowserFetcher? = null

        /** Chrome's network stack from Google Play services. Null until ready, or if unavailable. */
        @Volatile var cronet: CronetEngine? = null
            private set

        fun initNetwork(ctx: Context) {
            val app = ctx.applicationContext
            try {
                CronetProviderInstaller.installProvider(app).addOnCompleteListener { task ->
                    try {
                        cronet = CronetEngine.Builder(app)
                            .enableHttp2(true)
                            .enableQuic(true)
                            .enableBrotli(true)
                            .build()
                        Log.i("CastBrowser", "Relay uses Cronet ${cronet?.versionString} (installer ok=${task.isSuccessful})")
                    } catch (e: Throwable) {
                        Log.w("CastBrowser", "Cronet unavailable, using plain HTTP client", e)
                    }
                }
            } catch (e: Throwable) {
                Log.w("CastBrowser", "Cronet installer failed", e)
            }
        }

        fun get(): ProxyServer = shared?.takeIf { it.isAlive } ?: startShared()

        @Synchronized
        fun startShared(): ProxyServer {
            shared?.let { if (it.isAlive) return it }
            var last: Exception? = null
            for (p in 8765..8790) {
                try {
                    val s = ProxyServer(p)
                    s.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true)
                    shared = s
                    return s
                } catch (e: IOException) {
                    last = e
                }
            }
            throw IllegalStateException("No free port for the relay server", last)
        }
    }

    // ---------- public API ----------

    fun localBase() = "http://127.0.0.1:$listeningPort"
    fun lanBase(ip: String) = "http://$ip:$listeningPort"

    fun registerContext(ctx: RequestContext): String {
        val id = UUID.randomUUID().toString().substring(0, 8)
        contexts[id] = ctx
        return id
    }

    fun streamUrl(base: String, sid: String, target: String, role: Role): String {
        val name = when (role) {
            Role.PLAYLIST -> "m.m3u8"
            Role.KEY -> "k.key"
            Role.INIT -> "i.mp4"
            Role.SEGMENT -> "f." + segmentExt(target)
            Role.FILE -> "v." + fileExt(target)
        }
        return "$base/s/$sid/$name?u=" + URLEncoder.encode(target, "UTF-8")
    }

    fun registerRemoteSub(url: String, ctx: RequestContext?): Int {
        val id = subIds.getAndIncrement()
        subs[id] = SubEntry(url, ctx, null)
        return id
    }

    fun registerTextSub(text: String): Int {
        val id = subIds.getAndIncrement()
        subs[id] = SubEntry(null, null, SubtitleConverter.toVtt(text))
        return id
    }

    fun subUrl(base: String, id: Int) = "$base/sub/$id.vtt"

    fun fetchBytes(url: String, ctx: RequestContext?): Pair<ByteArray, String> {
        val f = fetch(url, ctx, null)
        val bytes = readAll(f)
        if (f.code >= 400) throw IOException("HTTP ${f.code} for $url")
        return bytes to f.finalUrl
    }

    /**
     * Gets [target] directly (Chrome network stack, trying Referer variants). If the host refuses,
     * asks the page's own player frame to fetch it, which sends exactly what the browser sends.
     */
    private fun fetch(target: String, ctx: RequestContext?, range: String?): Fetched {
        if (range == null) captured[target]?.let { (body, type) ->
            record(200, "captured from page", null, target)
            return Fetched(200, type, target, null, null, body.size.toLong(), ByteArrayInputStream(body)) {}
        }
        if (ctx != null && ctx.useBrowser) browserFetch(target, ctx, range)?.let { return it }
        val up = try { open(target, ctx, range) } catch (e: IOException) { null }
        if (up != null) {
            val code = up.conn.responseCode
            if (code !in REFUSED || ctx == null) return fromConn(up)
            val b = browserFetch(target, ctx, range)
            if (b != null && b.code !in REFUSED) {
                ctx.useBrowser = true
                up.conn.disconnect()
                return b
            }
            return fromConn(up)
        }
        browserFetch(target, ctx, range)?.let { return it }
        throw IOException("Can't reach $target")
    }

    private fun fromConn(up: Upstream): Fetched {
        val c = up.conn
        val code = c.responseCode
        val encoding = c.getHeaderField("Content-Encoding")
        val len = if (encoding != null && !encoding.equals("identity", true)) -1L else c.contentLengthLong
        val stream = if (code >= 400) {
            try { c.errorStream } catch (e: Exception) { null } ?: ByteArrayInputStream(ByteArray(0))
        } else c.inputStream
        return Fetched(
            code, c.contentType ?: "", up.finalUrl, c.getHeaderField("Content-Range"),
            c.getHeaderField("Accept-Ranges"), len, stream
        ) { c.disconnect() }
    }

    private fun browserFetch(target: String, ctx: RequestContext?, range: String?): Fetched? {
        val fetcher = browserFetcher ?: return null
        val r = try { fetcher.fetch(ctx?.frameOrigin, target, range, 30_000) } catch (e: Exception) { null }
        if (r == null) {
            record(0, "browser (no player frame)", ctx?.frameOrigin, target)
            return null
        }
        record(r.status, "browser", ctx?.frameOrigin, target)
        if (r.status <= 0) {
            record(0, "browser failed: ${r.contentType ?: "?"}", ctx?.frameOrigin, target)
            return null
        }
        return Fetched(
            r.status, r.contentType ?: "", r.finalUrl?.takeIf { it.startsWith("http") } ?: target,
            r.contentRange, null, r.body.size.toLong(), ByteArrayInputStream(r.body)
        ) {}
    }

    private fun readAll(f: Fetched): ByteArray = try { f.stream.use { it.readBytes() } } finally { f.close() }

    /** Opens [target], trying the context's Referer candidates until the host stops answering 401/403. */
    fun open(target: String, ctx: RequestContext?, range: String?): Upstream {
        if (ctx == null) return openWith(target, null, DEFAULT_UA, range)
        val first = ctx.working.coerceIn(0, ctx.candidates.size - 1)
        val order = listOf(first) + ctx.candidates.indices.filter { it != first }
        var last: Upstream? = null
        for (i in order) {
            last?.conn?.disconnect()
            val up = openWith(target, ctx.candidates[i], ctx.userAgent, range)
            val code = up.conn.responseCode
            // Some video hosts disguise a refused request as 404, so retry on that too.
            if (code !in REFUSED) {
                ctx.working = i
                return up
            }
            last = up
        }
        return last!!
    }

    private fun openWith(target: String, referer: String?, ua: String, range: String?): Upstream {
        var url = target
        val origin = RequestContext.originOf(referer)
        repeat(8) {
            val u = URL(url)
            val engine = cronet
            val cronetConn = try { engine?.openConnection(u) } catch (e: Throwable) { null }
            val viaCronet = cronetConn != null
            val raw = cronetConn ?: u.openConnection()
            val c = (raw as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = 30_000
                // Same headers Chrome sends for a video player's cross-site request.
                setRequestProperty("User-Agent", ua)
                setRequestProperty("Accept", "*/*")
                setRequestProperty("Accept-Language", acceptLanguage())
                setRequestProperty("Sec-Fetch-Dest", "empty")
                setRequestProperty("Sec-Fetch-Mode", "cors")
                setRequestProperty("Sec-Fetch-Site", fetchSite(referer, u))
                if (referer != null) setRequestProperty("Referer", referer)
                if (origin != null) setRequestProperty("Origin", origin)
                cookiesFor(url)?.let { setRequestProperty("Cookie", it) }
                range?.let { setRequestProperty("Range", it) }
            }
            val code = c.responseCode
            record(code, if (viaCronet) "chrome-net" else "basic-net", referer, url)
            val loc = c.getHeaderField("Location")
            if (code in 300..399 && code != 304 && loc != null) {
                url = URL(URL(url), loc).toString()
                c.disconnect()
                return@repeat
            }
            return Upstream(c, url)
        }
        throw IOException("Too many redirects")
    }

    // ---------- HTTP handling ----------

    override fun serve(session: IHTTPSession): Response {
        if (session.method == Method.OPTIONS) return cors(newFixedLengthResponse(Response.Status.OK, MIME_PLAINTEXT, ""))
        val uri = session.uri ?: "/"
        return try {
            when {
                uri.startsWith("/sub/") -> serveSub(uri)
                uri.startsWith("/s/") -> serveStream(session, uri)
                uri == "/ping" -> cors(newFixedLengthResponse("ok"))
                else -> notFound()
            }
        } catch (e: Exception) {
            cors(newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, e.toString()))
        }
    }

    private fun serveSub(uri: String): Response {
        val id = uri.removePrefix("/sub/").substringBefore('.').toIntOrNull() ?: return notFound()
        val entry = subs[id] ?: return notFound()
        var vtt = entry.vtt
        if (vtt == null) {
            val (bytes, _) = fetchBytes(entry.url ?: return notFound(), entry.ctx)
            vtt = SubtitleConverter.toVtt(SubtitleConverter.decode(bytes))
            entry.vtt = vtt
        }
        return cors(newFixedLengthResponse(Response.Status.OK, "text/vtt; charset=utf-8", vtt))
    }

    private fun serveStream(session: IHTTPSession, uri: String): Response {
        val parts = uri.split('/')
        val sid = parts.getOrNull(2) ?: ""
        val name = parts.getOrNull(3) ?: ""
        val role = name.firstOrNull() ?: 'v'
        val target = session.parameters["u"]?.firstOrNull() ?: return notFound()
        val ctx = contexts[sid]
        val host = session.headers["host"] ?: "127.0.0.1:$listeningPort"
        val base = "http://$host"
        val range = if (role == 'm') null else session.headers["range"]

        val f = fetch(target, ctx, range)
        val code = f.code

        if (code >= 400) {
            val err = try { readAll(f) } catch (e: Exception) { ByteArray(0) }
            return cors(newFixedLengthResponse(RawStatus(code), MIME_PLAINTEXT, ByteArrayInputStream(err), err.size.toLong()))
        }

        val upstreamType = f.contentType.lowercase(Locale.ROOT)

        // Playlists: rewrite every URI so it also comes through this server.
        if (role == 'm' || upstreamType.contains("mpegurl")) {
            val bytes = readAll(f)
            val text = String(bytes, Charsets.UTF_8).removePrefix("\uFEFF")
            if (text.trimStart().startsWith("#EXTM3U")) {
                val out = HlsRewriter.rewrite(text, f.finalUrl) { abs, r -> streamUrl(base, sid, abs, r) }
                return cors(newFixedLengthResponse(Response.Status.OK, "application/vnd.apple.mpegurl", out))
            }
            val mime = upstreamType.substringBefore(';').ifEmpty { "application/octet-stream" }
            return cors(newFixedLengthResponse(RawStatus(code), mime, ByteArrayInputStream(bytes), bytes.size.toLong()))
        }

        var mime = upstreamType.substringBefore(';').trim().ifEmpty { "application/octet-stream" }
        val ext = name.substringAfter('.', "")
        val looksWrong = mime.startsWith("image/") || mime.startsWith("text/html") ||
            mime == "text/plain" || mime.contains("octet-stream")

        when (role) {
            'f' -> {
                if (looksWrong && ext != "vtt" && ext != "webvtt") mime = segmentMime(ext)
                // Some hosts hide TS segments behind a fake image header. Cut it off.
                if (upstreamType.startsWith("image/") && range == null && ext == "ts") {
                    val bytes = readAll(f)
                    val off = findTsStart(bytes)
                    return cors(newFixedLengthResponse(
                        Response.Status.OK, mime,
                        ByteArrayInputStream(bytes, off, bytes.size - off), (bytes.size - off).toLong()
                    ))
                }
            }
            'v' -> if (looksWrong) mime = fileMime(ext)
            'i' -> if (looksWrong) mime = "video/mp4"
        }

        val resp = if (f.length >= 0) newFixedLengthResponse(RawStatus(code), mime, f.stream, f.length)
        else newChunkedResponse(RawStatus(code), mime, f.stream)
        f.contentRange?.let { resp.addHeader("Content-Range", it) }
        resp.addHeader("Accept-Ranges", f.acceptRanges ?: "bytes")
        return cors(resp)
    }

    // ---------- helpers ----------

    private fun cors(r: Response): Response {
        r.addHeader("Access-Control-Allow-Origin", "*")
        r.addHeader("Access-Control-Allow-Methods", "GET, HEAD, OPTIONS")
        r.addHeader("Access-Control-Allow-Headers", "Range, Content-Type, Accept, Origin, *")
        r.addHeader("Access-Control-Expose-Headers", "Content-Length, Content-Range, Accept-Ranges")
        return r
    }

    private fun notFound() = cors(newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "not found"))

    private fun acceptLanguage(): String {
        val l = Locale.getDefault()
        return if (l.language == "en") "en-US,en;q=0.9" else "${l.toLanguageTag()},${l.language};q=0.9,en-US;q=0.8,en;q=0.7"
    }

    private fun fetchSite(referer: String?, target: URL): String {
        if (referer == null) return "none"
        val r = try { URL(referer) } catch (e: Exception) { return "cross-site" }
        if (r.protocol == target.protocol && r.authority == target.authority) return "same-origin"
        fun site(h: String) = h.split('.').takeLast(2).joinToString(".")
        return if (site(r.host) == site(target.host)) "same-site" else "cross-site"
    }

    private fun cookiesFor(url: String): String? =
        try { CookieManager.getInstance().getCookie(url) } catch (e: Exception) { null }

    private fun pathExt(url: String): String =
        try { URL(url).path.substringAfterLast('/').substringAfterLast('.', "").lowercase(Locale.ROOT) } catch (e: Exception) { "" }

    private fun segmentExt(url: String): String {
        val e = pathExt(url)
        return if (e in setOf("ts", "m4s", "mp4", "m4a", "m4v", "aac", "vtt", "webvtt", "mp3")) e else "ts"
    }

    private fun fileExt(url: String): String {
        val e = pathExt(url)
        return if (e in setOf("mp4", "m4v", "webm", "mkv")) e else "mp4"
    }

    private fun segmentMime(ext: String) = when (ext) {
        "m4s", "mp4", "m4v" -> "video/mp4"
        "m4a" -> "audio/mp4"
        "aac" -> "audio/aac"
        "mp3" -> "audio/mpeg"
        else -> "video/mp2t"
    }

    private fun fileMime(ext: String) = when (ext) {
        "webm" -> "video/webm"
        "mkv" -> "video/x-matroska"
        else -> "video/mp4"
    }

    private fun findTsStart(b: ByteArray): Int {
        val sync = 0x47.toByte()
        var i = 0
        val limit = b.size - 188 * 2
        while (i < limit) {
            if (b[i] == sync && b[i + 188] == sync && b[i + 376] == sync) return i
            i++
        }
        return 0
    }
}

/** Rewrites every URI in an HLS playlist with [map]. Handles master and media playlists. */
object HlsRewriter {
    private val uriAttr = Regex("URI=\"([^\"]*)\"")

    fun rewrite(text: String, baseUrl: String, map: (String, ProxyServer.Role) -> String): String {
        val base = URL(baseUrl)
        val sb = StringBuilder(text.length + 2048)
        var nextIsPlaylist = false
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) { sb.append('\n'); continue }
            if (line.startsWith("#")) {
                if (line.startsWith("#EXT-X-STREAM-INF")) nextIsPlaylist = true
                if (line.contains("URI=\"")) {
                    val role = when {
                        line.startsWith("#EXT-X-MEDIA:") || line.startsWith("#EXT-X-I-FRAME-STREAM-INF") ||
                            line.startsWith("#EXT-X-RENDITION-REPORT") -> ProxyServer.Role.PLAYLIST
                        line.startsWith("#EXT-X-KEY") || line.startsWith("#EXT-X-SESSION-KEY") -> ProxyServer.Role.KEY
                        line.startsWith("#EXT-X-MAP") -> ProxyServer.Role.INIT
                        else -> ProxyServer.Role.SEGMENT
                    }
                    sb.append(uriAttr.replace(line) { m ->
                        val v = m.groupValues[1]
                        if (v.isEmpty() || v.startsWith("data:") || v.startsWith("skd:")) m.value
                        else "URI=\"" + map(resolve(base, v), role) + "\""
                    })
                } else {
                    sb.append(line)
                }
            } else {
                val role = if (nextIsPlaylist) ProxyServer.Role.PLAYLIST else ProxyServer.Role.SEGMENT
                sb.append(map(resolve(base, line), role))
                nextIsPlaylist = false
            }
            sb.append('\n')
        }
        return sb.toString()
    }

    private fun resolve(base: URL, ref: String): String =
        try { URL(base, ref).toString() } catch (e: Exception) { ref }
}
