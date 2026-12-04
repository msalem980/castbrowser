package com.castbrowser

import android.content.Context
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.annotation.OptIn
import androidx.media3.cast.MediaItemConverter
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.HlsSegmentFormat
import com.google.android.gms.cast.HlsVideoSegmentFormat
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaQueueItem
import com.google.android.gms.cast.MediaTrack
import com.google.android.gms.cast.TextTrackStyle
import com.google.android.gms.cast.framework.CastOptions
import com.google.android.gms.cast.framework.OptionsProvider
import com.google.android.gms.cast.framework.SessionProvider
import com.google.android.gms.cast.framework.media.CastMediaOptions
import com.google.android.gms.cast.framework.media.NotificationOptions
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface

/** Tells the Cast SDK to use Google's Default Media Receiver, which your LG TV has built in. */
class CastOptionsProvider : OptionsProvider {
    override fun getCastOptions(context: Context): CastOptions {
        val notification = NotificationOptions.Builder()
            .setTargetActivityClassName(PlayerActivity::class.java.name)
            .build()
        val media = CastMediaOptions.Builder()
            .setNotificationOptions(notification)
            .build()
        return CastOptions.Builder()
            .setReceiverApplicationId(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID)
            .setCastMediaOptions(media)
            .setStopReceiverApplicationWhenEndingSession(true)
            .build()
    }

    override fun getAdditionalSessionProviders(context: Context): List<SessionProvider>? = null
}

data class CastSub(val id: Long, val url: String, val name: String, val lang: String?)

data class CastPayload(
    val mediaId: String,
    val url: String,
    val mime: String,
    val title: String,
    val subs: List<CastSub>,
    val activeSubId: Long?,
    /** null = unknown, let the receiver guess. */
    val hlsFmp4: Boolean?,
    val subScale: Float,
)

object SubStyle {
    fun build(scale: Float): TextTrackStyle = TextTrackStyle().apply {
        setFontScale(scale)
        setForegroundColor(Color.WHITE)
        setBackgroundColor(Color.TRANSPARENT)
        setEdgeType(TextTrackStyle.EDGE_TYPE_OUTLINE)
        setEdgeColor(Color.BLACK)
        setFontGenericFamily(TextTrackStyle.FONT_FAMILY_SANS_SERIF)
    }
}

/**
 * Builds what is sent to the TV: the relayed video URL, its type, and every subtitle
 * as a real Cast text track, so the TV's own subtitle menu works too.
 */
@OptIn(UnstableApi::class)
class CastItemConverter : MediaItemConverter {
    @Volatile var payload: CastPayload? = null

    override fun toMediaQueueItem(mediaItem: MediaItem): MediaQueueItem {
        val p = payload?.takeIf { it.mediaId == mediaItem.mediaId }
            ?: return fallbackItem(mediaItem)

        val meta = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply {
            putString(MediaMetadata.KEY_TITLE, p.title)
        }
        val tracks = p.subs.map {
            MediaTrack.Builder(it.id, MediaTrack.TYPE_TEXT)
                .setName(it.name)
                .setSubtype(MediaTrack.SUBTYPE_SUBTITLES)
                .setContentId(it.url)
                .setContentType("text/vtt")
                .setLanguage(it.lang?.takeIf { l -> l.isNotBlank() } ?: "und")
                .build()
        }
        val info = MediaInfo.Builder(p.url)
            .setContentUrl(p.url)
            .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
            .setContentType(p.mime)
            .setMetadata(meta)
            .setMediaTracks(tracks)
            .setTextTrackStyle(SubStyle.build(p.subScale))
            .setCustomData(JSONObject().put("mediaId", p.mediaId))
        when (p.hlsFmp4) {
            true -> info.setHlsSegmentFormat(HlsSegmentFormat.FMP4).setHlsVideoSegmentFormat(HlsVideoSegmentFormat.FMP4)
            false -> info.setHlsSegmentFormat(HlsSegmentFormat.TS).setHlsVideoSegmentFormat(HlsVideoSegmentFormat.MPEG2_TS)
            null -> Unit
        }
        val item = MediaQueueItem.Builder(info.build()).setAutoplay(true)
        p.activeSubId?.let { item.setActiveTrackIds(longArrayOf(it)) }
        return item.build()
    }

    private fun fallbackItem(mediaItem: MediaItem): MediaQueueItem {
        val uri = mediaItem.localConfiguration?.uri?.toString() ?: ""
        val info = MediaInfo.Builder(uri)
            .setContentUrl(uri)
            .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
            .setContentType(mediaItem.localConfiguration?.mimeType ?: "video/mp4")
            .setCustomData(JSONObject().put("mediaId", mediaItem.mediaId))
            .build()
        return MediaQueueItem.Builder(info).build()
    }

    override fun toMediaItem(mediaQueueItem: MediaQueueItem): MediaItem {
        val info = mediaQueueItem.media
        val id = info?.customData?.optString("mediaId").orEmpty()
        val title = info?.metadata?.getString(MediaMetadata.KEY_TITLE)
        return MediaItem.Builder()
            .setMediaId(id.ifEmpty { info?.contentId ?: "remote" })
            .setUri(info?.contentUrl ?: info?.contentId ?: "")
            .setMimeType(info?.contentType)
            .setMediaMetadata(androidx.media3.common.MediaMetadata.Builder().setTitle(title).build())
            .build()
    }
}

object NetUtil {
    /** The phone's address on the home Wi-Fi, which the TV uses to reach the relay. */
    @Suppress("DEPRECATION")
    fun lanIp(ctx: Context): String? {
        try {
            val cm = ctx.getSystemService(ConnectivityManager::class.java)
            val wifi = cm.allNetworks.firstOrNull {
                cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }
            val addr = wifi?.let { cm.getLinkProperties(it) }?.linkAddresses
                ?.map { it.address }
                ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            if (addr != null) return addr.hostAddress
        } catch (e: Exception) { /* fall through */ }

        return try {
            val all = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.isUp && !it.isLoopback }
            val preferred = all.sortedBy { if (it.name.startsWith("wlan") || it.name.startsWith("ap") || it.name.startsWith("swlan")) 0 else 1 }
            preferred.flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
        } catch (e: Exception) {
            null
        }
    }
}
