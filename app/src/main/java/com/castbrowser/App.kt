package com.castbrowser

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media3.cast.CastPlayer
import androidx.media3.common.util.UnstableApi
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener

data class PlaybackRequest(
    val id: String,
    val media: DetectedMedia,
    val alternatives: List<DetectedMedia>,
    val subs: List<DetectedSub>,
    val title: String,
    val userAgent: String,
    /** The frame whose video was playing (the embedded player), if known. */
    val frameUrl: String? = null,
    /** The top-level page. */
    val pageUrl: String? = null,
) {
    private val playerOrigin get() = RequestContext.originOf(frameUrl ?: media.referer)

    fun mediaContext() = RequestContext(listOf(media.referer, frameUrl, pageUrl), userAgent, playerOrigin)
    fun subContext(s: DetectedSub) =
        RequestContext(listOf(s.referer, frameUrl, pageUrl), userAgent, RequestContext.originOf(s.referer) ?: playerOrigin)
}

/** Hands the chosen video from the browser to the player screen. */
object PlaybackHolder {
    @Volatile var current: PlaybackRequest? = null
}

class App : Application() {

    override fun onCreate() {
        super.onCreate()
        ProxyServer.initNetwork(this)
        try { ProxyServer.startShared() } catch (e: Exception) { /* retried when needed */ }
        try {
            CastContext.getSharedInstance(this).sessionManager
                .addSessionManagerListener(sessionListener, CastSession::class.java)
        } catch (e: Exception) { /* no Google Play services */ }
    }

    private val sessionListener = object : SessionManagerListener<CastSession> {
        override fun onSessionEnded(session: CastSession, error: Int) = KeepAliveService.stop(this@App)
        override fun onSessionStarting(session: CastSession) {}
        override fun onSessionStarted(session: CastSession, sessionId: String) {}
        override fun onSessionStartFailed(session: CastSession, error: Int) {}
        override fun onSessionEnding(session: CastSession) {}
        override fun onSessionResuming(session: CastSession, sessionId: String) {}
        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) {}
        override fun onSessionResumeFailed(session: CastSession, error: Int) {}
        override fun onSessionSuspended(session: CastSession, reason: Int) {}
    }

    companion object {
        val converter = CastItemConverter()
        private var castPlayer: CastPlayer? = null

        /** One CastPlayer for the whole app, so closing the player screen doesn't disconnect the TV. */
        @OptIn(UnstableApi::class)
        fun castPlayer(ctx: Context): CastPlayer? {
            if (castPlayer == null) {
                castPlayer = try {
                    CastPlayer(CastContext.getSharedInstance(ctx.applicationContext), converter)
                } catch (e: Exception) {
                    null
                }
            }
            return castPlayer
        }
    }
}

/**
 * While the TV is playing, it pulls every video chunk from this phone. This foreground service
 * keeps the app, Wi-Fi and CPU awake so that keeps working with the screen off.
 */
class KeepAliveService : Service() {
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    companion object {
        private const val CHANNEL = "relay"
        private const val ACTION_STOP = "com.castbrowser.STOP_RELAY"

        fun start(ctx: Context) {
            try { ContextCompat.startForegroundService(ctx, Intent(ctx, KeepAliveService::class.java)) } catch (e: Exception) { }
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, KeepAliveService::class.java))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.keepalive_channel), NotificationManager.IMPORTANCE_LOW))

        val open = PendingIntent.getActivity(
            this, 0, Intent(this, PlayerActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, KeepAliveService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_tv)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.keepalive_text))
            .setContentIntent(open)
            .addAction(0, "Stop relay", stop)
            .setOngoing(true)
            .build()

        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0
        ServiceCompat.startForeground(this, 42, n, type)

        val wm = applicationContext.getSystemService(WifiManager::class.java)
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "CastBrowser:relay").apply {
            setReferenceCounted(false); acquire()
        }
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CastBrowser:relay").apply {
            setReferenceCounted(false); acquire(6 * 60 * 60 * 1000L)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        try { wifiLock?.release() } catch (e: Exception) { }
        try { wakeLock?.release() } catch (e: Exception) { }
        super.onDestroy()
    }
}
