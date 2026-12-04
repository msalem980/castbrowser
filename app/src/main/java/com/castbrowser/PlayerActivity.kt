package com.castbrowser

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.View
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.cast.CastPlayer
import androidx.media3.cast.SessionAvailabilityListener
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import androidx.mediarouter.app.MediaRouteButton
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.MediaTrack
import com.google.android.gms.cast.framework.CastButtonFactory
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URL
import java.util.Locale

/**
 * The app's own player. Plays on the phone with ExoPlayer, and the moment you connect to the TV
 * it hands the same video (same position, same subtitles) to the TV through the relay.
 */
@OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity(), SessionAvailabilityListener {

    private data class SubItem(val castId: Long, val serverId: Int, val label: String, val lang: String?)

    private lateinit var playerView: PlayerView
    private lateinit var topBar: View
    private lateinit var castingLabel: View
    private lateinit var castingText: TextView
    private lateinit var titleText: TextView

    private var exo: ExoPlayer? = null
    private var castPlayer: CastPlayer? = null
    private var current: Player? = null
    private var req: PlaybackRequest? = null
    private val proxy by lazy { ProxyServer.get() }
    private var sid = ""

    private val subs = mutableListOf<SubItem>()
    private var selectedSub = -1
    private var subScale = 1.0f
    private var probe: Deferred<Boolean?>? = null
    private var lastCastPos = 0L
    private var errorShownFor: String? = null
    private var callbackClient: RemoteMediaClient? = null

    private val main = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            val cp = castPlayer
            if (cp != null && current === cp) {
                val p = cp.currentPosition
                if (p > 0) lastCastPos = p
            }
            main.postDelayed(this, 1000)
        }
    }

    private val pickSubFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) loadSubFile(uri)
    }

    private val localListener = object : Player.Listener {
        override fun onPlayerError(error: PlaybackException) {
            val more = if ((req?.alternatives?.size ?: 0) > 1) " Try another source with the list button." else ""
            val cause = error.cause
            val detail = if (cause is HttpDataSource.InvalidResponseCodeException) {
                val what = when (cause.dataSpec.uri.path?.substringAfterLast('/')?.firstOrNull()) {
                    'm' -> "playlist"; 'f' -> "video segment"; 'k' -> "decryption key"; 'v' -> "video file"; else -> "request"
                }
                "the video host answered HTTP ${cause.responseCode} for the $what"
            } else error.errorCodeName
            if (isFinishing || isDestroyed) return
            AlertDialog.Builder(this@PlayerActivity)
                .setTitle("Can't play this stream")
                .setMessage("${detail.replaceFirstChar { it.uppercase() }}.$more\n\nRecent requests:\n${proxy.recentLog().ifEmpty { "(none)" }}")
                .setPositiveButton("OK", null)
                .show()
        }
    }

    private val remoteCallback = object : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() {
            val st = callbackClient?.mediaStatus ?: return
            if (st.playerState == MediaStatus.PLAYER_STATE_IDLE && st.idleReason == MediaStatus.IDLE_REASON_ERROR) {
                val id = req?.id
                if (errorShownFor != id) {
                    errorShownFor = id
                    toast("The TV couldn't play this stream. Try another source with the list button.")
                }
            }
        }
    }

    // ---------------- setup ----------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)
        playerView = findViewById(R.id.playerView)
        topBar = findViewById(R.id.topBar)
        castingLabel = findViewById(R.id.castingLabel)
        castingText = findViewById(R.id.castingText)
        titleText = findViewById(R.id.titleText)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        playerView.setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
        playerView.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { v -> topBar.visibility = v })

        findViewById<ImageButton>(R.id.btnClose).setOnClickListener { finish() }
        findViewById<ImageButton>(R.id.btnSubs).setOnClickListener { showSubsMenu() }
        findViewById<ImageButton>(R.id.btnSources).setOnClickListener { showSources() }

        try {
            CastButtonFactory.setUpMediaRouteButton(applicationContext, findViewById<MediaRouteButton>(R.id.castButton))
        } catch (e: Exception) {
            findViewById<View>(R.id.castButton).visibility = View.GONE
        }

        castPlayer = App.castPlayer(this)
        castPlayer?.setSessionAvailabilityListener(this)
        main.post(tick)

        val r = PlaybackHolder.current
        if (r == null) {
            // Opened from the notification after Android restarted the app: just show TV controls.
            if (castPlayer?.isCastSessionAvailable == true) attachCast() else finish()
            return
        }
        startRequest(r)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val r = PlaybackHolder.current ?: return
        if (r.id != req?.id) {
            subs.clear()
            startRequest(r)
        }
    }

    private fun startRequest(r: PlaybackRequest, positionMs: Long = 0) {
        req = r
        errorShownFor = null
        titleText.text = r.title
        sid = proxy.registerContext(r.mediaContext())
        if (subs.isEmpty()) buildSubs(r)
        probe = if (r.media.kind == MediaKind.HLS) lifecycleScope.async(Dispatchers.IO) { probeFmp4(r) } else null

        if (exo == null) {
            exo = ExoPlayer.Builder(this)
                .setAudioAttributes(AudioAttributes.DEFAULT, true)
                .setHandleAudioBecomingNoisy(true)
                .build()
                .also { it.addListener(localListener) }
        }

        val cp = castPlayer
        when {
            cp != null && cp.isCastSessionAvailable && cp.currentMediaItem?.mediaId == r.id -> attachCast()
            cp != null && cp.isCastSessionAvailable -> playOn(cp, positionMs, true)
            else -> playOn(exo!!, positionMs, true)
        }
    }

    private fun buildSubs(r: PlaybackRequest) {
        r.subs.forEachIndexed { i, s ->
            val serverId = proxy.registerRemoteSub(s.url, r.subContext(s))
            subs += SubItem(1000L + i, serverId, uniqueLabel(s.label), s.lang)
        }
        selectedSub = pickDefaultSub(r.subs)
    }

    private fun uniqueLabel(label: String): String {
        if (subs.none { it.label == label }) return label
        var n = 2
        while (subs.any { it.label == "$label ($n)" }) n++
        return "$label ($n)"
    }

    private fun pickDefaultSub(list: List<DetectedSub>): Int {
        if (list.isEmpty()) return -1
        val device = Locale.getDefault().language
        list.indexOfFirst { Lang.matches(it, device) }.let { if (it >= 0) return it }
        list.indexOfFirst { Lang.matches(it, "en") }.let { if (it >= 0) return it }
        return 0
    }

    // ---------------- switching between phone and TV ----------------

    private fun playOn(target: Player, positionMs: Long, play: Boolean) {
        val prev = current
        if (prev != null && prev !== target && prev === exo) exo?.stop()
        current = target
        playerView.player = target
        if (target === castPlayer) {
            showCastingUi()
            loadOnCast(positionMs, play)
        } else {
            showLocalUi()
            loadLocal(positionMs, play)
        }
    }

    private fun attachCast() {
        val cp = castPlayer ?: return
        exo?.stop()
        current = cp
        playerView.player = cp
        showCastingUi()
    }

    private fun showCastingUi() {
        castingLabel.visibility = View.VISIBLE
        val name = try { CastContext.getSharedInstance(this).sessionManager.currentCastSession?.castDevice?.friendlyName } catch (e: Exception) { null }
        castingText.text = if (name != null) "Playing on $name" else getString(R.string.casting_on_tv)
        playerView.setControllerShowTimeoutMs(0)
        playerView.setControllerHideOnTouch(false)
        playerView.showController()
        playerView.keepScreenOn = false
        registerRemoteCallback()
    }

    private fun showLocalUi() {
        castingLabel.visibility = View.GONE
        playerView.setControllerShowTimeoutMs(3500)
        playerView.setControllerHideOnTouch(true)
        playerView.keepScreenOn = true
    }

    private fun registerRemoteCallback() {
        val client = rmc()
        if (client === callbackClient) return
        callbackClient?.unregisterCallback(remoteCallback)
        callbackClient = client
        client?.registerCallback(remoteCallback)
    }

    override fun onCastSessionAvailable() {
        val cp = castPlayer ?: return
        if (req == null) { attachCast(); return }
        val e = exo
        val pos = if (e != null && current === e) e.currentPosition else 0L
        playOn(cp, pos, true)
    }

    override fun onCastSessionUnavailable() {
        if (req == null) { finish(); return }
        val cp = castPlayer
        val pos = maxOf(lastCastPos, cp?.currentPosition ?: 0L)
        playOn(exo ?: return, pos, false)
    }

    private fun loadLocal(positionMs: Long, play: Boolean) {
        val r = req ?: return
        val e = exo ?: return
        e.trackSelectionParameters = e.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, selectedSub < 0)
            .build()
        e.setMediaItem(buildLocalItem(r), positionMs)
        e.playWhenReady = play
        e.prepare()
    }

    private fun streamRole(r: PlaybackRequest) =
        if (r.media.kind == MediaKind.HLS) ProxyServer.Role.PLAYLIST else ProxyServer.Role.FILE

    private fun buildLocalItem(r: PlaybackRequest): MediaItem {
        val base = proxy.localBase()
        val url = proxy.streamUrl(base, sid, r.media.url, streamRole(r))
        val subConfigs = subs.mapIndexed { i, s ->
            MediaItem.SubtitleConfiguration.Builder(Uri.parse(proxy.subUrl(base, s.serverId)))
                .setMimeType(MimeTypes.TEXT_VTT)
                .setLabel(s.label)
                .setLanguage(s.lang)
                .setId("sub${s.castId}")
                .setSelectionFlags(if (i == selectedSub) C.SELECTION_FLAG_DEFAULT else 0)
                .build()
        }
        return MediaItem.Builder()
            .setMediaId(r.id)
            .setUri(url)
            .setMimeType(if (r.media.kind == MediaKind.HLS) MimeTypes.APPLICATION_M3U8 else null)
            .setSubtitleConfigurations(subConfigs)
            .setMediaMetadata(MediaMetadata.Builder().setTitle(r.title).build())
            .build()
    }

    private fun loadOnCast(positionMs: Long, play: Boolean) {
        val r = req ?: return
        val cp = castPlayer ?: return
        val ip = NetUtil.lanIp(this)
        if (ip == null) {
            toast("Connect your phone to the same Wi-Fi as the TV")
            return
        }
        lifecycleScope.launch {
            val fmp4 = try { withTimeoutOrNull(6000) { probe?.await() } } catch (e: Exception) { null }
            val base = proxy.lanBase(ip)
            val url = proxy.streamUrl(base, sid, r.media.url, streamRole(r))
            App.converter.payload = CastPayload(
                mediaId = r.id,
                url = url,
                mime = r.media.kind.castMime,
                title = r.title,
                subs = subs.map { CastSub(it.castId, proxy.subUrl(base, it.serverId), it.label, it.lang) },
                activeSubId = subs.getOrNull(selectedSub)?.castId,
                hlsFmp4 = fmp4,
                subScale = subScale,
            )
            cp.setMediaItem(
                MediaItem.Builder()
                    .setMediaId(r.id)
                    .setUri(url)
                    .setMimeType(r.media.kind.castMime)
                    .setMediaMetadata(MediaMetadata.Builder().setTitle(r.title).build())
                    .build(),
                positionMs
            )
            cp.playWhenReady = play
            cp.prepare()
            KeepAliveService.start(this@PlayerActivity)
            main.postDelayed({ registerRemoteCallback() }, 1500)
        }
    }

    /** The Default Media Receiver needs to know if HLS segments are TS or fragmented MP4. */
    private fun probeFmp4(r: PlaybackRequest): Boolean? = try {
        val ctx = r.mediaContext()
        val (bytes, finalUrl) = proxy.fetchBytes(r.media.url, ctx)
        var text = String(bytes, Charsets.UTF_8)
        if (text.contains("#EXT-X-STREAM-INF")) {
            val lines = text.lines().map { it.trim() }
            val idx = lines.indexOfFirst { it.startsWith("#EXT-X-STREAM-INF") }
            val variant = lines.drop(idx + 1).firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
            if (variant != null) {
                text = String(proxy.fetchBytes(URL(URL(finalUrl), variant).toString(), ctx).first, Charsets.UTF_8)
            }
        }
        text.contains("#EXT-X-MAP") || Regex("""\.(m4s|mp4)(\?|$)""", RegexOption.MULTILINE).containsMatchIn(text)
    } catch (e: Exception) {
        null
    }

    private fun reloadCurrent() {
        val p = current ?: return
        val pos = p.currentPosition
        val play = p.playWhenReady
        if (p === castPlayer) loadOnCast(pos, play) else loadLocal(pos, play)
    }

    // ---------------- sources ----------------

    private fun showSources() {
        val r = req ?: return
        val list = r.alternatives.ifEmpty { listOf(r.media) }
        val items = list.map { (if (it.url == r.media.url) "▶ " else "") + it.describe() }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Video sources on the page")
            .setItems(items) { _, i ->
                val m = list[i]
                if (m.url != r.media.url) startRequest(r.copy(id = r.id + "-" + i, media = m))
            }
            .setNegativeButton("Close", null)
            .show()
    }

    // ---------------- subtitles ----------------

    private fun showSubsMenu() {
        val labels = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()
        fun mark(on: Boolean, s: String) = (if (on) "✓  " else "     ") + s

        val cp = castPlayer
        if (cp != null && current === cp) {
            val client = rmc()
            val tracks = client?.mediaInfo?.mediaTracks.orEmpty().filter { it.type == MediaTrack.TYPE_TEXT }
            val active = client?.mediaStatus?.activeTrackIds?.toSet().orEmpty()
            val anyOn = tracks.any { it.id in active }
            labels += mark(!anyOn, "Off")
            actions += { client?.setActiveMediaTracks(longArrayOf()); selectedSub = -1 }
            tracks.forEach { t ->
                labels += mark(t.id in active, t.name ?: t.language ?: "Track ${t.id}")
                actions += {
                    client?.setActiveMediaTracks(longArrayOf(t.id))
                    selectedSub = subs.indexOfFirst { it.castId == t.id }
                }
            }
        } else {
            val groups = exo?.currentTracks?.groups.orEmpty().filter { it.type == C.TRACK_TYPE_TEXT && it.length > 0 }
            val anyOn = groups.any { it.isSelected }
            labels += mark(!anyOn, "Off")
            actions += { setLocalText(null); selectedSub = -1 }
            groups.forEach { g ->
                val f = g.getTrackFormat(0)
                val name = f.label ?: f.language ?: "Subtitles"
                labels += mark(g.isSelected, name)
                actions += { setLocalText(g); selectedSub = subs.indexOfFirst { it.label == f.label } }
            }
        }
        labels += "Load subtitle file from phone…"
        actions += { pickSubFile.launch(arrayOf("*/*")) }
        labels += "Subtitle size…"
        actions += { showSizeMenu() }

        AlertDialog.Builder(this)
            .setTitle("Subtitles")
            .setItems(labels.toTypedArray()) { _, i -> actions[i]() }
            .show()
    }

    private fun setLocalText(g: Tracks.Group?) {
        val e = exo ?: return
        val b = e.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_TEXT)
        if (g == null) b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
        else b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, 0))
        e.trackSelectionParameters = b.build()
    }

    private fun showSizeMenu() {
        val names = arrayOf("Small", "Normal", "Large", "Extra large")
        val scales = floatArrayOf(0.75f, 1.0f, 1.3f, 1.6f)
        AlertDialog.Builder(this)
            .setTitle("Subtitle size")
            .setSingleChoiceItems(names, scales.indexOfFirst { it == subScale }.coerceAtLeast(0)) { d, i ->
                subScale = scales[i]
                rmc()?.setTextTrackStyle(SubStyle.build(subScale))
                playerView.subtitleView?.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * subScale)
                d.dismiss()
            }
            .show()
    }

    private fun loadSubFile(uri: Uri) {
        lifecycleScope.launch {
            val serverId = withContext(Dispatchers.IO) {
                try {
                    val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@withContext null
                    proxy.registerTextSub(SubtitleConverter.decode(bytes))
                } catch (e: Exception) {
                    null
                }
            }
            if (serverId == null) {
                toast("Couldn't read that subtitle file")
                return@launch
            }
            val name = displayName(uri)?.substringBeforeLast('.') ?: "My subtitles"
            val castId = (subs.maxOfOrNull { it.castId } ?: 999L) + 1
            subs += SubItem(castId, serverId, uniqueLabel(name), Lang.guess(name))
            selectedSub = subs.size - 1
            toast("Subtitles added")
            reloadCurrent()
        }
    }

    private fun displayName(uri: Uri): String? = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    } catch (e: Exception) {
        null
    }

    // ---------------- misc ----------------

    private fun rmc(): RemoteMediaClient? = try {
        CastContext.getSharedInstance(this).sessionManager.currentCastSession?.remoteMediaClient
    } catch (e: Exception) {
        null
    }

    override fun onStop() {
        super.onStop()
        val e = exo
        if (e != null && current === e) e.pause()
    }

    override fun onDestroy() {
        main.removeCallbacks(tick)
        callbackClient?.unregisterCallback(remoteCallback)
        castPlayer?.setSessionAvailabilityListener(null)
        playerView.player = null
        exo?.release()
        exo = null
        super.onDestroy()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}
