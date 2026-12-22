package local.kino.web

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.util.Log
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.SafeBrowsingResponse
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import local.kino.DisplayScale
import local.kino.R
import java.io.ByteArrayInputStream
import java.util.Locale

/**
 * Обёртка системного WebView для Zona: штатная проверка TLS, JavaScript и
 * DOM storage, явный запуск медиа, блокировка рекламных запросов и навигации
 * за пределы доверенного HTTPS-хоста, отладочный мост только для разрешённых страниц.
 */
class ZonaWebView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    private val callbacks: Callbacks,
    private val debug: Boolean,
    private val filterEnabled: Boolean = true,
    private val experimentalAdRules: Boolean = false,
    private val forceExplicitViewport: Boolean = false
) : FrameLayout(context, attrs) {

    interface Callbacks {
        fun onPageStarted(url: String)
        fun onScriptsReady(url: String)
        fun onMainFrameError(message: String)
        fun onHttpError(code: Int)
        fun onTlsError()
        fun onBlockedNavigation(host: String)
        fun onProgress(progress: Int)
        fun onPageReport(report: PageReport)
        fun onPlayerReport(report: PlayerReport)
        fun onScrollReport(report: ScrollReport)
        fun onNavigationChanged(canGoBack: Boolean)
        fun onPlayBlocked(reason: String)
        fun onShowCustomView(view: View, callback: WebChromeClient.CustomViewCallback)
        fun onHideCustomView()
    }

    val webView: WebView = WebView(context)

    private val handler = Handler(Looper.getMainLooper())
    private val bridge = Bridge()
    private var pageGeneration = 0
    private var pageFailed = false
    private var destroyed = false
    private var lastAllowedUrl: String? = null
    private var appliedInitialScale = 0
    private var scaleAdjustAttempts = 0
    // Явный meta viewport (width = ширина WebView в px) для устройств, где
    // setInitialScale не даёт 1 CSS px на физический px.
    private var explicitViewport = forceExplicitViewport

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureSettings() {
        val s = webView.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.mediaPlaybackRequiresUserGesture = true
        s.allowFileAccess = false
        s.allowContentAccess = false
        s.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        s.javaScriptCanOpenWindowsAutomatically = false
        s.setSupportMultipleWindows(true)
        s.setSupportZoom(false)
        s.builtInZoomControls = false
        s.displayZoomControls = false
        s.useWideViewPort = false
        s.loadWithOverviewMode = false
        // Системный масштаб шрифта (font_scale) WebView по умолчанию применяет
        // к тексту страницы (textZoom), из-за чего на авто-головных устройствах
        // с крупным системным шрифтом сайт «раздувается» даже при нормальном
        // вьюпорте. Фиксируем 100%, чтобы вёрстка не зависела от font_scale.
        s.textZoom = 100
        // Не передаём фокус первому полю ввода страницы при загрузке:
        // иначе на ТВ сразу открывается экранная клавиатура.
        s.setNeedInitialFocus(false)
        s.cacheMode = WebSettings.LOAD_DEFAULT
        s.safeBrowsingEnabled = true
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, false)
        if (explicitViewport) applyExplicitViewportSettings()
        appliedInitialScale = if (explicitViewport) 0 else DisplayScale.webInitialScalePercent(context)
        if (appliedInitialScale > 0) {
            webView.setInitialScale(appliedInitialScale)
            // При изменении размера WebView (полный экран, клавиатура, поворот)
            // WebView может вернуть масштаб к системной плотности. Повторно
            // фиксируем масштаб, чтобы CSS-вьюпорт оставался прежним.
            webView.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
                if (appliedInitialScale > 0 &&
                    (r - l != or - ol || b - t != ob - ot)
                ) {
                    webView.setInitialScale(appliedInitialScale)
                }
            }
        }
    }

    /** Пересчитывает масштаб WebView после смены конфигурации экрана. */
    fun updateInitialScale() {
        if (destroyed || explicitViewport) return
        val scale = DisplayScale.webInitialScalePercent(context)
        if (scale != appliedInitialScale) {
            appliedInitialScale = scale
            scaleAdjustAttempts = 0
            webView.setInitialScale(scale)
        }
        if (appliedInitialScale > 0) {
            webView.requestLayout()
        }
    }

    /**
     * Страховка для устройств/WebView, где setInitialScale(100) на компактном
     * экране всё равно оставляет плотностный масштаб (CSS-вьюпорт уже ширины
     * экрана). Проверяет фактическую ширину layout-вьюпорта: сначала
     * корректирует масштаб (до двух попыток), а если WebView масштаб
     * игнорирует — переключается на явный meta viewport `width=<ширина экрана>`.
     */
    private fun verifyCompactViewport() {
        if (destroyed) return
        if (DisplayScale.isTelevision(context)) return
        if (DisplayScale.webInitialScalePercent(context) != 100) return
        val viewW = webView.width
        if (viewW <= 0) return
        webView.evaluateJavascript(
            "(function(){var v=window.visualViewport;" +
                "return Math.round(v?v.width:innerWidth);})()"
        ) { raw ->
            if (destroyed) return@evaluateJavascript
            val innerW = raw?.trim()?.trim('"')?.toIntOrNull() ?: return@evaluateJavascript
            if (kotlin.math.abs(innerW - viewW) <= 8) {
                scaleAdjustAttempts = 0
                return@evaluateJavascript
            }
            if (explicitViewport) {
                if (debug) Log.i(TAG, "viewport-mismatch-explicit viewW=$viewW innerW=$innerW")
                return@evaluateJavascript
            }
            if (scaleAdjustAttempts >= MAX_SCALE_ADJUST_ATTEMPTS) {
                enableExplicitViewport(viewW, innerW)
                return@evaluateJavascript
            }
            val base = if (appliedInitialScale > 0) appliedInitialScale else 100
            val corrected = (base.toFloat() * innerW / viewW).toInt().coerceIn(25, 400)
            if (corrected == appliedInitialScale) return@evaluateJavascript
            scaleAdjustAttempts++
            appliedInitialScale = corrected
            webView.setInitialScale(corrected)
            if (debug) Log.i(TAG, "viewport-adjust viewW=$viewW innerW=$innerW scale=$corrected")
            handler.postDelayed({
                if (destroyed) return@postDelayed
                webView.evaluateJavascript("(function(){return window.innerWidth|0;})()") { raw2 ->
                    if (destroyed) return@evaluateJavascript
                    val iw2 = raw2?.trim()?.trim('"')?.toIntOrNull() ?: return@evaluateJavascript
                    if (kotlin.math.abs(iw2 - viewW) > 8 && scaleAdjustAttempts < MAX_SCALE_ADJUST_ATTEMPTS) {
                        scaleAdjustAttempts++
                        if (debug) Log.i(TAG, "viewport-reload innerW=$iw2 expected=$viewW")
                        webView.reload()
                    } else if (kotlin.math.abs(iw2 - viewW) <= 8) {
                        scaleAdjustAttempts = 0
                    }
                }
            }, 350L)
        }
    }

    /** Краткое описание текущего режима масштаба для диагностики. */
    fun viewportSummary(): String =
        if (explicitViewport) "meta width (резервный)" else "initialScale=$appliedInitialScale%"

    private fun applyExplicitViewportSettings() {
        webView.settings.useWideViewPort = true
        webView.settings.loadWithOverviewMode = false
        webView.setInitialScale(0)
    }

    /** Резервный режим: ширина макета задаётся meta viewport в px экрана. */
    private fun enableExplicitViewport(viewW: Int, innerW: Int) {
        if (destroyed || explicitViewport) return
        explicitViewport = true
        appliedInitialScale = 0
        if (debug) Log.i(TAG, "viewport-explicit viewW=$viewW innerW=$innerW")
        applyExplicitViewportSettings()
        webView.reload()
    }

    /**
     * В явном режиме сообщаем странице ширину макета, равную ширине WebView в
     * физических px, и явный initial-scale = 1/плотность: 1 CSS px на
     * физический px независимо от плотности (meta обрабатывается рендерером
     * даже там, где embedding игнорирует setInitialScale).
     */
    private fun injectExplicitViewportMeta(view: WebView) {
        val width = view.width
        if (width <= 0) return
        val density = resources.displayMetrics.density
        if (density <= 0f) return
        val initialScale = String.format(Locale.US, "%.4f", 1f / density)
        view.evaluateJavascript(
            "(function(){var h=document.head||document.documentElement;if(!h)return false;" +
                "var m=document.querySelector('meta[name=\"viewport\"]');" +
                "if(!m){m=document.createElement('meta');m.setAttribute('name','viewport');h.appendChild(m);}" +
                "m.setAttribute('content','width=$width, initial-scale=$initialScale');" +
                "return m.getAttribute('content');})()",
            null
        )
    }

    private val kinoClient: WebViewClient by lazy {
        object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val url = request.url?.toString()
            if (NavigationPolicy.isAllowedNavigation(url, debug)) return false
            val host = NavigationPolicy.hostForLog(url)
            if (debug) Log.i(TAG, "blocked navigation host=$host")
            callbacks.onBlockedNavigation(host)
            return true
        }

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            if (!filterEnabled) return null
            val url = request.url?.toString()
            val vastRule = AdFilter.shouldRewriteVast(url)
            if (vastRule != null) {
                if (debug) Log.i(TAG, "ad-vast-empty rule=${vastRule.id} host=${NavigationPolicy.hostForLog(url)}")
                return emptyVastResponse()
            }
            val rule = AdFilter.shouldBlock(url, experimentalAdRules) ?: return null
            if (debug) Log.i(TAG, "ad-blocked rule=${rule.id} host=${NavigationPolicy.hostForLog(url)}")
            return blockedResponse()
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
            val safeUrl = url ?: return
            if (!NavigationPolicy.isAllowedNavigation(safeUrl, debug)) return
            pageGeneration++
            pageFailed = false
            lastAllowedUrl = safeUrl
            callbacks.onPageStarted(safeUrl)
        }

        override fun onPageCommitVisible(view: WebView, url: String?) {
            if (destroyed) return
            val safeUrl = url ?: return
            if (!NavigationPolicy.isAllowedNavigation(safeUrl, debug)) return
            if (explicitViewport) injectExplicitViewportMeta(view)
            try {
                val guard = SiteAdapter.loadAsset(context, SiteAdapter.EARLY_GUARD_SCRIPT)
                if (guard.isNotEmpty()) {
                    view.evaluateJavascript(guard + "\n;true;", null)
                }
            } catch (_: Exception) {
                // Повторно ранний слой внедряется вместе с остальными скриптами.
            }
        }

        override fun onPageFinished(view: WebView, url: String?) {
            if (destroyed) return
            val safeUrl = view.url ?: url ?: return
            if (!NavigationPolicy.isAllowedNavigation(safeUrl, debug)) return
            callbacks.onNavigationChanged(view.canGoBack())
            if (pageFailed) return
            verifyCompactViewport()
            injectScripts(safeUrl, pageGeneration)
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (!request.isForMainFrame) return
            pageFailed = true
            val message = when (error.errorCode) {
                ERROR_HOST_LOOKUP, ERROR_CONNECT, ERROR_TIMEOUT, ERROR_IO ->
                    if (isNetworkAvailable()) context.getString(R.string.error_site_unavailable)
                    else context.getString(R.string.error_offline)
                ERROR_FAILED_SSL_HANDSHAKE -> context.getString(R.string.error_tls)
                else -> context.getString(R.string.error_unknown)
            }
            if (debug) Log.i(TAG, "main-frame-error code=${error.errorCode}")
            callbacks.onMainFrameError(message)
        }

        override fun onReceivedHttpError(
            view: WebView,
            request: WebResourceRequest,
            errorResponse: WebResourceResponse
        ) {
            if (!request.isForMainFrame) return
            if (request.url?.scheme == "file") return
            pageFailed = true
            callbacks.onHttpError(errorResponse.statusCode)
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: android.net.http.SslError) {
            handler.cancel()
            pageFailed = true
            callbacks.onTlsError()
        }

        override fun onSafeBrowsingHit(
            view: WebView,
            request: WebResourceRequest,
            threatType: Int,
            callback: SafeBrowsingResponse
        ) {
            callback.backToSafety(true)
            pageFailed = true
            callbacks.onMainFrameError(context.getString(R.string.error_site_unavailable))
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
            callbacks.onNavigationChanged(view.canGoBack())
        }

        override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
            // Renderer завершился: показываем понятное состояние с повтором.
            callbacks.onMainFrameError(context.getString(R.string.error_unknown))
            return true
        }
    }
    }

    private val chromeClient: WebChromeClient by lazy {
        object : WebChromeClient() {
        override fun onCreateWindow(
            view: WebView,
            isDialog: Boolean,
            isUserGesture: Boolean,
            resultMsg: android.os.Message
        ): Boolean {
            // Рекламные всплывающие окна и новые вкладки подавляются.
            if (debug) Log.i(TAG, "blocked popup window")
            return false
        }

        override fun onShowCustomView(view: View?, callback: WebChromeClient.CustomViewCallback?) {
            if (view == null || callback == null) return
            callbacks.onShowCustomView(view, callback)
        }

        override fun onHideCustomView() {
            callbacks.onHideCustomView()
        }

        override fun onProgressChanged(view: WebView, newProgress: Int) {
            callbacks.onProgress(newProgress)
        }

        override fun onPermissionRequest(request: android.webkit.PermissionRequest) {
            // Веб-камера и микрофон не запрашиваются.
            request.deny()
        }
    }
    }

    init {
        setBackgroundColor(Color.BLACK)
        webView.setBackgroundColor(Color.BLACK)
        webView.layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        webView.isFocusable = true
        webView.isFocusableInTouchMode = true
        webView.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        // Отладка WebView включается только в отладочной сборке.
        WebView.setWebContentsDebuggingEnabled(debug)

        configureSettings()
        addView(webView)
        webView.addJavascriptInterface(bridge, BRIDGE_NAME)
        webView.webViewClient = kinoClient
        webView.webChromeClient = chromeClient
    }

    private fun injectScripts(url: String, generation: Int) {
        val scripts = try {
            local.kino.input.TouchInput.loadPageScripts(context, filterEnabled)
        } catch (_: Exception) {
            emptyList()
        }
        if (scripts.isEmpty()) {
            callbacks.onScriptsReady(url)
            return
        }
        var index = 0
        fun next() {
            if (destroyed || generation != pageGeneration) return
            if (index >= scripts.size) {
                callbacks.onScriptsReady(url)
                return
            }
            val script = scripts[index++]
            webView.evaluateJavascript(script + "\n;true;") { next() }
        }
        next()
    }

    private fun emptyVastResponse(): WebResourceResponse {
        val headers = HashMap<String, String>()
        headers["Content-Type"] = "application/xml"
        headers["Access-Control-Allow-Origin"] = "*"
        headers["Access-Control-Allow-Headers"] = "*"
        headers["Cache-Control"] = "no-store"
        val body = AdFilter.EMPTY_VAST_XML.toByteArray(Charsets.UTF_8)
        return WebResourceResponse(
            "application/xml",
            "utf-8",
            200,
            "OK",
            headers,
            ByteArrayInputStream(body)
        )
    }

    private fun blockedResponse(): WebResourceResponse {
        val headers = HashMap<String, String>()
        headers["Cache-Control"] = "no-store"
        return WebResourceResponse(
            "text/plain",
            "utf-8",
            403,
            "Blocked",
            headers,
            ByteArrayInputStream(ByteArray(0))
        )
    }

    private fun isNetworkAvailable(): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            true
        }
    }

    private inner class Bridge {
        @JavascriptInterface
        fun onPageState(json: String?) {
            if (destroyed) return
            val report = SiteAdapter.parsePageReport(json) ?: return
            handler.post { if (!destroyed) callbacks.onPageReport(report) }
        }

        @JavascriptInterface
        fun onPlayerState(json: String?) {
            if (destroyed) return
            val report = SiteAdapter.parsePlayerReport(json) ?: return
            handler.post { if (!destroyed) callbacks.onPlayerReport(report) }
        }

        @JavascriptInterface
        fun onScroll(json: String?) {
            if (destroyed) return
            val report = SiteAdapter.parseScrollReport(json) ?: return
            if (!NavigationPolicy.isAllowedNavigation(report.url, debug)) return
            handler.post { if (!destroyed) callbacks.onScrollReport(report) }
        }

        @JavascriptInterface
        fun onPlayBlocked(reason: String?) {
            val safe = reason?.take(24) ?: ""
            if (debug) Log.i(TAG, "play-blocked reason=$safe")
            handler.post { if (!destroyed) callbacks.onPlayBlocked(safe) }
        }

        @JavascriptInterface
        fun onGesture(action: String?) {
            if (debug) Log.i(TAG, "gesture=${action?.take(24) ?: ""}")
        }
    }

    fun loadHome() {
        loadUrl(NavigationPolicy.HOME_URL)
    }

    fun loadValidationPage(name: String) {
        if (!debug) return
        val safeName = name.substringBefore('#').substringBefore('?')
        if (!Regex("[A-Za-z0-9._-]{1,64}").matches(safeName)) return
        val url = NavigationPolicy.VALIDATION_PREFIX + safeName
        loadUrl(url)
    }

    fun loadUrl(url: String) {
        if (destroyed) return
        if (!NavigationPolicy.isAllowedNavigation(url, debug)) return
        webView.loadUrl(url)
    }

    fun retry(targetUrl: String? = null) {
        val target = targetUrl?.takeIf { NavigationPolicy.isAllowedNavigation(it, debug) }
            ?: lastAllowedUrl
            ?: NavigationPolicy.HOME_URL
        loadUrl(target)
    }

    fun currentUrl(): String? {
        val live = webView.url
        if (live != null && NavigationPolicy.isAllowedNavigation(live, debug)) return live
        return lastAllowedUrl
    }

    fun canGoBack(): Boolean = webView.canGoBack()

    fun goBack(): Boolean {
        if (!webView.canGoBack()) return false
        webView.goBack()
        return true
    }

    fun evaluate(script: String, callback: ((String?) -> Unit)? = null) {
        if (destroyed) {
            callback?.invoke(null)
            return
        }
        webView.evaluateJavascript(script) { value -> callback?.invoke(value) }
    }

    fun reloadCurrent() {
        val url = currentUrl() ?: NavigationPolicy.HOME_URL
        loadUrl(url)
    }

    fun destroyWebView() {
        destroyed = true
        handler.removeCallbacksAndMessages(null)
        try {
            webView.stopLoading()
            webView.removeJavascriptInterface(BRIDGE_NAME)
            webView.webChromeClient = null
            webView.destroy()
        } catch (_: Exception) {
            // ignore cleanup errors
        }
    }

    companion object {
        private const val TAG = "KinoWeb"
        private const val BRIDGE_NAME = "KinoHost"
        private const val MAX_SCALE_ADJUST_ATTEMPTS = 2
    }
}
