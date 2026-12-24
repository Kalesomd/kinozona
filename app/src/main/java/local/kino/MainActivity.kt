package local.kino

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.webkit.WebChromeClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Button
import android.widget.Toast
import local.kino.input.CursorOverlayView
import local.kino.input.RemoteInput
import local.kino.player.DrivingRestriction
import local.kino.player.FullscreenController
import local.kino.state.InputMode
import local.kino.state.NavigationContext
import local.kino.state.PageKind
import local.kino.state.PlaybackSession
import local.kino.state.PlaybackState
import local.kino.state.SessionStore
import local.kino.update.UpdateCheckResult
import local.kino.update.UpdateCheckStatus
import local.kino.update.UpdateFileProvider
import local.kino.update.UpdateLogic
import local.kino.update.UpdateManager
import local.kino.update.UpdateRelease
import local.kino.web.NavigationPolicy
import local.kino.web.PageReport
import local.kino.web.PlayerReport
import local.kino.web.ScrollReport
import local.kino.web.SiteAdapter
import local.kino.web.ZonaWebView
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Единственная Activity KINO: каталог и плеер Zona в WebView, собственная
 * панель навигации, режимы пульта/курсора/касаний, полноэкранный слой,
 * состояния загрузки и ошибок.
 */
class MainActivity : Activity() {

    private enum class ErrorKind { NONE, OFFLINE, SITE, TLS, HTTP, PLAYER, UNKNOWN }

    private enum class UpdateUiState {
        HIDDEN, CHECKING, LATEST, NO_RELEASES, AVAILABLE, DOWNLOADING, READY,
        CHECK_FAILED, DOWNLOAD_FAILED, INSTALL_FAILED
    }

    private lateinit var root: FrameLayout
    private lateinit var column: LinearLayout
    private lateinit var topBar: LinearLayout
    private lateinit var contentFrame: FrameLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var fullscreenContainer: FrameLayout
    private lateinit var cursorOverlay: CursorOverlayView
    private lateinit var loadingOverlay: LinearLayout
    private lateinit var errorOverlay: LinearLayout
    private lateinit var errorMessageView: TextView
    private lateinit var retryButton: TextView
    private lateinit var errorHomeButton: TextView
    private lateinit var emptySearchBanner: LinearLayout
    private lateinit var compatBanner: LinearLayout
    private lateinit var emptySearchText: TextView
    private lateinit var emptySearchDismiss: TextView
    private lateinit var restrictionBanner: TextView
    private lateinit var updateOverlay: LinearLayout
    private lateinit var updateTitleView: TextView
    private lateinit var updateMessageView: TextView
    private lateinit var updateProgress: ProgressBar
    private lateinit var updatePrimaryButton: TextView
    private lateinit var updateDismissButton: TextView
    private lateinit var homeButton: TextView
    private lateinit var backButton: TextView
    private lateinit var modeButton: TextView
    private lateinit var updateButton: TextView
    private lateinit var seekBackButton: TextView
    private lateinit var playPauseButton: TextView
    private lateinit var seekForwardButton: TextView
    private lateinit var fullscreenButton: TextView
    private lateinit var zonaWebView: ZonaWebView
    private lateinit var fullscreenController: FullscreenController
    private lateinit var remoteInput: RemoteInput
    private lateinit var sessionStore: SessionStore
    private lateinit var drivingRestriction: DrivingRestriction
    private lateinit var updateManager: UpdateManager

    private val mainHandler = Handler(Looper.getMainLooper())
    private val debug: Boolean by lazy {
        (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    }
    private var uiDensity: Float = 1f

    private var filterEnabled = true
    private var experimentalAdRules = false
    private var initialValidationPage: String? = null
    private var simulateDriving = false
    private var forceWvFallback = false

    private val navigationContexts = LinkedHashMap<String, NavigationContext>()
    private val lastResumeSaved = HashMap<String, Double>()
    private val appClickableViews = ArrayList<View>()

    private var playbackSession = PlaybackSession()
    private var pageReport = PageReport()
    private var currentPageKey: String? = null
    private var lastAttemptedUrl: String? = null
    private var pendingResumeUrl: String? = null
    private var pendingResumeSeconds: Double? = null
    private var lastContextPersist = 0L

    private var errorVisible = false
    private var errorKind = ErrorKind.NONE
    private var imeVisible = false
    private var userRequestedIme = false
    private var lastAutoImeHideAt = 0L
    private var imeCompactChrome = false
    private var legacyStableBottom = 0
    private var playerBarVisible = false
    private var emptyBannerDismissed = false
    private var drivingRestricted = false
    private var resumedFlag = false
    private var destroyed = false
    private var loading = false

    private var updateVisible = false
    private var updateUiState = UpdateUiState.HIDDEN
    private var updateRelease: UpdateRelease? = null
    private var downloadedUpdateTag: String? = null
    private var updateCheckManual = false
    private var updateCheckErrorCode: String? = null
    private var updateDownloadedBytes = 0L
    private var updateTotalBytes = -1L
    private var installedVersionCache: String? = null

    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Плотность считается до построения интерфейса: dp()/sp() и WebView
        // должны сразу получить нормализованный масштаб, даже если метрики
        // дисплея на старте пришли в неожиданном порядке/состоянии.
        uiDensity = DisplayScale.uiDensity(this)
        if (debug) {
            val dm = resources.displayMetrics
            android.util.Log.i(
                "KinoScale",
                "screen=${dm.widthPixels}x${dm.heightPixels} density=${dm.density} " +
                    "uiDensity=$uiDensity tv=${DisplayScale.isTelevision(this)} " +
                    "webScale=${DisplayScale.webInitialScalePercent(this)}"
            )
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = Color.TRANSPARENT
            window.isNavigationBarContrastEnforced = false
        }
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        sessionStore = SessionStore(this)
        parseDebugIntent(intent)
        buildUi()
        buildCompatBanner()
        setupNavigationIdsAndFocus()
        setupInsets()
        registerNetworkCallback()

        drivingRestriction = DrivingRestriction(this) { restricted ->
            mainHandler.post { onDrivingRestrictionChanged(restricted) }
        }
        drivingRestriction.start()
        if (simulateDriving) {
            mainHandler.post { onDrivingRestrictionChanged(true) }
        }

        val defaultMode = defaultInputMode()
        remoteInput.initialize(sessionStore.loadModeWithMigration(defaultMode), defaultMode)
        updateModeButton(remoteInput.mode)
        updateChromeFocusability(remoteInput.mode)
        updateButton.isEnabled = true
        if (debug && initialValidationPage != null) {
            zonaWebView.loadValidationPage(initialValidationPage!!)
        } else {
            zonaWebView.loadHome()
        }
        updateChromeVisibility()
        updateManager = UpdateManager(this, updateListener)
        // Автоматическая проверка обновлений — только в release-сборке; в debug
        // доступна ручная проверка кнопкой «Обновить» (без ложного предложения
        // установить release APK поверх debug-подписи).
        if (!debug) {
            mainHandler.postDelayed({ if (!destroyed) beginUpdateCheck(manual = false) }, 1800L)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (debug && (intent.hasExtra("validation_page") || intent.hasExtra("disable_filter") ||
                intent.hasExtra("simulate_driving") || intent.hasExtra("enable_ad_network_rule"))
        ) {
            setIntent(intent)
            recreate()
        }
    }

    private fun parseDebugIntent(intent: Intent?) {
        filterEnabled = true
        experimentalAdRules = false
        initialValidationPage = null
        simulateDriving = false
        forceWvFallback = false
        if (!debug || intent == null) return
        if (intent.getBooleanExtra("disable_filter", false)) filterEnabled = false
        if (intent.getBooleanExtra("simulate_driving", false)) simulateDriving = true
        if (intent.getBooleanExtra("force_wv_fallback", false)) forceWvFallback = true
        if (intent.getBooleanExtra("enable_ad_network_rule", false)) experimentalAdRules = true
        val page = intent.getStringExtra("validation_page")
        if (!page.isNullOrBlank()) initialValidationPage = page
    }

    // ---------- Построение интерфейса ----------

    private fun buildUi() {
        root = FrameLayout(this).apply {
            setBackgroundColor(getColor(R.color.kino_background))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_bar)
            setPadding(dp(4), 0, dp(4), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(48)
            )
        }
        homeButton = makeBarButton(R.string.action_home)
        backButton = makeBarButton(R.string.action_back)
        modeButton = makeBarButton(R.string.mode_focus)
        modeButton.contentDescription = getString(R.string.mode_toggle_description)
        updateButton = makeBarButton(R.string.update_button)
        updateButton.contentDescription = getString(R.string.update_button_description)
        topBar.addView(homeButton)
        topBar.addView(backButton)
        topBar.addView(modeButton)
        topBar.addView(updateButton)
        appClickableViews.add(homeButton)
        appClickableViews.add(backButton)
        appClickableViews.add(modeButton)
        appClickableViews.add(updateButton)

        contentFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.bg_bar)
            setPadding(dp(4), 0, dp(4), 0)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(48)
            )
        }
        seekBackButton = makeBarButton(R.string.player_seek_back)
        playPauseButton = makeBarButton(R.string.player_play)
        seekForwardButton = makeBarButton(R.string.player_seek_forward)
        fullscreenButton = makeBarButton(R.string.player_fullscreen)
        bottomBar.addView(seekBackButton)
        bottomBar.addView(playPauseButton)
        bottomBar.addView(seekForwardButton)
        bottomBar.addView(fullscreenButton)
        bottomBar.contentDescription = getString(R.string.player_bar_description)
        appClickableViews.add(seekBackButton)
        appClickableViews.add(playPauseButton)
        appClickableViews.add(seekForwardButton)
        appClickableViews.add(fullscreenButton)

        column.addView(topBar)
        column.addView(contentFrame)
        column.addView(bottomBar)

        cursorOverlay = CursorOverlayView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            visibility = View.GONE
        }
        fullscreenContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        // WebView — первый слой области контента.
        val webCallbacks = object : ZonaWebView.Callbacks {
            override fun onPageStarted(url: String) = this@MainActivity.onPageStarted(url)
            override fun onScriptsReady(url: String) = this@MainActivity.onScriptsReady(url)
            override fun onMainFrameError(message: String) = this@MainActivity.onMainFrameError(message)
            override fun onHttpError(code: Int) = this@MainActivity.onHttpError(code)
            override fun onTlsError() = this@MainActivity.onTlsError()
            override fun onBlockedNavigation(host: String) {
                // Внешние переходы подавляются без навигации; хост не логируется в release.
            }
            override fun onProgress(progress: Int) {
                // Индикатор загрузки управляется жизненным циклом страницы.
            }
            override fun onPageReport(report: PageReport) = this@MainActivity.onPageReport(report)
            override fun onPlayerReport(report: PlayerReport) = this@MainActivity.onPlayerReport(report)
            override fun onScrollReport(report: ScrollReport) = this@MainActivity.onScrollReport(report)
            override fun onNavigationChanged(canGoBack: Boolean) {
                // Кнопка Back всегда доступна; навигация проверяется политикой.
            }
            override fun onPlayBlocked(reason: String) = fallbackTapPlayerCenter()
            override fun onShowCustomView(view: View, callback: WebChromeClient.CustomViewCallback) {
                fullscreenController.showCustomView(view, callback)
            }
            override fun onHideCustomView() {
                fullscreenController.hideCustomView()
            }
        }
        zonaWebView = ZonaWebView(
            this, null, webCallbacks, debug, filterEnabled, experimentalAdRules,
            forceExplicitViewport = forceWvFallback
        )
        zonaWebView.webView.id = View.generateViewId()
        contentFrame.addView(
            zonaWebView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        buildOverlays()

        root.addView(column)
        root.addView(cursorOverlay)
        root.addView(fullscreenContainer)
        setContentView(root)

        fullscreenController = FullscreenController(this, fullscreenContainer, zonaWebView.webView) {
            onFullscreenChanged()
        }
        remoteInput = RemoteInput(this, zonaWebView.webView, cursorOverlay, remoteCallbacks)

        homeButton.setOnClickListener { goHome() }
        backButton.setOnClickListener { handleBack() }
        modeButton.setOnClickListener { remoteInput.toggleMode() }
        updateButton.setOnClickListener { beginUpdateCheck(manual = true) }
        updateButton.setOnLongClickListener {
            showDiagnostics()
            true
        }
        seekBackButton.setOnClickListener { seekBy(-10.0) }
        seekForwardButton.setOnClickListener { seekBy(10.0) }
        playPauseButton.setOnClickListener { onPlayPauseClicked() }
        fullscreenButton.setOnClickListener {
            if (fullscreenController.isAppFullscreen()) fullscreenController.exitAppFullscreen()
            else fullscreenController.enterAppFullscreen()
        }
    }

    private fun buildOverlays() {
        loadingOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(getColor(R.color.kino_background))
            isClickable = true
            visibility = View.GONE
        }
        val progress = ProgressBar(this).apply { isIndeterminate = true }
        loadingOverlay.addView(progress, LinearLayout.LayoutParams(dp(48), dp(48)))
        val loadingText = TextView(this).apply {
            text = getString(R.string.state_loading)
            setTextColor(getColor(R.color.kino_muted))
            setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(16f))
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, 0)
        }
        loadingOverlay.addView(loadingText)
        contentFrame.addView(
            loadingOverlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        errorOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(getColor(R.color.kino_background))
            setPadding(dp(24), dp(16), dp(24), dp(16))
            isClickable = true
            visibility = View.GONE
        }
        errorMessageView = TextView(this).apply {
            setTextColor(getColor(R.color.kino_text))
            setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(18f))
            gravity = Gravity.CENTER
            maxLines = 3
        }
        errorOverlay.addView(
            errorMessageView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        val errorButtons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, 0)
        }
        retryButton = makeBarButton(R.string.action_retry).apply {
            isFocusableInTouchMode = true
            setOnClickListener { retryCurrent() }
        }
        errorHomeButton = makeBarButton(R.string.action_home).apply {
            isFocusableInTouchMode = true
            setOnClickListener { goHome() }
        }
        errorButtons.addView(retryButton)
        errorButtons.addView(errorHomeButton)
        errorOverlay.addView(errorButtons)
        appClickableViews.add(retryButton)
        appClickableViews.add(errorHomeButton)
        contentFrame.addView(
            errorOverlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        emptySearchBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = getDrawable(R.drawable.bg_overlay_panel)
            setPadding(dp(12), 0, dp(4), 0)
            isClickable = true
            visibility = View.GONE
        }
        emptySearchText = TextView(this).apply {
            text = getString(R.string.empty_search)
            setTextColor(getColor(R.color.kino_text))
            setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(14f))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        emptySearchBanner.addView(
            emptySearchText,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        emptySearchDismiss = makeBarButton(R.string.action_dismiss).apply {
            setOnClickListener {
                emptyBannerDismissed = true
                refreshEmptyBanner()
            }
        }
        emptySearchBanner.addView(emptySearchDismiss)
        appClickableViews.add(emptySearchDismiss)
        val bannerParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            setMargins(dp(6), dp(6), dp(6), 0)
        }
        // Баннер пустого поиска занимает отдельную строку и не перекрывает диалог.
        column.addView(emptySearchBanner, 1, bannerParams)

        restrictionBanner = TextView(this).apply {
            text = getString(R.string.driving_restricted)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(14f))
            gravity = Gravity.CENTER
            setBackgroundColor(getColor(R.color.kino_accent))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            visibility = View.GONE
        }
        contentFrame.addView(
            restrictionBanner,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        )

        updateOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(getColor(R.color.kino_background))
            setPadding(dp(24), dp(12), dp(24), dp(12))
            isClickable = true
            visibility = View.GONE
        }
        updateTitleView = TextView(this).apply {
            setTextColor(getColor(R.color.kino_text))
            setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(20f))
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
        }
        updateOverlay.addView(
            updateTitleView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        updateMessageView = TextView(this).apply {
            setTextColor(getColor(R.color.kino_muted))
            setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(16f))
            gravity = Gravity.CENTER
            maxLines = 6
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(8), 0, dp(8))
        }
        updateOverlay.addView(
            updateMessageView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        updateProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
            isIndeterminate = false
        }
        updateOverlay.addView(
            updateProgress,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        val updateButtons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, 0)
        }
        updatePrimaryButton = makeBarButton(R.string.update_action_update).apply {
            isFocusableInTouchMode = true
            setOnClickListener { onUpdatePrimaryClicked() }
        }
        updateDismissButton = makeBarButton(R.string.update_action_later).apply {
            isFocusableInTouchMode = true
            setOnClickListener { onUpdateDismissClicked() }
        }
        updateButtons.addView(updatePrimaryButton)
        updateButtons.addView(updateDismissButton)
        updateOverlay.addView(updateButtons)
        appClickableViews.add(updatePrimaryButton)
        appClickableViews.add(updateDismissButton)
        contentFrame.addView(
            updateOverlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
    }

    /**
     * Сайт Zona собран на Tailwind CSS 4, которому нужен современный движок
     * (Chrome 111+). На старом системном WebView предупреждаем и предлагаем
     * открыть настройки выбора/обновления WebView.
     */
    private fun buildCompatBanner() {
        val webPkg = try {
            android.webkit.WebView.getCurrentWebViewPackage()
        } catch (_: Exception) {
            null
        } ?: return
        val version = webPkg.versionName ?: return
        val major = version.substringBefore('.').toIntOrNull() ?: return
        if (major >= MIN_SUPPORTED_WEBVIEW_MAJOR) return
        compatBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = getDrawable(R.drawable.bg_overlay_panel)
            setPadding(dp(12), 0, dp(4), 0)
            isClickable = true
        }
        val text = TextView(this).apply {
            text = getString(R.string.webview_outdated, major.toString())
            setTextColor(getColor(R.color.kino_text))
            setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(13f))
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            isClickable = true
            setOnClickListener { openWebViewUpdater(webPkg.packageName) }
        }
        compatBanner.addView(
            text,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        val settings = makeBarButton(R.string.webview_settings_button).apply {
            setOnClickListener { openWebViewProviderSettings() }
        }
        compatBanner.addView(settings)
        appClickableViews.add(settings)
        val dismiss = makeBarButton(R.string.action_dismiss).apply {
            setOnClickListener { compatBanner.visibility = View.GONE }
        }
        compatBanner.addView(dismiss)
        appClickableViews.add(dismiss)
        val params = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            setMargins(dp(6), dp(6), dp(6), 0)
        }
        column.addView(compatBanner, 1, params)
    }

    /** Открывает настройки выбора WebView, Play Store или сведения о пакете. */
    private fun openWebViewUpdater(pkg: String) {
        val candidates = listOf(
            Intent("android.settings.WEBVIEW_SETTINGS"),
            Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$pkg")),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg"))
        )
        for (intent in candidates) {
            try {
                startActivity(intent)
                return
            } catch (_: Exception) {
                // пробуем следующий вариант
            }
        }
        Toast.makeText(this, R.string.webview_outdated_settings_failed, Toast.LENGTH_LONG).show()
    }

    /**
     * Открывает системный экран выбора реализации WebView, а если он недоступен —
     * раздел «Для разработчиков» (там на Android 11 находится «Реализация WebView»).
     */
    private fun openWebViewProviderSettings() {
        val candidates = listOf(
            Intent("android.settings.WEBVIEW_SETTINGS"),
            Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
        )
        for (intent in candidates) {
            try {
                startActivity(intent)
                return
            } catch (_: Exception) {
                // пробуем следующий вариант
            }
        }
        Toast.makeText(this, R.string.webview_outdated_settings_failed, Toast.LENGTH_LONG).show()
    }

    /** Список установленных WebView/Chrome-пакетов с версиями и отметкой текущего. */
    private fun webViewProvidersSummary(current: android.content.pm.PackageInfo?): String {
        val known = setOf(
            "com.android.webview", "com.google.android.webview", "com.android.chrome",
            "com.chrome.beta", "com.chrome.dev", "com.chrome.canary",
            "org.chromium.android_webview", "org.bromite.webview", "us.spotco.mulch_wv"
        )
        val installed = try {
            packageManager.getInstalledPackages(0)
        } catch (_: Exception) {
            emptyList()
        }
        val rows = installed
            .filter { it.packageName in known || it.packageName.contains("webview", ignoreCase = true) }
            .sortedBy { it.packageName }
        if (rows.isEmpty()) return "  — не найдены\n"
        val currentName = current?.packageName
        val sb = StringBuilder()
        for (p in rows) {
            val mark = if (p.packageName == currentName) " (текущий)" else ""
            sb.append("  ${p.packageName} ${p.versionName ?: "?"}$mark\n")
        }
        return sb.toString()
    }

    private fun setupNavigationIdsAndFocus() {        val webId = zonaWebView.webView.id
        listOf(homeButton, backButton, modeButton, updateButton).forEach { it.nextFocusDownId = webId }
        listOf(seekBackButton, playPauseButton, seekForwardButton, fullscreenButton).forEach {
            it.nextFocusUpId = webId
        }
        modeButton.nextFocusRightId = updateButton.id
        updateButton.nextFocusLeftId = modeButton.id
        retryButton.nextFocusRightId = errorHomeButton.id
        errorHomeButton.nextFocusLeftId = retryButton.id
        zonaWebView.webView.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus && ::remoteInput.isInitialized && remoteInput.mode == InputMode.FOCUS && !errorVisible && !updateVisible) {
                zonaWebView.evaluate(SiteAdapter.ensureFocusJs(), null)
            }
        }
    }

    private fun makeBarButton(textRes: Int): TextView {
        return TextView(this, null, 0, R.style.KinoBarButton).apply {
            text = getString(textRes)
            id = View.generateViewId()
            setTextColor(resources.getColorStateList(R.color.bar_button_text, theme))
            background = resources.getDrawable(R.drawable.bg_bar_button, theme)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(14f))
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            includeFontPadding = false
            setPadding(dp(12), 0, dp(12), 0)
            minHeight = dp(48)
            minWidth = dp(48)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(48)
            ).apply {
                marginEnd = dp(4)
            }
        }
    }

    private fun dp(value: Int): Int = (value * uiDensity).roundToInt()

    private fun sp(value: Float): Float = value * uiDensity

    /**
     * Диагностика экрана для отчётов о проблемах вёрстки: версия, фактические
     * метрики дисплея, эффективная плотность, масштаб и CSS-вьюпорт WebView.
     * Открывается долгим нажатием на кнопку «Обновить».
     */
    private fun showDiagnostics() {
        val dm = resources.displayMetrics
        val wv = zonaWebView.webView
        val pkg = try {
            packageManager.getPackageInfo(packageName, 0)
        } catch (_: Exception) {
            null
        }
        val webPkg = try {
            android.webkit.WebView.getCurrentWebViewPackage()
        } catch (_: Exception) {
            null
        }
        val base = buildString {
            appendLine("Версия: ${pkg?.versionName ?: "?"} (${pkg?.longVersionCode ?: 0L})")
            appendLine("Экран: ${dm.widthPixels}×${dm.heightPixels} px")
            appendLine("Плотность: ${dm.density} (${dm.densityDpi} dpi)")
            appendLine("Эффективная плотность: $uiDensity")
            appendLine("Масштаб WebView: ${zonaWebView.viewportSummary()}")
            appendLine("Тип: ${if (DisplayScale.isTelevision(this@MainActivity)) "ТВ / leanback" else "обычный Android"}")
            appendLine("Системный шрифт: ${resources.configuration.fontScale}")
            appendLine("WebView: ${webPkg?.packageName ?: "?"} ${webPkg?.versionName ?: ""}")
            appendLine(resources.getString(R.string.webview_providers_title) + ":")
            append(webViewProvidersSummary(webPkg))
            appendLine("Область WebView: ${wv.width}×${wv.height} px")
            appendLine("Ориентация: ${if (dm.widthPixels >= dm.heightPixels) "landscape" else "portrait"}")
            appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        }
        zonaWebView.evaluate(
            "JSON.stringify({innerWidth:innerWidth,innerHeight:innerHeight," +
                "devicePixelRatio:devicePixelRatio," +
                "visualViewportScale:(window.visualViewport?visualViewport.scale:null)," +
                "scrollWidth:document.documentElement.scrollWidth," +
                "bodyFont:getComputedStyle(document.body).fontSize})"
        ) { raw ->
            if (destroyed) return@evaluate
            val text = base + "CSS: " + (raw ?: "?")
            if (debug) android.util.Log.i("KinoDiag", text.replace("\n", " | "))
            val scroll = android.widget.ScrollView(this)
            val container = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
            val message = TextView(this).apply {
                this.text = text
                setTextColor(getColor(R.color.kino_text))
                setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(13f))
                setTextIsSelectable(true)
                setPadding(dp(20), dp(12), dp(20), dp(12))
            }
            container.addView(message)
            val installButton = Button(this).apply {
                this.text = getString(R.string.webview_install_button)
                setOnClickListener {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/Kalesomd/kinozona/releases/tag/0#%3A~%3Atext%3Dcom.google.android.webview_158.0.8127.93%2D812709303_minAPI29.arm64%2Dv8a.armeabi%2Dv7a.nodpi._apkmirror.com.apk"))
                    try {
                        startActivity(intent)
                    } catch (e: Exception) {
                        Toast.makeText(this@MainActivity, "Не удалось открыть ссылку", Toast.LENGTH_LONG).show()
                    }
                }
            }
            container.addView(installButton)
            scroll.addView(container)
            val dialog = AlertDialog.Builder(this)
                .setTitle("Диагностика экрана")
                .setView(scroll)
                .setPositiveButton("Настройки WebView") { _, _ -> openWebViewProviderSettings() }
                .setNeutralButton("Копировать") { _, _ ->
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("KINO diagnostics", text))
                }
                .setNegativeButton("Закрыть", null)
                .create()
            dialog.show()
        }
    }

    private fun defaultInputMode(): InputMode {
        val pm = packageManager
        val television = DisplayScale.isTelevision(this)
        val touch = pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_TOUCHSCREEN)
        // На ТВ и приставках с пультом основной режим — экранный курсор;
        // режим «Фокус» остаётся доступен через переключатель.
        return if (television || !touch) InputMode.CURSOR else InputMode.TOUCH
    }

    private val remoteCallbacks = object : RemoteInput.Callbacks {
        override fun onModeChanged(mode: InputMode) {
            updateModeButton(mode)
            updateChromeFocusability(mode)
        }

        override fun isImeVisible(): Boolean = imeVisible

        override fun isNativeFocusLayerActive(): Boolean = errorVisible || updateVisible

        override fun focusToolbarModeButton(): Boolean {
            if (topBar.visibility != View.VISIBLE) return false
            modeButton.requestFocus()
            return true
        }

        override fun focusBottomBar(): Boolean {
            if (bottomBar.visibility != View.VISIBLE) return false
            val target = when {
                playPauseButton.isEnabled -> playPauseButton
                seekBackButton.isEnabled -> seekBackButton
                seekForwardButton.isEnabled -> seekForwardButton
                else -> fullscreenButton
            }
            return target.requestFocus()
        }

        override fun onCursorTapAt(x: Float, y: Float): Boolean = handleCursorTap(x, y)

        override fun onCursorDoubleTap(): Boolean = handleCursorDoubleTap()

        override fun shouldDeferCursorTap(x: Float, y: Float, onResult: (Boolean) -> Unit) {
            classifyCursorTap(x, y, onResult)
        }

        override fun onImeRequested() {
            userRequestedIme = true
        }

        override fun onPlayRestricted() {
            showRestrictedToast()
        }

        override fun saveMode(mode: InputMode) {
            sessionStore.saveMode(mode)
        }
    }

    private fun updateModeButton(mode: InputMode) {
        val res = when (mode) {
            InputMode.FOCUS -> R.string.mode_focus
            InputMode.CURSOR -> R.string.mode_cursor
            InputMode.TOUCH -> R.string.mode_touch
        }
        modeButton.text = getString(res)
        modeButton.contentDescription = getString(R.string.mode_toggle_description)
    }

    /**
     * В режиме курсора и касаний собственные кнопки панелей не получают
     * фокусного контура: указатель — единственный визуальный фокус.
     */
    private fun updateChromeFocusability(mode: InputMode) {
        if (!::homeButton.isInitialized || !::updateButton.isInitialized) return
        val focusable = mode == InputMode.FOCUS
        val controls = listOf(
            homeButton, backButton, modeButton, updateButton,
            seekBackButton, playPauseButton, seekForwardButton, fullscreenButton,
            emptySearchDismiss
        )
        for (view in controls) {
            if (!focusable && view.isFocused) view.clearFocus()
            if (view.isFocusable != focusable) view.isFocusable = focusable
        }
    }

    // ---------- Системные отступы и клавиатура ----------

    private fun setupInsets() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            root.setOnApplyWindowInsetsListener { v, insets ->
                val fullscreen = ::fullscreenController.isInitialized && fullscreenController.isFullscreen()
                val ime = insets.getInsets(WindowInsets.Type.ime())
                val imeShown = insets.isVisible(WindowInsets.Type.ime())
                if (imeVisible && !imeShown) userRequestedIme = false
                imeVisible = imeShown
                if (imeShown && !userRequestedIme) suppressUnexpectedIme()
                var availableHeight: Int
                if (fullscreen) {
                    v.setPadding(0, 0, 0, ime.bottom)
                    availableHeight = v.height - ime.bottom
                } else {
                    val bars = insets.getInsets(
                        WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
                    )
                    val bottom = maxOf(bars.bottom, ime.bottom)
                    v.setPadding(bars.left, bars.top, bars.right, bottom)
                    availableHeight = v.height - bars.top - bottom
                }
                // На очень низком окне (телефон в ландшафте с большой клавиатурой)
                // прячем верхнюю панель, чтобы полю ввода и диалогу хватало места.
                val compact = imeShown && !fullscreen &&
                    availableHeight < (COMPACT_IME_HEIGHT_DP * uiDensity)
                val compactChanged = compact != imeCompactChrome
                imeCompactChrome = compact
                if (compactChanged && ::topBar.isInitialized) updateChromeVisibility()
                if (::remoteInput.isInitialized) remoteInput.onContainerResized()
                WindowInsets.CONSUMED
            }
        } else {
            @Suppress("DEPRECATION")
            root.setOnApplyWindowInsetsListener { _, insets ->
                @Suppress("DEPRECATION")
                legacyStableBottom = insets.stableInsetBottom
                root.post { updateLegacyWindowState() }
                insets
            }
            root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                    root.post { updateLegacyWindowState() }
                }
            }
        }
        root.requestApplyInsets()
    }

    /**
     * API 28–29: окно сжимается клавиатурой через adjustResize, а inset клавиатуры
     * может не приходить. Определяем клавиатуру по нижней области экрана вне окна
     * и на низком экране прячем шапку, чтобы полю ввода хватало места.
     */
    private fun updateLegacyWindowState() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) return
        if (!::root.isInitialized || !::topBar.isInitialized) return
        val dm = resources.displayMetrics
        val loc = IntArray(2)
        root.getLocationOnScreen(loc)
        val gap = dm.heightPixels - (loc[1] + root.height) - legacyStableBottom
        val ime = gap > (60f * uiDensity).toInt()
        val fullscreen = ::fullscreenController.isInitialized && fullscreenController.isFullscreen()
        val availableDp = root.height / uiDensity
        val compact = ime && !fullscreen && availableDp < COMPACT_IME_HEIGHT_DP
        var changed = false
        if (ime != imeVisible) {
            if (imeVisible && !ime) userRequestedIme = false
            imeVisible = ime
            changed = true
        }
        if (ime && !userRequestedIme) suppressUnexpectedIme()
        if (compact != imeCompactChrome) {
            imeCompactChrome = compact
            changed = true
        }
        if (changed && ::remoteInput.isInitialized) {
            updateChromeVisibility()
            remoteInput.onContainerResized()
        }
    }

    private fun hideSoftInput() {
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(zonaWebView.webView.windowToken, 0)
        } catch (_: Exception) {
            // ignore
        }
    }

    /**
     * Клавиатура, появившаяся сама при загрузке страницы (без действия
     * пользователя), сразу скрывается; фокус с поля ввода снимается.
     */
    private fun suppressUnexpectedIme() {
        if (userRequestedIme) return
        val now = SystemClock.uptimeMillis()
        if (now - lastAutoImeHideAt < 400L) return
        lastAutoImeHideAt = now
        hideSoftInput()
        if (::zonaWebView.isInitialized) {
            if (::remoteInput.isInitialized && remoteInput.mode == InputMode.CURSOR) {
                zonaWebView.webView.clearFocus()
            }
            zonaWebView.evaluate(SiteAdapter.blurActiveJs(), null)
        }
    }

    // ---------- Сетевые состояния ----------

    private fun registerNetworkCallback() {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onLost(network: Network) {
                    mainHandler.post { onNetworkLost() }
                }
            }
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        } catch (_: Exception) {
            // ignore
        }
    }

    private fun onNetworkLost() {
        if (destroyed || errorVisible) return
        val url = zonaWebView.currentUrl() ?: return
        if (url.startsWith(NavigationPolicy.VALIDATION_PREFIX)) return
        lastAttemptedUrl = url
        val key = NavigationPolicy.pageKey(url)
        if (key != null) {
            pendingResumeUrl = key
            pendingResumeSeconds = playbackSession.resumeSeconds ?: sessionStore.loadResume(key)
        }
        zonaWebView.evaluate(SiteAdapter.pauseForBackgroundJs(), null)
        showError(getString(R.string.error_offline), ErrorKind.OFFLINE)
    }

    // ---------- Колбэки WebView ----------

    private fun onPageStarted(url: String) {
        if (destroyed) return
        lastAttemptedUrl = url
        userRequestedIme = false
        if (imeVisible) hideSoftInput()
        val key = NavigationPolicy.pageKey(url)
        currentPageKey = key
        if (pendingResumeUrl != null && pendingResumeUrl != key) {
            pendingResumeUrl = null
            pendingResumeSeconds = null
        }
        hideError()
        emptyBannerDismissed = false
        pageReport = PageReport()
        refreshEmptyBanner()
        playbackSession = PlaybackSession()
        lastResumeSaved.clear()
        loading = true
        loadingOverlay.visibility = View.VISIBLE
        remoteInput.cancelKeys()
        updatePlayerBar()
    }

    private fun onScriptsReady(url: String) {
        if (destroyed) return
        loading = false
        loadingOverlay.visibility = View.GONE
        if (!userRequestedIme) {
            zonaWebView.evaluate(SiteAdapter.blurActiveJs(), null)
            if (imeVisible) hideSoftInput()
        }
        remoteInput.onScriptsReady()
        zonaWebView.evaluate(SiteAdapter.setDrivingRestrictedJs(drivingRestricted), null)
        val key = NavigationPolicy.pageKey(url)
        val ctx = key?.let { navigationContexts[it] }
        if (ctx != null && (ctx.scroll > 0 || !ctx.focusAnchor.isNullOrBlank())) {
            zonaWebView.evaluate(SiteAdapter.restoreContextJs(ctx.scroll, ctx.focusAnchor), null)
        }
        if (pendingResumeUrl != null && pendingResumeUrl == key) {
            val seconds = pendingResumeSeconds
            if (seconds != null && seconds > 5.0) {
                zonaWebView.evaluate(SiteAdapter.applyResumeJs(seconds), null)
            }
            pendingResumeUrl = null
            pendingResumeSeconds = null
        }
    }

    private fun onMainFrameError(message: String) {
        if (destroyed) return
        val kind = if (message == getString(R.string.error_offline)) ErrorKind.OFFLINE
        else if (message == getString(R.string.error_tls)) ErrorKind.TLS
        else ErrorKind.SITE
        showError(message, kind)
    }

    private fun onHttpError(code: Int) {
        showError(getString(R.string.error_http, code), ErrorKind.HTTP)
    }

    private fun onTlsError() {
        showError(getString(R.string.error_tls), ErrorKind.TLS)
    }

    private fun onPageReport(report: PageReport) {
        if (destroyed) return
        pageReport = report
        if (!report.emptySearch) emptyBannerDismissed = false
        refreshEmptyBanner()
    }

    private fun refreshEmptyBanner() {
        if (!::emptySearchBanner.isInitialized) return
        val show = pageReport.emptySearch && !emptyBannerDismissed && !errorVisible && !updateVisible
        val wanted = if (show) View.VISIBLE else View.GONE
        if (emptySearchBanner.visibility != wanted) emptySearchBanner.visibility = wanted
    }

    private fun onPlayerReport(report: PlayerReport) {
        if (destroyed) return
        val previous = playbackSession
        val pageKey = NavigationPolicy.pageKey(zonaWebView.currentUrl() ?: "") ?: currentPageKey
        if (pageKey != null) currentPageKey = pageKey
        val resumePos = report.positionSeconds?.takeIf {
            report.state == PlaybackState.PLAYING || report.state == PlaybackState.PAUSED
        }
        playbackSession = PlaybackSession(
            state = report.state,
            resumeSeconds = previous.resumeSeconds,
            canSeek = report.canSeek,
            controllable = report.controllable,
            durationSeconds = report.durationSeconds
        ).withResume(resumePos ?: previous.resumeSeconds)

        if (resumePos != null && report.canSeek && resumePos > 5.0 && pageKey != null) {
            val last = lastResumeSaved[pageKey]
            if (last == null || abs(last - resumePos) >= 5.0) {
                lastResumeSaved[pageKey] = resumePos
                sessionStore.saveResume(pageKey, resumePos)
            }
        }

        if (report.state == PlaybackState.UNAVAILABLE) {
            if (pageKey != null) {
                pendingResumeUrl = pageKey
                pendingResumeSeconds = report.positionSeconds ?: sessionStore.loadResume(pageKey)
                    ?: previous.resumeSeconds
            }
            if (!(errorVisible && errorKind == ErrorKind.PLAYER)) {
                showError(getString(R.string.error_player_unavailable), ErrorKind.PLAYER)
            }
        } else if (errorVisible && errorKind == ErrorKind.PLAYER && report.state != PlaybackState.IDLE) {
            hideError()
        }
        updatePlayerBar()
    }

    private fun onScrollReport(report: ScrollReport) {
        if (destroyed) return
        val key = NavigationPolicy.pageKey(report.url) ?: return
        currentPageKey = key
        val ctx = NavigationContext(report.url, report.scroll, report.anchor).sanitized()
        navigationContexts[key] = ctx
        while (navigationContexts.size > MAX_NAV_CONTEXTS) {
            val oldest = navigationContexts.keys.firstOrNull() ?: break
            navigationContexts.remove(oldest)
        }
        val now = SystemClock.uptimeMillis()
        if (now - lastContextPersist >= 1000L) {
            lastContextPersist = now
            sessionStore.saveNavigation(ctx)
        }
    }

    private fun onFullscreenChanged() {
        updateChromeVisibility()
        root.requestApplyInsets()
        remoteInput.onContainerResized()
        if (::remoteInput.isInitialized) {
            remoteInput.setFullscreen(fullscreenController.isFullscreen())
        }
        if (remoteInput.mode == InputMode.CURSOR) {
            remoteInput.clearNativeFocus()
        } else if (!fullscreenController.hasCustomView() && remoteInput.mode == InputMode.FOCUS &&
            !errorVisible && !updateVisible
        ) {
            zonaWebView.webView.requestFocus()
            zonaWebView.evaluate(SiteAdapter.ensureFocusJs(), null)
        }
    }

    private fun updateChromeVisibility() {
        val fullscreen = ::fullscreenController.isInitialized && fullscreenController.isFullscreen()
        val topWanted = if (fullscreen || imeCompactChrome) View.GONE else View.VISIBLE
        if (topBar.visibility != topWanted) topBar.visibility = topWanted
        val bottomWanted = if (!fullscreen && playerBarVisible) View.VISIBLE else View.GONE
        if (bottomBar.visibility != bottomWanted) bottomBar.visibility = bottomWanted
    }

    private fun updatePlayerBar() {
        val state = playbackSession.state
        val active = state == PlaybackState.LOADING || state == PlaybackState.PLAYING ||
            state == PlaybackState.PAUSED
        playerBarVisible = active && !errorVisible && !updateVisible
        updateChromeVisibility()
        // Не переписываем тексты и состояния кнопок без изменения: ежесекундные
        // отчёты плеера о позиции не должны дёргать разметку панели.
        val wantedText = getString(
            if (state == PlaybackState.PLAYING || state == PlaybackState.LOADING) R.string.player_pause
            else R.string.player_play
        )
        if (playPauseButton.text.toString() != wantedText) playPauseButton.text = wantedText
        val playEnabled = active && playbackSession.controllable && !drivingRestricted
        if (playPauseButton.isEnabled != playEnabled) playPauseButton.isEnabled = playEnabled
        val seekEnabled = active && playbackSession.canSeek && !drivingRestricted
        if (seekBackButton.isEnabled != seekEnabled) seekBackButton.isEnabled = seekEnabled
        if (seekForwardButton.isEnabled != seekEnabled) seekForwardButton.isEnabled = seekEnabled
        if (fullscreenButton.isEnabled != active) fullscreenButton.isEnabled = active
    }

    private fun showError(message: String, kind: ErrorKind) {
        if (destroyed) return
        hideUpdateOverlayForcibly()
        errorVisible = true
        errorKind = kind
        errorMessageView.text = message
        errorOverlay.visibility = View.VISIBLE
        loading = false
        loadingOverlay.visibility = View.GONE
        refreshEmptyBanner()
        if (fullscreenController.isFullscreen()) fullscreenController.exit()
        playerBarVisible = false
        updateChromeVisibility()
        retryButton.post { retryButton.requestFocus() }
    }

    private fun hideError() {
        if (!errorVisible) return
        errorVisible = false
        errorKind = ErrorKind.NONE
        errorOverlay.visibility = View.GONE
        refreshEmptyBanner()
        updatePlayerBar()
        if (::remoteInput.isInitialized && remoteInput.mode == InputMode.FOCUS &&
            !fullscreenController.hasCustomView() && !updateVisible
        ) {
            zonaWebView.webView.requestFocus()
            zonaWebView.evaluate(SiteAdapter.ensureFocusJs(), null)
        } else if (::remoteInput.isInitialized && remoteInput.mode == InputMode.CURSOR) {
            remoteInput.clearNativeFocus()
        }
    }

    private fun retryCurrent() {
        val target = lastAttemptedUrl?.takeIf { NavigationPolicy.isAllowedNavigation(it, debug) }
            ?: zonaWebView.currentUrl()
        if (errorKind == ErrorKind.PLAYER && target != null) {
            val key = NavigationPolicy.pageKey(target)
            pendingResumeUrl = key
            pendingResumeSeconds = playbackSession.resumeSeconds
                ?: key?.let { sessionStore.loadResume(it) }
        }
        hideError()
        loading = true
        loadingOverlay.visibility = View.VISIBLE
        zonaWebView.retry(target)
        updatePlayerBar()
    }

    // ---------- Действия интерфейса ----------

    private fun goHome() {
        if (updateVisible) dismissUpdateOverlay(cancelWork = true)
        pendingResumeUrl = null
        pendingResumeSeconds = null
        hideError()
        emptyBannerDismissed = false
        refreshEmptyBanner()
        zonaWebView.loadHome()
    }

    private fun handleBack() {
        if (::remoteInput.isInitialized) remoteInput.cancelKeys()
        if (fullscreenController.exit()) return
        if (updateVisible) {
            dismissUpdateOverlay(cancelWork = true)
            return
        }
        if (errorVisible) {
            navigateBackFallback()
            return
        }
        zonaWebView.evaluate(SiteAdapter.closeTopLayerJs()) { raw ->
            if (raw != "true") navigateBackFallback()
        }
    }

    private fun navigateBackFallback() {
        if (zonaWebView.goBack()) {
            mainHandler.postDelayed({ restoreContextForCurrentUrl() }, 450L)
            return
        }
        val current = zonaWebView.currentUrl()
        if (debug && !errorVisible && current != null &&
            current.startsWith(NavigationPolicy.VALIDATION_PREFIX)
        ) {
            zonaWebView.evaluate(SiteAdapter.historyBackJs()) { raw ->
                if (raw == "true") {
                    mainHandler.postDelayed({ restoreContextForCurrentUrl() }, 600L)
                } else {
                    goHome()
                }
            }
            return
        }
        val url = current
        val key = NavigationPolicy.pageKey(url)
        val homeKey = NavigationPolicy.pageKey(NavigationPolicy.HOME_URL)
        if (url != null && key != homeKey) {
            goHome()
        } else if (errorVisible) {
            goHome()
        } else {
            finish()
        }
    }

    private fun restoreContextForCurrentUrl() {
        if (destroyed) return
        val url = zonaWebView.currentUrl() ?: return
        val key = NavigationPolicy.pageKey(url) ?: return
        val ctx = navigationContexts[key] ?: return
        if (ctx.scroll > 0 || !ctx.focusAnchor.isNullOrBlank()) {
            zonaWebView.evaluate(SiteAdapter.restoreContextJs(ctx.scroll, ctx.focusAnchor), null)
        }
    }

    private fun onPlayPauseClicked() {
        if (drivingRestricted) {
            showRestrictedToast()
            return
        }
        val state = playbackSession.state
        if (state == PlaybackState.PLAYING || state == PlaybackState.LOADING) {
            zonaWebView.evaluate(SiteAdapter.pauseJs(), null)
        } else {
            zonaWebView.evaluate(SiteAdapter.playJs()) { raw ->
                val res = SiteAdapter.unquote(raw)
                if (res == "blocked" || res == "no") {
                    fallbackTapPlayerCenter()
                } else if (res == "restricted") {
                    showRestrictedToast()
                }
            }
        }
    }

    private fun seekBy(seconds: Double) {
        if (drivingRestricted) {
            showRestrictedToast()
            return
        }
        zonaWebView.evaluate(SiteAdapter.seekByJs(seconds), null)
    }

    private fun fallbackTapPlayerCenter() {
        if (destroyed || errorVisible || fullscreenController.hasCustomView() || drivingRestricted) return
        zonaWebView.evaluate(
            "(function(){try{return (window.__kino&&window.__kino.getPlayerCenter)?window.__kino.getPlayerCenter():'';}catch(e){return '';}})()"
        ) { raw ->
            val value = SiteAdapter.unquote(raw) ?: return@evaluate
            val parts = value.split(',')
            if (parts.size == 2) {
                val x = parts[0].toFloatOrNull()
                val y = parts[1].toFloatOrNull()
                if (x != null && y != null) remoteInput.tapWebViewAt(x, y)
            }
        }
    }

    private fun cursorLocalPoint(view: View, overlayLoc: IntArray, x: Float, y: Float): FloatArray? {
        if (!view.isShown || view.width <= 0 || view.height <= 0) return null
        val loc = IntArray(2)
        view.getLocationInWindow(loc)
        val left = (loc[0] - overlayLoc[0]).toFloat()
        val top = (loc[1] - overlayLoc[1]).toFloat()
        if (x < left || x > left + view.width || y < top || y > top + view.height) return null
        return floatArrayOf(x - left, y - top)
    }

    private fun appClickableViewAt(x: Float, y: Float, overlayLoc: IntArray): View? {
        val vLoc = IntArray(2)
        for (i in appClickableViews.indices.reversed()) {
            val v = appClickableViews[i]
            if (!v.isShown || !v.isEnabled) continue
            v.getLocationInWindow(vLoc)
            val left = vLoc[0] - overlayLoc[0]
            val top = vLoc[1] - overlayLoc[1]
            if (x >= left && x <= left + v.width && y >= top && y <= top + v.height) return v
        }
        return null
    }

    private fun isOverBannerAt(x: Float, y: Float, overlayLoc: IntArray): Boolean {
        val vLoc = IntArray(2)
        if (restrictionBanner.isShown) {
            restrictionBanner.getLocationInWindow(vLoc)
            val top = vLoc[1] - overlayLoc[1]
            if (y >= top && y <= top + restrictionBanner.height) return true
        }
        if (emptySearchBanner.isShown) {
            emptySearchBanner.getLocationInWindow(vLoc)
            val left = vLoc[0] - overlayLoc[0]
            val top = vLoc[1] - overlayLoc[1]
            if (x >= left && x <= left + emptySearchBanner.width &&
                y >= top && y <= top + emptySearchBanner.height
            ) {
                return true
            }
        }
        return false
    }

    private fun handleCursorTap(x: Float, y: Float): Boolean {
        val oLoc = IntArray(2)
        cursorOverlay.getLocationInWindow(oLoc)
        val appView = appClickableViewAt(x, y, oLoc)
        if (appView != null) {
            appView.performClick()
            return true
        }
        if (errorVisible || updateVisible) return true
        if (loading) return true
        if (!fullscreenController.isFullscreen() && isOverBannerAt(x, y, oLoc)) return true
        if (fullscreenController.hasCustomView()) {
            val local = cursorLocalPoint(fullscreenContainer, oLoc, x, y) ?: return false
            userRequestedIme = true
            remoteInput.tapViewAt(fullscreenContainer, local[0], local[1])
            return true
        }
        val local = cursorLocalPoint(zonaWebView.webView, oLoc, x, y) ?: return false
        userRequestedIme = true
        remoteInput.tapWebViewAt(local[0], local[1])
        return true
    }

    /**
     * Решает, можно ли выполнить одиночный клик курсором сразу (ссылки,
     * кнопки, поля и элементы оболочки) или нужно короткое ожидание, чтобы
     * отличить его от двойного нажатия для полноэкранного режима.
     */
    private fun classifyCursorTap(x: Float, y: Float, onResult: (Boolean) -> Unit) {
        val oLoc = IntArray(2)
        cursorOverlay.getLocationInWindow(oLoc)
        if (appClickableViewAt(x, y, oLoc) != null) {
            onResult(false)
            return
        }
        if (errorVisible || updateVisible || loading) {
            onResult(false)
            return
        }
        if (!fullscreenController.isFullscreen() && isOverBannerAt(x, y, oLoc)) {
            onResult(false)
            return
        }
        val target: View
        val local: FloatArray
        if (fullscreenController.hasCustomView()) {
            target = fullscreenContainer
            val p = cursorLocalPoint(target, oLoc, x, y)
            if (p == null) {
                onResult(false)
                return
            }
            local = p
        } else {
            target = zonaWebView.webView
            val p = cursorLocalPoint(target, oLoc, x, y)
            if (p == null) {
                onResult(false)
                return
            }
            local = p
        }
        zonaWebView.evaluate(
            SiteAdapter.classifyTapJs(
                local[0].toDouble(), local[1].toDouble(), target.width, target.height
            )
        ) { raw ->
            if (destroyed) {
                onResult(false)
                return@evaluate
            }
            val kind = SiteAdapter.unquote(raw)
            onResult(kind != "immediate")
        }
    }

    /**
     * Двойное нажатие курсора по экрану: вход в полноэкранный режим видео
     * (или оболочки, если видео нет) и выход из него.
     */
    private fun handleCursorDoubleTap(): Boolean {
        if (fullscreenController.isFullscreen()) {
            fullscreenController.exit()
            return true
        }
        if (errorVisible || updateVisible || loading) return false
        zonaWebView.evaluate(SiteAdapter.armFullscreenGestureJs()) { raw ->
            if (destroyed) return@evaluate
            val armed = SiteAdapter.unquote(raw)
            if (armed == "video") {
                remoteInput.tapWebViewAt(2f, 2f)
                mainHandler.postDelayed({
                    if (destroyed || fullscreenController.isFullscreen()) return@postDelayed
                    zonaWebView.evaluate(SiteAdapter.completeFullscreenGestureJs()) { res ->
                        if (destroyed) return@evaluate
                        val out = SiteAdapter.unquote(res)
                        if (out == "ok" || out == "already") {
                            mainHandler.postDelayed({
                                if (!destroyed && !fullscreenController.isFullscreen()) {
                                    fullscreenController.enterAppFullscreen()
                                }
                            }, 450L)
                        } else {
                            fullscreenController.enterAppFullscreen()
                        }
                    }
                }, 110L)
            } else if (armed == "already") {
                fullscreenController.exit()
            } else {
                fullscreenController.enterAppFullscreen()
            }
        }
        return true
    }

    // ---------- Обновление через GitHub Releases ----------

    private fun installedVersionName(): String {
        installedVersionCache?.let { return it }
        val version = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "0.0.0"
        } catch (_: Exception) {
            "0.0.0"
        }
        installedVersionCache = version
        return version
    }

    private val updateListener = object : UpdateManager.Listener {
        override fun onUpdateCheckFinished(result: UpdateCheckResult) {
            if (destroyed) return
            handleUpdateCheckResult(result)
        }

        override fun onUpdateDownloadProgress(downloaded: Long, total: Long, percent: Int?) {
            if (destroyed || updateUiState != UpdateUiState.DOWNLOADING) return
            updateDownloadedBytes = downloaded
            if (total > 0) updateTotalBytes = total
            val version = updateRelease?.versionName ?: ""
            if (updateTotalBytes > 0) {
                val progress = ((downloaded * 100L) / updateTotalBytes).toInt().coerceIn(0, 100)
                updateProgress.isIndeterminate = false
                updateProgress.progress = progress
                updateMessageView.text = getString(R.string.update_msg_downloading, version, "$progress%")
            } else {
                updateProgress.isIndeterminate = true
                updateMessageView.text = getString(
                    R.string.update_msg_downloading,
                    version,
                    UpdateLogic.formatBytes(downloaded)
                )
            }
        }

        override fun onUpdateDownloadFinished(release: UpdateRelease, apkFile: File) {
            if (destroyed) return
            downloadedUpdateTag = release.tag
            updateRelease = release
            setUpdateUiState(UpdateUiState.READY)
        }

        override fun onUpdateDownloadFailed(message: String?) {
            if (destroyed) return
            if (updateUiState == UpdateUiState.DOWNLOADING) {
                setUpdateUiState(UpdateUiState.DOWNLOAD_FAILED)
            }
        }
    }

    private fun beginUpdateCheck(manual: Boolean) {
        if (destroyed || !::updateManager.isInitialized) return
        if (manual) {
            updateCheckManual = true
            updateCheckErrorCode = null
            setUpdateUiState(UpdateUiState.CHECKING)
        } else {
            updateCheckManual = false
            updateCheckErrorCode = null
        }
        updateManager.checkForUpdates()
    }

    private fun handleUpdateCheckResult(result: UpdateCheckResult) {
        val manual = updateCheckManual
        updateCheckManual = false
        when (result.status) {
            UpdateCheckStatus.UPDATE_AVAILABLE -> {
                val release = result.release
                if (release == null) {
                    if (manual) {
                        updateCheckErrorCode = "INVALID_RELEASE"
                        setUpdateUiState(UpdateUiState.CHECK_FAILED)
                    }
                    return
                }
                updateRelease = release
                val cached = downloadedUpdateTag == release.tag && UpdateFileProvider.apkFile(this).exists()
                val canShow = manual || (!fullscreenController.isFullscreen() && !errorVisible)
                if (canShow) {
                    setUpdateUiState(if (cached) UpdateUiState.READY else UpdateUiState.AVAILABLE)
                }
            }
            UpdateCheckStatus.UP_TO_DATE -> {
                if (manual) setUpdateUiState(UpdateUiState.LATEST)
            }
            UpdateCheckStatus.NO_RELEASES -> {
                if (manual) setUpdateUiState(UpdateUiState.NO_RELEASES)
            }
            UpdateCheckStatus.FAILED -> {
                if (manual) {
                    updateCheckErrorCode = result.message
                    setUpdateUiState(UpdateUiState.CHECK_FAILED)
                }
            }
        }
    }

    private fun startUpdateDownload() {
        val release = updateRelease
        if (release == null || !::updateManager.isInitialized) {
            beginUpdateCheck(manual = true)
            return
        }
        downloadedUpdateTag = null
        updateDownloadedBytes = 0L
        updateTotalBytes = release.apkSize
        setUpdateUiState(UpdateUiState.DOWNLOADING)
        updateManager.downloadUpdate(release)
    }

    private fun onUpdatePrimaryClicked() {
        when (updateUiState) {
            UpdateUiState.AVAILABLE -> startUpdateDownload()
            UpdateUiState.DOWNLOAD_FAILED, UpdateUiState.INSTALL_FAILED -> {
                if (updateRelease == null) beginUpdateCheck(manual = true) else startUpdateDownload()
            }
            UpdateUiState.READY -> launchUpdateInstaller()
            UpdateUiState.CHECK_FAILED -> beginUpdateCheck(manual = true)
            else -> Unit
        }
    }

    private fun onUpdateDismissClicked() {
        dismissUpdateOverlay(cancelWork = false)
    }

    private fun dismissUpdateOverlay(cancelWork: Boolean) {
        if (cancelWork && (updateUiState == UpdateUiState.CHECKING || updateUiState == UpdateUiState.DOWNLOADING)) {
            if (::updateManager.isInitialized) updateManager.cancelCurrent()
        }
        updateCheckManual = false
        setUpdateUiState(UpdateUiState.HIDDEN)
    }

    private fun hideUpdateOverlayForcibly() {
        if (!::updateOverlay.isInitialized) return
        if (::updateManager.isInitialized) updateManager.cancelCurrent()
        updateCheckManual = false
        updateUiState = UpdateUiState.HIDDEN
        updateVisible = false
        updateOverlay.visibility = View.GONE
        updateButton.isEnabled = true
    }

    private fun setUpdateUiState(state: UpdateUiState) {
        if (!::updateOverlay.isInitialized) return
        updateUiState = state
        if (state == UpdateUiState.HIDDEN) {
            updateButton.isEnabled = true
            val wasVisible = updateVisible
            updateVisible = false
            updateOverlay.visibility = View.GONE
            updatePlayerBar()
            refreshEmptyBanner()
            if (wasVisible) {
                if (errorVisible) {
                    retryButton.post { retryButton.requestFocus() }
                } else if (!fullscreenController.hasCustomView() &&
                    ::remoteInput.isInitialized && remoteInput.mode == InputMode.FOCUS
                ) {
                    zonaWebView.webView.requestFocus()
                    zonaWebView.evaluate(SiteAdapter.ensureFocusJs(), null)
                } else if (::remoteInput.isInitialized && remoteInput.mode == InputMode.CURSOR) {
                    remoteInput.clearNativeFocus()
                }
            }
            return
        }
        val local = installedVersionName()
        val release = updateRelease
        val version = release?.versionName ?: local
        var title: String
        var message: String
        var primary: String? = null
        var dismiss: String? = null
        var progressMode = 0 // 0 — скрыт, 1 — бегущий, 2 — определённый
        var progressValue = 0
        when (state) {
            UpdateUiState.CHECKING -> {
                title = getString(R.string.update_title_checking)
                message = getString(R.string.update_msg_checking)
                progressMode = 1
            }
            UpdateUiState.LATEST -> {
                title = getString(R.string.update_title_update)
                message = getString(R.string.update_msg_latest, local)
                dismiss = getString(R.string.update_action_close)
            }
            UpdateUiState.NO_RELEASES -> {
                title = getString(R.string.update_title_update)
                message = getString(R.string.update_msg_no_releases)
                dismiss = getString(R.string.update_action_close)
            }
            UpdateUiState.AVAILABLE -> {
                title = getString(R.string.update_title_available)
                var text = getString(R.string.update_msg_available, version, local)
                val notes = release?.notes.orEmpty()
                if (notes.isNotBlank()) text += "\n\n" + notes
                if (debug) text += "\n\n" + getString(R.string.update_debug_note)
                message = text
                primary = getString(R.string.update_action_update)
                dismiss = getString(R.string.update_action_later)
            }
            UpdateUiState.DOWNLOADING -> {
                title = getString(R.string.update_title_downloading)
                val progressText = if (updateTotalBytes > 0) {
                    ((updateDownloadedBytes * 100L) / updateTotalBytes).toInt().coerceIn(0, 100).toString() + "%"
                } else {
                    UpdateLogic.formatBytes(updateDownloadedBytes)
                }
                message = getString(R.string.update_msg_downloading, version, progressText)
                progressMode = if (updateTotalBytes > 0) 2 else 1
                progressValue = if (updateTotalBytes > 0) {
                    ((updateDownloadedBytes * 100L) / updateTotalBytes).toInt().coerceIn(0, 100)
                } else {
                    0
                }
            }
            UpdateUiState.READY -> {
                title = getString(R.string.update_title_ready)
                var text = getString(R.string.update_msg_ready, version)
                if (debug) text += "\n\n" + getString(R.string.update_debug_note)
                message = text
                primary = getString(R.string.update_action_install)
                dismiss = getString(R.string.update_action_later)
            }
            UpdateUiState.CHECK_FAILED -> {
                title = getString(R.string.update_title_check_failed)
                message = if (updateCheckErrorCode == "INVALID_RELEASE") {
                    getString(R.string.update_msg_invalid_release)
                } else {
                    getString(R.string.update_msg_check_failed)
                }
                primary = getString(R.string.update_action_retry)
                dismiss = getString(R.string.update_action_close)
            }
            UpdateUiState.DOWNLOAD_FAILED -> {
                title = getString(R.string.update_title_download_failed)
                message = getString(R.string.update_msg_download_failed)
                primary = getString(R.string.update_action_retry)
                dismiss = getString(R.string.update_action_close)
            }
            UpdateUiState.INSTALL_FAILED -> {
                title = getString(R.string.update_title_install_failed)
                message = getString(R.string.update_msg_install_failed)
                primary = getString(R.string.update_action_retry)
                dismiss = getString(R.string.update_action_close)
            }
            UpdateUiState.HIDDEN -> return
        }
        updateTitleView.text = title
        updateMessageView.text = message
        if (primary == null) {
            updatePrimaryButton.visibility = View.GONE
        } else {
            updatePrimaryButton.text = primary
            updatePrimaryButton.visibility = View.VISIBLE
        }
        if (dismiss == null) {
            updateDismissButton.visibility = View.GONE
        } else {
            updateDismissButton.text = dismiss
            updateDismissButton.visibility = View.VISIBLE
        }
        if (progressMode == 0) {
            updateProgress.visibility = View.GONE
        } else {
            updateProgress.visibility = View.VISIBLE
            if (progressMode == 1) {
                updateProgress.isIndeterminate = true
            } else {
                updateProgress.isIndeterminate = false
                updateProgress.max = 100
                updateProgress.progress = progressValue
            }
        }
        updateButton.isEnabled = false
        updateVisible = true
        updateOverlay.visibility = View.VISIBLE
        updatePlayerBar()
        refreshEmptyBanner()
        val target = when {
            primary != null -> updatePrimaryButton
            dismiss != null -> updateDismissButton
            else -> null
        }
        if (target != null) {
            target.post {
                if (updateVisible && target.visibility == View.VISIBLE && target.isEnabled) {
                    target.requestFocus()
                }
            }
        }
    }

    private fun launchUpdateInstaller() {
        val file = UpdateFileProvider.apkFile(this)
        if (!file.exists()) {
            setUpdateUiState(UpdateUiState.DOWNLOAD_FAILED)
            return
        }
        if (!packageManager.canRequestPackageInstalls()) {
            Toast.makeText(this, R.string.update_permission_toast, Toast.LENGTH_LONG).show()
            try {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: Exception) {
                // Настройки недоступны на устройстве — пользователь увидит сообщение ниже.
            }
            return
        }
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(UpdateFileProvider.uri(this), UpdateFileProvider.APK_MIME)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(intent)
        } catch (_: Exception) {
            setUpdateUiState(UpdateUiState.INSTALL_FAILED)
        }
    }

    // ---------- Автомобильное ограничение ----------

    private fun onDrivingRestrictionChanged(restricted: Boolean) {
        drivingRestricted = restricted
        restrictionBanner.visibility = if (restricted) View.VISIBLE else View.GONE
        zonaWebView.evaluate(SiteAdapter.setDrivingRestrictedJs(restricted), null)
        if (restricted) {
            if (playbackSession.state == PlaybackState.PLAYING || playbackSession.state == PlaybackState.LOADING) {
                playbackSession = playbackSession.copy(state = PlaybackState.PAUSED)
            }
        }
        updatePlayerBar()
        if (restricted) showRestrictedToast()
    }

    private fun showRestrictedToast() {
        Toast.makeText(this, R.string.driving_restricted, Toast.LENGTH_SHORT).show()
    }

    // ---------- Ввод и жизненный цикл ----------

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (!destroyed && event.actionMasked == MotionEvent.ACTION_DOWN) {
            userRequestedIme = true
        }
        return super.dispatchTouchEvent(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (destroyed) return super.dispatchKeyEvent(event)
        val key = event.keyCode
        if (key == KeyEvent.KEYCODE_BACK || key == KeyEvent.KEYCODE_ESCAPE) {
            if (imeVisible) return super.dispatchKeyEvent(event)
            if (event.action == KeyEvent.ACTION_UP) handleBack()
            return true
        }
        if (fullscreenController.hasCustomView()) {
            if (remoteInput.mode == InputMode.CURSOR && remoteInput.handleKeyEvent(event)) return true
            return super.dispatchKeyEvent(event)
        }
        if (remoteInput.handleKeyEvent(event)) return true
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            when (key) {
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    if (playerBarVisible) {
                        onPlayPauseClicked()
                        return true
                    }
                }
                KeyEvent.KEYCODE_MEDIA_PLAY -> {
                    if (playerBarVisible && !drivingRestricted) {
                        zonaWebView.evaluate(SiteAdapter.playJs(), null)
                        return true
                    }
                }
                KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                    if (playerBarVisible) {
                        zonaWebView.evaluate(SiteAdapter.pauseJs(), null)
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (imeVisible) {
            @Suppress("DEPRECATION")
            super.onBackPressed()
            return
        }
        handleBack()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (::fullscreenController.isInitialized) fullscreenController.onWindowFocusChanged(hasFocus)
        if (!hasFocus && ::remoteInput.isInitialized) remoteInput.cancelKeys()
        if (hasFocus && ::remoteInput.isInitialized && remoteInput.mode == InputMode.CURSOR) {
            remoteInput.clearNativeFocus()
            mainHandler.postDelayed({
                if (!destroyed && ::remoteInput.isInitialized && remoteInput.mode == InputMode.CURSOR) {
                    remoteInput.clearNativeFocus()
                }
            }, 150L)
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::root.isInitialized) {
            val newDensity = DisplayScale.uiDensity(this)
            if (kotlin.math.abs(newDensity - uiDensity) > 0.001f) {
                // Смена разрешения/плотности/ориентации должна перестроить все
                // dp/sp-размеры и масштаб WebView, а не оставлять старые.
                recreate()
                return
            }
            if (::zonaWebView.isInitialized) zonaWebView.updateInitialScale()
        }
        root.requestApplyInsets()
        if (::remoteInput.isInitialized) remoteInput.onContainerResized()
    }

    override fun onResume() {
        super.onResume()
        resumedFlag = true
        if (::zonaWebView.isInitialized) {
            zonaWebView.webView.onResume()
        }
    }

    override fun onPause() {
        super.onPause()
        resumedFlag = false
        if (::remoteInput.isInitialized) remoteInput.cancelKeys()
        if (::zonaWebView.isInitialized) {
            zonaWebView.evaluate(SiteAdapter.pauseForBackgroundJs(), null)
            mainHandler.postDelayed({
                if (!resumedFlag && !destroyed) {
                    try {
                        zonaWebView.webView.onPause()
                    } catch (_: Exception) {
                        // ignore
                    }
                }
            }, 100L)
        }
    }

    override fun onDestroy() {
        destroyed = true
        mainHandler.removeCallbacksAndMessages(null)
        try {
            networkCallback?.let {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                cm.unregisterNetworkCallback(it)
            }
        } catch (_: Exception) {
            // ignore
        }
        if (::updateManager.isInitialized) updateManager.destroy()
        if (::drivingRestriction.isInitialized) drivingRestriction.stop()
        if (::remoteInput.isInitialized) remoteInput.release()
        if (::fullscreenController.isInitialized) fullscreenController.release()
        if (::zonaWebView.isInitialized) zonaWebView.destroyWebView()
        super.onDestroy()
    }

    companion object {
        private const val MAX_NAV_CONTEXTS = 20
        private const val COMPACT_IME_HEIGHT_DP = 200f
        // Tailwind CSS 4 на сайте Zona требует Chrome 111+; на более старом
        // системном WebView показываем предупреждение с обновлением.
        private const val MIN_SUPPORTED_WEBVIEW_MAJOR = 111
    }
}
