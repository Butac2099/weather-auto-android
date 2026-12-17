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
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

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
    val manualPage get() = view?.url != null && Website.origin(view?.url) == null
    val visibleWeather get() = locationVisible && view?.isShown == true && Website.origin(view?.url) != null && !loading
    private var scheduledOrigin: String? = null

    fun scheduledLocation(origin: String?) {
        scheduledOrigin = origin
        location.scheduled(origin)
        view?.settings?.setGeolocationEnabled(locationVisible || origin != null)
    }

    fun setLocationVisible(visible: Boolean) {
        locationVisible = visible
        location.visible(visible)
        view?.settings?.setGeolocationEnabled(visible || scheduledOrigin != null)
    }

    private val chrome = object : WebChromeClient() {
        override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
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
        // A check can start from Home before Compose has ever attached this WebView.
        // Give the document a viewport for layout, leaving visibility and focus untouched.
        val display = context.resources.displayMetrics
        web.measure(
            View.MeasureSpec.makeMeasureSpec(display.widthPixels, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(display.heightPixels, View.MeasureSpec.EXACTLY),
        )
        web.layout(0, 0, web.measuredWidth, web.measuredHeight)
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
        if (current.url == null) return open()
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
        val old = view ?: return
        view = null
        ended()
        (old.parent as? ViewGroup)?.removeView(old)
        old.stopLoading()
        old.destroy()
    }

    private fun diagnostic(data: JSONObject): EventKind? = when (data.optString("diagnostic")) {
        "BLOCK_MISSING" -> EventKind.BLOCK_MISSING
        "UNRELATED_PAIR" -> EventKind.UNRELATED_PAIR
        "INCOMPLETE_PAIR" -> EventKind.INCOMPLETE_PAIR
        "AMBIGUOUS_POLL" -> EventKind.AMBIGUOUS_POLL
        else -> null
    }

    private fun trace(data: JSONObject): ProbeTrace? {
        val state = data.optString("domState").takeIf { it in setOf("loading", "interactive", "complete") }
            ?: return null
        val node = Regex("(?:DIV|SPAN|BUTTON|A|SECTION|P|ARTICLE|UL|LI|LABEL|HEADER|MAIN|OTHER)(?:[.](?:weather-now|fact|fact__temp-wrap|button|poll|vote|answers|controls|weather-poll|c[0-9]{1,3})){0,3}")
        fun parent(key: String) = data.optString(key).takeIf { node.matches(it) }
        val outline = data.optString("outline").takeIf { value ->
            value.length <= 1500 && value != "|" && value.split('>', '|').all { it.isEmpty() || node.matches(it) }
        }
        val reason = data.optString("rejected").takeIf {
            it in setOf("NO_COMMON_PARENT", "OUTSIDE_CONTENT", "MULTIPLE_CONTROLS", "CONTAINER_TOO_BROAD",
                "OTHER_QUESTION", "OTHER_QUESTION_SUBSCRIPTION", "OTHER_QUESTION_ACTION", "OTHER_QUESTION_MARK",
                "NO_WEATHER_LABEL", "AMBIGUOUS_POLL", "INCOMPLETE_PAIR", "BLOCK_MISSING",
                "PREVIOUS", "NO_CONTROLS")
        }
        return ProbeTrace(state, data.optInt("yesCount"), data.optInt("noCount"),
            parent("yesParent"), parent("noParent"), outline, reason)
    }

    private fun parse(value: String): PageSample? = runCatching {
        val sample = JSONObject(value)
        PageSample(
            poll = Poll.valueOf(sample.getString("poll")),
            diagnostic = diagnostic(sample),
            trace = trace(sample),
            ready = sample.getBoolean("ready"),
            visible = sample.getBoolean("visible"),
            focused = sample.getBoolean("focused"),
            guard = sample.optString("guard").takeUnless { sample.isNull("guard") || it.isBlank() }?.let(StopReason::valueOf),
        )
    }.getOrNull()

    suspend fun probe(action: String): CyclePage? {
        val web = view ?: return null
        val url = web.url
        if (loading || Website.origin(url) == null) return null
        val marker = generation
        val command = script.trimEnd().removeSuffix("()") + "(" + JSONObject.quote(action) + ")"
        val raw = withTimeoutOrNull(3_000) {
            suspendCancellableCoroutine<String?> { continuation ->
                web.evaluateJavascript(command) { continuation.resume(it) }
            }
        } ?: return null
        if (view !== web || marker != generation || web.url != url) return null
        val sample = parse(raw) ?: return null
        sample.guard?.let {
            if (it == StopReason.AUTH) guard(it) else blocked(it)
            return null
        }
        if (!sample.ready) return null
        val data = JSONObject(raw)
        if (!data.has("stable")) return null
        return CyclePage(
            diagnostic = sample.diagnostic,
            trace = sample.trace,
            refreshed = data.optBoolean("refreshed"),
            poll = sample.poll, stable = data.optBoolean("stable"),
            region = data.optString("region"), forecast = data.optString("forecast"),
            siteLocated = data.optBoolean("siteLocated"), siteFailed = data.optBoolean("siteFailed"),
            pollId = data.optString("pollId").takeUnless { data.isNull("pollId") },
            action = data.optString("action"),
        )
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
