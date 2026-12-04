package com.castbrowser

import android.net.Uri
import java.util.Locale

enum class MediaKind(val label: String, val castMime: String) {
    HLS("HLS stream", "application/x-mpegurl"),
    MP4("MP4 file", "video/mp4"),
    WEBM("WebM file", "video/webm"),
    MKV("MKV file", "video/x-matroska"),
}

data class DetectedMedia(
    val url: String,
    val kind: MediaKind,
    /** The frame that requested it. Used as Referer, which many video hosts require. */
    val referer: String?,
    val time: Long = System.currentTimeMillis(),
) {
    fun describe(): String {
        val u = Uri.parse(url)
        val name = u.lastPathSegment?.takeLast(40) ?: ""
        return "${kind.label} · ${u.host ?: "?"}\n$name"
    }
}

data class DetectedSub(
    val url: String,
    val label: String,
    val lang: String?,
    val referer: String?,
    /** True when the label came from the page itself (a <track> tag or the player's config). */
    val labelFromPage: Boolean = false,
)

/** Everything video- or subtitle-like that the current page has loaded. Thread-safe. */
object MediaRegistry {
    private val lock = Any()
    private val media = LinkedHashMap<String, DetectedMedia>()
    private val subs = LinkedHashMap<String, DetectedSub>()

    /** Called on whatever thread found something. Listeners must hop to the main thread. */
    @Volatile var listener: (() -> Unit)? = null

    fun clear() {
        synchronized(lock) { media.clear(); subs.clear() }
        listener?.invoke()
    }

    fun addMedia(m: DetectedMedia) {
        val added = synchronized(lock) {
            if (media.containsKey(m.url)) false else { media[m.url] = m; true }
        }
        if (added) listener?.invoke()
    }

    fun addSub(s: DetectedSub) {
        val changed = synchronized(lock) {
            val old = subs[s.url]
            when {
                old == null -> { subs[s.url] = s; true }
                s.labelFromPage && !old.labelFromPage -> { subs[s.url] = s; true }
                else -> false
            }
        }
        if (changed) listener?.invoke()
    }

    /** Oldest first: on most sites the first HLS playlist is the master one. */
    fun mediaList(): List<DetectedMedia> = synchronized(lock) { ArrayList(media.values) }

    fun subList(): List<DetectedSub> = synchronized(lock) { ArrayList(subs.values) }
}

/** Looks at every network request the WebView makes (all frames, including iframes). */
object MediaSniffer {
    private val subExt = listOf(".vtt", ".srt", ".ass", ".ssa", ".webvtt")
    private val subJunk = listOf("thumb", "sprite", "preview", "storyboard", "chapters")

    fun inspect(url: String, headers: Map<String, String>?, pageUrl: String?) {
        if (!url.startsWith("http")) return
        val uri = Uri.parse(url)
        val path = (uri.path ?: return).lowercase(Locale.ROOT)
        val referer = headers?.entries?.firstOrNull { it.key.equals("Referer", true) }?.value ?: pageUrl

        val kind = kindForPath(path)
        if (kind != null) {
            MediaRegistry.addMedia(DetectedMedia(url, kind, referer))
            return
        }
        if (subExt.any { path.endsWith(it) } && subJunk.none { path.contains(it) }) {
            val name = Uri.decode(uri.lastPathSegment ?: "subtitle").substringBeforeLast('.')
            MediaRegistry.addSub(DetectedSub(url, name, Lang.guess(name), referer))
        }
    }

    fun kindForPath(path: String): MediaKind? = when {
        path.contains(".m3u8") -> MediaKind.HLS
        path.endsWith(".mp4") || path.endsWith(".m4v") -> MediaKind.MP4
        path.endsWith(".webm") -> MediaKind.WEBM
        path.endsWith(".mkv") -> MediaKind.MKV
        else -> null
    }

    fun kindForUrl(url: String): MediaKind? =
        kindForPath((Uri.parse(url).path ?: "").lowercase(Locale.ROOT))
}

object Lang {
    private val table = mapOf(
        "en" to listOf("en", "eng", "english"),
        "ar" to listOf("ar", "ara", "arabic", "عربي", "العربية"),
        "fr" to listOf("fr", "fre", "fra", "french"),
        "es" to listOf("es", "spa", "spanish", "español"),
        "de" to listOf("de", "ger", "deu", "german"),
        "pt" to listOf("pt", "por", "portuguese", "pt-br"),
        "it" to listOf("it", "ita", "italian"),
        "ru" to listOf("ru", "rus", "russian"),
        "tr" to listOf("tr", "tur", "turkish"),
        "ja" to listOf("ja", "jpn", "japanese"),
        "id" to listOf("ind", "indonesian"),
    )

    fun guess(text: String): String? {
        val tokens = text.lowercase(Locale.ROOT).split(Regex("[^\\p{L}]+")).filter { it.isNotEmpty() }
        for ((code, names) in table) if (tokens.any { it in names }) return code
        return null
    }

    fun matches(sub: DetectedSub, code: String): Boolean {
        if (sub.lang?.lowercase(Locale.ROOT)?.startsWith(code) == true) return true
        return guess(sub.label) == code
    }
}
