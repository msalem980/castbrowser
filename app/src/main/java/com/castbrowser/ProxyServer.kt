package com.castbrowser

import android.webkit.CookieManager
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
class RequestContext(referers: List<String?>, val userAgent: String) {
    val candidates: List<String?> = buildList {
        for (r in referers) {
            if (r.isNullOrBlank()) continue
            add(r)
            originOf(r)?.let { add("$it/") }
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

    private class SubEntry(val url: String?, val ctx: RequestContext?, @Volatile var vtt: String?)

    private class RawStatus(private val code: Int) : NanoHTTPD.Response.IStatus {
        override fun getDescription(): String = "$code " + when (code) {
            200 -> "OK"; 206 -> "Partial Content"; 403 -> "Forbidden"; 404 -> "Not Found"
            416 -> "Range Not Satisfiable"; else -> "Status"
        }
        override fun getRequestStatus(): Int = code
    }

    private val contexts = ConcurrentHashMap<String, RequestContext>()
    private val subs = ConcurrentHashMap<Int, SubEntry>()
    private val subIds = AtomicInteger(1)

    companion object {
        const val DEFAULT_UA =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

        @Volatile private var shared: ProxyServer? = null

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
        val up = open(url, ctx, null)
        val c = up.conn
        try {
            if (c.responseCode >= 400) throw IOException("HTTP ${c.responseCode} for $url")
            return c.inputStream.use { it.readBytes() } to up.finalUrl
        } finally {
            c.disconnect()
        }
    }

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
            if (code != 401 && code != 403) {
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
            val c = (URL(url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = 30_000
                setRequestProperty("User-Agent", ua)
                setRequestProperty("Accept", "*/*")
                if (referer != null) setRequestProperty("Referer", referer)
                if (origin != null) setRequestProperty("Origin", origin)
                cookiesFor(url)?.let { setRequestProperty("Cookie", it) }
                range?.let { setRequestProperty("Range", it) }
            }
            val code = c.responseCode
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

        val up = open(target, ctx, range)
        val conn = up.conn
        val code = conn.responseCode

        if (code >= 400) {
            val err = try { conn.errorStream?.use { it.readBytes() } } catch (e: Exception) { null } ?: ByteArray(0)
            conn.disconnect()
            return cors(newFixedLengthResponse(RawStatus(code), MIME_PLAINTEXT, ByteArrayInputStream(err), err.size.toLong()))
        }

        val upstreamType = (conn.contentType ?: "").lowercase(Locale.ROOT)

        // Playlists: rewrite every URI so it also comes through this server.
        if (role == 'm' || upstreamType.contains("mpegurl")) {
            val bytes = conn.inputStream.use { it.readBytes() }
            conn.disconnect()
            val text = String(bytes, Charsets.UTF_8).removePrefix("﻿")
            if (text.trimStart().startsWith("#EXTM3U")) {
                val out = HlsRewriter.rewrite(text, up.finalUrl) { abs, r -> streamUrl(base, sid, abs, r) }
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
                    val bytes = conn.inputStream.use { it.readBytes() }
                    conn.disconnect()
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

        val stream: InputStream = conn.inputStream
        val length = conn.contentLengthLong
        val resp = if (length >= 0) newFixedLengthResponse(RawStatus(code), mime, stream, length)
        else newChunkedResponse(RawStatus(code), mime, stream)
        conn.getHeaderField("Content-Range")?.let { resp.addHeader("Content-Range", it) }
        resp.addHeader("Accept-Ranges", conn.getHeaderField("Accept-Ranges") ?: "bytes")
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
