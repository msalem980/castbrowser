package com.castbrowser

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.mediarouter.app.MediaRouteButton
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.ServiceWorkerClientCompat
import androidx.webkit.ServiceWorkerControllerCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.google.android.gms.cast.framework.CastButtonFactory
import com.google.android.gms.cast.framework.CastContext
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.Locale
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : AppCompatActivity() {

    private lateinit var web: WebView
    private lateinit var urlBar: EditText
    private lateinit var progress: ProgressBar
    private lateinit var fab: ExtendedFloatingActionButton
    private lateinit var fullscreen: FrameLayout
    private lateinit var toolbar: View

    private val main = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    private var forcePlayer: Boolean
        get() = prefs.getBoolean("force_player", true)
        set(v) { prefs.edit().putBoolean("force_player", v).apply() }
    private val homeUrl get() = prefs.getString("home", "https://www.google.com")!!

    @Volatile private var pageUrl: String? = null
    private var docStartScript = false
    private var resumed = false
    private var lastPlayMsg = 0L
    private var lastPlayFrame: String? = null
    // One reply channel per frame origin, so the relay can ask a player frame to fetch for it.
    private val frameProxies = ConcurrentHashMap<String, JavaScriptReplyProxy>()
    private val pendingFetches = ConcurrentHashMap<Int, CompletableFuture<String>>()
    private val fetchIds = AtomicInteger(1)

    private val browserFetcher = object : ProxyServer.BrowserFetcher {
        override fun fetch(frameOrigin: String?, url: String, range: String?, timeoutMs: Long): ProxyServer.BrowserResponse? {
            val proxy = frameOrigin?.let { frameProxies[it] } ?: return null
            val id = fetchIds.getAndIncrement()
            val fut = CompletableFuture<String>()
            pendingFetches[id] = fut
            val msg = JSONObject().put("op", "fetch").put("id", id).put("url", url)
                .apply { if (range != null) put("range", range) }.toString()
            main.post { try { proxy.postMessage(msg) } catch (e: Exception) { fut.complete("") } }
            return try {
                parseFetchResult(fut.get(timeoutMs, TimeUnit.MILLISECONDS))
            } catch (e: Exception) {
                null
            } finally {
                pendingFetches.remove(id)
            }
        }
    }

    /** "R|id|status|type|range|finalUrl|base64" from the page script. */
    private fun parseFetchResult(raw: String): ProxyServer.BrowserResponse? {
        val p = raw.split('|', limit = 7)
        if (p.size < 7) return null
        fun dec(v: String) = URLDecoder.decode(v, "UTF-8").ifEmpty { null }
        val body = if (p[6].isEmpty()) ByteArray(0) else android.util.Base64.decode(p[6], android.util.Base64.DEFAULT)
        return ProxyServer.BrowserResponse(p[2].toIntOrNull() ?: 0, dec(p[3]), dec(p[4]), dec(p[5]), body)
    }

    private var customView: View? = null
    private var customCallback: WebChromeClient.CustomViewCallback? = null

    // Common ad and pop-up networks. Blocking them keeps pop-unders from stealing your taps.
    private val blockedHosts = listOf(
        "doubleclick.net", "googlesyndication.com", "adservice.google.com", "popads.net", "popcash.net",
        "propellerads.com", "exoclick.com", "adsterra.com", "juicyads.com", "onclickads.net",
        "hilltopads.net", "a-ads.com", "clickadu.com", "trafficjunky.net", "adcash.com",
        "mgid.com", "outbrain.com", "taboola.com", "pubmatic.com", "rubiconproject.com"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        web = findViewById(R.id.web)
        urlBar = findViewById(R.id.urlBar)
        progress = findViewById(R.id.progress)
        fab = findViewById(R.id.fab)
        fullscreen = findViewById(R.id.fullscreenContainer)
        toolbar = findViewById(R.id.toolbar)

        try {
            CastContext.getSharedInstance(this)
            CastButtonFactory.setUpMediaRouteButton(applicationContext, findViewById<MediaRouteButton>(R.id.castButton))
        } catch (e: Exception) {
            findViewById<View>(R.id.castButton).visibility = View.GONE
            toast("Google Cast isn't available on this phone (Google Play services missing)")
        }

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }

        setupToolbar()
        setupWebView()

        MediaRegistry.listener = { main.post { updateFab() } }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    customView != null -> exitFullscreen()
                    web.canGoBack() -> web.goBack()
                    else -> { isEnabled = false; onBackPressedDispatcher.onBackPressed() }
                }
            }
        })

        if (savedInstanceState != null) web.restoreState(savedInstanceState)
        else load(urlFromIntent(intent) ?: homeUrl)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        urlFromIntent(intent)?.let { load(it) }
    }

    private fun urlFromIntent(i: Intent?): String? = when (i?.action) {
        Intent.ACTION_VIEW -> i.dataString
        Intent.ACTION_SEND -> i.getStringExtra(Intent.EXTRA_TEXT)?.let { t ->
            Regex("https?://\\S+").find(t)?.value
        }
        else -> null
    }

    // ---------------- toolbar ----------------

    private fun setupToolbar() {
        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { if (web.canGoBack()) web.goBack() }
        findViewById<ImageButton>(R.id.btnForward).setOnClickListener { if (web.canGoForward()) web.goForward() }
        findViewById<ImageButton>(R.id.btnRefresh).setOnClickListener { web.reload() }
        findViewById<ImageButton>(R.id.btnMore).setOnClickListener { showMenu(it) }
        fab.setOnClickListener { chooseAndPlay(fromUser = true) }

        urlBar.setOnEditorActionListener { _, actionId, event ->
            val go = actionId == EditorInfo.IME_ACTION_GO ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            if (go) {
                load(toUrl(urlBar.text.toString()))
                urlBar.clearFocus()
                getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(urlBar.windowToken, 0)
            }
            go
        }
    }

    private fun showMenu(anchor: View) {
        val pm = PopupMenu(this, anchor)
        val n = MediaRegistry.mediaList().size
        pm.menu.add(0, 1, 0, "Videos found on this page ($n)")
        pm.menu.add(0, 2, 1, "Open player").isEnabled = PlaybackHolder.current != null
        pm.menu.add(0, 3, 2, "Force built-in player").apply { isCheckable = true; isChecked = forcePlayer }
        pm.menu.add(0, 4, 3, "Home")
        pm.menu.add(0, 5, 4, "Set this page as home")
        pm.setOnMenuItemClickListener {
            when (it.itemId) {
                1 -> chooseAndPlay(fromUser = true)
                2 -> startActivity(Intent(this, PlayerActivity::class.java))
                3 -> { forcePlayer = !forcePlayer; web.reload(); toast(if (forcePlayer) "Videos will open in the cast player" else "Videos will play in the page") }
                4 -> load(homeUrl)
                5 -> { web.url?.let { u -> prefs.edit().putString("home", u).apply(); toast("Home page saved") } }
            }
            true
        }
        pm.show()
    }

    private fun toUrl(input: String): String {
        val t = input.trim()
        return when {
            t.startsWith("http://") || t.startsWith("https://") -> t
            !t.contains(' ') && t.contains('.') -> "https://$t"
            else -> "https://www.google.com/search?q=" + Uri.encode(t)
        }
    }

    private fun load(url: String) {
        web.loadUrl(url)
        urlBar.setText(url)
    }

    // ---------------- WebView ----------------

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = true
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = true
            displayZoomControls = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(true) // so we can refuse pop-up windows in onCreateWindow
            // Look like normal Chrome; some sites refuse to play in "WebView".
            userAgentString = userAgentString.replace("; wv", "").replace(Regex("Version/\\d+\\.\\d+ "), "")
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)

        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.addWebMessageListener(web, "CastBridge", setOf("*")) { _, message, sourceOrigin, _, reply ->
                frameProxies[sourceOrigin.toString().trimEnd('/')] = reply
                message.data?.let { handleJsMessage(it, reply) }
            }
            ProxyServer.browserFetcher = browserFetcher
        } else {
            web.addJavascriptInterface(LegacyBridge(), "CastBridge")
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(web, InjectedScript.JS, setOf("*"))
            docStartScript = true
        }

        if (WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_BASIC_USAGE) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_SHOULD_INTERCEPT_REQUEST)
        ) {
            ServiceWorkerControllerCompat.getInstance().setServiceWorkerClient(object : ServiceWorkerClientCompat() {
                override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? {
                    MediaSniffer.inspect(request.url.toString(), request.requestHeaders, pageUrl)
                    return null
                }
            })
        }

        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val url = request.url
                val host = url.host?.lowercase(Locale.ROOT) ?: ""
                if (blockedHosts.any { host == it || host.endsWith(".$it") }) {
                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                }
                MediaSniffer.inspect(url.toString(), request.requestHeaders, pageUrl)
                return null
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val scheme = request.url.scheme?.lowercase(Locale.ROOT)
                // Block intent://, market:// etc. that ad scripts use to jump out of the browser.
                return scheme != "http" && scheme != "https" && scheme != "about" && scheme != "data" && scheme != "blob"
            }

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                pageUrl = url
                lastPlayFrame = null
                frameProxies.clear()
                if (!urlBar.hasFocus()) urlBar.setText(url)
                MediaRegistry.clear()
            }

            override fun onPageFinished(view: WebView, url: String) {
                pageUrl = url
                if (!docStartScript) view.evaluateJavascript(InjectedScript.JS, null)
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                pageUrl = url
                if (!urlBar.hasFocus()) urlBar.setText(url)
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                progress.progress = newProgress
                progress.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
            }

            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message): Boolean {
                // Pop-ups are almost always ads on these sites.
                return false
            }

            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                customView = view
                customCallback = callback
                fullscreen.addView(view)
                fullscreen.visibility = View.VISIBLE
                toolbar.visibility = View.GONE
            }

            override fun onHideCustomView() = exitFullscreen()
        }
    }

    private fun exitFullscreen() {
        customView?.let { fullscreen.removeView(it) }
        customView = null
        fullscreen.visibility = View.GONE
        toolbar.visibility = View.VISIBLE
        customCallback?.onCustomViewHidden()
        customCallback = null
    }

    /** Fallback for old WebView versions (main frame only). */
    inner class LegacyBridge {
        @android.webkit.JavascriptInterface
        fun postMessage(json: String) {
            main.post { handleJsMessage(json, null) }
        }
    }

    // ---------------- messages from the page ----------------

    private fun handleJsMessage(json: String, reply: JavaScriptReplyProxy?) {
        if (json.startsWith("R|")) {
            // A fetch result can be several MB: hand it over untouched, it's decoded off the main thread.
            val id = json.substring(2, json.indexOf('|', 2).coerceAtLeast(2)).toIntOrNull() ?: return
            pendingFetches[id]?.complete(json)
            return
        }
        val o = try { JSONObject(json) } catch (e: Exception) { return }
        val frame = o.optString("frame").ifEmpty { pageUrl }
        when (o.optString("type")) {
            "hello" -> try { reply?.postMessage(if (forcePlayer) "1" else "0") } catch (e: Exception) { }

            "net" -> {
                val url = o.optString("url")
                val status = o.optInt("status")
                val kind = o.optString("kind")
                if (!url.startsWith("http")) return
                ProxyServer.get().logPage(status, kind, url)
                if (status in 200..299) when (kind) {
                    "playlist" -> {
                        ProxyServer.get().capture(url, o.optString("body").toByteArray(), "application/vnd.apple.mpegurl")
                        MediaRegistry.addMedia(DetectedMedia(url, MediaKind.HLS, frame))
                    }
                    "key" -> try {
                        val key = android.util.Base64.decode(o.optString("body"), android.util.Base64.DEFAULT)
                        ProxyServer.get().capture(url, key, "application/octet-stream")
                    } catch (e: Exception) { }
                }
            }

            "media" -> {
                val url = o.optString("url")
                if (url.startsWith("http")) {
                    val kind = MediaSniffer.kindForUrl(url) ?: MediaKind.HLS
                    MediaRegistry.addMedia(DetectedMedia(url, kind, frame))
                }
            }

            "play" -> {
                if (frame != null && frame != pageUrl) lastPlayFrame = frame
                val tracks = o.optJSONArray("tracks")
                if (tracks != null) for (i in 0 until tracks.length()) {
                    val t = tracks.optJSONObject(i) ?: continue
                    val url = t.optString("url")
                    if (!url.startsWith("http")) continue
                    val label = t.optString("label").ifEmpty { "Subtitle" }
                    val lang = t.optString("lang").ifEmpty { Lang.guess(label) }
                    MediaRegistry.addSub(DetectedSub(url, label, lang, frame, labelFromPage = true))
                }

                val direct = o.optString("src").ifEmpty { o.optString("jwFile") }
                var directMedia: DetectedMedia? = null
                if (direct.startsWith("http")) {
                    directMedia = DetectedMedia(direct, MediaSniffer.kindForUrl(direct) ?: MediaKind.MP4, frame)
                    MediaRegistry.addMedia(directMedia)
                }

                if (!forcePlayer || !resumed) return
                val now = System.currentTimeMillis()
                if (now - lastPlayMsg < 2000) return
                lastPlayMsg = now

                if (directMedia != null) launchPlayer(directMedia)
                else chooseAndPlay(fromUser = false, frame = frame)
            }
        }
    }

    private fun updateFab() {
        val n = MediaRegistry.mediaList().size
        if (n == 0) {
            fab.visibility = View.GONE
        } else {
            fab.text = if (n == 1) "Play video" else "$n videos"
            fab.visibility = View.VISIBLE
        }
    }

    /**
     * Picks the stream to play. One found: play it. Several: ask. None yet: the player may still
     * be loading it, so wait a little and look again.
     */
    private fun chooseAndPlay(fromUser: Boolean, frame: String? = null, attempt: Int = 0) {
        val list = MediaRegistry.mediaList()
        // When the page started a video, prefer streams requested by that same player frame.
        // The first HLS playlist from it is normally the master playlist (all qualities).
        val frameHost = frame?.let { Uri.parse(it).host }
        val fromFrame = if (fromUser || frameHost == null) emptyList()
        else list.filter { m -> m.referer?.let { Uri.parse(it).host } == frameHost }
        when {
            list.isEmpty() && attempt < 5 -> {
                if (attempt == 0) toast("Looking for the video stream…")
                main.postDelayed({ chooseAndPlay(fromUser, frame, attempt + 1) }, 1200)
            }
            list.isEmpty() -> toast("No castable video found yet. Start the video in the page, then tap the menu → Videos found.")
            list.size == 1 -> launchPlayer(list[0])
            fromFrame.isNotEmpty() -> launchPlayer(fromFrame.firstOrNull { it.kind == MediaKind.HLS } ?: fromFrame[0])
            else -> {
                AlertDialog.Builder(this)
                    .setTitle("Which video?")
                    .setItems(list.map { it.describe() }.toTypedArray()) { _, which -> launchPlayer(list[which]) }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
    }

    private fun launchPlayer(m: DetectedMedia) {
        PlaybackHolder.current = PlaybackRequest(
            id = UUID.randomUUID().toString(),
            media = m,
            alternatives = MediaRegistry.mediaList(),
            subs = MediaRegistry.subList(),
            title = web.title?.takeIf { it.isNotBlank() } ?: (Uri.parse(m.url).host ?: "Video"),
            userAgent = web.settings.userAgentString,
            frameUrl = lastPlayFrame,
            pageUrl = pageUrl,
        )
        startActivity(Intent(this, PlayerActivity::class.java))
    }

    // ---------------- lifecycle ----------------

    override fun onResume() {
        super.onResume()
        resumed = true
        web.onResume()
        updateFab()
    }

    override fun onPause() {
        resumed = false
        web.onPause()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    override fun onDestroy() {
        if (ProxyServer.browserFetcher === browserFetcher) ProxyServer.browserFetcher = null
        MediaRegistry.listener = null
        web.destroy()
        super.onDestroy()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
