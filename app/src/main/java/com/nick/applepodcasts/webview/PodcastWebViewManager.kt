package com.nick.applepodcasts.webview

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.MutableContextWrapper
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.Window
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.nick.applepodcasts.R
import com.nick.applepodcasts.model.PlaybackSnapshot
import com.nick.applepodcasts.service.PlaybackFailureDiagnoser
import com.nick.applepodcasts.service.PlaybackFailureSignal
import com.nick.applepodcasts.service.PlaybackIssueAlert
import com.nick.applepodcasts.service.SubresourceErrorRecord
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONTokener
import java.lang.ref.WeakReference
import kotlin.coroutines.resume

data class CurrentPageDomSnapshot(
    val url: String = "",
    val ldJsonBlocks: List<String> = emptyList(),
    val serverDataJson: String = "",
    val headingTitle: String = "",
    val ogTitle: String = "",
    val documentTitle: String = ""
)

/**
 * Owns the singleton [BackgroundWebView] outside any Activity lifecycle so audio
 * playback continues across screen rotation, backgrounding, and screen off.
 */
object PodcastWebViewManager {

    const val HOME_URL = "https://podcasts.apple.com"
    private const val BRIDGE_NAME = "AndroidPodcastBridge"
    private const val BRIDGE_ASSET_PATH = "podcast_bridge.js"
    private val NON_AUDIO_EXT_REGEX = Regex(
        """.*\.(m3u8|mpd|jpg|jpeg|png|webp|gif|svg|avif|ico|html|htm|js|css|json|xml|txt|pdf|zip)$"""
    )

    private val BLOCKED_SCHEMES = setOf(
        "podcasts",
        "podcast",
        "itms",
        "itms-apps",
        "itms-appss",
        "itmss",
        "macappstores",
        "intent"
    )
    private val INTERNAL_SCHEMES = setOf("about", "data", "blob", "javascript")
    private val MEDIA_PATH_EXT_REGEX = Regex(
        """.*\.(mp3|m4a|aac|ogg|opus|wav|flac|webm|m3u8|mpd|ts|m4s)$""",
        RegexOption.IGNORE_CASE
    )
    private const val USER_INTERACTION_WINDOW_MS = 4_500L
    private const val ALERT_DEDUP_WINDOW_MS = 3_000L
    private const val MAX_SUBRESOURCE_ERRORS = 10

    private val mainHandler = Handler(Looper.getMainLooper())
    private val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val recentSubresourceErrors = ArrayDeque<SubresourceErrorRecord>()
    private var diagnosisJob: Job? = null
    private var lastAlertSignature: String = ""
    private var lastAlertElapsedMs: Long = 0L

    private var appContext: Context? = null
    private var contextWrapper: MutableContextWrapper? = null
    private var webView: BackgroundWebView? = null
    private var activityRef: WeakReference<Activity>? = null
    private var popupDialog: Dialog? = null
    private var popupWebView: WebView? = null
    private var bridgeScript: String = ""
    private var pendingInitialUrl: String? = null
    private var failedMainFrameUrl: String = ""

    @Volatile
    var resolvedUserAgent: String = ""
        private set

    private val _playbackState = MutableStateFlow(PlaybackSnapshot())
    val playbackState: StateFlow<PlaybackSnapshot> = _playbackState.asStateFlow()

    private val _episodeEndedEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val episodeEndedEvents: SharedFlow<Unit> = _episodeEndedEvents.asSharedFlow()

    private val _playbackIssues = MutableSharedFlow<PlaybackIssueAlert>(extraBufferCapacity = 4)
    val playbackIssues: SharedFlow<PlaybackIssueAlert> = _playbackIssues.asSharedFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _loadProgress = MutableStateFlow(0)
    val loadProgress: StateFlow<Int> = _loadProgress.asStateFlow()

    private val _hasPageLoadError = MutableStateFlow(false)
    val hasPageLoadError: StateFlow<Boolean> = _hasPageLoadError.asStateFlow()

    fun init(context: Context) {
        val applicationContext = context.applicationContext
        appContext = applicationContext
        if (Looper.myLooper() == Looper.getMainLooper()) {
            initOnMainThread(applicationContext)
        } else {
            mainHandler.post { initOnMainThread(applicationContext) }
        }
    }

    private fun initOnMainThread(applicationContext: Context) {
        if (webView != null) {
            return
        }

        val wrapper = MutableContextWrapper(applicationContext)
        contextWrapper = wrapper
        bridgeScript = loadBridgeScript(applicationContext)

        val backgroundWebView = BackgroundWebView(wrapper).apply {
            configureWebSettings(settings, applicationContext)
            val cookieManager = CookieManager.getInstance()
            cookieManager.setAcceptCookie(true)
            cookieManager.setAcceptThirdPartyCookies(this, true)
            addJavascriptInterface(
                PodcastJsBridge(
                    onStateUpdated = { snapshot ->
                        val prev = _playbackState.value
                        val newlyStartedOrSwitched = snapshot.isPlaying &&
                            (!prev.isPlaying ||
                                snapshot.title != prev.title ||
                                snapshot.audioUrl != prev.audioUrl)
                        if (newlyStartedOrSwitched) {
                            cancelPendingDiagnosis()
                        }
                        _playbackState.value = snapshot
                    },
                    onEpisodeEnded = { _episodeEndedEvents.tryEmit(Unit) },
                    onPlaybackFailure = { signal -> handlePlaybackFailureSignal(signal) }
                ),
                BRIDGE_NAME
            )
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) &&
                bridgeScript.isNotEmpty()
            ) {
                WebViewCompat.addDocumentStartJavaScript(
                    this,
                    bridgeScript,
                    setOf(HOME_URL, "https://*.podcasts.apple.com")
                )
            }
            webViewClient = createMainWebViewClient()
            webChromeClient = createMainWebChromeClient()
            onResume()
            resumeTimers()
            val initialUrl = pendingInitialUrl?.also { pendingInitialUrl = null } ?: HOME_URL
            loadUrl(initialUrl)
        }

        webView = backgroundWebView
    }

    fun attachTo(container: ViewGroup, activity: Activity) {
        init(activity.applicationContext)
        activityRef = WeakReference(activity)
        contextWrapper?.baseContext = activity

        val currentWebView = webView ?: return
        (currentWebView.parent as? ViewGroup)?.removeView(currentWebView)
        container.addView(
            currentWebView,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
    }

    fun detachFrom(container: ViewGroup, activity: Activity) {
        val currentWebView = webView
        if (currentWebView != null && currentWebView.parent === container) {
            container.removeView(currentWebView)
        }
        val activeActivity = activityRef?.get()
        if (activeActivity == null || activeActivity === activity) {
            cancelPendingDiagnosis()
            evaluateBridgeCall("cancelPendingPlayCheck()")
            closePopup()
            contextWrapper?.baseContext = appContext
            activityRef = null
        }
    }

    fun loadHome() {
        runOnMainThread {
            cancelPendingDiagnosis()
            _hasPageLoadError.value = false
            failedMainFrameUrl = ""
            webView?.loadUrl(HOME_URL)
        }
    }

    fun reload() {
        runOnMainThread {
            cancelPendingDiagnosis()
            _hasPageLoadError.value = false
            webView?.reload()
        }
    }

    fun retryAfterError() {
        runOnMainThread {
            val currentWebView = webView ?: return@runOnMainThread
            _hasPageLoadError.value = false
            val target = failedMainFrameUrl
            failedMainFrameUrl = ""
            if (target.isNotBlank() && isPodcastsAppleHost(target)) {
                currentWebView.loadUrl(target)
            } else {
                currentWebView.reload()
            }
        }
    }

    fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) {
            return
        }
        val uri = intent.data ?: return
        val scheme = uri.scheme?.lowercase() ?: return
        if (scheme != "http" && scheme != "https") {
            return
        }
        val normalizedUrl = if (scheme == "http") {
            uri.buildUpon().scheme("https").build().toString()
        } else {
            uri.toString()
        }
        if (!isPodcastsAppleHost(normalizedUrl)) {
            return
        }
        runOnMainThread {
            _hasPageLoadError.value = false
            val currentWebView = webView
            if (currentWebView == null) {
                pendingInitialUrl = normalizedUrl
            } else if (currentWebView.url != normalizedUrl) {
                currentWebView.loadUrl(normalizedUrl)
            }
        }
    }

    fun canGoBack(): Boolean = webView?.canGoBack() == true

    fun goBack() {
        runOnMainThread { webView?.goBack() }
    }

    fun play() {
        evaluateBridgeCall("play()")
    }

    fun pause() {
        evaluateBridgeCall("pause()")
    }

    fun togglePlayPause() {
        if (_playbackState.value.isPlaying) {
            pause()
        } else {
            play()
        }
    }

    fun seekBySeconds(deltaSeconds: Int) {
        evaluateBridgeCall("seekBy($deltaSeconds)")
    }

    fun seekToMs(positionMs: Long) {
        val targetSeconds = positionMs.coerceAtLeast(0L) / 1000.0
        evaluateBridgeCall("seekTo($targetSeconds)")
    }

    fun setVolume(volume: Float) {
        val clamped = volume.coerceIn(0f, 1f)
        evaluateBridgeCall("setVolume($clamped)")
    }

    fun restoreVolume() {
        evaluateBridgeCall("restoreVolume()")
    }

    fun finishTimerFadeAndPause() {
        evaluateBridgeCall("finishTimerFadeAndPause()")
    }

    fun setStopAtEpisodeEnd(enabled: Boolean) {
        evaluateBridgeCall("setStopAtEpisodeEnd($enabled)")
    }

    suspend fun getCurrentPageUrl(): String = withContext(Dispatchers.Main.immediate) {
        webView?.url.orEmpty()
    }

    suspend fun captureCurrentPageSnapshot(): CurrentPageDomSnapshot =
        withContext(Dispatchers.Main.immediate) {
            val currentWebView = webView ?: return@withContext CurrentPageDomSnapshot()
            val fallbackUrl = currentWebView.url.orEmpty()
            val evaluated = withTimeoutOrNull(1_500L) {
                suspendCancellableCoroutine<CurrentPageDomSnapshot?> { cont ->
                    currentWebView.evaluateJavascript(PAGE_SNAPSHOT_SCRIPT) { rawResult ->
                        if (!cont.isActive) return@evaluateJavascript
                        val parsed = parseDomSnapshotResult(rawResult, fallbackUrl)
                        cont.resume(parsed)
                    }
                }
            }
            evaluated ?: CurrentPageDomSnapshot(url = fallbackUrl)
        }

    fun stopAndDestroy() {
        runOnMainThread {
            cancelPendingDiagnosis()
            recentSubresourceErrors.clear()
            closePopup()
            val currentWebView = webView ?: return@runOnMainThread
            currentWebView.allowBackgroundSuspend = true
            currentWebView.evaluateJavascript(
                "if (window.__applePodcastsBridge) { window.__applePodcastsBridge.pause(); }",
                null
            )
            currentWebView.stopLoading()
            currentWebView.onPause()
            (currentWebView.parent as? ViewGroup)?.removeView(currentWebView)
            currentWebView.removeJavascriptInterface(BRIDGE_NAME)
            currentWebView.destroy()
            webView = null
            contextWrapper = null
            activityRef = null
            failedMainFrameUrl = ""
            _isLoading.value = false
            _loadProgress.value = 0
            _hasPageLoadError.value = false
            _playbackState.value = PlaybackSnapshot()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebSettings(settings: WebSettings, baseContext: Context) {
        val defaultUa = WebSettings.getDefaultUserAgent(baseContext)
        val cleanUa = defaultUa
            .replace("; wv", "")
            .replace(Regex("""\bVersion/\d+(\.\d+)*\s*"""), "")
        resolvedUserAgent = cleanUa

        settings.apply {
            userAgentString = cleanUa
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(true)
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            cacheMode = WebSettings.LOAD_DEFAULT
        }
    }

    private fun createMainWebViewClient(): WebViewClient = object : WebViewClient() {
        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
            super.onPageStarted(view, url, favicon)
            _isLoading.value = true
            if (isPodcastsAppleHost(url)) {
                _hasPageLoadError.value = false
            }
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            super.onPageFinished(view, url)
            _isLoading.value = false
            _loadProgress.value = 100
            CookieManager.getInstance().flush()
            if (bridgeScript.isNotEmpty() && isPodcastsAppleHost(url)) {
                view?.evaluateJavascript(bridgeScript, null)
            }
        }

        override fun onReceivedError(
            view: WebView?,
            request: WebResourceRequest?,
            error: WebResourceError?
        ) {
            super.onReceivedError(view, request, error)
            if (request?.isForMainFrame != true) {
                recordSubresourceNetworkError(request, error)
                return
            }
            val failingUrl = request.url?.toString().orEmpty()
            if (!isPodcastsAppleHost(failingUrl)) {
                return
            }
            val desc = error?.description?.toString().orEmpty()
            if (desc.contains("ERR_ABORTED", ignoreCase = true)) {
                return
            }
            failedMainFrameUrl = failingUrl
            _isLoading.value = false
            _hasPageLoadError.value = true
        }

        override fun onReceivedHttpError(
            view: WebView?,
            request: WebResourceRequest?,
            errorResponse: WebResourceResponse?
        ) {
            super.onReceivedHttpError(view, request, errorResponse)
            if (request?.isForMainFrame == false) {
                recordSubresourceHttpError(request, errorResponse)
            }
        }

        override fun shouldOverrideUrlLoading(
            view: WebView?,
            request: WebResourceRequest?
        ): Boolean = handleUrlRouting(
            uri = request?.url,
            hasGesture = request?.hasGesture() == true
        )
    }

    private fun createMainWebChromeClient(): WebChromeClient = object : WebChromeClient() {
        override fun onProgressChanged(view: WebView?, newProgress: Int) {
            super.onProgressChanged(view, newProgress)
            _loadProgress.value = newProgress
            _isLoading.value = newProgress in 1..99
        }

        override fun onPermissionRequest(request: PermissionRequest?) {
            if (request == null) {
                return
            }
            val isTrustedAppleOrigin = isAppleDomain(request.origin?.host)
            val requestsProtectedMedia =
                PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID in request.resources
            if (isTrustedAppleOrigin && requestsProtectedMedia) {
                request.grant(arrayOf(PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID))
            } else {
                request.deny()
            }
        }

        override fun onCreateWindow(
            view: WebView?,
            isDialog: Boolean,
            isUserGesture: Boolean,
            resultMsg: Message?
        ): Boolean {
            val transportMsg = resultMsg ?: return false
            val activity = activityRef?.get()
            if (activity == null || activity.isFinishing || activity.isDestroyed) {
                return false
            }

            cancelPendingDiagnosis()
            evaluateBridgeCall("cancelPendingPlayCheck()")
            closePopup()

            val dialog = Dialog(activity, R.style.Theme_ApplePodcasts).apply {
                requestWindowFeature(Window.FEATURE_NO_TITLE)
                setOnDismissListener { cleanupPopupWebView() }
                setOnKeyListener { _, keyCode, event ->
                    if (keyCode == KeyEvent.KEYCODE_BACK &&
                        event.action == KeyEvent.ACTION_UP &&
                        popupWebView?.canGoBack() == true
                    ) {
                        popupWebView?.goBack()
                        true
                    } else {
                        false
                    }
                }
            }

            val popup = WebView(activity).apply {
                configureWebSettings(settings, activity)
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        popupView: WebView?,
                        request: WebResourceRequest?
                    ): Boolean {
                        if (handleUrlRouting(
                                uri = request?.url,
                                hasGesture = isUserGesture || request?.hasGesture() == true,
                                closePopupOnExternal = true
                            )
                        ) {
                            return true
                        }
                        showPopupIfActive(activity, dialog)
                        return false
                    }

                    override fun onPageStarted(
                        popupView: WebView?,
                        url: String?,
                        favicon: Bitmap?
                    ) {
                        super.onPageStarted(popupView, url, favicon)
                        val uri = url?.let { runCatching { Uri.parse(it) }.getOrNull() }
                        if (uri != null && uri.scheme?.lowercase() in BLOCKED_SCHEMES) {
                            handleUrlRouting(
                                uri = uri,
                                hasGesture = isUserGesture,
                                closePopupOnExternal = true
                            )
                            return
                        }
                        if (uri != null && isExternalWebUrl(uri)) {
                            openExternalUrl(uri)
                            closePopup()
                            return
                        }
                        showPopupIfActive(activity, dialog)
                    }

                    override fun onPageFinished(popupView: WebView?, url: String?) {
                        super.onPageFinished(popupView, url)
                        CookieManager.getInstance().flush()
                    }
                }
                webChromeClient = object : WebChromeClient() {
                    override fun onCloseWindow(window: WebView?) {
                        CookieManager.getInstance().flush()
                        closePopup()
                    }
                }
            }

            val popupContainer = FrameLayout(activity).apply {
                addView(
                    popup,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
            }
            ViewCompat.setOnApplyWindowInsetsListener(popupContainer) { view, insets ->
                val bars = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
                )
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }

            dialog.setContentView(popupContainer)
            dialog.window?.let { win ->
                WindowCompat.setDecorFitsSystemWindows(win, false)
                win.setLayout(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                val isNight = (activity.resources.configuration.uiMode and
                    Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
                WindowInsetsControllerCompat(win, win.decorView).apply {
                    isAppearanceLightStatusBars = !isNight
                    isAppearanceLightNavigationBars = !isNight
                }
            }

            popupDialog = dialog
            popupWebView = popup

            val transport = transportMsg.obj as? WebView.WebViewTransport ?: run {
                closePopup()
                return false
            }
            transport.webView = popup
            transportMsg.sendToTarget()
            return true
        }
    }

    private fun showPopupIfActive(activity: Activity, dialog: Dialog) {
        if (!activity.isFinishing && !activity.isDestroyed && !dialog.isShowing && popupDialog === dialog) {
            dialog.show()
        }
    }

    private fun closePopup() {
        val dialog = popupDialog
        popupDialog = null
        if (dialog != null && dialog.isShowing) {
            dialog.dismiss()
        } else {
            cleanupPopupWebView()
        }
    }

    private fun cleanupPopupWebView() {
        popupDialog = null
        val popup = popupWebView ?: return
        popupWebView = null
        (popup.parent as? ViewGroup)?.removeView(popup)
        popup.stopLoading()
        popup.destroy()
    }

    private fun handleUrlRouting(
        uri: Uri?,
        hasGesture: Boolean = false,
        closePopupOnExternal: Boolean = false
    ): Boolean {
        val target = uri ?: return false
        val scheme = target.scheme?.lowercase() ?: return false
        if (scheme in BLOCKED_SCHEMES) {
            if (closePopupOnExternal) {
                closePopup()
            }
            if (hasGesture || hasRecentUserTouch()) {
                cancelPendingDiagnosis()
                evaluateBridgeCall("cancelPendingPlayCheck()")
                val ctx = activityRef?.get() ?: appContext
                if (ctx != null) {
                    emitPlaybackIssue(
                        PlaybackFailureDiagnoser.diagnoseImmediateAppRedirect(ctx, target)
                    )
                }
            }
            return true
        }
        if (scheme in INTERNAL_SCHEMES) {
            return false
        }
        if ((scheme == "http" || scheme == "https") && isAppleDomain(target.host)) {
            return false
        }
        openExternalUrl(target)
        if (closePopupOnExternal) {
            closePopup()
        }
        return true
    }

    private fun hasRecentUserTouch(): Boolean {
        val lastTouch = webView?.lastTouchElapsedMs ?: 0L
        if (lastTouch <= 0L) {
            return false
        }
        return (SystemClock.elapsedRealtime() - lastTouch) in 0..USER_INTERACTION_WINDOW_MS
    }

    private fun cancelPendingDiagnosis() {
        diagnosisJob?.cancel()
        diagnosisJob = null
    }

    private fun handlePlaybackFailureSignal(signal: PlaybackFailureSignal) {
        runOnMainThread {
            if (popupDialog?.isShowing == true) {
                return@runOnMainThread
            }
            val ctx = activityRef?.get() ?: appContext ?: return@runOnMainThread
            val errorsSnapshot = recentSubresourceErrors.toList()
            val startState = _playbackState.value
            val wasPlayingAtSignal = startState.isPlaying
            val startTrackKey = "${startState.title}|${startState.audioUrl}"

            diagnosisJob?.cancel()
            diagnosisJob = managerScope.launch {
                val alert = PlaybackFailureDiagnoser.diagnose(
                    context = ctx,
                    signal = signal,
                    recentErrors = errorsSnapshot,
                    snapshotProvider = { captureCurrentPageSnapshot() }
                )
                val nowState = _playbackState.value
                val nowTrackKey = "${nowState.title}|${nowState.audioUrl}"
                val newlyRecovered = nowState.isPlaying &&
                    (!wasPlayingAtSignal || nowTrackKey != startTrackKey)
                if (!newlyRecovered && popupDialog?.isShowing != true) {
                    emitPlaybackIssue(alert)
                }
            }
        }
    }

    private fun emitPlaybackIssue(alert: PlaybackIssueAlert) {
        val now = SystemClock.elapsedRealtime()
        val signature = "${alert.title}|${alert.message}"
        if (signature == lastAlertSignature && (now - lastAlertElapsedMs) < ALERT_DEDUP_WINDOW_MS) {
            return
        }
        lastAlertSignature = signature
        lastAlertElapsedMs = now
        _playbackIssues.tryEmit(alert)
    }

    private fun recordSubresourceNetworkError(
        request: WebResourceRequest?,
        error: WebResourceError?
    ) {
        val req = request ?: return
        val uri = req.url ?: return
        val desc = error?.description?.toString().orEmpty()
        if (desc.contains("ERR_ABORTED", ignoreCase = true)) {
            return
        }
        val classification = classifySubresource(req, uri) ?: return
        pushSubresourceError(
            SubresourceErrorRecord(
                url = uri.toString(),
                host = uri.host?.lowercase().orEmpty(),
                netErrorCode = error?.errorCode ?: 0,
                netErrorDesc = desc,
                isRangeOrAudio = classification.first,
                isAppleApi = classification.second,
                timestampElapsedMs = SystemClock.elapsedRealtime()
            )
        )
    }

    private fun recordSubresourceHttpError(
        request: WebResourceRequest?,
        errorResponse: WebResourceResponse?
    ) {
        val req = request ?: return
        val uri = req.url ?: return
        val statusCode = errorResponse?.statusCode ?: return
        if (statusCode < 400) {
            return
        }
        val classification = classifySubresource(req, uri) ?: return
        pushSubresourceError(
            SubresourceErrorRecord(
                url = uri.toString(),
                host = uri.host?.lowercase().orEmpty(),
                httpCode = statusCode,
                isRangeOrAudio = classification.first,
                isAppleApi = classification.second,
                timestampElapsedMs = SystemClock.elapsedRealtime()
            )
        )
    }

    private fun classifySubresource(
        request: WebResourceRequest,
        uri: Uri
    ): Pair<Boolean, Boolean>? {
        val host = uri.host?.lowercase().orEmpty()
        if (host.isEmpty()) {
            return null
        }
        val path = uri.path?.lowercase().orEmpty()
        val headers = request.requestHeaders
        val hasRangeHeader = headers?.keys?.any { it.equals("Range", ignoreCase = true) } == true
        val acceptHeader = headers?.entries
            ?.firstOrNull { it.key.equals("Accept", ignoreCase = true) }
            ?.value?.lowercase().orEmpty()

        val isAppleApi = host.contains("amp-api") && host.endsWith(".apple.com")
        val isMediaExt = MEDIA_PATH_EXT_REGEX.matches(path)
        val isAudioAccept = acceptHeader.startsWith("audio/") || acceptHeader.contains("audio/*")
        val isThirdPartyHost = !isAppleDomain(host)

        val isRangeOrAudio = hasRangeHeader || isMediaExt || isAudioAccept ||
            (isThirdPartyHost && !NON_AUDIO_EXT_REGEX.matches(path))

        return if (isRangeOrAudio || isAppleApi) {
            isRangeOrAudio to isAppleApi
        } else {
            null
        }
    }

    private fun pushSubresourceError(record: SubresourceErrorRecord) {
        runOnMainThread {
            while (recentSubresourceErrors.size >= MAX_SUBRESOURCE_ERRORS) {
                recentSubresourceErrors.removeFirst()
            }
            recentSubresourceErrors.addLast(record)
        }
    }

    private fun isAppleDomain(host: String?): Boolean {
        val normalized = host?.lowercase() ?: return false
        return normalized == "apple.com" ||
            normalized.endsWith(".apple.com") ||
            normalized == "icloud.com" ||
            normalized.endsWith(".icloud.com") ||
            normalized == "mzstatic.com" ||
            normalized.endsWith(".mzstatic.com")
    }

    private fun isExternalWebUrl(uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase() ?: return false
        return (scheme == "http" || scheme == "https") && !isAppleDomain(uri.host)
    }

    private fun isPodcastsAppleHost(url: String?): Boolean {
        val host = url?.let { runCatching { Uri.parse(it).host?.lowercase() }.getOrNull() }
        return host == "podcasts.apple.com" || host?.endsWith(".podcasts.apple.com") == true
    }

    fun isDirectDownloadableHttpUrl(url: String): Boolean {
        if (url.isEmpty()) {
            return false
        }
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") {
            return false
        }
        val host = uri.host?.lowercase().orEmpty()
        val path = uri.path?.lowercase().orEmpty()
        if (host.isEmpty()) {
            return false
        }
        if (host == "podcasts.apple.com" || host.endsWith(".podcasts.apple.com")) {
            return false
        }
        if ((host == "mzstatic.com" || host.endsWith(".mzstatic.com")) &&
            path.contains("/image/")
        ) {
            return false
        }
        return !NON_AUDIO_EXT_REGEX.matches(path)
    }

    private fun openExternalUrl(uri: Uri) {
        val context = activityRef?.get() ?: appContext ?: return
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        try {
            context.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            runOnMainThread {
                Toast.makeText(
                    context,
                    R.string.external_link_open_failed,
                    Toast.LENGTH_SHORT
                ).show()
            }
        } catch (_: Exception) {
            runOnMainThread {
                Toast.makeText(
                    context,
                    R.string.external_link_open_failed,
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun evaluateBridgeCall(jsCall: String) {
        runOnMainThread {
            val currentWebView = webView ?: return@runOnMainThread
            currentWebView.evaluateJavascript(
                "if (window.__applePodcastsBridge) { window.__applePodcastsBridge.$jsCall; }",
                null
            )
        }
    }

    private fun runOnMainThread(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun parseDomSnapshotResult(
        rawResult: String?,
        fallbackUrl: String
    ): CurrentPageDomSnapshot? {
        if (rawResult.isNullOrBlank() || rawResult == "null") {
            return null
        }
        return runCatching {
            val obj = when (val outer = JSONTokener(rawResult).nextValue()) {
                is String -> JSONObject(outer)
                is JSONObject -> outer
                else -> return null
            }
            val ldArray = obj.optJSONArray("ldJson")
            val ldBlocks = buildList {
                if (ldArray != null) {
                    for (i in 0 until ldArray.length()) {
                        val item = ldArray.optString(i).trim()
                        if (item.isNotEmpty()) add(item)
                    }
                }
            }
            CurrentPageDomSnapshot(
                url = obj.optString("url").trim().ifEmpty { fallbackUrl },
                ldJsonBlocks = ldBlocks,
                serverDataJson = obj.optString("serverData").trim(),
                headingTitle = obj.optString("h1Title").trim(),
                ogTitle = obj.optString("ogTitle").trim(),
                documentTitle = obj.optString("docTitle").trim()
            )
        }.getOrNull()
    }

    private fun loadBridgeScript(context: Context): String = runCatching {
        context.assets.open(BRIDGE_ASSET_PATH).bufferedReader().use { it.readText() }
    }.getOrDefault("")

    private const val PAGE_SNAPSHOT_SCRIPT = """
        (function() {
            try {
                var ldNodes = document.querySelectorAll('script[type="application/ld+json"]');
                var ldList = [];
                for (var i = 0; i < ldNodes.length; i++) {
                    var txt = (ldNodes[i].textContent || '').trim();
                    if (txt && txt.length < 524288) ldList.push(txt);
                }
                var sdEl = document.getElementById('serialized-server-data');
                var sdTxt = sdEl ? (sdEl.textContent || '').trim() : '';
                if (sdTxt.length > 2621440) sdTxt = '';
                var h1El = document.querySelector('main h1, [data-testid*="episode" i] h1, h1');
                var h1Txt = h1El ? (h1El.textContent || '').replace(/\s+/g, ' ').trim() : '';
                var ogEl = document.querySelector('meta[property="og:title"]');
                var ogTxt = ogEl ? (ogEl.getAttribute('content') || '').trim() : '';
                return JSON.stringify({
                    url: String(window.location.href || ''),
                    ldJson: ldList,
                    serverData: sdTxt,
                    h1Title: h1Txt,
                    ogTitle: ogTxt,
                    docTitle: String(document.title || '').trim()
                });
            } catch (e) {
                return JSON.stringify({ url: String(window.location.href || '') });
            }
        })();
    """
}
