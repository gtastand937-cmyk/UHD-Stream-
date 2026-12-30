package com.uhdstream.app

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.CookieManager
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

class MainActivity : AppCompatActivity() {
    companion object {
        @Volatile var instance: MainActivity? = null
    }

    // The app page stays loaded in appWeb. Websites open in siteWeb on top of it, so going back
    // returns to the same screen instead of reloading the app from the start.
    private lateinit var appWeb: WebView
    private var siteWeb: WebView? = null
    private var logoSplash: LogoSplashOverlay? = null
    private val web: WebView get() = siteWeb ?: appWeb   // the one currently on screen
    private var pageDied = false

    override fun onResume() {
        super.onResume()
        if (pageDied) { pageDied = false; recreate() }
    }

    private val playerLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        appWeb.evaluateJavascript("localStorage.removeItem('back1')", null)   // page survived: nothing to restore
        val p = r.data?.getStringExtra("trailerOf")
        if (!p.isNullOrEmpty()) appWeb.evaluateJavascript("window.__trailerOnly(" + JSONObject.quote(p) + ")", null)
        val dub = r.data?.getIntExtra("dub", -1) ?: -1
        if (dub >= 0) appWeb.evaluateJavascript("window.__switchDub($dub," + (r.data?.getLongExtra("pos", 0L) ?: 0L) + ")", null)
    }

    // <input type="file"> in the page (importing an M3U playlist) needs a native picker
    private var fileCallback: android.webkit.ValueCallback<Array<android.net.Uri>>? = null
    private val filePicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        fileCallback?.onReceiveValue(if (uri == null) emptyArray() else arrayOf(uri))
        fileCallback = null
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        instance = this
        StrictAdBlocker.init(this)
        com.uhdstream.app.providers.ProviderHub.init(this)
        run {
            // notifications + permission to see the video/audio files already in Download/UHD Stream
            val want = ArrayList<String>()
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                want.add(android.Manifest.permission.POST_NOTIFICATIONS)
                want.add(android.Manifest.permission.READ_MEDIA_VIDEO)
                want.add(android.Manifest.permission.READ_MEDIA_AUDIO)
            } else {
                want.add(android.Manifest.permission.READ_EXTERNAL_STORAGE)
            }
            val missing = want.filter { checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED }
            if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 101)
        }
        CrashReport.install(this)
        appWeb = newWebView(isSite = false)
        setContentView(appWeb)
        cursor = CursorView(this).apply {
            visibility = android.view.View.GONE
            isFocusable = false
            isClickable = false
        }
        addContentView(cursor, android.view.ViewGroup.LayoutParams(-1, -1))
        CookieManager.getInstance().setAcceptCookie(true)
        installShield()
        applyUiMode(getSharedPreferences("ui", MODE_PRIVATE).getString("mode", "") ?: "")
        appWeb.loadUrl("file:///android_asset/index.html")
        // the page loads behind the animated splash
        // not after a silent reload, only on a real launch
        if (savedInstanceState == null) {
            val splash = LogoSplashOverlay(this) { logoSplash = null; appWeb.requestFocus() }
            logoSplash = splash
            splash.ready = { done ->
                appWeb.evaluateJavascript("document.querySelectorAll('#shelves .shelf').length>=2") { done(it == "true") }
            }
            addContentView(splash, android.view.ViewGroup.LayoutParams(-1, -1))
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (siteWeb != null) siteBack()
                else if (appWeb.canGoBack()) appWeb.goBack() else finish()
            }
        })
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun newWebView(isSite: Boolean): WebView {
        val view = WebView(this)
        view.setBackgroundColor(android.graphics.Color.BLACK) // no white flash before the intro
        view.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            startWebsiteDownload(url, userAgent, contentDisposition, mimeType)
        }
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            textZoom = 100
            useWideViewPort = true
            loadWithOverviewMode = false
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            setSupportMultipleWindows(true)              // pop-ups arrive in onCreateWindow where the ad blocker judges them
            javaScriptCanOpenWindowsAutomatically = false // no pop-up without a user tap
        }
        // keep the page's process alive while the player covers it
        view.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
        view.webViewClient = object : WebViewClient() {
            override fun onRenderProcessGone(v: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                // without this Android kills the whole app when the page process dies
                CrashReport.note(this@MainActivity, "Web page process stopped (crashed=${detail.didCrash()})")
                // never restart underneath the video player: reload the page once the user is back
                if (PlayerActivity.playing()) pageDied = true else v.post { recreate() }
                return true
            }
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val uri = request?.url ?: return super.shouldInterceptRequest(view, request)
                // Main-frame navigations are judged in shouldOverrideUrlLoading; only sub-resources are filtered here.
                if (request.isForMainFrame) return super.shouldInterceptRequest(view, request)
                if (StrictAdBlocker.shouldBlockRequest(uri)) {
                    return WebResourceResponse("text/plain", "utf-8", 204, "No Content", emptyMap(), java.io.ByteArrayInputStream(ByteArray(0)))
                }
                return super.shouldInterceptRequest(view, request)
            }

            // Pop-unders, ad redirects and "open the Play Store" intent:// tricks end here.
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val r = request ?: return false
                if (!r.isForMainFrame) return false
                if (StrictAdBlocker.shouldBlockNavigation(r.url, r.hasGesture(), r.isRedirect)) return true
                if (!isSite && (r.url.scheme == "http" || r.url.scheme == "https")) {
                    openSite(r.url.toString())   // never replace the app page with a website
                    return true
                }
                StrictAdBlocker.onPageStarted(r.url.toString())   // so the first sub-resources already use the right page
                return false
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                StrictAdBlocker.onPageStarted(url)
                updateCursor(url)
                // Brave-style: no cross-site cookies on provider websites (the app's own page is unaffected)
                if (view != null && StrictAdBlocker.BLOCK_THIRD_PARTY_COOKIES) {
                    CookieManager.getInstance().setAcceptThirdPartyCookies(view, !StrictAdBlocker.siteMode())
                }
                // Older WebViews without document-start scripts: inject as early as we can
                if (StrictAdBlocker.siteMode() && !WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    view?.evaluateJavascript(StrictAdBlocker.SHIELD_JS, null)
                }
                if (StrictAdBlocker.siteMode()) startShieldCounter() else stopShieldCounter()
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                updateCursor(url)
                if (url.isNullOrBlank() || url.startsWith("file://")) return
                // A persistent in-page back control for provider websites; Android system back
                // continues to use the same WebView history through OnBackPressedDispatcher.
                view?.evaluateJavascript("""(function(){
                  if(document.getElementById('__uhd_app_back')) return;
                  var b=document.createElement('button'); b.id='__uhd_app_back';
                  b.type='button'; b.textContent='‹  Back to UHD Stream';
                  b.setAttribute('aria-label','Back to UHD Stream');
                  b.style.cssText='position:fixed;z-index:2147483647;top:calc(env(safe-area-inset-top,0px) + 10px);left:10px;padding:11px 16px;border:1px solid rgba(255,255,255,.28);border-radius:24px;background:rgba(18,18,18,.94);color:#fff;font:600 14px system-ui,sans-serif;box-shadow:0 3px 14px rgba(0,0,0,.45);';
                  b.onclick=function(){try{Android.websiteBack();}catch(e){history.back();}};
                  (document.body||document.documentElement).appendChild(b);
                  if(!document.getElementById('__uhd_shield')){
                    var s=document.createElement('div'); s.id='__uhd_shield'; s.textContent='\uD83D\uDEE1 0 blocked';
                    s.style.cssText='position:fixed;z-index:2147483647;top:calc(env(safe-area-inset-top,0px) + 10px);right:10px;padding:9px 13px;border-radius:24px;background:rgba(18,18,18,.94);border:1px solid rgba(255,255,255,.28);color:#ffffff;font:600 12px system-ui,sans-serif;pointer-events:none;';
                    (document.body||document.documentElement).appendChild(s);
                  }
                })();""", null)
            }
        }
        view.webChromeClient = object : WebChromeClient() {
            // target=_blank links and window.open. Ad pop-ups (no tap, or to an ad host) are dropped;
            // a real link the user tapped opens in this same WebView, so there are no stray windows.
            override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message?): Boolean {
                val msg = resultMsg ?: return false
                val host = view ?: return false
                if (StrictAdBlocker.siteMode() && !isUserGesture) return false
                val transport = msg.obj as? WebView.WebViewTransport ?: return false
                val tmp = WebView(host.context)
                val ui = android.os.Handler(android.os.Looper.getMainLooper())
                var done = false
                fun settle(url: String?) {
                    if (done) return
                    done = true
                    if (url != null && StrictAdBlocker.allowPopupNavigation(url)) ui.post { if (isSite) host.loadUrl(url) else openSite(url) }
                    ui.post { try { tmp.stopLoading(); tmp.destroy() } catch (_: Exception) {} }
                }
                tmp.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView?, request: WebResourceRequest?): Boolean {
                        settle(request?.url?.toString()); return true
                    }
                    override fun onPageStarted(v: WebView?, url: String?, favicon: android.graphics.Bitmap?) { settle(url) }
                }
                transport.webView = tmp
                msg.sendToTarget()
                return true
            }

            // Removes the grey "play" placeholder WebView draws on a <video> before its first frame
            override fun getDefaultVideoPoster(): android.graphics.Bitmap? =
                android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888)

            override fun onShowFileChooser(
                view: WebView?,
                callback: android.webkit.ValueCallback<Array<android.net.Uri>>?,
                params: WebChromeClient.FileChooserParams?
            ): Boolean {
                fileCallback?.onReceiveValue(emptyArray())
                fileCallback = callback
                return try {
                    filePicker.launch("*/*")
                    true
                } catch (_: Exception) {
                    fileCallback = null
                    false
                }
            }
        }
        // websites only get the "Back to UHD Stream" button, not the app's internal bridge
        view.addJavascriptInterface(if (isSite) SiteBridge() else Bridge(), "Android")
        return view
    }

    inner class SiteBridge {
        @JavascriptInterface
        fun websiteBack() { runOnUiThread { siteBack() } }
    }

    private fun openSite(url: String) {
        closeSite()
        removeDownloadBanner()
        val s = newWebView(isSite = true)
        siteWeb = s
        addContentView(s, android.view.ViewGroup.LayoutParams(-1, -1))
        cursor?.bringToFront()
        installShield()
        StrictAdBlocker.onPageStarted(url)
        s.requestFocus()
        s.loadUrl(url)
    }

    private fun closeSite() {
        val s = siteWeb ?: return
        stopShieldCounter()
        siteWeb = null
        (s.parent as? android.view.ViewGroup)?.removeView(s)
        s.destroy()
        StrictAdBlocker.onPageStarted(appWeb.url)
        updateCursor(appWeb.url)
        appWeb.requestFocus()
    }

    private fun siteBack() {
        val s = siteWeb ?: return
        if (s.canGoBack()) s.goBack() else closeSite()
    }

    // ---- strict ad blocker: in-page shield + live "N blocked" counter -------------------------------------------------
    private var shieldHandle: ScriptHandler? = null

    /** (Re)installs the document-start shield script; call again after the user flips the switch. */
    private fun installShield() {
        shieldHandle?.remove()
        shieldHandle = null
        if (!StrictAdBlocker.enabled) return
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            // "*" = all origins; the script itself only runs in the top frame of http(s) pages, never in the app's file:// page
            shieldHandle = WebViewCompat.addDocumentStartJavaScript(web, StrictAdBlocker.SHIELD_JS, setOf("*"))
        }
    }

    private val shieldTick = object : Runnable {
        override fun run() {
            if (!StrictAdBlocker.siteMode()) return
            web.evaluateJavascript(
                "(function(){var e=document.getElementById('__uhd_shield');if(e)e.textContent='\\uD83D\\uDEE1 ' + ${StrictAdBlocker.blockedCount} + ' blocked'})()", null)
            web.postDelayed(this, 1200)
        }
    }
    private fun startShieldCounter() { web.removeCallbacks(shieldTick); web.postDelayed(shieldTick, 600) }
    private fun stopShieldCounter() { web.removeCallbacks(shieldTick) }

    private fun applyUiMode(mode: String) {
        requestedOrientation = if (mode == "tv")
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        web.isFocusable = true
        web.requestFocus()
    }

    override fun onDestroy() {
        logoSplash?.cancel()
        logoSplash = null
        if (instance === this) instance = null
        super.onDestroy()
    }

    // Called by PlayerActivity: ask the page's provider engine for the streams of another provider
    // version so the player can switch without closing. The page answers via Bridge.deliverPlayerSwitch.
    fun requestPlayerSwitch(token: Int, verIdx: Int, se: Int, ep: Int) {
        runOnUiThread { appWeb.evaluateJavascript("window.__playerSwitch($token,$verIdx,$se,$ep)", null) }
    }

    // Reads at most `cap` bytes of a response. Provider pages/JSON are small; without this cap a
    // provider link that points at a video file would be loaded whole into RAM, base64-encoded and
    // pushed into the WebView, which exhausts memory and crashes the app.
    private fun readCapped(stream: java.io.InputStream?, cap: Int = 3 * 1024 * 1024): ByteArray {
        if (stream == null) return ByteArray(0)
        stream.use { inp ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            while (out.size() < cap) {
                val n = inp.read(buf, 0, minOf(buf.size, cap - out.size()))
                if (n <= 0) break
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }

    inner class Bridge {
        @JavascriptInterface
        fun openFiles() {
            runOnUiThread { startActivity(Intent(this@MainActivity, LocalFilesActivity::class.java)) }
        }

        @JavascriptInterface
        fun getAdBlock(): Boolean = StrictAdBlocker.enabled

        @JavascriptInterface
        fun setAdBlock(on: Boolean) {
            StrictAdBlocker.setEnabled(this@MainActivity, on)
            runOnUiThread { installShield() }
        }

        @JavascriptInterface
        fun websiteBack() {
            runOnUiThread { siteBack() }
        }

        @JavascriptInterface
        fun openDownloads() { openDownloadsTab() }

        // Open download-provider pages only in UHD Stream's own WebView, never an external browser.
        @JavascriptInterface
        fun openWebsite(url: String) {
            val uri = try { android.net.Uri.parse(url) } catch (_: Exception) { return }
            if (uri.scheme != "http" && uri.scheme != "https") return
            runOnUiThread { openSite(uri.toString()) }
        }

        @android.webkit.JavascriptInterface
        fun setUiMode(mode: String) {
            getSharedPreferences("ui", MODE_PRIVATE).edit().putString("mode", mode).apply()
            runOnUiThread { applyUiMode(mode) }
        }

        // Native HTTP: no CORS, and we can send any header the provider wants.
        @JavascriptInterface
        fun httpGet(id: Int, url: String, headersJson: String) {
            thread {
                var status = 0
                var body = ByteArray(0)
                try {
                    val c = URL(url).openConnection() as HttpURLConnection
                    c.connectTimeout = 15000
                    c.readTimeout = 20000
                    c.instanceFollowRedirects = true
                    c.setRequestProperty("User-Agent", UA)
                    c.setRequestProperty("Accept", "application/json, text/html")
                    val h = JSONObject(headersJson)
                    h.keys().forEach { k -> c.setRequestProperty(k, h.getString(k)) }
                    status = c.responseCode
                    val stream = if (status in 200..299) c.inputStream else c.errorStream
                    body = readCapped(stream)
                } catch (e: Exception) {
                    status = 0
                }
                val b64 = Base64.encodeToString(body, Base64.NO_WRAP)
                runOnUiThread { appWeb.evaluateJavascript("window.__nat($id,$status,'$b64')", null) }
            }
        }

        @JavascriptInterface
        fun httpPost(id: Int, url: String, headersJson: String, bodyStr: String) {
            thread {
                var status = 0
                var body = ByteArray(0)
                try {
                    val c = (URL(url).openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        doOutput = true
                        connectTimeout = 15000
                        readTimeout = 20000
                        instanceFollowRedirects = true
                        setRequestProperty("User-Agent", UA)
                        setRequestProperty("Accept", "application/json, text/html")
                        setRequestProperty("Content-Type", "application/json")
                    }
                    val h = JSONObject(headersJson)
                    h.keys().forEach { k -> c.setRequestProperty(k, h.getString(k)) }
                    c.outputStream.use { os -> os.write(bodyStr.toByteArray(Charsets.UTF_8)) }
                    status = c.responseCode
                    val stream = if (status in 200..299) c.inputStream else c.errorStream
                    body = readCapped(stream)
                } catch (_: Exception) {
                    status = 0
                }
                val b64 = Base64.encodeToString(body, Base64.NO_WRAP)
                runOnUiThread { appWeb.evaluateJavascript("window.__nat($id,$status,'$b64')", null) }
            }
        }

        private val dohHttp by lazy {
            okhttp3.OkHttpClient.Builder()
                .dns(com.uhdstream.app.providers.AppDohDns)
                .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(25, java.util.concurrent.TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
        }

        private val dohHttpNoRedirect by lazy {
            dohHttp.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
        }

        // Extended native HTTP (used for TMDB) using OkHttp + AppDohDns (bypasses ISP DNS blocks).
        @JavascriptInterface
        fun httpRequestEx(id: Int, method: String, url: String, headersJson: String, bodyStr: String, followRedirects: Boolean) {
            thread {
                var status = 0
                var body = ByteArray(0)
                val respHeaders = JSONObject()
                var finalUrl = url
                try {
                    val verb = method.uppercase()
                    val rb = okhttp3.Request.Builder().url(url)
                        .header("User-Agent", UA)
                        .header("Accept", "text/html,application/json,*/*")
                    val h = JSONObject(if (headersJson.isBlank()) "{}" else headersJson)
                    var contentType = "application/json; charset=utf-8"
                    h.keys().forEach { k ->
                        val v = h.optString(k)
                        if (k.equals("accept-encoding", ignoreCase = true)) return@forEach
                        if (k.equals("content-type", ignoreCase = true) && v.isNotBlank()) contentType = v
                        rb.header(k, v)
                    }
                    if (verb != "GET" && verb != "HEAD") {
                        val mediaType = contentType.toMediaTypeOrNull()
                        val reqBody = bodyStr.toRequestBody(mediaType)
                        rb.method(verb, reqBody)
                    } else {
                        rb.method(verb, null)
                    }
                    val client = if (followRedirects) dohHttp else dohHttpNoRedirect
                    client.newCall(rb.build()).execute().use { r ->
                        status = r.code
                        finalUrl = r.request.url.toString()
                        for (name in r.headers.names()) {
                            respHeaders.put(name.lowercase(), r.headers.values(name).joinToString(", "))
                        }
                        body = readCapped(r.body?.byteStream())
                    }
                } catch (e: Exception) {
                    status = 0
                    body = (e.message ?: "Network error").toByteArray(Charsets.UTF_8)
                }
                val b64 = Base64.encodeToString(body, Base64.NO_WRAP)
                val hdrJson = JSONObject.quote(respHeaders.toString())
                val urlJson = JSONObject.quote(finalUrl)
                runOnUiThread { appWeb.evaluateJavascript("window.__natEx($id,$status,'$b64',$hdrJson,$urlJson)", null) }
            }
        }

        // Provider calls run off the UI thread and return through the same callback channel
        // used by the existing WebView network bridge.
        @JavascriptInterface
        fun providerSearch(id: Int, provider: String, title: String, year: String, isTv: Int) {
            thread {
                provReply(id, com.uhdstream.app.providers.ProviderHub.search(provider, title, year, isTv))
            }
        }

        @JavascriptInterface
        fun providerStreams(id: Int, provider: String, subjectId: String, isTv: Int, season: Int, episode: Int, detailPath: String) {
            thread {
                provReply(id, com.uhdstream.app.providers.ProviderHub.streams(provider, subjectId, isTv, season, episode, detailPath))
            }
        }


        // ---- User-added sources: M3U playlists (Live TV) ----
        // ExternalSources never throws; failures come back as {"ok":false,"error":...}.
        @JavascriptInterface
        fun loadPlaylist(id: Int, url: String, text: String) {
            thread { provReply(id, com.uhdstream.app.providers.ExternalSources.playlist(url, text)) }
        }

        @JavascriptInterface
        fun checkLiveChannels(id: Int, channelsJson: String) {
            thread { provReply(id, com.uhdstream.app.providers.ExternalSources.checkLiveChannels(channelsJson)) }
        }

        @JavascriptInterface
        fun streamType(id: Int, url: String, headersJson: String) {
            thread { provReply(id, com.uhdstream.app.providers.ExternalSources.streamType(url, headersJson)) }
        }

        private fun provReply(id: Int, json: String) {
            val b64 = Base64.encodeToString(json.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            runOnUiThread { appWeb.evaluateJavascript("window.__nat($id,200,'$b64')", null) }
        }

        // Providers that finish searching after the player opened are added to its Providers list
        @JavascriptInterface
        fun updateDubVers(json: String) {
            PlayerActivity.current?.updateDubVersFromJs(json)
        }

        @JavascriptInterface
        fun playNative(json: String) {
            runOnUiThread {
                if (org.json.JSONObject(json).optBoolean("embed"))
                    startActivity(Intent(this@MainActivity, EmbedActivity::class.java).putExtra("data", json))
                else playerLauncher.launch(Intent(this@MainActivity, PlayerActivity::class.java).putExtra("data", json))
            }
        }

        @JavascriptInterface
        fun playTrailer(ytId: String, title: String) {
            runOnUiThread {
                val safeId = ytId.replace(Regex("[^A-Za-z0-9_-]"), "")
                if (safeId.isEmpty()) return@runOnUiThread
                val dlg = android.app.Dialog(this@MainActivity, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
                val root = android.widget.LinearLayout(this@MainActivity).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                    setBackgroundColor(android.graphics.Color.BLACK)
                }
                val bar = android.widget.LinearLayout(this@MainActivity).apply {
                    orientation = android.widget.LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setBackgroundColor(0xFF0f0f0f.toInt())
                    setPadding(24, 16, 24, 16)
                }
                val backBtn = android.widget.Button(this@MainActivity).apply {
                    text = "←"
                    setTextColor(0xFFbcbcbc.toInt())
                    setBackgroundColor(android.graphics.Color.TRANSPARENT)
                    textSize = 18f
                    setOnClickListener { dlg.dismiss() }
                }
                val titleTv = android.widget.TextView(this@MainActivity).apply {
                    text = title
                    setTextColor(0xFFFEFCF9.toInt())
                    textSize = 15f
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }
                bar.addView(backBtn)
                bar.addView(titleTv)
                val wv = WebView(this@MainActivity).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.mediaPlaybackRequiresUserGesture = false
                    webChromeClient = WebChromeClient()
                    webViewClient = WebViewClient()
                    val html = "<!DOCTYPE html><html><body style=\"margin:0;background:#000000;overflow:hidden\">" +
                        "<iframe style=\"position:fixed;inset:0;width:100%;height:100%;border:0\" " +
                        "src=\"https://www.youtube.com/embed/$safeId?autoplay=1&playsinline=1&rel=0\" " +
                        "allow=\"autoplay; encrypted-media; fullscreen\" allowfullscreen></iframe></body></html>"
                    loadDataWithBaseURL("https://www.youtube.com/", html, "text/html", "UTF-8", null)
                }
                root.addView(bar, android.widget.LinearLayout.LayoutParams(-1, -2))
                root.addView(wv, android.widget.LinearLayout.LayoutParams(-1, 0, 1f))
                dlg.setContentView(root)
                dlg.setOnDismissListener { wv.destroy() }
                dlg.show()
            }
        }

        @JavascriptInterface
        fun getFileSize(id: Int, urlStr: String, base: String, headersJson: String) {
            thread {
                var size = -1L
                try {
                    // Provider headers (Referer, Cookie...) override the defaults, as in the downloader
                    val hdrs = try { JSONObject(headersJson) } catch (_: Exception) { JSONObject() }
                    fun HttpURLConnection.applyHeaders() {
                        setRequestProperty("User-Agent", UA)
                        if (base.isNotEmpty()) {
                            setRequestProperty("Referer", "$base/")
                            setRequestProperty("Origin", base)
                        }
                        hdrs.keys().forEach { k -> setRequestProperty(k, hdrs.optString(k)) }
                    }
                    // A web page's length is not the file's length
                    fun isPage(ct: String?): Boolean {
                        val t = (ct ?: "").lowercase()
                        return t.startsWith("text/") || t.contains("html") || t.contains("json")
                    }
                    val c = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                        requestMethod = "HEAD"
                        connectTimeout = 8000
                        readTimeout = 8000
                        instanceFollowRedirects = true
                        applyHeaders()
                    }
                    c.connect()
                    size = if (c.responseCode in 200..299 && !isPage(c.contentType)) c.contentLengthLong else -1L
                    c.disconnect()
                    if (size <= 0L) {
                        val c2 = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                            connectTimeout = 8000
                            readTimeout = 8000
                            instanceFollowRedirects = true
                            applyHeaders()
                            setRequestProperty("Range", "bytes=0-0")
                        }
                        c2.connect()
                        if (c2.responseCode in 200..299 && !isPage(c2.contentType)) {
                            val cr = c2.getHeaderField("Content-Range") ?: ""
                            val slash = cr.lastIndexOf('/')
                            if (slash >= 0) {
                                size = cr.substring(slash + 1).trim().toLongOrNull() ?: -1L
                            }
                            if (size <= 0L) size = c2.contentLengthLong
                        }
                        c2.disconnect()
                    }
                } catch (_: Exception) {
                    size = -1L
                }
                runOnUiThread { appWeb.evaluateJavascript("window.__fsize($id,$size)", null) }
            }
        }

        @JavascriptInterface
        fun startDownload(
            id: String, url: String, title: String, folderName: String, ext: String, base: String,
            subUrl: String, subLang: String, poster: String, quality: Int, dub: String, headersJson: String
        ) {
            dlStart(id, url, title, folderName, ext, base, subUrl, subLang, poster, quality, dub, headersJson, "", "")
        }

        // Same as startDownload plus the provider name and the stream's original file name,
        // which the download manager shows.
        @JavascriptInterface
        fun startDownload2(
            id: String, url: String, title: String, folderName: String, ext: String, base: String,
            subUrl: String, subLang: String, poster: String, quality: Int, dub: String, headersJson: String,
            provider: String, srcFile: String
        ) {
            dlStart(id, url, title, folderName, ext, base, subUrl, subLang, poster, quality, dub, headersJson, provider, srcFile)
        }

        // Result of window.__playerSwitch(): JSON {ok, dub, sources[], subs[]} or {ok:false, error}
        @JavascriptInterface
        fun deliverPlayerSwitch(token: Int, json: String) {
            PlayerActivity.current?.onSwitchResult(token, json)
        }

        // Push updated list of verified playable providers to the active player.
        @JavascriptInterface
        fun updatePlayerProviders(json: String) {
            PlayerActivity.current?.updateDubVersFromJs(json)
        }

        @JavascriptInterface
        fun pauseDownload(id: String) {
            dlEnsureLoaded()
            dlPaused.add(id)
            dlTasks[id]?.let {
                it.status = "paused"
                it.speedBps = 0L
                dlSaveAll()
                updateDlNotification(it)
                dlPumpQueue()
            }
        }

        @JavascriptInterface
        fun resumeDownload(id: String) {
            dlEnsureLoaded()
            dlPaused.remove(id)
            dlTasks[id]?.let {
                if (it.status != "completed") {
                    it.status = "queued"
                    it.error = ""
                    dlSaveAll()
                    dlPumpQueue()
                }
            }
        }

        @JavascriptInterface
        fun deleteDownload(id: String) {
            dlEnsureLoaded()
            dlPaused.add(id)
            val task = dlTasks.remove(id)
            dlSaveAll()
            if (task != null) {
                cancelDlNotification(task.id)
                syncForegroundService()
                thread {
                    try {
                        if (task.filePath.startsWith("content://")) {
                            val n = try { contentResolver.delete(android.net.Uri.parse(task.filePath), null, null) } catch (_: Exception) { 0 }
                            // a file from an earlier install can't be deleted by this app: stop listing it
                            if (n == 0) dlHide(task.filePath.substringAfterLast('/'))
                        } else {
                            val f = java.io.File(task.filePath)
                            val parent = f.parentFile
                            if (f.exists()) f.delete()
                            if (task.custom) {
                                if (task.subUrl.isNotEmpty()) {
                                    val subExt = if (task.subUrl.contains(".vtt")) "vtt" else "srt"
                                    java.io.File(parent, "${f.nameWithoutExtension} (${task.subLang}).$subExt").delete()
                                }
                                return@thread
                            }
                            parent?.listFiles()?.forEach { child ->
                                if (child.name.startsWith(f.nameWithoutExtension)) child.delete()
                            }
                            if (parent != null && (parent.listFiles()?.isEmpty() == true)) parent.delete()
                        }
                    } catch (_: Exception) {}
                }
            }
        }

        @JavascriptInterface
        fun setMaxConcurrentDownloads(n: Int) {
            val clamped = n.coerceIn(1, 5)
            getSharedPreferences("uhd_dls", MODE_PRIVATE).edit().putInt("max_concurrent", clamped).apply()
            dlPumpQueue()
        }

        @JavascriptInterface
        fun getMaxConcurrentDownloads(): Int {
            return getSharedPreferences("uhd_dls", MODE_PRIVATE).getInt("max_concurrent", 1).coerceIn(1, 5)
        }

        @JavascriptInterface
        fun getDownloadsJson(): String {
            dlEnsureLoaded()
            dlScanFolder()
            val arr = org.json.JSONArray()
            for (t in dlTasks.values.sortedByDescending { it.createdAt }) {
                arr.put(t.toJson())
            }
            return arr.toString()
        }
    }

    private fun normalizeDownloadUrl(raw: String): String {
        return try {
            val u = android.net.Uri.parse(raw)
            u.buildUpon().fragment(null).build().toString().trimEnd('/')
        } catch (_: Exception) { raw.substringBefore("#").trimEnd('/') }
    }

    private fun openDownloadsTab() {
        runOnUiThread {
            closeSite()
            appWeb.evaluateJavascript("if(typeof goToDownloads==='function')goToDownloads()", null)
        }
    }

    // Native banner (not injected into the website): provider pages can't swallow its taps, and the TV mouse can press it.
    private var dlBanner: android.view.View? = null
    private var dlBannerBtn: android.widget.Button? = null

    private fun removeDownloadBanner() {
        dlBanner?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }
        dlBanner = null; dlBannerBtn = null
    }

    private fun showWebsiteDownloadBanner(message: String) {
        runOnUiThread {
            removeDownloadBanner()
            val d = resources.displayMetrics.density
            val row = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding((16 * d).toInt(), (12 * d).toInt(), (12 * d).toInt(), (12 * d).toInt())
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(0xFF171717.toInt()); cornerRadius = 14 * d; setStroke((1 * d).toInt(), 0xFF606060.toInt())
                }
                elevation = 24 * d
            }
            val label = android.widget.TextView(this).apply {
                text = message; setTextColor(android.graphics.Color.WHITE); textSize = 14f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
            }
            val btn = android.widget.Button(this).apply {
                text = "Go to Downloads"; isAllCaps = false; setTextColor(0xFF0f0f0f.toInt())
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                background = android.graphics.drawable.GradientDrawable().apply { setColor(0xFFffffff.toInt()); cornerRadius = 10 * d }
                setOnClickListener { removeDownloadBanner(); openDownloadsTab() }
            }
            row.addView(label, android.widget.LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(btn, android.widget.LinearLayout.LayoutParams(-2, (44 * d).toInt()))
            addContentView(row, android.widget.FrameLayout.LayoutParams(-1, -2, android.view.Gravity.BOTTOM).apply {
                setMargins((12 * d).toInt(), 0, (12 * d).toInt(), (24 * d).toInt())
            })
            dlBanner = row; dlBannerBtn = btn
            row.postDelayed({ if (dlBanner === row) removeDownloadBanner() }, 12000)
        }
    }

    // ---------- TV remote "mouse" for provider websites ----------
    private inner class CursorView(ctx: android.content.Context) : android.view.View(ctx) {
        var cx = 0f
        var cy = 0f
        private val fill = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.WHITE }
        private val edge = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.BLACK; style = android.graphics.Paint.Style.STROKE; strokeWidth = 3f
        }
        private val path = android.graphics.Path()
        override fun onDraw(c: android.graphics.Canvas) {
            val k = resources.displayMetrics.density * 1.3f
            path.reset()
            path.moveTo(cx, cy); path.lineTo(cx, cy + 22 * k); path.lineTo(cx + 6 * k, cy + 17 * k)
            path.lineTo(cx + 10 * k, cy + 26 * k); path.lineTo(cx + 14 * k, cy + 24 * k)
            path.lineTo(cx + 10 * k, cy + 15 * k); path.lineTo(cx + 17 * k, cy + 15 * k); path.close()
            c.drawPath(path, fill); c.drawPath(path, edge)
        }
    }

    private var cursor: CursorView? = null
    private var mouseEnabled = true

    private fun isTvMode(): Boolean =
        getSharedPreferences("ui", MODE_PRIVATE).getString("mode", "") == "tv" ||
            (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_TYPE_MASK) == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION

    private fun cursorActive() = cursor?.visibility == android.view.View.VISIBLE

    private fun updateCursor(url: String?) {
        val cv = cursor ?: return
        val onSite = !url.isNullOrBlank() && !url.startsWith("file://")
        val show = onSite && isTvMode() && mouseEnabled
        if (show && cv.visibility != android.view.View.VISIBLE && cv.cx == 0f && cv.cy == 0f) {
            cv.cx = web.width / 2f; cv.cy = web.height / 2f
        }
        cv.visibility = if (show) android.view.View.VISIBLE else android.view.View.GONE
        cv.invalidate()
    }

    private fun moveCursor(key: Int, repeat: Int) {
        val cv = cursor ?: return
        val d = resources.displayMetrics.density
        val step = (10 + minOf(repeat, 25) * 3) * d
        val margin = 48 * d
        var scrollY = 0
        when (key) {
            android.view.KeyEvent.KEYCODE_DPAD_LEFT -> cv.cx -= step
            android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> cv.cx += step
            android.view.KeyEvent.KEYCODE_DPAD_UP -> { if (cv.cy <= margin) scrollY = -(step * 2.2f).toInt(); cv.cy -= step }
            android.view.KeyEvent.KEYCODE_DPAD_DOWN -> { if (cv.cy >= web.height - margin) scrollY = (step * 2.2f).toInt(); cv.cy += step }
        }
        cv.cx = cv.cx.coerceIn(0f, (web.width - 2).toFloat())
        cv.cy = cv.cy.coerceIn(0f, (web.height - 2).toFloat())
        if (scrollY != 0) {
            val fx = cv.cx / web.width.coerceAtLeast(1)
            val fy = cv.cy / web.height.coerceAtLeast(1)
            // scroll the scrollable element under the pointer (inner scroll areas), else the page
            web.evaluateJavascript("""(function(fx,fy,dy){var x=innerWidth*fx,y=innerHeight*fy,e=document.elementFromPoint(x,y);
              while(e&&e!==document.body&&e!==document.documentElement){var o=getComputedStyle(e).overflowY;
              if(/(auto|scroll)/.test(o)&&e.scrollHeight>e.clientHeight){e.scrollBy(0,dy);return}e=e.parentElement}
              window.scrollBy(0,dy)})($fx,$fy,${scrollY / d})""", null)
        }
        cv.invalidate()
    }

    private fun clickCursor() {
        val cv = cursor ?: return
        // the native "Go to Downloads" banner sits above the page
        val btn = dlBannerBtn
        if (btn != null) {
            val r = android.graphics.Rect()
            if (btn.getGlobalVisibleRect(r)) {
                val loc = IntArray(2); web.getLocationOnScreen(loc)
                if (r.contains((cv.cx + loc[0]).toInt(), (cv.cy + loc[1]).toInt())) { btn.performClick(); return }
            }
        }
        val t = android.os.SystemClock.uptimeMillis()
        val down = android.view.MotionEvent.obtain(t, t, android.view.MotionEvent.ACTION_DOWN, cv.cx, cv.cy, 0)
        web.dispatchTouchEvent(down); down.recycle()
        web.postDelayed({
            val t2 = android.os.SystemClock.uptimeMillis()
            val up = android.view.MotionEvent.obtain(t2, t2, android.view.MotionEvent.ACTION_UP, cv.cx, cv.cy, 0)
            web.dispatchTouchEvent(up); up.recycle()
        }, 60)
    }

    override fun dispatchKeyEvent(e: android.view.KeyEvent): Boolean {
        val onSite = !(web.url ?: "").startsWith("file://") && !web.url.isNullOrBlank()
        if (onSite && isTvMode()) {
            if (cursorActive()) {
                when (e.keyCode) {
                    android.view.KeyEvent.KEYCODE_DPAD_UP, android.view.KeyEvent.KEYCODE_DPAD_DOWN,
                    android.view.KeyEvent.KEYCODE_DPAD_LEFT, android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        if (e.action == android.view.KeyEvent.ACTION_DOWN) moveCursor(e.keyCode, e.repeatCount)
                        return true
                    }
                    android.view.KeyEvent.KEYCODE_DPAD_CENTER, android.view.KeyEvent.KEYCODE_ENTER, android.view.KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                        if (e.action == android.view.KeyEvent.ACTION_DOWN && e.repeatCount == 0) clickCursor()
                        return true
                    }
                    android.view.KeyEvent.KEYCODE_MENU -> {   // Menu turns the mouse off (normal D-pad focus)
                        if (e.action == android.view.KeyEvent.ACTION_UP) {
                            mouseEnabled = false; updateCursor(web.url)
                            android.widget.Toast.makeText(this, "Remote mouse off. Press Menu to turn it on.", android.widget.Toast.LENGTH_SHORT).show()
                        }
                        return true
                    }
                }
            } else if (e.keyCode == android.view.KeyEvent.KEYCODE_MENU) {
                if (e.action == android.view.KeyEvent.ACTION_UP) {
                    mouseEnabled = true; updateCursor(web.url)
                    android.widget.Toast.makeText(this, "Remote mouse on. D-pad moves, OK clicks, Menu turns it off.", android.widget.Toast.LENGTH_LONG).show()
                }
                return true
            }
        }
        return super.dispatchKeyEvent(e)
    }

    private fun startWebsiteDownload(url: String?, userAgent: String?, contentDisposition: String?, mimeType: String?) {
        if (url.isNullOrBlank() || !(url.startsWith("http://", true) || url.startsWith("https://", true))) return
        // Keep the file's real name and format: Content-Disposition first, then the URL, and only then Android's guess
        var fileName = cleanFileName(
            parseDispositionName(contentDisposition) ?: urlFileName(url)
                ?: android.webkit.URLUtil.guessFileName(url, contentDisposition, mimeType)
        ).ifBlank { "download" }
        if (!hasRealExt(fileName)) {
            val me = extFromMime(mimeType)
            if (me != null) fileName = fileName.substringBeforeLast('.', fileName) + "." + me
        }
        val ext = fileName.substringAfterLast('.', "bin").lowercase().replace(Regex("[^a-z0-9]"), "").ifBlank { "bin" }
        val title = fileName.substringBeforeLast('.', fileName).ifBlank { "Website download" }
        val headers = JSONObject().apply {
            put("User-Agent", userAgent?.takeIf { it.isNotBlank() } ?: UA)
            put("Referer", web.url ?: url)
            val cookie = try { CookieManager.getInstance().getCookie(url) } catch (_: Exception) { null }
            if (!cookie.isNullOrBlank()) put("Cookie", cookie)
        }
        dlEnsureLoaded()
        val activeWebsiteDownload = dlTasks.values.firstOrNull {
            it.webDownload && it.status in setOf("queued", "downloading", "paused")
        }
        if (activeWebsiteDownload != null) {
            showWebsiteDownloadBanner("One website download at a time")
            android.widget.Toast.makeText(this, "Finish or cancel the current website download first.", android.widget.Toast.LENGTH_LONG).show()
            return
        }
        if (dlTasks.values.any { normalizeDownloadUrl(it.url) == normalizeDownloadUrl(url) }) {
            showWebsiteDownloadBanner("Already in Downloads")
            android.widget.Toast.makeText(this, "This download is already in your Downloads.", android.widget.Toast.LENGTH_LONG).show()
            return
        }
        val id = "web_" + java.security.MessageDigest.getInstance("SHA-256")
            .digest(normalizeDownloadUrl(url).toByteArray(Charsets.UTF_8))
            .take(12).joinToString("") { "%02x".format(it) }
        dlStart(id, url, title, "Websites", ext, web.url ?: "", "", "", "", 0, "", headers.toString(), "Website", fileName, true)
    }

    // ---------- file naming / format helpers for website downloads ----------
    private val videoExts = setOf("mkv", "mp4", "webm", "avi", "mov", "m4v", "ts", "3gp", "flv", "wmv", "mpg", "mpeg", "m2ts", "mp3", "m4a", "aac", "flac", "ogg", "opus", "wav")
    private val knownExts = videoExts + setOf("pdf", "zip", "rar", "7z", "jpg", "jpeg", "png", "gif", "webp", "txt", "srt", "vtt", "apk", "iso")
    private val junkExts = setOf("", "bin", "php", "html", "htm", "asp", "aspx", "jsp", "cgi", "download", "tmp", "dat")

    private fun cleanFileName(raw: String): String {
        var n = raw.replace(Regex("[\\\\/:*?\"<>|\u0000-\u001f]"), "_").trim().trim('.')
        if (n.length > 150) {
            val e = n.substringAfterLast('.', "")
            n = if (e.isNotEmpty() && e.length <= 6) n.substringBeforeLast('.').take(143) + "." + e else n.take(150)
        }
        return n
    }

    private fun hasRealExt(name: String): Boolean {
        val e = name.substringAfterLast('.', "").lowercase()
        return e.isNotEmpty() && e.length <= 5 && e !in junkExts
    }

    private fun parseDispositionName(cd: String?): String? {
        if (cd.isNullOrBlank()) return null
        Regex("filename\\*\\s*=\\s*([^']*)'[^']*'([^;]+)", RegexOption.IGNORE_CASE).find(cd)?.let {
            try {
                val cs = it.groupValues[1].ifBlank { "UTF-8" }
                return java.net.URLDecoder.decode(it.groupValues[2].trim().trim('"').replace("+", "%2B"), cs)
            } catch (_: Exception) {}
        }
        Regex("filename\\s*=\\s*\"([^\"]+)\"", RegexOption.IGNORE_CASE).find(cd)?.let { return it.groupValues[1] }
        Regex("filename\\s*=\\s*([^;]+)", RegexOption.IGNORE_CASE).find(cd)?.let { return it.groupValues[1].trim().trim('"') }
        return null
    }

    private fun urlFileName(url: String): String? = try {
        android.net.Uri.parse(url).lastPathSegment?.takeIf { it.contains('.') && it.length < 200 }
    } catch (_: Exception) { null }

    private fun extFromMime(m: String?): String? = when (m?.substringBefore(';')?.trim()?.lowercase()) {
        "video/x-matroska" -> "mkv"
        "video/mp4" -> "mp4"
        "video/webm" -> "webm"
        "video/x-msvideo" -> "avi"
        "video/quicktime" -> "mov"
        "video/mp2t" -> "ts"
        "video/3gpp" -> "3gp"
        "audio/mpeg" -> "mp3"
        "audio/mp4" -> "m4a"
        "application/pdf" -> "pdf"
        "application/zip" -> "zip"
        "image/jpeg" -> "jpg"
        "image/png" -> "png"
        else -> null
    }

    // Identify the real container from the first bytes, so a file is never saved under the wrong format
    private fun sniffExt(h: ByteArray, n: Int): String? {
        fun str(off: Int, len: Int) = if (n >= off + len) String(h, off, len, Charsets.ISO_8859_1) else ""
        if (n >= 4 && h[0] == 0x1A.toByte() && h[1] == 0x45.toByte() && h[2] == 0xDF.toByte() && h[3] == 0xA3.toByte())
            return if (String(h, 0, n, Charsets.ISO_8859_1).contains("webm")) "webm" else "mkv"
        if (str(4, 4) == "ftyp") return if (str(8, 2) == "qt") "mov" else "mp4"
        if (str(0, 4) == "RIFF" && str(8, 4) == "AVI ") return "avi"
        if (str(0, 4) == "%PDF") return "pdf"
        if (str(0, 2) == "PK" && n >= 4 && h[2] == 3.toByte() && h[3] == 4.toByte()) return "zip"
        return null
    }

    private fun extGroup(e: String) = when (e) {
        "mkv", "webm" -> "ebml"
        "mp4", "m4v", "mov", "3gp" -> "isobmff"
        else -> e
    }

    // ---------- list the video/audio files already sitting in Download/UHD Stream ----------
    @Volatile private var lastScan = 0L

    private fun dlHidden(): MutableSet<String> =
        HashSet(getSharedPreferences("uhd_dls", MODE_PRIVATE).getStringSet("hidden", emptySet()) ?: emptySet())

    private fun dlHide(key: String) {
        val h = dlHidden(); h.add(key)
        getSharedPreferences("uhd_dls", MODE_PRIVATE).edit().putStringSet("hidden", h).apply()
    }

    private fun dlCanReadMedia(): Boolean =
        if (android.os.Build.VERSION.SDK_INT >= 33) checkSelfPermission(android.Manifest.permission.READ_MEDIA_VIDEO) == android.content.pm.PackageManager.PERMISSION_GRANTED
        else checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) == android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun dlScanFolder() {
        val now = System.currentTimeMillis()
        if (now - lastScan < 4000) return
        lastScan = now
        try {
            data class Found(val key: String, val path: String, val name: String, val folder: String, val size: Long, val date: Long)
            val found = ArrayList<Found>()
            var scanned = false
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                val coll = android.provider.MediaStore.Files.getContentUri("external")
                val proj = arrayOf(
                    android.provider.MediaStore.MediaColumns._ID, android.provider.MediaStore.MediaColumns.DISPLAY_NAME,
                    android.provider.MediaStore.MediaColumns.SIZE, android.provider.MediaStore.MediaColumns.RELATIVE_PATH,
                    android.provider.MediaStore.MediaColumns.DATE_ADDED
                )
                contentResolver.query(coll, proj, "${android.provider.MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
                    arrayOf(android.os.Environment.DIRECTORY_DOWNLOADS + "/UHD Stream/%"), null)?.use { c ->
                    scanned = true
                    while (c.moveToNext()) {
                        val id = c.getLong(0); val name = c.getString(1) ?: continue
                        if (name.substringAfterLast('.', "").lowercase() !in videoExts) continue
                        val rel = (c.getString(3) ?: "").trimEnd('/')
                        val folder = rel.substringAfter("UHD Stream/", "").ifBlank { "Videos" }
                        found.add(Found(id.toString(), android.content.ContentUris.withAppendedId(coll, id).toString(), name, folder, c.getLong(2), c.getLong(4) * 1000L))
                    }
                }
            } else {
                val root = java.io.File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS), "UHD Stream")
                if (root.isDirectory) {
                    scanned = true
                    root.walkTopDown().filter { it.isFile && it.extension.lowercase() in videoExts }.forEach { f ->
                        found.add(Found(f.absolutePath, f.absolutePath, f.name, f.parentFile?.name ?: "Videos", f.length(), f.lastModified()))
                    }
                }
            }
            if (!scanned) return
            val ids = found.map { it.key }.toSet()
            fun keyOf(path: String) = if (path.startsWith("content://")) path.substringAfterLast('/') else path
            val tracked = dlTasks.values.map { keyOf(it.filePath) }.toSet()
            val hidden = dlHidden()
            var changed = false
            // files deleted outside the app disappear from the list
            for (t in dlTasks.values.toList()) {
                if (t.status != "completed" || t.custom) continue
                val gone = if (t.filePath.startsWith("content://")) keyOf(t.filePath) !in ids
                           else !java.io.File(t.filePath).exists()
                if (gone && (t.filePath.startsWith("content://") || t.filePath.startsWith("/"))) { dlTasks.remove(t.id); changed = true }
            }
            // files found in the folder but not in the list are added, ready to play
            val df = java.text.SimpleDateFormat("dd/MM/yyyy", java.util.Locale.US)
            for (f in found) {
                if (f.key in tracked || f.key in hidden || f.size <= 0L) continue
                val ext = f.name.substringAfterLast('.', "mp4").lowercase()
                val id = "scan_" + f.key.hashCode().toUInt().toString(16)
                dlTasks[id] = DlTask(
                    id = id, url = "", title = f.name.substringBeforeLast('.', f.name), folder = f.folder, ext = ext,
                    base = "", subUrl = "", subLang = "", poster = "", quality = 0, dub = "", filePath = f.path,
                    bytesDone = f.size, totalBytes = f.size, speedBps = 0L, status = "completed",
                    date = df.format(java.util.Date(f.date)), createdAt = f.date, provider = "On device", srcFile = f.name
                )
                changed = true
            }
            if (changed) dlSaveAll()
        } catch (_: Exception) {}
    }

    private fun dlStart(
        id: String, url: String, title: String, folderName: String, ext: String, base: String,
        subUrl: String, subLang: String, poster: String, quality: Int, dub: String, headersJson: String,
        provider: String, srcFile: String, webDownload: Boolean = false
    ) {
        dlEnsureLoaded()
        val normalizedUrl = normalizeDownloadUrl(url)
        val duplicate = dlTasks.values.firstOrNull { normalizeDownloadUrl(it.url) == normalizedUrl }
        if (duplicate != null) {
            runOnUiThread {
                android.widget.Toast.makeText(this, "This download is already in your Downloads.", android.widget.Toast.LENGTH_LONG).show()
                showWebsiteDownloadBanner("Already in Downloads")
            }
            return
        }
        dlChooseLocation { chosen ->
        val safeFolder = folderName.replace(Regex("[^A-Za-z0-9._ -]"), "_").trim().ifEmpty { "Movie" }.take(50)
        // Website downloads keep the original name (brackets, accents, any language); only characters a file system rejects are replaced
        val safeName = if (webDownload) cleanFileName(title).ifEmpty { "download" }
            else title.replace(Regex("[^A-Za-z0-9._ -]"), "_").trim().ifEmpty { "video" }.take(60)
        val safeExt = ext.lowercase().replace(Regex("[^a-z0-9]"), "").ifEmpty { "mp4" }
        val pubDir = java.io.File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS), "UHD Stream/$safeFolder")
        val dir = chosen ?: try {
            pubDir.mkdirs()
            val probe = java.io.File(pubDir, ".probe")
            probe.createNewFile()
            probe.delete()
            pubDir
        } catch (_: Exception) {
            java.io.File(getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS), "UHD Stream/$safeFolder").apply { mkdirs() }
        }
        var outFile = java.io.File(dir, "$safeName.$safeExt")
        if (outFile.exists() && outFile.length() > 0L) {
            var suffix = 2
            while (java.io.File(dir, "$safeName ($suffix).$safeExt").exists()) suffix++
            outFile = java.io.File(dir, "$safeName ($suffix).$safeExt")
        }

        val task = DlTask(
            id = id,
            url = url,
            title = title,
            folder = safeFolder,
            ext = safeExt,
            base = base,
            subUrl = subUrl,
            subLang = subLang,
            poster = poster,
            quality = quality,
            dub = dub,
            provider = provider,
            srcFile = srcFile,
            headers = headersJson,
            filePath = outFile.absolutePath,
            bytesDone = if (outFile.exists()) outFile.length() else 0L,
            totalBytes = -1L,
            speedBps = 0L,
            status = "queued",
            webDownload = webDownload,
            custom = chosen != null,
            date = java.text.SimpleDateFormat("dd/MM/yyyy", java.util.Locale.US).format(java.util.Date())
        )
        dlPaused.remove(id)
        dlTasks[id] = task
        dlSaveAll()
        dlPumpQueue()
        if (webDownload) runOnUiThread { showWebsiteDownloadBanner("Download started") }
        }
    }

    private var dlPendingLocation: ((java.io.File?) -> Unit)? = null

    private val dlFolderPicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val go = dlPendingLocation
        dlPendingLocation = null
        val path = r.data?.getStringExtra(LocalFilesActivity.PICKED)
        if (r.resultCode == RESULT_OK && path != null) go?.invoke(java.io.File(path))
        else android.widget.Toast.makeText(this, "Download cancelled", android.widget.Toast.LENGTH_SHORT).show()
    }

    /** With an SD card or USB drive connected, ask where to save. null means the normal folder. */
    private fun dlChooseLocation(go: (java.io.File?) -> Unit) {
        runOnUiThread {
            val external = LocalFilesActivity.drives(this).drop(1)
            if (external.isEmpty()) {
                go(null)
                return@runOnUiThread
            }
            val labels = listOf("Internal storage (Download/UHD Stream)") + external.map { "USB / SD card: ${it.name}" }
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("Where to download?")
                .setItems(labels.toTypedArray()) { _, i ->
                    if (i == 0) {
                        go(null)
                    } else {
                        dlPendingLocation = go
                        dlFolderPicker.launch(
                            Intent(this, LocalFilesActivity::class.java)
                                .putExtra(LocalFilesActivity.PICK_ROOT, external[i - 1].path)
                        )
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private data class DlTask(
        val id: String,
        val url: String,
        var title: String,
        val folder: String,
        var ext: String,
        val base: String,
        val subUrl: String,
        val subLang: String,
        val poster: String,
        val quality: Int,
        val dub: String,
        val headers: String = "{}",   // per-stream request headers from the provider (JSON)
        var filePath: String,
        var bytesDone: Long,
        var totalBytes: Long,
        var speedBps: Long,
        var status: String,
        val date: String,
        val createdAt: Long = System.currentTimeMillis(),
        val provider: String = "",     // provider display name, shown in the download manager
        var srcFile: String = "",      // original file name reported by the provider
        val webDownload: Boolean = false,
        var error: String = "",  // last failure reason (or a non-fatal warning once completed)
        val custom: Boolean = false // saved in a folder the user picked: never move it
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("id", id); put("url", url); put("title", title); put("folder", folder)
            put("ext", ext); put("base", base); put("subUrl", subUrl); put("subLang", subLang)
            put("poster", poster); put("quality", quality); put("dub", dub); put("headers", headers); put("filePath", filePath)
            put("bytesDone", bytesDone); put("totalBytes", totalBytes); put("speedBps", speedBps)
            put("status", status); put("date", date); put("createdAt", createdAt)
            put("provider", provider); put("srcFile", srcFile); put("webDownload", webDownload); put("error", error); put("custom", custom)
        }
    }

    private val dlTasks = java.util.concurrent.ConcurrentHashMap<String, DlTask>()
    private val dlPaused = java.util.Collections.synchronizedSet(HashSet<String>())
    @Volatile private var dlLoaded = false

    private fun dlEnsureLoaded() {
        if (dlLoaded) return
        dlLoaded = true
        try {
            val raw = getSharedPreferences("uhd_dls", MODE_PRIVATE).getString("tasks", "[]") ?: "[]"
            val arr = org.json.JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val t = DlTask(
                    id = o.getString("id"),
                    url = o.getString("url"),
                    title = o.getString("title"),
                    folder = o.optString("folder", "Movie"),
                    ext = o.optString("ext", "mp4"),
                    base = o.optString("base", ""),
                    subUrl = o.optString("subUrl", ""),
                    subLang = o.optString("subLang", ""),
                    poster = o.optString("poster", ""),
                    quality = o.optInt("quality", 720),
                    dub = o.optString("dub", "Original"),
                    headers = o.optString("headers", "{}"),
                    filePath = o.getString("filePath"),
                    bytesDone = o.optLong("bytesDone", 0L),
                    totalBytes = o.optLong("totalBytes", -1L),
                    speedBps = 0L,
                    status = when (o.optString("status")) { "completed" -> "completed"; "error" -> "error"; else -> "paused" },
                    date = o.optString("date", ""),
                    createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                    provider = o.optString("provider", ""),
                    srcFile = o.optString("srcFile", ""),
                    webDownload = o.optBoolean("webDownload", false),
                    error = o.optString("error", ""),
                    custom = o.optBoolean("custom", false)
                )
                dlTasks[t.id] = t
            }
        } catch (_: Exception) {}
    }

    private fun dlSaveAll() {
        try {
            val arr = org.json.JSONArray()
            dlTasks.values.forEach { arr.put(it.toJson()) }
            getSharedPreferences("uhd_dls", MODE_PRIVATE).edit().putString("tasks", arr.toString()).apply()
        } catch (_: Exception) {}
    }

    private fun publishToPublicDownloads(srcFile: java.io.File, folder: String, mime: String): String? {
        try {
            val pubRoot = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS).absolutePath
            if (srcFile.absolutePath.startsWith(pubRoot)) return srcFile.absolutePath
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                val cv = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Downloads.DISPLAY_NAME, srcFile.name)
                    put(android.provider.MediaStore.Downloads.MIME_TYPE, mime)
                    put(android.provider.MediaStore.Downloads.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS + "/UHD Stream/$folder")
                    put(android.provider.MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: return null
                contentResolver.openOutputStream(uri)?.use { out ->
                    srcFile.inputStream().use { inp -> inp.copyTo(out) }
                }
                cv.clear()
                cv.put(android.provider.MediaStore.Downloads.IS_PENDING, 0)
                contentResolver.update(uri, cv, null, null)
                srcFile.delete()
                return uri.toString()
            } else {
                val pubDir = java.io.File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS), "UHD Stream/$folder")
                pubDir.mkdirs()
                val dest = java.io.File(pubDir, srcFile.name)
                srcFile.copyTo(dest, overwrite = true)
                srcFile.delete()
                return dest.absolutePath
            }
        } catch (_: Exception) {
            return null
        }
    }

    private val dlQueueLock = Any()

    private fun dlPumpQueue() {
        synchronized(dlQueueLock) {
            val maxC = getSharedPreferences("uhd_dls", MODE_PRIVATE).getInt("max_concurrent", 1).coerceIn(1, 5)
            var active = dlTasks.values.count { it.status == "downloading" }
            val queued = dlTasks.values.filter { it.status == "queued" }.sortedBy { it.createdAt }
            for (t in queued) {
                if (active >= maxC) break
                t.status = "downloading"
                t.error = ""
                dlPaused.remove(t.id)
                active++
                dlSaveAll()
                updateDlNotification(t)
                dlRunTask(t)
            }
            syncForegroundService()
        }
    }

    private fun syncForegroundService() {
        try {
            val activeCount = dlTasks.values.count { it.status == "downloading" }
            val queuedCount = dlTasks.values.count { it.status == "queued" }
            val svc = Intent(this, DownloadService::class.java)
            if (activeCount > 0 || queuedCount > 0) {
                val msg = buildString {
                    append("Downloading $activeCount")
                    if (queuedCount > 0) append(" • $queuedCount queued")
                }
                svc.putExtra("text", msg)
                if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(svc) else startService(svc)
            } else {
                stopService(svc)
            }
        } catch (_: Exception) {}
    }

    private fun fmtNotifBytes(b: Long): String {
        if (b <= 0L) return "0 B"
        return when {
            b >= 1073741824L -> String.format(java.util.Locale.US, "%.2f GB", b / 1073741824.0)
            b >= 1048576L -> String.format(java.util.Locale.US, "%.1f MB", b / 1048576.0)
            else -> "${b / 1024L} KB"
        }
    }

    private fun fmtNotifSpeed(bps: Long): String {
        if (bps <= 0L) return ""
        return if (bps >= 1048576L) {
            String.format(java.util.Locale.US, "%.1f MB/s", bps / 1048576.0)
        } else {
            "${bps / 1024L} KB/s"
        }
    }

    private fun updateDlNotification(task: DlTask) {
        try {
            val nm = getSystemService(android.content.Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            val chId = "uhd_dl"
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                if (nm.getNotificationChannel(chId) == null) {
                    val ch = android.app.NotificationChannel(
                        chId,
                        "Downloads",
                        android.app.NotificationManager.IMPORTANCE_LOW
                    )
                    nm.createNotificationChannel(ch)
                }
            }
            val pct = if (task.totalBytes > 0L) ((task.bytesDone * 100L) / task.totalBytes).toInt().coerceIn(0, 100) else 0
            val doneStr = fmtNotifBytes(task.bytesDone)
            val totalStr = if (task.totalBytes > 0L) fmtNotifBytes(task.totalBytes) else "?"
            val spStr = fmtNotifSpeed(task.speedBps)

            val infoText = when (task.status) {
                "completed" -> if (task.custom) "Completed • ${java.io.File(task.filePath).parent}" else "Completed • Download/UHD Stream/${task.folder}"
                "paused" -> "Paused ($pct%) • $doneStr / $totalStr"
                "error" -> if (task.error.isNotEmpty()) "Failed: ${task.error}" else "Download failed"
                else -> buildString {
                    append(if (task.totalBytes > 0L) "$pct% • " else "")
                    append("$doneStr / $totalStr")
                    if (spStr.isNotEmpty()) append(" • $spStr")
                }
            }

            val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
            val pi = if (launchIntent != null) {
                android.app.PendingIntent.getActivity(
                    this, 0, launchIntent,
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
                )
            } else null

            val b = androidx.core.app.NotificationCompat.Builder(this, chId)
                .setSmallIcon(
                    when (task.status) {
                        "completed" -> android.R.drawable.stat_sys_download_done
                        else -> android.R.drawable.stat_sys_download
                    }
                )
                .setContentTitle(task.title)
                .setContentText(infoText)
                .setOnlyAlertOnce(true)
                .setOngoing(task.status == "downloading")
                .setAutoCancel(task.status == "completed" || task.status == "error")
            if (pi != null) b.setContentIntent(pi)
            if (task.status == "downloading" || task.status == "paused") {
                b.setProgress(100, pct, task.status == "downloading" && task.totalBytes <= 0L)
            } else {
                b.setProgress(0, 0, false)
            }
            nm.notify(task.id.hashCode(), b.build())
        } catch (_: Exception) {}
    }

    private fun cancelDlNotification(id: String) {
        try {
            val nm = getSystemService(android.content.Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            nm.cancel(id.hashCode())
        } catch (_: Exception) {}
    }

    private class DlException(val reason: String) : java.io.IOException(reason)

    private fun httpReason(code: Int): String = when (code) {
        400 -> "HTTP 400: Bad request. The download link is invalid."
        401 -> "HTTP 401: Authorization required. The provider rejected the request."
        403 -> "HTTP 403: Access denied. The stream URL may have expired or the server blocked the request."
        404 -> "HTTP 404: File not found. The link is dead or has been removed."
        410 -> "HTTP 410: This stream URL has expired."
        429 -> "HTTP 429: Too many requests. The server is rate limiting, try again later."
        in 500..599 -> "HTTP $code: Server unavailable. The provider's server has a problem, try again later."
        else -> "HTTP $code: Unexpected response from the download server."
    }

    // Turn an exception into the real, human-readable reason the download failed
    private fun describeDlError(e: Throwable): String {
        if (e is DlException) return e.reason
        val msg = e.message.orEmpty()
        return when {
            e is java.net.SocketTimeoutException -> "Network timeout: the server stopped responding."
            e is java.net.UnknownHostException -> "Server not found. Check your internet connection; the link's host may no longer exist."
            e is java.net.ConnectException -> "Server unavailable: couldn't connect to the download server."
            e is javax.net.ssl.SSLException -> "Secure connection failed: ${msg.take(90)}"
            e is java.net.MalformedURLException || e is IllegalArgumentException -> "Invalid or expired stream URL."
            msg.contains("ENOSPC", true) || msg.contains("No space left", true) -> "Storage full: not enough free space on this device."
            e is SecurityException || msg.contains("EACCES", true) || msg.contains("EPERM", true) || msg.contains("Permission denied", true) ->
                "Storage permission denied: the app can't write to the download folder."
            e is java.io.FileNotFoundException -> "Couldn't create the file on storage (permission or folder problem): ${msg.take(80)}"
            e is java.net.SocketException -> "Connection lost: ${msg.take(90).ifEmpty { "the network dropped" }}. Tap Retry to resume."
            e is java.io.IOException -> msg.take(140).ifEmpty { "Network or storage error." }
            else -> (e.javaClass.simpleName + ": " + msg).take(140)
        }
    }

    private fun dlRunTask(task: DlTask) {
        thread {
            try {
                var outFile = java.io.File(task.filePath)
                outFile.parentFile?.mkdirs()
                var existing = if (outFile.exists()) outFile.length() else 0L

                val c = (URL(task.url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15000
                    readTimeout = 25000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", UA)
                    // Only send Referer/Origin when the stream supplies a base
                    if (task.base.isNotEmpty()) {
                        setRequestProperty("Referer", "${task.base}/")
                        setRequestProperty("Origin", task.base)
                    }
                    // Provider headers (Referer, Origin, Cookie...) override the defaults above
                    val hdrs = try { JSONObject(task.headers) } catch (_: Exception) { JSONObject() }
                    hdrs.keys().forEach { k -> setRequestProperty(k, hdrs.optString(k)) }
                    if (existing > 0L) setRequestProperty("Range", "bytes=$existing-")
                }
                val code = c.responseCode
                if (code == 416) {
                    task.status = "completed"
                    task.speedBps = 0L
                    dlSaveAll()
                    return@thread
                }
                if (code !in 200..299) throw DlException(httpReason(code))
                // A web page or error page is not a video: fail instead of saving it as the movie
                val ctype = (c.contentType ?: "").lowercase()
                if (!task.webDownload && (ctype.startsWith("text/") || ctype.contains("html") || ctype.contains("json"))) {
                    throw DlException("Unsupported download response: the link returned a web page ($ctype) instead of a video file. The stream URL may be invalid or expired.")
                }
                val append = (code == 206 && existing > 0L)
                if (!append) {
                    existing = 0L
                }
                val contentLen = c.contentLengthLong
                task.totalBytes = if (contentLen > 0L) (existing + contentLen) else task.totalBytes
                task.bytesDone = existing
                updateDlNotification(task)

                val input = java.io.BufferedInputStream(c.inputStream, 128 * 1024)
                // Website download: work out the file's real name and format from the final response,
                // so the saved file keeps its own name and extension (mkv stays mkv, mp4 stays mp4).
                if (task.webDownload && !append) {
                    val peek = ByteArray(64)
                    input.mark(peek.size)
                    val pn = input.read(peek).coerceAtLeast(0)
                    input.reset()
                    val cdName = parseDispositionName(c.getHeaderField("Content-Disposition"))
                    val raw = cdName
                        ?: task.srcFile.takeIf { hasRealExt(it) }
                        ?: urlFileName(c.url.toString())
                        ?: task.srcFile
                    val name = cleanFileName(raw).ifBlank { "download" }
                    var nameExt = name.substringAfterLast('.', "").lowercase()
                    if (nameExt.length > 5 || !nameExt.all { it.isLetterOrDigit() }) nameExt = ""
                    val base = if (nameExt.isNotEmpty()) name.substringBeforeLast('.') else name
                    val sniff = sniffExt(peek, pn)
                    val mimeExt = extFromMime(c.contentType)
                    val finalExt = when {
                        sniff != null && (nameExt in junkExts || (nameExt in videoExts && extGroup(nameExt) != extGroup(sniff))) -> sniff
                        nameExt in junkExts && mimeExt != null -> mimeExt
                        nameExt.isEmpty() -> "bin"
                        else -> nameExt
                    }
                    var target = java.io.File(outFile.parentFile, "$base.$finalExt")
                    if (target.absolutePath != outFile.absolutePath) {
                        if (outFile.exists() && task.bytesDone <= 0L) outFile.delete()
                        var n2 = 2
                        while (target.exists() && target.length() > 0L) { target = java.io.File(outFile.parentFile, "$base ($n2).$finalExt"); n2++ }
                        outFile = target
                    }
                    task.filePath = outFile.absolutePath
                    task.title = base
                    task.ext = finalExt
                    task.srcFile = outFile.name
                    dlSaveAll()
                }

                val buf = ByteArray(64 * 1024)
                var lastTick = System.currentTimeMillis()
                var bytesSinceTick = 0L

                java.io.FileOutputStream(outFile, append).use { fos ->
                    input.use { inp ->
                        while (true) {
                            if (dlPaused.contains(task.id)) {
                                task.status = "paused"
                                task.speedBps = 0L
                                dlSaveAll()
                                updateDlNotification(task)
                                dlPumpQueue()
                                return@thread
                            }
                            val n = inp.read(buf)
                            if (n <= 0) break
                            fos.write(buf, 0, n)
                            task.bytesDone += n
                            bytesSinceTick += n
                            val now = System.currentTimeMillis()
                            val dt = now - lastTick
                            if (dt >= 700) {
                                task.speedBps = (bytesSinceTick * 1000L) / dt.coerceAtLeast(1L)
                                bytesSinceTick = 0L
                                lastTick = now
                                dlSaveAll()
                                updateDlNotification(task)
                            }
                        }
                    }
                }

                // Real movies are far bigger than this; anything smaller is an error page or a cut-off transfer
                if (!task.webDownload && task.bytesDone < 1_000_000L) {
                    outFile.delete()
                    throw DlException("Unsupported download response: only ${task.bytesDone} bytes were received, which is not a video file.")
                }
                if (task.totalBytes > 0L && task.bytesDone < task.totalBytes) {
                    throw DlException("Connection closed early (${fmtNotifBytes(task.bytesDone)} of ${fmtNotifBytes(task.totalBytes)}). Tap Retry to resume.")
                }
                task.speedBps = 0L
                task.status = "completed"
                if (task.totalBytes <= 0L) task.totalBytes = task.bytesDone
                dlSaveAll()
                updateDlNotification(task)
                dlPumpQueue()

                val vidMime = if (task.webDownload) {
                    when (task.ext.lowercase()) {
                        "pdf" -> "application/pdf"
                        "zip" -> "application/zip"
                        "jpg", "jpeg" -> "image/jpeg"
                        "png" -> "image/png"
                        "txt" -> "text/plain"
                        "mp3" -> "audio/mpeg"
                        "m4a" -> "audio/mp4"
                        "webm" -> "video/webm"
                        "mkv" -> "video/x-matroska"
                        "mp4", "m4v" -> "video/mp4"
                        "avi" -> "video/x-msvideo"
                        "mov" -> "video/quicktime"
                        "ts" -> "video/mp2t"
                        "3gp" -> "video/3gpp"
                        "flac" -> "audio/flac"
                        "wav" -> "audio/wav"
                        "ogg", "opus" -> "audio/ogg"
                        else -> "application/octet-stream"
                    }
                } else when (task.ext) {
                    "mkv" -> "video/x-matroska"
                    "ts" -> "video/mp2t"
                    "webm" -> "video/webm"
                    "avi" -> "video/x-msvideo"
                    "mov" -> "video/quicktime"
                    else -> "video/mp4"
                }
                val pubPath = if (task.custom) null else publishToPublicDownloads(outFile, task.folder, vidMime)
                if (pubPath != null) {
                    task.filePath = pubPath
                    dlSaveAll()
                }

                if (task.subUrl.isNotEmpty()) {
                    try {
                        val subExt = if (task.subUrl.contains(".vtt")) "vtt" else "srt"
                        val subFile = java.io.File(outFile.parentFile, "${outFile.nameWithoutExtension} (${task.subLang}).$subExt")
                        val sc = (URL(task.subUrl).openConnection() as HttpURLConnection).apply {
                            connectTimeout = 10000
                            readTimeout = 15000
                            setRequestProperty("User-Agent", UA)
                            if (task.base.isNotEmpty()) setRequestProperty("Referer", "${task.base}/")
                        }
                        if (sc.responseCode !in 200..299) throw DlException(httpReason(sc.responseCode))
                        sc.inputStream.use { sin -> subFile.outputStream().use { sout -> sin.copyTo(sout) } }
                        if (!task.custom) publishToPublicDownloads(subFile, task.folder, if (subExt == "vtt") "text/vtt" else "application/x-subrip")
                    } catch (e: Exception) {
                        // The video itself is fine; tell the user the subtitle is missing and why
                        task.error = "Video saved, but the subtitle (${task.subLang}) couldn't be downloaded: ${describeDlError(e)}"
                        dlSaveAll()
                    }
                }
            } catch (e: Exception) {
                android.util.Log.e("UHD", "download failed: ${task.title}", e)
                if (!dlPaused.contains(task.id)) {
                    task.status = "error"
                    task.error = describeDlError(e)
                    task.speedBps = 0L
                    dlSaveAll()
                    updateDlNotification(task)
                    // free the slot so queued downloads still start (this also syncs the service)
                    dlPumpQueue()
                }
            }
        }
    }
    override fun onPause() {
        try { CookieManager.getInstance().flush() } catch (_: Exception) {}
        super.onPause()
    }

    override fun onStop() {
        try { CookieManager.getInstance().flush() } catch (_: Exception) {}
        super.onStop()
    }
}

class DownloadService : android.app.Service() {
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val chId = "uhd_dl"
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(android.content.Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            if (nm.getNotificationChannel(chId) == null) {
                nm.createNotificationChannel(
                    android.app.NotificationChannel(chId, "Downloads", android.app.NotificationManager.IMPORTANCE_LOW)
                )
            }
        }
        val text = intent?.getStringExtra("text") ?: "Downloading in background…"
        val notif = androidx.core.app.NotificationCompat.Builder(this, chId)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("UHD Stream")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            startForeground(1001, notif, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(1001, notif)
        }
        return START_STICKY
    }
}