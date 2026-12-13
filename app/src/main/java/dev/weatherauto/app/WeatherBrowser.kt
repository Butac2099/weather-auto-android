package dev.weatherauto.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.http.SslError
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.WebChromeClient
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewFeature
import org.json.JSONObject

internal class WeatherBrowser(
    private val context: Context,
    private val changed: (WebView?, Boolean) -> Unit,
    private val page: (PageSample, Long?) -> Unit,
    private val failed: (PageProblem) -> Unit,
    private val guard: (StopReason) -> Unit,
    private val location: BrowserLocation,
) {
    var view: WebView? = null
        private set
    var loading = false
        private set
    private var startedAt = 0L
    private var generation = 0L
    private var probing = false
    private var locationVisible = false
    val manualPage get() = view != null && Website.origin(view?.url) == null
    val visibleWeather get() = locationVisible && view?.isShown == true && Website.origin(view?.url) != null && !loading
    val canTryLocation get() = visibleWeather && !locationAttempted && view?.hasWindowFocus() == true
    private var locationAttempted = false
    private val callbacks = android.os.Handler(android.os.Looper.getMainLooper())

    fun allowLocationAttempt() {
        locationAttempted = false
    }

    fun setLocationVisible(visible: Boolean) {
        locationVisible = visible
        location.visible(visible)
        view?.settings?.setGeolocationEnabled(visible)
    }

    private val chrome = object : WebChromeClient() {
        override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
            if (Website.weatherOrigin(origin, view?.url) != null) locationAttempted = true
            location.request(origin, callback)
        }

        override fun onGeolocationPermissionsHidePrompt() {
            location.cancel()
        }
    }
    private val script by lazy { context.assets.open("page-probe.js").bufferedReader().use { it.readText() } }

    @SuppressLint("SetJavaScriptEnabled")
    fun ensureView(): WebView = view ?: WebView(context).also { web ->
        // The live document stays with the service. Exclude its whole subtree
        // from the old Activity's view hierarchy snapshot and restoration.
        web.isSaveFromParentEnabled = false
        web.isSaveEnabled = false
        view = web
        web.settings.apply {
            javaScriptEnabled = true
            setGeolocationEnabled(locationVisible)
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setSupportMultipleWindows(false)
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.SAFE_BROWSING_ENABLE)) {
            web.settings.safeBrowsingEnabled = true
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, false)
        web.webViewClient = client
        web.webChromeClient = chrome
    }

    fun open(url: String = WEATHER_URL) {
        val browser = ensureView()
        beginLoad()
        browser.loadUrl(url)
    }

    private fun beginLoad() {
        location.cancel()
        generation++
        probing = false
        if (!loading) startedAt = SystemClock.elapsedRealtime()
        loading = true
        changed(view, true)
    }

    fun refresh() {
        val current = view
        if (current == null) {
            open()
            return
        }
        // Never replace a live sign-in challenge with the default weather URL.
        if (manualPage || Website.loginPage(current.url)) return
        beginLoad()
        current.reload()
    }

    fun goBack(): Boolean {
        val current = view ?: return false
        if (!current.canGoBack()) return false
        beginLoad()
        current.goBack()
        return true
    }

    private fun ended() {
        generation++
        probing = false
        loading = false
        changed(view, false)
    }

    private fun error(problem: PageProblem) {
        ended()
        failed(problem)
    }

    private fun blocked(reason: StopReason) {
        view?.stopLoading()
        ended()
        guard(reason)
    }

    fun cancelLoad() {
        if (loading) {
            view?.stopLoading()
            ended()
        }
    }

    fun close() {
        location.cancel()
        callbacks.removeCallbacksAndMessages(null)
        val old = view ?: return
        view = null
        ended()
        (old.parent as? ViewGroup)?.removeView(old)
        old.stopLoading()
        old.destroy()
    }

    private fun parse(value: String): PageSample? = runCatching {
        val sample = JSONObject(value)
        PageSample(
            eligible = sample.optBoolean("eligible"),
            canObserve = sample.optBoolean("canObserve"),
            matches = sample.optBoolean("matches"),
            poll = Poll.valueOf(sample.getString("poll")),
            ready = sample.getBoolean("ready"),
            visible = sample.getBoolean("visible"),
            focused = sample.getBoolean("focused"),
            guard = sample.optString("guard").takeUnless { sample.isNull("guard") || it.isBlank() }?.let(StopReason::valueOf),
        )
    }.getOrNull()

    fun act(action: String, result: (String) -> Unit) {
        val web = view ?: return result("skipped")
        if (!visibleWeather || !web.hasWindowFocus()) return result("skipped")
        if (action == "locate") {
            if (locationAttempted) return result("skipped")
            locationAttempted = true
        }
        val marker = generation
        val url = web.url
        val command = script.trimEnd().removeSuffix("()") + "(" + JSONObject.quote(action) + ")"
        var completed = false
        val timeout = Runnable {
            completed = true
            result("timeout")
        }
        callbacks.postDelayed(timeout, 3000)
        web.evaluateJavascript(command) { raw ->
            if (completed) return@evaluateJavascript
            callbacks.removeCallbacks(timeout)
            if (view !== web || marker != generation || web.url != url) return@evaluateJavascript result("changed")
            val reply = runCatching { JSONObject(raw) }.getOrNull()
            val reason = reply?.optString("guard")?.let { name -> StopReason.entries.find { it.name == name } }
            if (reason == StopReason.AUTH) guard(reason)
            else if (reason != null) blocked(reason)
            result(reply?.optString("action") ?: "failed")
        }
    }

    fun observe(load: Long? = null) {
        val web = view ?: return
        val url = web.url
        if (probing || !Website.allowed(url)) return
        val marker = generation
        probing = true
        web.evaluateJavascript(script) { result ->
            if (view !== web || marker != generation) return@evaluateJavascript
            probing = false
            if (web.url != url) return@evaluateJavascript
            val sample = parse(result)?.copy(webViewVisible = web.isShown && web.windowVisibility == View.VISIBLE)
            if (sample != null) {
                val reason = sample.guard
                if (reason == StopReason.AUTH) guard(reason)
                else if (reason != null) blocked(reason)
                else page(sample, load)
            } else if (load != null) {
                error(PageProblem.LOAD)
            }
        }
    }

    private val client = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(web: WebView, request: WebResourceRequest): Boolean =
            request.isForMainFrame && !Website.allowed(request.url.toString())

        override fun onPageStarted(web: WebView, url: String, favicon: Bitmap?) {
            if (view !== web) return
            if (!Website.allowed(url)) {
                web.stopLoading()
                ended()
                return
            }
            beginLoad()
            if (Website.login(url)) guard(StopReason.AUTH)
        }

        override fun onPageFinished(web: WebView, url: String) {
            if (view !== web || web.url != url || !loading) return
            val duration = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0)
            ended()
            CookieManager.getInstance().flush()
            observe(duration)
        }

        override fun onReceivedHttpError(web: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            if (view !== web || !loading || !request.isForMainFrame || !Website.allowed(request.url.toString())) return
            val reason = Website.httpGuard(request.url.toString(), true, response.statusCode)
            if (reason == null) error(PageProblem.HTTP) else blocked(reason)
        }

        override fun onReceivedError(web: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (view !== web || !loading || !request.isForMainFrame || !Website.allowed(request.url.toString())) return
            error(PageProblem.NETWORK)
        }

        override fun onReceivedSslError(web: WebView, handler: SslErrorHandler, error: SslError) {
            handler.cancel()
            if (view === web && error.url == web.url && Website.allowed(error.url)) error(PageProblem.TLS)
        }

        override fun onRenderProcessGone(web: WebView, detail: RenderProcessGoneDetail): Boolean {
            if (view === web) {
                location.cancel()
                view = null
                ended()
                (web.parent as? ViewGroup)?.removeView(web)
                web.destroy()
                failed(PageProblem.RENDERER)
            }
            return true
        }
    }
}
