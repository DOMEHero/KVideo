package com.kvideo.tv

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.util.Rational
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebChromeClient.CustomViewCallback
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class MainActivity : ComponentActivity() {

    companion object {
        private const val PREFS_NAME = "kvideo_tv_settings"
        private const val PREF_SERVER_URL = "server_url"
        private const val PREF_BACKGROUND_AUDIO = "background_audio"
        private const val TAG = "KVideoMainActivity"
    }

    private lateinit var webView: WebView
    private lateinit var setupContainer: View
    private lateinit var fullscreenContainer: FrameLayout
    private lateinit var urlInput: EditText
    private lateinit var backgroundAudioToggle: android.widget.Switch
    private lateinit var statusText: TextView
    private lateinit var openButton: Button
    private lateinit var saveButton: Button
    private lateinit var prefs: android.content.SharedPreferences
    private val playlistCache = linkedMapOf<String, String>()
    private var lastPlayback: JSONObject? = null
    private var suspendedPage: String? = null
    private var pendingRestore: JSONObject? = null
    private var backgroundScript: androidx.webkit.ScriptHandler? = null
    private var fallbackBackgroundScript = ""
    private var resumed = false
    private var bridgeOrigin = ""
    private var customView: View? = null
    private var customViewCallback: CustomViewCallback? = null
    private var wasSetupVisibleBeforeFullscreen = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        applyImmersiveMode()

        setContentView(R.layout.activity_main)
        webView = findViewById(R.id.webview)
        setupContainer = findViewById(R.id.setup_container)
        fullscreenContainer = findViewById(R.id.fullscreen_container)
        urlInput = findViewById(R.id.url_input)
        backgroundAudioToggle = findViewById(R.id.background_audio_toggle)
        statusText = findViewById(R.id.status_text)
        openButton = findViewById(R.id.open_button)
        saveButton = findViewById(R.id.save_button)

        findViewById<View>(R.id.native_settings_button).apply {
            if (packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)) visibility = View.GONE
            setOnClickListener { showSetup(getString(R.string.status_settings_hint)) }
        }

        backgroundAudioToggle.isChecked = prefs.getBoolean(PREF_BACKGROUND_AUDIO, true)
        backgroundAudioToggle.setOnCheckedChangeListener { _, enabled ->
            prefs.edit().putBoolean(PREF_BACKGROUND_AUDIO, enabled).apply()
            if (!enabled) BackgroundPlaybackService.active?.releaseForWeb()
        }

        saveButton.setOnClickListener {
            openConfiguredUrl()
        }
        urlInput.setOnEditorActionListener { _, actionId, event ->
            val isKeyboardConfirmAction = actionId == EditorInfo.IME_NULL ||
                actionId == EditorInfo.IME_ACTION_DONE ||
                actionId == EditorInfo.IME_ACTION_GO ||
                actionId == EditorInfo.IME_ACTION_SEND ||
                actionId == EditorInfo.IME_ACTION_NEXT
            val isEnterKey = event?.action == KeyEvent.ACTION_DOWN && (
                event.keyCode == KeyEvent.KEYCODE_ENTER ||
                    event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
                )

            if (isKeyboardConfirmAction || isEnterKey) {
                openConfiguredUrl()
                true
            } else {
                false
            }
        }

        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
        webView.apply {
            setLayerType(View.LAYER_TYPE_HARDWARE, null)

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = false
                loadWithOverviewMode = true
                useWideViewPort = true
                cacheMode = WebSettings.LOAD_DEFAULT
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                databaseEnabled = true
            }

            webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                    if (url != "about:blank" && origin(url) == bridgeOrigin && fallbackBackgroundScript.isNotEmpty()) {
                        view.evaluateJavascript(fallbackBackgroundScript, null)
                    }
                }

                override fun onPageFinished(view: WebView, url: String) {
                    if (url == "about:blank") return
                    if (origin(url) != bridgeOrigin) {
                        lastPlayback = null
                        return
                    }
                    if (backgroundScript == null && fallbackBackgroundScript.isNotEmpty()) {
                        view.evaluateJavascript(fallbackBackgroundScript, null)
                    }
                    val restore = pendingRestore
                    if (restore != null && restore.optString("page") == url) {
                        view.evaluateJavascript("window.__kvideoRestore?.(${restore});", null)
                    }
                }
                override fun shouldOverrideUrlLoading(view: WebView, request: android.webkit.WebResourceRequest): Boolean {
                    if (request.isForMainFrame && origin(request.url.toString()) != bridgeOrigin) {
                        lastPlayback = null
                    }
                    return false
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                    if (view == null || callback == null) {
                        callback?.onCustomViewHidden()
                        return
                    }

                    if (customView != null) {
                        callback.onCustomViewHidden()
                        return
                    }

                    wasSetupVisibleBeforeFullscreen = isSetupVisible()
                    customView = view
                    customViewCallback = callback

                    fullscreenContainer.removeAllViews()
                    fullscreenContainer.addView(
                        view,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    )
                    fullscreenContainer.visibility = View.VISIBLE
                    webView.visibility = View.GONE
                    setupContainer.visibility = View.GONE
                    applyImmersiveMode()
                }

                override fun onHideCustomView() {
                    exitCustomFullscreen()
                }
            }
            addJavascriptInterface(AndroidPlayerBridge(), "KVideoAndroid")
        }

        val configuredUrl = getConfiguredUrl()
        if (configuredUrl.isNotEmpty()) {
            urlInput.setText(configuredUrl)
            loadConfiguredUrl(configuredUrl)
        } else {
            showSetup(getString(R.string.status_first_launch))
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (!isSetupVisible() && keyCode == KeyEvent.KEYCODE_BACK && customView != null) {
            exitCustomFullscreen()
            return true
        }

        if (!isSetupVisible() && (keyCode == KeyEvent.KEYCODE_MENU || keyCode == KeyEvent.KEYCODE_SETTINGS)) {
            showSetup(getString(R.string.status_settings_hint))
            return true
        }

        // Map D-pad center to Enter for spatial navigation
        if (!isSetupVisible() && keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
            webView.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (!isSetupVisible() && keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
            webView.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    @Deprecated("Use OnBackPressedDispatcher")
    override fun onBackPressed() {
        if (customView != null) {
            exitCustomFullscreen()
            return
        }

        if (isSetupVisible()) {
            if (getConfiguredUrl().isNotEmpty()) {
                setupContainer.visibility = View.GONE
                return
            }
            @Suppress("DEPRECATION")
            super.onBackPressed()
            return
        }

        if (webView.canGoBack()) {
            webView.goBack()
        } else {
            showSetup(getString(R.string.status_settings_hint))
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        webView.onResume()
        webView.resumeTimers()
        val service = BackgroundPlaybackService.active
        val snapshot = service?.snapshot() ?: pendingRestore
        if (snapshot != null && suspendedPage != null) {
            pendingRestore = snapshot
            service?.releaseForWeb()
            installBackgroundBridge(snapshot.optString("page"))
            webView.loadUrl(snapshot.optString("page"))
            suspendedPage = null
        }
        applyImmersiveMode()
    }

    override fun onPause() {
        resumed = false
        val snapshot = lastPlayback
        if (!isInPictureInPictureMode && prefs.getBoolean(PREF_BACKGROUND_AUDIO, true)
            && snapshot != null && snapshot.optBoolean("playing")
            && webView.url == snapshot.optString("page")) {
            snapshot.put("playlists", JSONObject(playlistCache as Map<*, *>))
            pendingRestore = snapshot
            suspendedPage = snapshot.optString("page")
            val start = android.content.Intent(this, BackgroundPlaybackService::class.java)
                .setAction(BackgroundPlaybackService.START).putExtra("state", snapshot.toString())
            try {
                startForegroundService(start)
                // Unload the web player and stop its media requests during the native session.
                webView.stopLoading()
                webView.loadUrl("about:blank")
                lastPlayback = null
            } catch (error: IllegalStateException) {
                pendingRestore = null
                suspendedPage = null
                Log.w(TAG, "Background playback could not start", error)
            }
        }
        if (!isInPictureInPictureMode) {
            webView.onPause()
            webView.pauseTimers()
        }
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        super.onPause()
    }

    private fun origin(url: String): String {
        val uri = Uri.parse(url)
        return "${uri.scheme}://${uri.host}" + if (uri.port == -1) "" else ":${uri.port}"
    }

    private fun installBackgroundBridge(url: String) {
        backgroundScript?.remove()
        if (bridgeOrigin.isNotEmpty() && WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.removeWebMessageListener(webView, "KVideoBackground")
        }
        bridgeOrigin = origin(url)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.addWebMessageListener(webView, "KVideoBackground", setOf(bridgeOrigin)) { _, message, sourceOrigin, mainFrame, _ ->
                if (mainFrame && sourceOrigin.toString().removeSuffix("/") == bridgeOrigin) {
                    receiveBackgroundMessage(message.data.orEmpty())
                }
            }
        }
        val bridgeScript = "if (!window.KVideoBackground && window.KVideoAndroid) { window.KVideoBackground = { postMessage: function(value) { window.KVideoAndroid.postMessage(String(value)); } }; }\n"
        val script = bridgeScript + assets.open("playlist-filter.js").bufferedReader().use { it.readText() } + "\n" +
            assets.open("background-player.js").bufferedReader().use { it.readText() }
        val restoreScript = pendingRestore?.let {
            ";if(location.href === ${JSONObject.quote(it.optString("page"))}) window.__kvideoRestore($it);"
        }.orEmpty()
        fallbackBackgroundScript = script + restoreScript
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            backgroundScript = WebViewCompat.addDocumentStartJavaScript(webView, fallbackBackgroundScript, setOf(bridgeOrigin))
        }
    }

    private fun receiveBackgroundMessage(payload: String) {
        if (!resumed) return
        try {
            val snapshot = JSONObject(payload)
            if (snapshot.optString("type") == "playlist") {
                if (origin(snapshot.optString("page")) == bridgeOrigin && snapshot.optString("content").length <= 120_000) {
                    playlistCache[snapshot.optString("url")] = snapshot.optString("content")
                    while (playlistCache.values.sumOf { it.length } > 120_000) {
                        playlistCache.remove(playlistCache.keys.first())
                    }
                }
                return
            }
            val stream = Uri.parse(snapshot.optString("url"))
            if (snapshot.optString("page") == webView.url && origin(snapshot.optString("page")) == bridgeOrigin
                && stream.scheme in listOf("https", "http") && !stream.host.isNullOrEmpty()) {
                lastPlayback = snapshot
                pendingRestore = null
                if (snapshot.optBoolean("playing")) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        } catch (_: Exception) { /* Ignore incomplete media state. */ }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applyImmersiveMode()
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        dispatchPictureInPictureChange(isInPictureInPictureMode)
        if (!isInPictureInPictureMode) {
            applyImmersiveMode()
        }
    }

    override fun onDestroy() {
        exitCustomFullscreen()
        webView.destroy()
        super.onDestroy()
    }

    private fun openConfiguredUrl() {
        val normalizedUrl = normalizeUrl(urlInput.text.toString())
        if (!isValidUrl(normalizedUrl)) {
            statusText.text = getString(R.string.status_invalid_url)
            urlInput.requestFocus()
            return
        }

        prefs.edit().putString(PREF_SERVER_URL, normalizedUrl).apply()
        loadConfiguredUrl(normalizedUrl)
    }

    private fun loadConfiguredUrl(url: String) {
        setupContainer.visibility = View.GONE
        statusText.text = getString(R.string.status_ready)
        lastPlayback = null
        val service = BackgroundPlaybackService.active
        val resume = service?.snapshot() ?: getSharedPreferences("background_audio", MODE_PRIVATE)
            .getString("resume", null)?.let { runCatching { JSONObject(it).put("playing", false) }.getOrNull() }
        if (resume != null && origin(resume.optString("page")) == origin(url)) {
            pendingRestore = resume
            service?.releaseForWeb()
            installBackgroundBridge(url)
            webView.loadUrl(resume.optString("page"))
        } else {
            installBackgroundBridge(url)
            webView.loadUrl(url)
        }
    }

    private fun showSetup(message: String) {
        val currentUrl = getConfiguredUrl()
        if (currentUrl.isNotEmpty() && urlInput.text.toString().isBlank()) {
            urlInput.setText(currentUrl)
        }

        if (currentUrl.isNotEmpty()) {
            openButton.text = getString(R.string.button_open_saved)
            openButton.setOnClickListener {
                urlInput.setText(currentUrl)
                loadConfiguredUrl(currentUrl)
            }
        } else {
            openButton.text = getString(R.string.button_exit)
            openButton.setOnClickListener {
                finish()
            }
        }

        statusText.text = message
        setupContainer.visibility = View.VISIBLE
        if (currentUrl.isEmpty()) urlInput.requestFocus() else backgroundAudioToggle.requestFocus()
    }

    private fun getConfiguredUrl(): String {
        val savedUrl = prefs.getString(PREF_SERVER_URL, null)?.trim().orEmpty()
        if (isValidUrl(savedUrl)) {
            return savedUrl
        }

        return ""
    }

    private fun isSetupVisible(): Boolean = setupContainer.visibility == View.VISIBLE

    private fun normalizeUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) {
            return ""
        }

        val withScheme = if (
            trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            trimmed
        } else {
            "https://$trimmed"
        }

        return withScheme.removeSuffix("/")
    }

    private fun isValidUrl(url: String): Boolean {
        if (url.isBlank()) {
            return false
        }

        val uri = Uri.parse(url)
        val scheme = uri.scheme?.lowercase()
        return (scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()
    }

    private fun applyImmersiveMode() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        )
    }

    private fun exitCustomFullscreen() {
        val currentCustomView = customView ?: return
        fullscreenContainer.removeView(currentCustomView)
        fullscreenContainer.visibility = View.GONE
        customView = null
        webView.visibility = View.VISIBLE
        if (wasSetupVisibleBeforeFullscreen) {
            setupContainer.visibility = View.VISIBLE
        }
        customViewCallback?.onCustomViewHidden()
        customViewCallback = null
        wasSetupVisibleBeforeFullscreen = false
        applyImmersiveMode()
    }

    private fun isPictureInPictureSupported(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return false
        }

        return packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
    }

    private fun dispatchPictureInPictureChange(isInPictureInPictureMode: Boolean) {
        val js = """
            window.dispatchEvent(new CustomEvent('kvideo-android-pip-change', {
                detail: { inPictureInPicture: ${if (isInPictureInPictureMode) "true" else "false"} }
            }));
        """.trimIndent()

        webView.post {
            try {
                webView.evaluateJavascript(js, null)
            } catch (error: Throwable) {
                Log.w(TAG, "Failed to dispatch Picture-in-Picture change event", error)
            }
        }
    }

    private fun createSourceRectHint(left: Int, top: Int, right: Int, bottom: Int): Rect? {
        if (right <= left || bottom <= top) {
            return null
        }

        val density = resources.displayMetrics.density
        return Rect(
            (left * density).roundToInt(),
            (top * density).roundToInt(),
            (right * density).roundToInt(),
            (bottom * density).roundToInt()
        )
    }

    private inner class AndroidPlayerBridge {
        @JavascriptInterface
        fun postMessage(payload: String) {
            runOnUiThread { receiveBackgroundMessage(payload) }
        }

        @JavascriptInterface
        fun isPictureInPictureSupported(): Boolean = this@MainActivity.isPictureInPictureSupported()

        @JavascriptInterface
        fun enterPictureInPicture(
            width: Int,
            height: Int,
            left: Int,
            top: Int,
            right: Int,
            bottom: Int
        ): Boolean {
            if (!this@MainActivity.isPictureInPictureSupported()) {
                return false
            }

            val didEnterPiP = AtomicBoolean(false)
            val latch = CountDownLatch(1)

            runOnUiThread {
                try {
                    val builder = android.app.PictureInPictureParams.Builder()
                    if (width > 0 && height > 0) {
                        builder.setAspectRatio(Rational(width, height))
                    }
                    createSourceRectHint(left, top, right, bottom)?.let(builder::setSourceRectHint)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        builder.setSeamlessResizeEnabled(true)
                    }
                    didEnterPiP.set(enterPictureInPictureMode(builder.build()))
                } catch (error: IllegalStateException) {
                    Log.w(TAG, "Failed to enter Picture-in-Picture mode", error)
                } finally {
                    latch.countDown()
                }
            }

            return try {
                latch.await(1500, TimeUnit.MILLISECONDS)
                didEnterPiP.get()
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                Log.w(TAG, "Interrupted while waiting for Picture-in-Picture result", error)
                false
            }
        }
    }
}
