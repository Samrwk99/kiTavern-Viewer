package com.shinydiscoballsdev.kifossk

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.Context
import android.content.MutableContextWrapper
import android.content.pm.ApplicationInfo
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Uri
import android.net.http.SslError
import android.graphics.Point
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.os.Message
import android.os.Handler
import android.os.Looper
import android.os.Environment
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.WebResourceResponse
import android.webkit.DownloadListener
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.HttpAuthHandler
import android.webkit.WebViewRenderProcess
import android.webkit.WebViewRenderProcessClient
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.NoRouteToHostException
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean

@SuppressLint("SetJavaScriptEnabled")
class MainActivity : AppCompatActivity() {

    private lateinit var container: FrameLayout

    /**
     * One open page (a tab): its WebView, its selection assist, and the page's
     * own loading and "No Connection" state. Stored on its WebView (see tabOf),
     * so it moves with it through theme changes and parking.
     */
    class PageTab(val view: WebView, val selectionAutoScroller: SillyTavernSelectionAutoScroller) {
        val id = nextTabId++
        // Shown in the tabs list: character and chat, read from the page.
        var title = "SillyTavern"
        var noPageAssetPageFinished = false
        var mainFrameLoading = false
        var recoveryNavigationPending = false
        // A switch to the "No Connection" page has been queued (avoids double loads).
        var noPageRedirectPending = false
        // The last main-frame load error, so Android's own error page can be
        // recognised without having to read its text (scripts may not run there).
        var lastMainFrameErrorUrl: String? = null
        var lastMainFrameErrorText: String? = null
        var lastMainFrameErrorAt = 0L
        // When the current page finished loading (see checkServerAfterResourceFailure).
        var pageFinishedAt = 0L
        // A page request answered with the blank stand-in because the server was
        // down (see shouldInterceptRequest); its switch to nopage.html is running.
        @Volatile var interceptedNoPageUrl: String? = null
        // The page most recently requested (not its files), so a certificate
        // error can be told apart from one on a single file of the page.
        @Volatile var lastMainFrameRequestUrl: String? = null
        // The page's last certificate error. Auto-reload pauses for a while if
        // the same page fails its certificate again right after reloading.
        var lastCertErrorUrl: String? = null
        var lastCertErrorAt = 0L
        var certRecoveryPausedUntil = 0L
        // A real, working SillyTavern page is showing (checked after it loads).
        var workingPageShown = false
        // The checker's last result sent to the "No Connection" page (avoids repeats).
        var lastPingStatusShown = Int.MIN_VALUE
        // Hidden behind the "No Connection" colour while a failed load switches
        // to nopage.html, so Android's error page is never seen.
        var errorCoverActive = false
        // A "is the server down?" check is already running.
        val serverCheckInFlight = AtomicBoolean(false)
    }

    // The open tabs, in the order shown; one unless "Enable multiple tabs" is on.
    private val tabs = mutableListOf<PageTab>()
    // The tab on screen. All tabs keep running; only this one is visible and
    // gets the keyboard, selection assist and the No Connection checker.
    private lateinit var activeTab: PageTab
    private val hasWebView: Boolean get() = ::activeTab.isInitialized
    private val webView: WebView get() = activeTab.view
    private val selectionAutoScroller: SillyTavernSelectionAutoScroller?
        get() = if (hasWebView) activeTab.selectionAutoScroller else null

    private fun tabOf(view: WebView?): PageTab? = view?.getTag(R.id.kitavern_page_tab) as? PageTab
    // A native ACTION_DOWN can reach us before Chromium's compositor takes the
    // scrollbar gesture. Keep a passive snapshot of the *actual thumb bounds*
    // so we only intercept a new press on/near that thumb, never its whole track.
    private class ScrollbarTouchBridge {
        data class Bounds(
            val scope: String, val right: Float, val top: Float, val bottom: Float,
            val viewportWidth: Float, val viewportHeight: Float,
            // The whole bar: its track (top to bottom) and drawn width.
            val trackTop: Float, val trackBottom: Float, val barWidth: Float
        )
        @Volatile var bounds: Bounds? = null

        @JavascriptInterface
        fun report(scope: String, right: Float, top: Float, bottom: Float,
                   viewportWidth: Float, viewportHeight: Float,
                   trackTop: Float, trackBottom: Float, barWidth: Float) {
            if (scope != "chat" && scope != "root") return
            if (!right.isFinite() || !top.isFinite() || !bottom.isFinite() ||
                !viewportWidth.isFinite() || !viewportHeight.isFinite() ||
                !trackTop.isFinite() || !trackBottom.isFinite() || !barWidth.isFinite() ||
                viewportWidth < 1 || viewportHeight < 1 || bottom <= top ||
                bottom - top > viewportHeight + 40 || right < 1 || right > viewportWidth + 1 ||
                trackBottom <= trackTop || barWidth <= 0 || barWidth > 64) return
            bounds = Bounds(scope, right, top, bottom, viewportWidth, viewportHeight,
                trackTop, trackBottom, barWidth)
        }
        @JavascriptInterface
        fun clear() { bounds = null }
    }

    private var settingsFragment: SettingsFragment? = null
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingWebPermission: PermissionRequest? = null
    // The page that asked for it.
    private var pendingWebPermissionView: WebView? = null

    private lateinit var noPagePinger: NoPagePinger
    private var activityResumed = false
    private var activityHasWindowFocus = false
    // Servers that ask for a username and password (see HttpLoginPrompt).
    private val httpLogin by lazy {
        HttpLoginPrompt(this, { ip -> isOnThisPhone(ip) || wasOwnAddress(ip) },
            { view -> tabOf(view)?.lastMainFrameRequestUrl })
    }
    // When the app last left a working SillyTavern page because the server
    // stopped answering. Lets the "No Connection" page say SillyTavern may be
    // restarting.
    private var lastWorkingAt = 0L
    // Every address this phone has had (e.g. its own Wi-Fi IP), so a URL using
    // one is known to be this phone even after Wi-Fi is turned off.
    private val ownAddressesSeen: MutableSet<String> =
        java.util.Collections.synchronizedSet(mutableSetOf())
    // The tabs outlive this Activity (handed to a recreated one, or parked
    // after a swipe-away), so onDestroy must not destroy them.
    private var handingOffWebView = false
    // Close App was pressed: the process ends once this Activity is gone.
    private var closingApp = false

    // Screen-space IME obstruction; unlike adjustResize, the WebView retains its size.
    private var keyboardIsVisible = false
    private var keyboardInsetBottomPx = 0
    private var keyboardLiftUpdateScheduled = false
    private var lastLiftOcclusion = Int.MIN_VALUE
    private var lastLiftHeight = Int.MIN_VALUE
    private var lastLiftTarget: WebView? = null
    private val keyboardLiftUpdate = Runnable {
        keyboardLiftUpdateScheduled = false
        pushKeyboardLiftToWebView()
    }
    private val keyboardLayoutListener = ViewTreeObserver.OnGlobalLayoutListener {
        if (keyboardIsVisible) scheduleKeyboardLiftUpdate()
    }

    private val diagnosticsEnabled: Boolean
        get() = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0


    // The live tabs, with the download bridge so in-flight downloads continue
    // using the same output stream across Activity recreation.
    private class RetainedTabs(
        val tabs: MutableList<PageTab>,
        var active: PageTab,
        val downloads: BlobDownloaderInterface
    )

    /**
     * Carries the live tabs (a RetainedTabs) from an Activity being recreated
     * (theme change, rotation...) to the new one: ViewModels survive
     * recreation, so the pages' DOM and JavaScript state survive with them.
     */
    class WebViewHandoff : ViewModel() {
        var browser: Any? = null
    }
    private val webViewHandoff by lazy { ViewModelProvider(this)[WebViewHandoff::class.java] }
    private var retainedDownloadBridge: BlobDownloaderInterface? = null
    private var findOnPageBar: FindOnPageBar? = null
    private val blobDownloader: BlobDownloaderInterface
        get() = retainedDownloadBridge ?: BlobDownloaderInterface(applicationContext).also {
            retainedDownloadBridge = it
        }

    companion object {
        // The live tabs, parked when the app was swiped away with "Keep page
        // after swiping away" on. Lives as long as the process (kept running
        // by Keep Alive); the next MainActivity takes them back.
        private var parkedTabs: RetainedTabs? = null
        private var nextTabId = 1
        // "Enable multiple tabs": at most this many.
        const val MAX_TABS = 9
        // The character (or group) and chat open in a SillyTavern page.
        private const val TAB_TITLE_SCRIPT = """
            (function () {
                try {
                    var st = window.SillyTavern;
                    var c = st && st.getContext ? st.getContext() : null;
                    if (!c) return null;
                    var name = '';
                    if (c.groupId) {
                        var groups = c.groups || [];
                        for (var i = 0; i < groups.length; i++) {
                            if (String(groups[i].id) === String(c.groupId)) name = groups[i].name || '';
                        }
                    } else if (c.characterId !== undefined && c.characterId !== null &&
                            c.characters && c.characters[c.characterId]) {
                        name = c.characters[c.characterId].name || c.name2 || '';
                    }
                    var chat = c.chatId || (c.getCurrentChatId ? c.getCurrentChatId() : '') || '';
                    return {name: String(name), chat: String(chat)};
                } catch (e) { return null; }
            })();
        """

        // Scroll bar grab zone width (CSS px), measured in from the right edge
        // of the scroll bar. Used by both the app and the page, so this is the
        // one number to tune: smaller leaves more room for buttons near the bar,
        // larger makes the bar easier to grab.
        private const val SCROLLBAR_GRAB_WIDTH = 20
        // Extra room (CSS px) above and below the thumb, inside the bar
        // itself, that still grabs it. Covers small differences between where
        // the page thinks the thumb is and where Chromium draws it.
        private const val SCROLLBAR_THUMB_SLACK = 24
        const val EXTRA_RELOAD = "extra_reload"
        private const val TAG = "MainActivity"
        private const val SETTINGS_TAG = "kiTavern_settings_overlay"
        private const val STATE_WEBVIEW = "kiTavern_webview_state"
        private const val STATE_LAST_URL = "kiTavern_last_url"
        private const val NO_PAGE_ASSET_URL = "file:///android_asset/nopage.html"
        // "SillyTavern may be restarting or shutting down" is shown for this long
        // after leaving a working page; then the normal reason (see nopage.html).
        private const val RECENTLY_RUNNING_MS = 60_000L
        // nopage.html's background colour (#1a1a2e).
        private const val NO_PAGE_COLOUR = 0xFF1A1A2E.toInt()
        // Shown for an instant, in nopage.html's colours, while switching to it.
        private const val BLANK_NO_PAGE_HTML =
            "<!DOCTYPE html><html><head><meta name=\"viewport\" content=\"width=device-width\">" +
            "<style>html,body{margin:0;height:100%;background:#1a1a2e}</style></head>" +
            "<body></body></html>"
    }

    // The file picker for the page's file uploads.
    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val resultCode = result.resultCode
        val data = result.data
        val results = if (data == null || resultCode != RESULT_OK) {
            null
        } else {
            data.clipData?.let { clip ->
                (0 until clip.itemCount)
                    .mapNotNull { clip.getItemAt(it).uri }
                    .toTypedArray()
                    .takeIf { it.isNotEmpty() }
            } ?: WebChromeClient.FileChooserParams.parseResult(resultCode, data)
        }
        filePathCallback?.onReceiveValue(results)
        filePathCallback = null
    }

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        results.forEach { (permission, granted) ->
            Log.d("Permissions", "$permission: ${if (granted) "granted" else "denied"}")
        }
        completePendingWebPermission()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        applyTheme()
        super.onCreate(savedInstanceState)
        requestPermissionsIfNeeded()

        configureKeyboardInsets()
        container = FrameLayout(this)
        container.setBackgroundColor(Color.parseColor("#1a1a2e"))
        setContentView(container)
        installKeyboardInsetsListener()
        // Window panning can move the WebView without changing IME inset height.
        // Observe the Activity container (not the retained WebView) for those moves.
        container.viewTreeObserver.addOnGlobalLayoutListener(keyboardLayoutListener)

        // A restored settings overlay must be rebound to this Activity instance.
        settingsFragment = supportFragmentManager.findFragmentByTag(SETTINGS_TAG) as? SettingsFragment
        settingsFragment?.let(::bindSettingsCallbacks)

        noPagePinger = NoPagePinger(
            targetUrlProvider = { currentNoPageRetryUrl() },
            shouldPing = { shouldPingNoPageTarget() },
            onSuccessfulPing = { target -> recoverFromNoPageIfIdle(target) },
            onPingStatus = { status -> showPingStatusOnNoPage(status) },
            isOnPhone = { target -> isOnPhoneTarget(target) }
        )

        setupWebView(savedInstanceState)

        // Start independently of the Activity lifecycle. Never stop the service in onDestroy().
        if (KioskPrefs.getKeepAlive(this)) {
            KeepAliveService.start(this)
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (findOnPageBar?.dismiss() == true) return
                // Inside Saved Credentials: Back returns to the main settings page.
                if (settingsFragment?.closeSubPage() == true) return
                if (settingsFragment != null) closeSettings() else showSettings()
            }
        })
    }

    private fun applyTheme() {
        val theme = KioskPrefs.getTheme(this)
        setTheme(if (theme == "light") R.style.Theme_KioskViewer_Light else R.style.Theme_KioskViewer)
    }

    /**
     * Keyboard handling: the window pans (adjustPan) and the page places
     * itself above the keyboard (installKeyboardLift). Don't combine with IME
     * padding or adjustResize. Edge-to-edge stays, for the settings overlay.
     */
    private fun configureKeyboardInsets() {
        @Suppress("DEPRECATION")
        updateKeyboardStartupMode()
        WindowCompat.setDecorFitsSystemWindows(window, false)
    }

    /** Keep Android's initial IME state hidden when chat auto-focus is disabled. */
    private fun updateKeyboardStartupMode() {
        val state = if (KioskPrefs.getAutoFocusChatInput(this)) 0 else
            WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
        @Suppress("DEPRECATION")
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN or state)
    }

    /** SillyTavern focuses #send_textarea programmatically on chat changes.
     *  Ignore that automatic focus only when the setting is off; explicit taps
     *  on the composer still focus it normally. Other websites are untouched.
     */
    private fun updateChatFocusPolicy(target: WebView) {
        if (!UrlValidator.isValid(target.url)) return
        val autoFocus = KioskPrefs.getAutoFocusChatInput(this)
        target.evaluateJavascript(
            """
            (function() {
                var state = window.__kiTavernFocusPolicy;
                if (!state) {
                    state = {autoFocus: true, allowedUntil: 0};
                    window.__kiTavernFocusPolicy = state;
                    function isComposer(el) {
                        return el && el.nodeType === 1 &&
                            (el.id === 'send_textarea' ||
                             (el.closest && el.closest('#send_textarea')));
                    }
                    // Only an actual interaction with the composer opts in to
                    // keyboard focus. Clicking a message/chat elsewhere doesn't.
                    function allowUserFocus(e) {
                        if (isComposer(e.target))
                            state.allowedUntil = performance.now() + 1600;
                    }
                    document.addEventListener('pointerdown', allowUserFocus, true);
                    document.addEventListener('touchstart', allowUserFocus, true);
                    document.addEventListener('mousedown', allowUserFocus, true);
                    document.addEventListener('focusin', function(e) {
                        if (!state.autoFocus && isComposer(e.target) &&
                            performance.now() > state.allowedUntil) {
                            e.target.blur();
                        }
                    }, true);
                }
                state.autoFocus = $autoFocus;
                if (!state.autoFocus && document.activeElement &&
                    (document.activeElement.id === 'send_textarea' ||
                     (document.activeElement.closest &&
                      document.activeElement.closest('#send_textarea'))) &&
                    performance.now() > state.allowedUntil) {
                    document.activeElement.blur();
                }
            })();
            """.trimIndent(), null
        )
    }

    private fun installKeyboardInsetsListener() {
        val root = findViewById<FrameLayout>(android.R.id.content)
        val barsAndCutout = WindowInsetsCompat.Type.systemBars() or
            WindowInsetsCompat.Type.displayCutout()
        val handledTypes = barsAndCutout or WindowInsetsCompat.Type.ime()

        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(barsAndCutout)
            // Keep only system-bar padding for both WebView and the native overlay.
            // IME padding here would shrink WebView and double-count the JS adjustment.
            if (view.paddingLeft != bars.left || view.paddingTop != bars.top ||
                view.paddingRight != bars.right || view.paddingBottom != bars.bottom
            ) {
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            }

            val visible = insets.isVisible(WindowInsetsCompat.Type.ime())
            val bottom = if (visible) insets.getInsets(WindowInsetsCompat.Type.ime()).bottom else 0
            if (keyboardIsVisible != visible || keyboardInsetBottomPx != bottom) {
                keyboardIsVisible = visible
                keyboardInsetBottomPx = bottom
                scheduleKeyboardLiftUpdate()
                // A hold-and-drag in the chat waits for the keyboard to finish
                // closing (the chat moves under the finger until then).
                selectionAutoScroller?.onKeyboardChanged(visible)
            }

            // We handle IME occlusion in JavaScript. Tell WebView that this inset
            // has been handled, avoiding modern WebView's second viewport resize.
            WindowInsetsCompat.Builder(insets)
                .setInsets(handledTypes, Insets.NONE)
                .setVisible(WindowInsetsCompat.Type.ime(), false)
                .build()
        }
        ViewCompat.requestApplyInsets(root)
    }

    private fun scheduleKeyboardLiftUpdate() {
        if (!::container.isInitialized) return
        // Coalesce IME and layout callbacks into at most one update per frame.
        if (!keyboardLiftUpdateScheduled) {
            keyboardLiftUpdateScheduled = true
            container.postOnAnimation(keyboardLiftUpdate)
        }
    }

    /** In screen coordinates so adjustPan's own window movement is not counted twice. */
    private fun getWindowScreenBottomPx(): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return windowManager.currentWindowMetrics.bounds.bottom
        }
        val size = Point()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealSize(size)
        return size.y
    }

    private fun pushKeyboardLiftToWebView() {
        if (!hasWebView || !webView.isAttachedToWindow ||
            !UrlValidator.isValid(webView.url) || webView.height <= 0
        ) return

        // Calculate only the part of the *currently positioned* WebView actually
        // hidden by the keyboard. This avoids blindly moving the bar by the full
        // IME height if Android has already panned the window upward.
        val location = IntArray(2)
        webView.getLocationOnScreen(location)
        val obscuredPx = if (keyboardIsVisible && settingsFragment == null) {
            val keyboardTop = getWindowScreenBottomPx() - keyboardInsetBottomPx
            (location[1] + webView.height - keyboardTop).coerceIn(0, webView.height)
        } else {
            0
        }
        // Avoid invoking JavaScript for every unrelated global layout pass.
        if (lastLiftTarget === webView && lastLiftOcclusion == obscuredPx &&
            lastLiftHeight == webView.height
        ) return
        lastLiftTarget = webView
        lastLiftOcclusion = obscuredPx
        lastLiftHeight = webView.height
        webView.evaluateJavascript(
            "window.__kiTavernKeyboardLift && " +
                "window.__kiTavernKeyboardLift.setOcclusion($obscuredPx, ${webView.height});",
            null
        )
    }

    private fun invalidateKeyboardLift() {
        lastLiftTarget = null
        lastLiftOcclusion = Int.MIN_VALUE
        lastLiftHeight = Int.MIN_VALUE
    }

    /** Injected only into normal HTTP(S) pages; nopage.html needs no keyboard code. */
    private fun installKeyboardLift(target: WebView) {
        if (!UrlValidator.isValid(target.url)) return
        val script = """
            (function () {
                if (window.__kiTavernKeyboardLift) return;
                var hiddenPx = 0;
                var viewHeightPx = 0;
                var adjustedElement = null;
                var adjustedScrollbar = null;
                var adjustedShell = null;
                var originalShellHeight = '';
                var originalShellMaxHeight = '';
                var naturalShellHeight = 0;
                var originalTranslate = '';
                var lastLift = 0;
                var scheduled = false;
                var popupRefreshScheduled = false;
                var composerResizeObserver = window.ResizeObserver ?
                    new ResizeObserver(schedule) : null;

                // SillyTavern's Options popup lives outside #sheld and is placed
                // by Popper. The Android IME doesn't resize this WebView, so
                // Popper otherwise keeps the old, keyboard-height position.
                function refreshAnchoredMenus() {
                    if (popupRefreshScheduled) return;
                    var options = document.getElementById('options');
                    var extensions = document.getElementById('extensionsMenu');
                    if ((!options || getComputedStyle(options).display === 'none') &&
                        (!extensions || getComputedStyle(extensions).display === 'none')) return;
                    popupRefreshScheduled = true;
                    requestAnimationFrame(function() {
                        popupRefreshScheduled = false;
                        window.dispatchEvent(new Event('resize'));
                    });
                }

                function reset() {
                    var changedShell = !!adjustedShell;
                    if (adjustedElement) {
                        adjustedElement.style.translate = originalTranslate;
                        if (composerResizeObserver) composerResizeObserver.unobserve(adjustedElement);
                    }
                    if (adjustedScrollbar) {
                        adjustedScrollbar.style.removeProperty('--kiTavernScrollbarBottomSpace');
                    }
                    if (adjustedShell) {
                        adjustedShell.style.height = originalShellHeight;
                        adjustedShell.style.maxHeight = originalShellMaxHeight;
                    }
                    adjustedElement = null;
                    adjustedScrollbar = null;
                    adjustedShell = null;
                    originalTranslate = '';
                    lastLift = 0;
                    if (changedShell) refreshAnchoredMenus();
                }

                // Fields outside the chat shell (prompt editors, settings,
                // popups) aren't moved by the shell resize below. The WebView
                // isn't resized for the keyboard, so Chromium would scroll the
                // caret down behind it. So the scroll box around the focused
                // field ends at the keyboard's top for now, its contents pinned
                // at their size first (fields that fill a panel must not be
                // squashed). Restored when the keyboard closes.
                var fittedEditors = [];
                var fittedKey = '';
                var fittedActive = null;
                function isTextEditor(el) {
                    if (!el || el.nodeType !== 1) return false;
                    if (el.tagName === 'TEXTAREA' || el.isContentEditable) return true;
                    return el.tagName === 'INPUT' &&
                        /^(text|search|url|email|password|number|tel)?$/i.test(el.type || '');
                }
                function remember(el, props) {
                    var entry = {el: el, values: {}};
                    for (var i = 0; i < props.length; i++) entry.values[props[i]] = el.style[props[i]];
                    fittedEditors.push(entry);
                }
                function clearEditorFit() {
                    for (var i = fittedEditors.length - 1; i >= 0; i--) {
                        var entry = fittedEditors[i];
                        for (var prop in entry.values) entry.el.style[prop] = entry.values[prop];
                    }
                    fittedEditors = [];
                    fittedKey = '';
                    fittedActive = null;
                }
                function fitInside(active, scroller, usableBottom) {
                    var sr = scroller.getBoundingClientRect();
                    var hidden = Math.ceil(sr.bottom - usableBottom);
                    if (sr.height <= 0 || hidden <= 0 || sr.top >= usableBottom - 48) return false;
                    // Measure everything before changing anything.
                    var chain = [];
                    for (var el = active; el && el !== scroller; el = el.parentElement) {
                        chain.push({el: el, height: parseFloat(getComputedStyle(el).height)});
                    }
                    var scrollerHeight = parseFloat(getComputedStyle(scroller).height);
                    var fieldHeight = active.getBoundingClientRect().height;
                    if (!(scrollerHeight > 0)) return false;
                    for (var i = 0; i < chain.length; i++) {
                        if (!(chain[i].height > 0)) continue;
                        remember(chain[i].el, ['minHeight', 'flexShrink']);
                        chain[i].el.style.minHeight = chain[i].height + 'px';
                        chain[i].el.style.flexShrink = '0';
                    }
                    remember(scroller, ['maxHeight']);
                    // Computed height follows box-sizing, as max-height does.
                    scroller.style.maxHeight = Math.max(48, Math.floor(scrollerHeight - hidden)) + 'px';
                    var after = scroller.getBoundingClientRect();
                    // A box anchored to the bottom (or centred) does not end
                    // above the keyboard this way; and the field must keep its size.
                    if (after.bottom > usableBottom + 1 ||
                        Math.abs(active.getBoundingClientRect().height - fieldHeight) > 1) {
                        clearEditorFit();
                        return false;
                    }
                    // If the tapped field is now mostly hidden, bring it up.
                    var ar = active.getBoundingClientRect();
                    if (usableBottom - ar.top < Math.min(ar.height, 120)) {
                        var desiredTop = Math.max(after.top + 8, usableBottom - ar.height - 8);
                        if (ar.top > desiredTop) scroller.scrollTop += Math.ceil(ar.top - desiredTop);
                    }
                    return true;
                }
                // Popup windows (SillyTavern's <dialog> popups, e.g. the expanded
                // editor) are centred, so a scroll box inside them cannot simply
                // be ended at the keyboard. Instead the window itself is limited
                // to the space above the keyboard and lifted into it; its text
                // box then gets shorter, like an ordinary keyboard resize.
                function fitDialog(dialog, usableBottom) {
                    var dr = dialog.getBoundingClientRect();
                    if (dr.height <= 0 || dr.bottom <= usableBottom) return;
                    var topGap = 4;
                    var available = Math.floor(usableBottom - topGap);
                    if (available < 80) return;
                    remember(dialog, ['maxHeight', 'translate']);
                    if (dr.height > available) {
                        var cs = getComputedStyle(dialog);
                        var frame = cs.boxSizing === 'border-box' ? 0 :
                            (parseFloat(cs.paddingTop) || 0) + (parseFloat(cs.paddingBottom) || 0) +
                            (parseFloat(cs.borderTopWidth) || 0) + (parseFloat(cs.borderBottomWidth) || 0);
                        dialog.style.maxHeight = Math.max(60, available - frame) + 'px';
                        dr = dialog.getBoundingClientRect();
                    }
                    var lift = Math.min(Math.ceil(dr.bottom - usableBottom),
                        Math.max(0, Math.floor(dr.top - topGap)));
                    if (lift > 0) dialog.style.translate = '0px ' + (-lift) + 'px';
                }
                // Where the caret line is on screen. For a textarea it is
                // measured with an invisible copy of its text up to the caret.
                function caretBox(field) {
                    var fr = field.getBoundingClientRect();
                    if (field.tagName !== 'TEXTAREA') return {top: fr.top, bottom: fr.bottom};
                    var end;
                    try { end = field.selectionEnd; } catch (_) { end = null; }
                    if (typeof end !== 'number') return null;
                    var cs = getComputedStyle(field);
                    var mirror = document.createElement('div');
                    ['boxSizing', 'paddingTop', 'paddingRight', 'paddingBottom', 'paddingLeft',
                     'borderTopWidth', 'borderRightWidth', 'borderBottomWidth', 'borderLeftWidth',
                     'borderTopStyle', 'borderRightStyle', 'borderBottomStyle', 'borderLeftStyle',
                     'fontFamily', 'fontSize', 'fontWeight', 'fontStyle', 'fontVariant',
                     'letterSpacing', 'lineHeight', 'textTransform', 'wordSpacing', 'textIndent',
                     'tabSize', 'wordBreak', 'overflowWrap'].forEach(function (prop) {
                        mirror.style[prop] = cs[prop];
                    });
                    mirror.style.position = 'absolute';
                    mirror.style.visibility = 'hidden';
                    mirror.style.left = '-10000px';
                    mirror.style.top = '0';
                    mirror.style.height = 'auto';
                    mirror.style.overflow = 'hidden';
                    mirror.style.whiteSpace = 'pre-wrap';
                    // The text wraps at the textarea's inner width (without its scrollbar).
                    mirror.style.boxSizing = 'content-box';
                    mirror.style.width = Math.max(1, field.clientWidth -
                        (parseFloat(cs.paddingLeft) || 0) - (parseFloat(cs.paddingRight) || 0)) + 'px';
                    mirror.textContent = field.value.slice(0, end);
                    var marker = document.createElement('span');
                    marker.textContent = '\u200b';
                    mirror.appendChild(marker);
                    document.body.appendChild(mirror);
                    var top = marker.offsetTop + (parseFloat(cs.borderTopWidth) || 0);
                    var height = marker.offsetHeight || parseFloat(cs.lineHeight) || 20;
                    mirror.remove();
                    return {top: fr.top + top - field.scrollTop,
                        bottom: fr.top + top + height - field.scrollTop};
                }
                // Bring the caret just above the keyboard: by scrolling the box
                // around the field first (keeps the text where it is), then the
                // field's own text if that is not enough.
                function revealCaret(field, scroller, usableBottom) {
                    var caret = caretBox(field);
                    if (!caret) return;
                    var limit = usableBottom - 8;
                    if (caret.bottom <= limit) return;
                    if (scroller) {
                        var room = scroller.scrollHeight - scroller.clientHeight - scroller.scrollTop;
                        var sr = scroller.getBoundingClientRect();
                        // Never push the caret above the top of the scroll box.
                        var step = Math.min(Math.ceil(caret.bottom - limit), room,
                            Math.max(0, Math.floor(caret.top - sr.top - 8)));
                        if (step > 0) {
                            scroller.scrollTop += step;
                            caret.top -= step;
                            caret.bottom -= step;
                        }
                    }
                    if (caret.bottom > limit && field.tagName === 'TEXTAREA') {
                        field.scrollTop += Math.ceil(caret.bottom - limit);
                    }
                }
                function scrollBoxWithin(field, outer) {
                    for (var el = field.parentElement; el; el = el.parentElement) {
                        if (el.scrollHeight > el.clientHeight + 1 &&
                            /(auto|scroll|overlay)/.test(getComputedStyle(el).overflowY)) return el;
                        if (el === outer || el === document.body) break;
                    }
                    return null;
                }
                function fitFocusedEditor(usableBottom) {
                    var active = document.activeElement;
                    var shell = document.getElementById('sheld');
                    if (!isTextEditor(active) || (shell && shell.contains(active))) {
                        clearEditorFit();
                        return;
                    }
                    var key = Math.round(usableBottom) + ':' + innerHeight;
                    if (fittedKey === key && fittedActive === active) return;
                    clearEditorFit();
                    var scroller = null;
                    var dialog = active.closest ? active.closest('dialog') : null;
                    if (dialog && dialog.open) {
                        fitDialog(dialog, usableBottom);
                        scroller = scrollBoxWithin(active, dialog);
                    } else {
                        // The nearest scroll box that runs under the keyboard is
                        // enough: the caret is kept inside it, so above the keyboard.
                        for (var el = active.parentElement; el && el !== document.body &&
                                el !== document.documentElement; el = el.parentElement) {
                            if (!/(auto|scroll|overlay)/.test(getComputedStyle(el).overflowY)) continue;
                            if (fitInside(active, el, usableBottom)) {
                                scroller = el;
                                break;
                            }
                        }
                    }
                    revealCaret(active, scroller, usableBottom);
                    fittedActive = active;
                    fittedKey = key;
                }

                function positionComposer() {
                    scheduled = false;
                    var input = document.getElementById('send_textarea');
                    var bar = document.getElementById('form_sheld') ||
                              document.getElementById('send_form');
                    // Keep the chat/composer lifted until the IME actually closes.
                    // Tapping Options blurs the textarea *before* Android finishes
                    // hiding the keyboard; resetting at blur makes the popup float.
                    if (!bar || !bar.isConnected || hiddenPx <= 0 ||
                        viewHeightPx <= 0) {
                        clearEditorFit();
                        reset();
                        return;
                    }

                    // Convert measured Android screen pixels to page CSS pixels.
                    // Using the actual WebView height accounts for the page's scale.
                    var pageHeight = window.innerHeight;
                    var hiddenCss = hiddenPx * (pageHeight / viewHeightPx);
                    var usableBottom = pageHeight - hiddenCss;
                    if (window.visualViewport) {
                        usableBottom = Math.min(usableBottom,
                            window.visualViewport.offsetTop + window.visualViewport.height);
                    }
                    usableBottom -= 10; // small gap above the keyboard
                    fitFocusedEditor(usableBottom);

                    // SillyTavern's chat and composer are flex children of #sheld.
                    // Shrinking their parent makes BOTH fit above the keyboard,
                    // instead of moving only the composer and scrollbar thumb.
                    var chat = document.getElementById('chat');
                    var shell = document.getElementById('sheld');
                    if (chat && shell && shell.contains(chat) && shell.contains(bar)) {
                        if (adjustedShell !== shell) {
                            reset();
                            adjustedShell = shell;
                            originalShellHeight = shell.style.height;
                            originalShellMaxHeight = shell.style.maxHeight;
                            naturalShellHeight = shell.getBoundingClientRect().height;
                        }
                        var availableHeight = Math.max(100, Math.floor(
                            usableBottom - shell.getBoundingClientRect().top));
                        var nextHeight = Math.min(naturalShellHeight, availableHeight) + 'px';
                        if (shell.style.height !== nextHeight || shell.style.maxHeight !== nextHeight) {
                            var atBottom = chat.scrollHeight - chat.clientHeight - chat.scrollTop < 32;
                            shell.style.height = nextHeight;
                            shell.style.maxHeight = nextHeight;
                            if (atBottom) chat.scrollTop = chat.scrollHeight;
                            refreshAnchoredMenus();
                        }
                        return;
                    }
                    if (adjustedShell) reset();

                    // Fallback for pages without SillyTavern's flex chat container.
                    if (adjustedElement !== bar) {
                        reset();
                        adjustedElement = bar;
                        originalTranslate = bar.style.translate || '';
                        if (composerResizeObserver) composerResizeObserver.observe(bar);
                    }

                    // getBoundingClientRect includes our previous lift. Add it back
                    // before computing the next lift so repeated events don't drift.
                    var naturalBottom = bar.getBoundingClientRect().bottom + lastLift;
                    var lift = Math.max(0, Math.ceil(naturalBottom - usableBottom));
                    lift = Math.min(lift, Math.max(0, pageHeight - 64));
                    if (lift !== lastLift) {
                        lastLift = lift;
                        bar.style.translate = lift > 0 ? ('0px -' + lift + 'px') : originalTranslate;
                    }

                    // The keyboard overlays the WebView, so the chat's scrollbar
                    // still extends behind it and behind the lifted composer.
                    // Shorten only the scrollbar track, not the chat layout.
                    if (adjustedScrollbar && adjustedScrollbar !== chat) {
                        adjustedScrollbar.style.removeProperty('--kiTavernScrollbarBottomSpace');
                    }
                    adjustedScrollbar = chat;
                    if (chat) {
                        var chatRect = chat.getBoundingClientRect();
                        var visibleBottom = Math.min(usableBottom,
                            bar.getBoundingClientRect().top - 4);
                        var blocked = Math.max(0, Math.min(chatRect.height - 24,
                            Math.ceil(chatRect.bottom - visibleBottom)));
                        chat.style.setProperty('--kiTavernScrollbarBottomSpace', blocked + 'px');
                    }
                }

                function schedule() {
                    if (scheduled) return;
                    scheduled = true;
                    window.requestAnimationFrame(function () {
                        positionComposer();
                        // The keyboard's edge or the chat's height may just have
                        // changed (e.g. the keyboard closing because a long-press
                        // in the chat took focus out of the chat box): have the
                        // selection code re-measure its area straight away.
                        if (window.__kiTavernSelectionReport) window.__kiTavernSelectionReport();
                    });
                }

                window.__kiTavernKeyboardLift = {
                    setOcclusion: function (pixels, height) {
                        hiddenPx = Math.max(0, Number(pixels) || 0);
                        viewHeightPx = Math.max(0, Number(height) || 0);
                        schedule();
                    },
                    // CSS y of the keyboard's top edge (innerHeight when hidden),
                    // used to keep selection handles above the keyboard.
                    visibleBottom: function () {
                        var pageHeight = window.innerHeight;
                        if (hiddenPx <= 0 || viewHeightPx <= 0) return pageHeight;
                        var bottom = pageHeight - hiddenPx * (pageHeight / viewHeightPx);
                        if (window.visualViewport) {
                            bottom = Math.min(bottom,
                                window.visualViewport.offsetTop + window.visualViewport.height);
                        }
                        return Math.max(0, bottom - 4);
                    }
                };
                document.addEventListener('focusin', schedule, true);
                document.addEventListener('focusout', function () { setTimeout(schedule, 0); }, true);
                window.addEventListener('resize', schedule);
                if (window.visualViewport) {
                    window.visualViewport.addEventListener('resize', schedule);
                    window.visualViewport.addEventListener('scroll', schedule);
                }
            })();
        """.trimIndent()
        target.evaluateJavascript(script) { _ ->
            if (hasWebView && webView === target) scheduleKeyboardLiftUpdate()
        }
    }

    /** Applies runtime preferences without navigating/reloading the WebView. */
    private fun applyRuntimeSettings() {
        val wantedOrientation = when (KioskPrefs.getOrientation(this)) {
            "landscape" -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            "portrait" -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            else -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        if (requestedOrientation != wantedOrientation) requestedOrientation = wantedOrientation

        updateKeyboardStartupMode()
        for (tab in tabs) {
            updateChatFocusPolicy(tab.view)
            installBusyWatcher(tab.view)
        }

        if (KioskPrefs.getScreenOn(this)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // Whether origin is the top-level page shown in this tab (not an embedded frame).
    private fun isPageOrigin(view: WebView?, origin: Uri): Boolean {
        if (view == null || tabOf(view) !in tabs) return false
        val page = Uri.parse(view.url ?: return false)
        val firstScheme = page.scheme?.lowercase() ?: return false
        if (firstScheme != "http" && firstScheme != "https") return false
        if (!firstScheme.equals(origin.scheme, ignoreCase = true) ||
            !page.host.equals(origin.host, ignoreCase = true)
        ) return false
        fun effectivePort(uri: Uri): Int = when {
            uri.port >= 0 -> uri.port
            uri.scheme.equals("https", ignoreCase = true) -> 443
            else -> 80
        }
        return effectivePort(page) == effectivePort(origin)
    }

    private fun requiredAndroidMediaPermissions(request: PermissionRequest): List<String> =
        request.resources.mapNotNull { resource ->
            when (resource) {
                PermissionRequest.RESOURCE_VIDEO_CAPTURE -> Manifest.permission.CAMERA
                PermissionRequest.RESOURCE_AUDIO_CAPTURE -> Manifest.permission.RECORD_AUDIO
                else -> null
            }
        }.distinct()

    private fun completePendingWebPermission() {
        val request = pendingWebPermission ?: return
        val view = pendingWebPermissionView
        pendingWebPermission = null
        pendingWebPermissionView = null
        if (!isPageOrigin(view, request.origin)) {
            request.deny()
            return
        }
        val allowed = request.resources.filter { resource ->
            val permission = when (resource) {
                PermissionRequest.RESOURCE_VIDEO_CAPTURE -> Manifest.permission.CAMERA
                PermissionRequest.RESOURCE_AUDIO_CAPTURE -> Manifest.permission.RECORD_AUDIO
                else -> null
            }
            permission != null && ContextCompat.checkSelfPermission(this, permission) ==
                PackageManager.PERMISSION_GRANTED
        }
        if (allowed.isEmpty()) request.deny() else request.grant(allowed.toTypedArray())
    }

    private fun requestPermissionsIfNeeded() {
        val permissions = mutableListOf<String>()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            permissions += Manifest.permission.POST_NOTIFICATIONS
        }
        // Request camera/microphone only if a webpage actually asks for them.
        // This avoids prompts and system work on an ordinary kiosk launch.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            permissions += Manifest.permission.WRITE_EXTERNAL_STORAGE
        }

        if (permissions.isNotEmpty()) requestPermissionLauncher.launch(permissions.toTypedArray())
    }

    private fun setupWebView(savedInstanceState: Bundle?) {
        applyRuntimeSettings()
        val forceReload = intent?.getBooleanExtra(EXTRA_RELOAD, false) == true
        val retained = webViewHandoff.browser as? RetainedTabs ?: takeParkedTabs()
        webViewHandoff.browser = null

        // A configuration/recreation hand-off, or tabs parked after a swipe-away:
        // keep the same WebViews and their live DOM/JS heaps. An explicit
        // EXTRA_RELOAD still reloads the tab on screen.
        if (retained != null) {
            retainedDownloadBridge = retained.downloads
            // Only the front tab is kept when multiple tabs are off.
            if (!KioskPrefs.getMultipleTabs(this)) {
                for (tab in retained.tabs.toList()) {
                    if (tab !== retained.active) {
                        retained.tabs.remove(tab)
                        destroyTab(tab)
                    }
                }
            }
            for (tab in retained.tabs) {
                // Rebind its clients to this Activity (the old one is gone).
                createConfiguredWebView(tab.view)
                tab.mainFrameLoading = tab.view.progress < 100
                tab.noPageAssetPageFinished = !tab.mainFrameLoading && isNoPageAssetUrl(tab.view.url)
                tabs.add(tab)
                addTabView(tab)
            }
            showTab(retained.active)
            for (tab in tabs) {
                val view = tab.view
                // A retained WebView may never fire onPageFinished again.
                view.post { installPageScripts(view) }
                view.postDelayed({ replaceAndroidErrorPage(view) }, 500L)
            }
            if (forceReload) {
                activeTab.noPageAssetPageFinished = false
                webView.loadUrl(KioskPrefs.getUrl(this))
            }
            intent?.removeExtra(EXTRA_RELOAD)
            updateNoPagePinger()
            return
        }

        val first = newTab()
        tabs.add(first)
        addTabView(first)
        showTab(first)
        webView.post { installPageScripts(first.view) }

        val previousWebViewState = savedInstanceState?.getBundle(STATE_WEBVIEW)
        val restoredHistory = if (!forceReload && previousWebViewState != null) {
            try {
                webView.restoreState(previousWebViewState)
            } catch (e: Exception) {
                Log.w(TAG, "WebView navigation state could not be restored", e)
                null
            }
        } else {
            null
        }

        when {
            forceReload -> webView.loadUrl(KioskPrefs.getUrl(this))
            restoredHistory == null || webView.url.isNullOrBlank() -> {
                val savedUrl = savedInstanceState?.getString(STATE_LAST_URL)
                    ?.takeIf { UrlValidator.isValid(it) || isNoPageAssetUrl(it) }
                // Only navigate if WebView state restoration failed. Normal Activity
                // resume/return-to-app paths never reload the current SillyTavern page.
                webView.loadUrl(savedUrl ?: KioskPrefs.getUrl(this))
            }
            else -> {
                Log.d(TAG, "Restored WebView back/forward state at ${webView.url}")
                // Saved history can bring back Android's own error page.
                val restored = webView
                restored.postDelayed({ replaceAndroidErrorPage(restored) }, 500L)
            }
        }

        // Restoring history may not produce another onPageFinished() callback.
        // Resume checking if the local fallback is already fully displayed.
        if (!forceReload && restoredHistory != null &&
            isNoPageAssetUrl(webView.url) && webView.progress >= 100
        ) {
            activeTab.mainFrameLoading = false
            activeTab.noPageAssetPageFinished = true
        }

        // Do not let a one-shot explicit reload extra cause another reload on recreation.
        intent?.removeExtra(EXTRA_RELOAD)
        updateNoPagePinger()
    }

    // The page scripts the app adds (keyboard lift, chat box focus, scroll bar
    // drag, selection assist, request watcher). Each skips pages that aren't
    // SillyTavern.
    private fun installPageScripts(view: WebView) {
        installKeyboardLift(view)
        updateChatFocusPolicy(view)
        installScrollbarDrag(view)
        installSelectionScript(view)
        installBusyWatcher(view)
    }

    /** A new tab with a fresh WebView (nothing loaded yet). */
    private fun newTab(): PageTab {
        val view = createConfiguredWebView()
        val tab = PageTab(view, SillyTavernSelectionAutoScroller(view))
        view.setTag(R.id.kitavern_page_tab, tab)
        return tab
    }

    // Adds a tab's WebView to the screen, hidden until showTab.
    private fun addTabView(tab: PageTab) {
        (tab.view.parent as? ViewGroup)?.removeView(tab.view)
        tab.selectionAutoScroller.isActiveTab = false
        tab.view.visibility = View.INVISIBLE
        container.addView(
            tab.view,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
    }

    /**
     * Puts this tab on screen. The other tabs stay attached and keep running,
     * just hidden, as a page does while the app is in the background.
     */
    private fun showTab(tab: PageTab) {
        val previous = if (hasWebView) activeTab else null
        if (previous === tab && tab.view.visibility == View.VISIBLE) return
        // (A tab whose renderer died is already out of the list.)
        if (previous != null && previous !== tab && previous in tabs) {
            findOnPageBar?.dismiss()
            previous.selectionAutoScroller.isActiveTab = false
            // The keyboard belonged to the page being hidden.
            if (keyboardIsVisible) {
                getSystemService(InputMethodManager::class.java)
                    ?.hideSoftInputFromWindow(previous.view.windowToken, 0)
            }
            previous.view.clearFocus()
            previous.view.evaluateJavascript(
                "window.__kiTavernKeyboardLift && " +
                    "window.__kiTavernKeyboardLift.setOcclusion(0, ${previous.view.height});", null
            )
            previous.view.visibility = View.INVISIBLE
            // Only the tab on screen hears about keyboard changes, so the one
            // being hidden would go on thinking the keyboard is up.
            previous.selectionAutoScroller.onKeyboardChanged(false)
        }
        activeTab = tab
        tab.selectionAutoScroller.onKeyboardChanged(keyboardIsVisible)
        tab.selectionAutoScroller.isActiveTab = true
        tab.view.visibility = View.VISIBLE
        invalidateKeyboardLift()
        scheduleKeyboardLiftUpdate()
        updateNoPagePinger()
    }

    // Closes a tab for good (never the last one; see closeTab).
    private fun destroyTab(tab: PageTab) {
        tab.selectionAutoScroller.close()
        blobBridgeOf(tab.view)?.close()
        busyBridgeOf(tab.view)?.close()
        try {
            tab.view.stopLoading()
            (tab.view.parent as? ViewGroup)?.removeView(tab.view)
            // Break native callback references before releasing the renderer.
            tab.view.webChromeClient = null
            tab.view.webViewClient = WebViewClient()
            tab.view.destroy()
        } catch (e: Exception) {
            Log.w(TAG, "Tab cleanup failed", e)
        }
    }

    // ---- Tabs (settings: "Enable multiple tabs") ---------------------------

    private fun tabInfos(): List<SettingsFragment.TabInfo> =
        tabs.map { SettingsFragment.TabInfo(it.id, it.title, hasWebView && it === activeTab) }

    /** A new tab with the SillyTavern URL, switched to straight away. */
    private fun openNewTab() {
        if (!KioskPrefs.getMultipleTabs(this) || tabs.size >= MAX_TABS || !hasWebView) return
        val tab = newTab()
        tabs.add(tab)
        addTabView(tab)
        tab.view.loadUrl(KioskPrefs.getUrl(this))
        showTab(tab)
        closeSettings()
    }

    private fun switchToTab(id: Int) {
        val tab = tabs.firstOrNull { it.id == id } ?: return
        showTab(tab)
        closeSettings()
    }

    // There is always at least one tab: the last one can't be closed.
    private fun closeTab(id: Int) {
        val tab = tabs.firstOrNull { it.id == id } ?: return
        if (tabs.size <= 1) return
        if (tab === activeTab) {
            val index = tabs.indexOf(tab)
            showTab(tabs.getOrNull(index + 1) ?: tabs[index - 1])
        }
        tabs.remove(tab)
        destroyTab(tab)
        settingsFragment?.refreshTabs()
    }

    // "Enable multiple tabs" turned off: only the tab on screen stays.
    private fun closeOtherTabs() {
        if (!hasWebView) return
        for (tab in tabs.toList()) {
            if (tab !== activeTab) {
                tabs.remove(tab)
                destroyTab(tab)
            }
        }
        settingsFragment?.refreshTabs()
    }

    /**
     * Names each tab after its character (or group) and chat, read from
     * SillyTavern, then updates the tabs list in settings.
     */
    private fun refreshTabTitles() {
        for (tab in tabs) {
            val url = tab.view.url
            when {
                isNoPageAssetUrl(url) -> tab.title = "No connection"
                !UrlValidator.isValid(url) -> tab.title = "SillyTavern"
                else -> tab.view.evaluateJavascript(TAB_TITLE_SCRIPT) { result ->
                    tab.title = tabTitleFrom(result)
                    settingsFragment?.refreshTabs()
                }
            }
        }
        settingsFragment?.refreshTabs()
    }

    private fun tabTitleFrom(result: String?): String {
        val info = try { JSONObject(result ?: "") } catch (_: Exception) { null }
            ?: return "SillyTavern"
        val name = info.optString("name").trim()
        var chat = info.optString("chat").trim()
        // Chat files are usually named "<character> - <date>": skip the repeat.
        if (name.isNotEmpty() && chat.startsWith("$name - ")) chat = chat.removePrefix("$name - ").trim()
        return when {
            name.isNotEmpty() && chat.isNotEmpty() -> "$name – $chat"
            name.isNotEmpty() -> name
            chat.isNotEmpty() -> chat
            else -> "SillyTavern"
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createConfiguredWebView(existing: WebView? = null): WebView {
        // A mutable context prevents our explicitly retained WebView from pinning an
        // obsolete Activity after configuration/theme recreation.
        val view = existing ?: FindOnPageWebView(MutableContextWrapper(this))
        (view.context as? MutableContextWrapper)?.baseContext = this
        // Rebind after Activity recreation: the retained WebView must not keep
        // a callback referencing the previous Activity instance.
        (view as? FindOnPageWebView)?.onFindOnPageRequested = { selectedText ->
            if (!isFinishing && !isDestroyed) {
                val findBar = findOnPageBar ?: FindOnPageBar(this).also { findOnPageBar = it }
                findBar.show(view, selectedText)
            }
        }
        view.setBackgroundColor(Color.parseColor("#1a1a2e"))
        // Disable Android's overscroll edge glow; the thumb highlight is CSS-only.
        view.overScrollMode = android.view.View.OVER_SCROLL_NEVER

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // Keep the renderer at important priority even when this WebView is not visible.
            // This reduces (but cannot eliminate) renderer process reclamation.
            view.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
        }

        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            enableWebSqlOnOlderWebViews()
            builtInZoomControls = true
            displayZoomControls = false
            useWideViewPort = true
            loadWithOverviewMode = true
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            allowFileAccess = true
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = false
            // Handle target=_blank and user-initiated window.open links externally.
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = false
        }

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(view, true)
        // Kept with the WebView, so its downloads stay its own after a theme
        // change, rotation or swipe-away.
        if (blobBridgeOf(view) == null) {
            val bridge = BlobPageBridge(blobDownloader)
            view.setTag(R.id.kitavern_blob_bridge, bridge)
            view.addJavascriptInterface(bridge, "KiTavernBlobDownloader")
        }
        if (busyBridgeOf(view) == null) {
            val bridge = BusyPageBridge()
            view.setTag(R.id.kitavern_busy_bridge, bridge)
            view.addJavascriptInterface(bridge, "KiTavernBusy")
        }
        // Reuse the bridge with retained WebViews (rotation does not re-inject
        // JavaScript interfaces into an already-loaded page).
        val scrollbarBridge = (view.tag as? ScrollbarTouchBridge)
            ?: ScrollbarTouchBridge().also {
                view.tag = it
                view.addJavascriptInterface(it, "KiTavernScrollbarTouch")
            }

        // Chromium keeps its own text selection and markers. Intercepted here:
        // the scroll bar thumb drag, and the hold-and-drag moves the selection
        // assist takes over. Everything else goes straight to the WebView.
        var nativeScrollbarTouch = false
        var nativeScrollbarPointerId = -1
        var nativeScrollbarY = 0f
        var nativeScrollbarScope = ""
        var nativeScrollbarFrameQueued = false
        // Keep no more than one move pending on the UI thread. Renderer messages
        // for 120Hz touch screens must not accumulate faster than paint frames.
        val nativeScrollbarMoveFrame = object : Runnable {
            override fun run() {
                nativeScrollbarFrameQueued = false
                if (nativeScrollbarTouch) {
                    view.evaluateJavascript(
                        "window.__kiTavernScrollbarNative && " +
                            "window.__kiTavernScrollbarNative.move($nativeScrollbarY);", null
                    )
                }
            }
        }
        fun nativeScrollbarEnd(cancel: Boolean) {
            if (!nativeScrollbarTouch) return
            nativeScrollbarTouch = false
            nativeScrollbarPointerId = -1
            nativeScrollbarFrameQueued = false
            view.removeCallbacks(nativeScrollbarMoveFrame)
            view.evaluateJavascript(
                "window.__kiTavernScrollbarNative && " +
                    "window.__kiTavernScrollbarNative.end(${if (cancel) "true" else "false"},$nativeScrollbarY);",
                null
            )
        }
        // A press in the scroll bar itself, but well away from the thumb.
        // Swallowed whole, so Chromium can't start its own (uncoloured, stiff)
        // drag or page jump from there.
        var scrollbarSwallow = false
        // ACTION_DOWN on the scroll bar: THUMB starts our (blue) drag, STRIP is
        // swallowed, null is anything else (goes to the page as normal).
        fun thumbPress(event: MotionEvent): Pair<ScrollbarTouchBridge.Bounds, Boolean>? {
            if (!UrlValidator.isValid(view.url) || view.width <= 0 || view.height <= 0) return null
            val b = scrollbarBridge.bounds ?: return null
            val x = event.x * b.viewportWidth / view.width
            val y = event.y * b.viewportHeight / view.height
            // On the thumb (b.top..b.bottom already include its tolerance),
            // anywhere from the grab zone's left edge to the screen's right edge.
            if (x >= b.right - SCROLLBAR_GRAB_WIDTH && y >= b.top && y <= b.bottom) return b to true
            val inBar = x >= b.right - b.barWidth - 2f && x <= b.right + 3f &&
                y >= b.trackTop && y <= b.trackBottom
            if (!inBar) return null
            // In the bar itself and close to the thumb: still grabs it.
            if (y >= b.top - SCROLLBAR_THUMB_SLACK && y <= b.bottom + SCROLLBAR_THUMB_SLACK) return b to true
            return b to false
        }
        view.setOnTouchListener { _, event ->
            // Intercept at the Android View boundary *before* Chromium can claim
            // the native scrollbar drag on the compositor. Otherwise it may
            // move without our blue pressed state and race the JS scroll guard.
            if (nativeScrollbarTouch) {
                when (event.actionMasked) {
                    MotionEvent.ACTION_MOVE -> {
                        if (event.pointerCount != 1 ||
                            event.getPointerId(0) != nativeScrollbarPointerId) {
                            nativeScrollbarEnd(true)
                        } else {
                            val geometry = scrollbarBridge.bounds
                            if (geometry != null) {
                                nativeScrollbarY = event.y * geometry.viewportHeight / view.height
                                if (!nativeScrollbarFrameQueued) {
                                    nativeScrollbarFrameQueued = true
                                    view.postOnAnimation(nativeScrollbarMoveFrame)
                                }
                            }
                        }
                    }
                    MotionEvent.ACTION_UP -> {
                        val geometry = scrollbarBridge.bounds
                        if (geometry != null && view.height > 0)
                            nativeScrollbarY = event.y * geometry.viewportHeight / view.height
                        nativeScrollbarEnd(false)
                    }
                    MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> nativeScrollbarEnd(true)
                }
                return@setOnTouchListener true
            }
            if (scrollbarSwallow) {
                if (event.actionMasked == MotionEvent.ACTION_UP ||
                    event.actionMasked == MotionEvent.ACTION_CANCEL) scrollbarSwallow = false
                return@setOnTouchListener true
            }
            if (event.actionMasked == MotionEvent.ACTION_DOWN && event.pointerCount == 1) {
                val press = thumbPress(event)
                if (press != null && !press.second) {
                    scrollbarSwallow = true
                    view.flingScroll(0, 0)
                    return@setOnTouchListener true
                }
                val hit = press?.first
                if (hit != null) {
                    nativeScrollbarTouch = true
                    nativeScrollbarPointerId = event.getPointerId(0)
                    nativeScrollbarScope = hit.scope
                    nativeScrollbarY = event.y * hit.viewportHeight / view.height
                    val x = event.x * hit.viewportWidth / view.width
                    // Zero velocity cancels an in-flight WebView fling at the
                    // Android boundary, before the dedicated drag takes control.
                    view.flingScroll(0, 0)
                    view.evaluateJavascript(
                        "window.__kiTavernScrollbarNative && " +
                            "window.__kiTavernScrollbarNative.down($x,$nativeScrollbarY,'$nativeScrollbarScope');",
                        null
                    )
                    return@setOnTouchListener true
                }
            }
            // Hold-and-drag selection: true for events the selection assist
            // takes over (held back, or forwarded with a clamped position).
            val assist = tabOf(view)?.selectionAutoScroller
            val forwarded = assist?.onWebViewTouch(event) == true
            if (event.actionMasked == MotionEvent.ACTION_UP ||
                event.actionMasked == MotionEvent.ACTION_CANCEL) {
                // Selection handles appear when a long press lifts.
                assist?.onWebViewTouchEnded()
            }
            forwarded // Otherwise WebView/Chromium owns selection, editing and scrolling.
        }

        view.webViewClient = object : WebViewClient() {
            /**
             * Runs on a background thread, before a page is requested. If the
             * server definitely refuses or cannot be reached, answer with a
             * blank page in the "No Connection" colours and switch to
             * nopage.html, so Android's own error page is never drawn (no
             * flicker, and it can never get stuck on screen). A slow server
             * is left to load normally.
             */
            override fun shouldInterceptRequest(
                view: WebView?, request: WebResourceRequest?
            ): WebResourceResponse? {
                if (view == null || request == null || !request.isForMainFrame ||
                    !request.method.equals("GET", ignoreCase = true)) return null
                val tab = tabOf(view) ?: return null
                val url = request.url
                tab.lastMainFrameRequestUrl = url.toString()
                val scheme = url.scheme?.lowercase()
                if (scheme != "http" && scheme != "https") return null
                val host = url.host ?: return null
                // A server on this phone works offline and answers instantly; a
                // hosted one needs the phone online and gets more time to answer.
                val onPhone = isOnThisPhone(host)
                val error = when {
                    // The phone's own Wi-Fi address, but Wi-Fi is now off: it no
                    // longer exists, so nothing can answer on it.
                    !onPhone && wasOwnAddress(host) -> "net::ERR_KT_OWN_ADDRESS_OFFLINE"
                    !onPhone && !phoneHasNetwork() -> "net::ERR_INTERNET_DISCONNECTED"
                    // Through a proxy, a direct check says nothing: let Android load.
                    !onPhone && systemProxyInUse() -> null
                    else -> quickConnectFailure(host, effectivePort(url),
                        timeoutMs = if (onPhone) 1_500 else 5_000,
                        timeoutMeansDown = !onPhone)
                } ?: return null
                val failedUrl = url.toString()
                tab.interceptedNoPageUrl = failedUrl
                Log.i(TAG, "Server unreachable ($error) for $failedUrl; showing No Connection page")
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) showNoPage(view, failedUrl, error, force = true)
                }
                return WebResourceResponse(
                    "text/html", "utf-8", 200, "OK",
                    mapOf("Cache-Control" to "no-store"),
                    ByteArrayInputStream(BLANK_NO_PAGE_HTML.toByteArray(Charsets.UTF_8))
                )
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val navigation = request ?: return false
                val requestedUrl = navigation.url.toString()

                if (requestedUrl.startsWith("blob:")) {
                    handleBlobDownload(view, requestedUrl)
                    return true
                }

                if (requestedUrl.startsWith("data:")) {
                    handleDataUrlDownload(requestedUrl)
                    return true
                }

                // Internal SillyTavern links stay in this WebView. Web links to other
                // origins leave the app; never replace the active chat with a web page.
                if (navigation.isForMainFrame && ExternalBrowserLauncher.isExternalWebLink(
                        this@MainActivity, navigation.url
                    )) {
                    ExternalBrowserLauncher.open(this@MainActivity, navigation.url)
                    return true
                }

                return false
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                val tab = tabOf(view)
                if (tab != null && hasWebView && tab === activeTab) {
                    findOnPageBar?.dismiss()
                    invalidateKeyboardLift()
                }
                tab?.selectionAutoScroller?.onNavigationStarted()
                scrollbarBridge.bounds = null
                super.onPageStarted(view, url, favicon)
                WakeLockKeeper.noteActivity()
                if (view != null) {
                    cancelDownloadsOfLeftPage(view)
                    forgetRequestsOfLeftPage(view)
                }
                if (tab != null) {
                    // Only ping when the local fallback has fully loaded and is idle.
                    tab.mainFrameLoading = true
                    tab.recoveryNavigationPending = false
                    tab.noPageAssetPageFinished = false
                    if (isNoPageAssetUrl(url)) {
                        tab.noPageRedirectPending = false
                        tab.interceptedNoPageUrl = null
                        tab.workingPageShown = false
                        tab.lastPingStatusShown = Int.MIN_VALUE
                    }
                }
                updateNoPagePinger()
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                WakeLockKeeper.noteActivity()
                if (view != null) {
                    cancelDownloadsOfLeftPage(view)
                    forgetRequestsOfLeftPage(view)
                    injectBlobInterceptor(view)
                    installPageScripts(view)
                    installDebugHeartbeat(view)
                }
                tabOf(view)?.let { tab ->
                    tab.mainFrameLoading = false
                    tab.recoveryNavigationPending = false
                    tab.noPageAssetPageFinished = isNoPageAssetUrl(url ?: view?.url)
                    if (UrlValidator.isValid(view?.url)) tab.pageFinishedAt = SystemClock.uptimeMillis()
                }
                updateNoPagePinger()
                if (view != null) {
                    // A page that just failed to load has finished as Android's
                    // own error page: replace it, even if a redirect was tried.
                    if (!replaceRecentErrorPage(view)) replaceAndroidErrorPage(view)
                    noteWorkingPage(view)
                    if (isNoPageAssetUrl(view.url)) uncoverWhenDrawn(view)
                    httpLogin.onPageFinished(view.url)
                }
            }

            // The server asks for a username and password before showing
            // anything: log in with a saved login, or ask (see HttpLoginPrompt).
            override fun onReceivedHttpAuthRequest(
                view: WebView?, handler: HttpAuthHandler?, host: String?, realm: String?
            ) {
                // No screen to ask on (the page is parked or being handed over).
                if (view == null || handler == null || host.isNullOrBlank() || isDestroyed) {
                    handler?.cancel()
                    return
                }
                httpLogin.onAuthRequest(view, handler, host)
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                // A single failed file must not replace the page with nopage.html,
                // but if the server itself went down while the page was loading,
                // the page is broken: confirm that, then show nopage.html.
                if (request?.isForMainFrame != true) {
                    if (view != null && request != null) {
                        checkServerAfterResourceFailure(view, request.url,
                            error?.description?.toString())
                    }
                    return
                }

                val tab = tabOf(view) ?: return
                val failedUrl = request.url.toString()
                val errorText = error?.description?.toString()
                // Already switching to the "No Connection" page for a certificate
                // error on this page: keep that (more useful) message.
                val certUrl = tab.lastCertErrorUrl
                if (certUrl != null && sameUrl(certUrl, failedUrl) &&
                    SystemClock.uptimeMillis() - tab.lastCertErrorAt < 3_000L) return
                tab.lastMainFrameErrorUrl = failedUrl
                tab.lastMainFrameErrorText = errorText
                tab.lastMainFrameErrorAt = SystemClock.uptimeMillis()
                if (view != null) {
                    coverErrorPage(view)
                    showNoPage(view, failedUrl, errorText)
                    // Safety net: if Android's error page still won the race,
                    // replace it shortly after.
                    view.postDelayed({ replaceRecentErrorPage(view) }, 800L)
                }
            }

            // Hosted servers: while SillyTavern is starting, stopping or cut off
            // behind a proxy (Cloudflare, nginx...), the proxy answers with its
            // own error page (502/503/504, Cloudflare 520-524 and 530). Show the
            // "No Connection" page instead, which explains it and loads
            // SillyTavern once it answers properly.
            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?
            ) {
                super.onReceivedHttpError(view, request, errorResponse)
                if (view == null || request?.isForMainFrame != true) return
                val status = errorResponse?.statusCode ?: return
                if (status == 401) httpLogin.onPageUnauthorized()
                if (isProxyNotReady(status)) {
                    coverErrorPage(view)
                    showNoPage(view, request.url.toString(), "HTTP $status")
                }
            }

            /**
             * The server's security certificate isn't trusted (self-signed,
             * expired, wrong address...). The connection is always refused, as
             * Android does by default; never bypassed. If it was the page
             * itself, show the "No Connection" page saying why. It reloads by
             * itself once the certificate is valid.
             */
            override fun onReceivedSslError(
                view: WebView?, handler: SslErrorHandler?, error: SslError?
            ) {
                handler?.cancel()
                if (view == null || error == null) return
                val tab = tabOf(view) ?: return
                val failedUrl = error.url ?: return
                val isPage = tab.lastMainFrameRequestUrl?.let { sameUrl(it, failedUrl) } == true ||
                    view.url?.let { sameUrl(it, failedUrl) } == true
                if (!isPage) return // one file of the page: just blocked
                val code = when (error.primaryError) {
                    SslError.SSL_UNTRUSTED -> "net::ERR_CERT_AUTHORITY_INVALID"
                    SslError.SSL_IDMISMATCH -> "net::ERR_CERT_COMMON_NAME_INVALID"
                    SslError.SSL_EXPIRED, SslError.SSL_NOTYETVALID,
                    SslError.SSL_DATE_INVALID -> "net::ERR_CERT_DATE_INVALID"
                    else -> "net::ERR_CERT_INVALID"
                }
                val now = SystemClock.uptimeMillis()
                // Failed again straight after reloading: the app's check and the
                // page disagree about this certificate, so don't keep reloading.
                val previous = tab.lastCertErrorUrl
                if (previous != null && sameUrl(previous, failedUrl) &&
                    now - tab.lastCertErrorAt < 10_000L) {
                    tab.certRecoveryPausedUntil = now + 30_000L
                }
                tab.lastCertErrorUrl = failedUrl
                tab.lastCertErrorAt = now
                tab.lastMainFrameErrorUrl = failedUrl
                tab.lastMainFrameErrorText = code
                tab.lastMainFrameErrorAt = now
                Log.i(TAG, "Certificate error ($code) for $failedUrl; showing No Connection page")
                showNoPage(view, failedUrl, code, force = true)
            }

            override fun onRenderProcessGone(
                view: WebView,
                detail: RenderProcessGoneDetail
            ): Boolean {
                Log.e(TAG, "WebView renderer exited; didCrash=${detail.didCrash()}")
                recoverWebViewAfterRendererExit(view)
                // Returning true says that this Activity handled the dead WebView.
                return true
            }
        }

        view.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(
                view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?
            ): Boolean {
                // Accept only user-triggered popups. SillyTavern's own page stays put.
                if (!isUserGesture || resultMsg == null) return false
                val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
                val child = WebView(this@MainActivity)
                var handedOff = false
                val mainHandler = Handler(Looper.getMainLooper())

                fun closeChild() {
                    mainHandler.post {
                        try {
                            child.stopLoading()
                            child.webViewClient = WebViewClient()
                            child.destroy()
                        } catch (_: Exception) { }
                    }
                }

                fun routePopup(address: String?): Boolean {
                    if (handedOff || address.isNullOrBlank() || address == "about:blank") return false
                    val uri = try { Uri.parse(address) } catch (_: Exception) { return false }
                    if (uri.scheme !in setOf("http", "https")) return false
                    handedOff = true
                    ExternalBrowserLauncher.open(this@MainActivity, uri)
                    closeChild()
                    return true
                }

                child.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView?, request: WebResourceRequest?
                    ): Boolean {
                        if (request?.isForMainFrame == true && routePopup(request.url.toString())) {
                            return true
                        }
                        return false
                    }

                    override fun onPageStarted(
                        view: WebView?, url: String?, favicon: android.graphics.Bitmap?
                    ) {
                        if (!handedOff) routePopup(url)
                    }
                }
                // Discard abandoned/about:blank windows without retaining extra renderers.
                mainHandler.postDelayed({ if (!handedOff) closeChild() }, 10_000L)
                transport.webView = child
                resultMsg.sendToTarget()
                return true
            }

            override fun onConsoleMessage(message: android.webkit.ConsoleMessage): Boolean {
                if (diagnosticsEnabled && message.message().startsWith("[kiTavern-heartbeat]")) {
                    Log.w("KiTavernDiagnostics", message.message())
                    return true
                }
                return super.onConsoleMessage(message)
            }
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                super.onProgressChanged(view, newProgress)
                // onPageFinished can run before WebView reaches 100% progress.
                // Start recovery probes once both signals say the page is idle.
                val tab = tabOf(view)
                if (newProgress == 100 && tab != null && tab.noPageAssetPageFinished &&
                    !tab.mainFrameLoading) {
                    updateNoPagePinger()
                }
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                this@MainActivity.filePathCallback?.onReceiveValue(null)
                this@MainActivity.filePathCallback = filePathCallback

                val chooserIntent = try {
                    fileChooserParams?.createIntent()
                } catch (e: Exception) {
                    Log.w(TAG, "Unable to create file chooser intent", e)
                    null
                }

                if (chooserIntent == null) {
                    this@MainActivity.filePathCallback?.onReceiveValue(null)
                    this@MainActivity.filePathCallback = null
                    return false
                }

                // WebView may convert accept=".json, .jsonl" into only application/json.
                // Many Android document providers do not assign a JSON MIME type to .jsonl,
                // so the picker hides valid chat exports. Only relax this particular
                // chooser request; keep all other upload filters and chooser extras intact.
                val acceptsJsonl = fileChooserParams?.acceptTypes?.any { accept ->
                    accept.split(',', ';', ' ', '\t', '\r', '\n')
                        .any { it.equals(".jsonl", ignoreCase = true) }
                } == true
                if (acceptsJsonl) {
                    chooserIntent.type = "*/*"
                    // A stale JSON-only MIME allowlist would override the wildcard on
                    // document providers that honour EXTRA_MIME_TYPES.
                    chooserIntent.removeExtra(Intent.EXTRA_MIME_TYPES)
                }

                return try {
                    fileChooserLauncher.launch(chooserIntent)
                    true
                } catch (e: Exception) {
                    Log.e(TAG, "Unable to open file chooser", e)
                    this@MainActivity.filePathCallback?.onReceiveValue(null)
                    this@MainActivity.filePathCallback = null
                    false
                }
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                if (request == null) return
                runOnUiThread {
                    // Grant media only to this tab's top-level origin, not
                    // arbitrary embedded third-party frames.
                    if (!isPageOrigin(view, request.origin)) {
                        request.deny()
                        return@runOnUiThread
                    }
                    pendingWebPermission?.deny()
                    pendingWebPermission = request
                    pendingWebPermissionView = view
                    val missing = requiredAndroidMediaPermissions(request).filter {
                        ContextCompat.checkSelfPermission(this@MainActivity, it) !=
                            PackageManager.PERMISSION_GRANTED
                    }
                    if (missing.isEmpty()) completePendingWebPermission()
                    else requestPermissionLauncher.launch(missing.toTypedArray())
                }
            }

            override fun onPermissionRequestCanceled(request: PermissionRequest?) {
                if (request != null && pendingWebPermission === request) {
                    pendingWebPermission = null
                    pendingWebPermissionView = null
                }
            }
        }

        // Observe a slow renderer, but NEVER terminate it just because long-running
        // JavaScript made it temporarily unresponsive.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            view.setWebViewRenderProcessClient(object : WebViewRenderProcessClient() {
                override fun onRenderProcessUnresponsive(
                    view: WebView, renderer: WebViewRenderProcess?
                ) {
                    Log.w(TAG, "WebView renderer unresponsive (work may still be running)")
                }

                override fun onRenderProcessResponsive(
                    view: WebView, renderer: WebViewRenderProcess?
                ) {
                    Log.i(TAG, "WebView renderer responsive again")
                }
            })
        }

        view.setDownloadListener(DownloadListener { downloadUrl, userAgent, contentDisposition, mimeType, _ ->
            if (downloadUrl.startsWith("blob:")) return@DownloadListener
            if (downloadUrl.startsWith("data:")) {
                handleDataUrlDownload(downloadUrl)
                return@DownloadListener
            }

            val downloadUri = try {
                Uri.parse(downloadUrl)
            } catch (_: Exception) {
                return@DownloadListener
            }
            if (downloadUri.scheme !in setOf("http", "https")) return@DownloadListener

            try {
                val fileName = URLUtil.guessFileName(downloadUrl, contentDisposition, mimeType)
                val request = DownloadManager.Request(downloadUri).apply {
                    setMimeType(mimeType)
                    CookieManager.getInstance().getCookie(downloadUrl)
                        ?.takeIf { it.isNotBlank() }
                        ?.let { addRequestHeader("cookie", it) }
                    addRequestHeader("User-Agent", userAgent)
                    setDescription("Downloading...")
                    setTitle(fileName)
                    scanWithMediaScannerOnOlderAndroid()
                    setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
                }
                val downloadManager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                downloadManager.enqueue(request)
                Toast.makeText(applicationContext, "Downloading file...", Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                Log.e(TAG, "Download could not be queued", e)
                Toast.makeText(applicationContext, "Unable to start download", Toast.LENGTH_LONG).show()
            }
        })

        return view
    }

    /**
     * A page's renderer was killed (all tabs share one, so usually every tab
     * at once). A tab that isn't on screen is closed rather than reloaded;
     * the tab on screen (or the last one left) reloads in a new WebView.
     */
    private fun recoverWebViewAfterRendererExit(deadWebView: WebView) {
        val deadTab = tabOf(deadWebView)
        val urlToRestore = deadWebView.url
            ?.takeIf { UrlValidator.isValid(it) || isNoPageAssetUrl(it) }
            ?: KioskPrefs.getUrl(this)

        // Parked tabs lost: the next open starts without them.
        parkedTabs?.let { parked ->
            if (deadTab != null && parked.tabs.remove(deadTab)) {
                if (parked.tabs.isEmpty()) parkedTabs = null
                else if (parked.active === deadTab) parked.active = parked.tabs[0]
            }
        }
        // A terminated renderer cannot finish its active Blob transfers.
        retainedDownloadBridge?.cancelAllDownloads()
        val wasActive = deadTab != null && hasWebView && deadTab === activeTab
        if (deadTab != null) deadTab.selectionAutoScroller.close()
        busyBridgeOf(deadWebView)?.close()
        (deadWebView.parent as? ViewGroup)?.removeView(deadWebView)
        try {
            deadWebView.destroy()
        } catch (e: Exception) {
            Log.w(TAG, "Could not destroy crashed WebView", e)
        }

        if (!::container.isInitialized || isFinishing || isDestroyed) return
        val index = tabs.indexOf(deadTab)
        if (index < 0) return
        if (!wasActive && tabs.size > 1) {
            tabs.removeAt(index)
            settingsFragment?.refreshTabs()
            return
        }
        if (wasActive) {
            findOnPageBar?.dismiss()
            invalidateKeyboardLift()
        }
        // This reload is intentional: the previous renderer is dead and cannot retain live JS state.
        val replacement = newTab()
        tabs[index] = replacement
        addTabView(replacement)
        replacement.view.loadUrl(urlToRestore)
        showTab(replacement)
        settingsFragment?.refreshTabs()
    }

    private fun blobBridgeOf(view: WebView): BlobPageBridge? =
        view.getTag(R.id.kitavern_blob_bridge) as? BlobPageBridge

    /**
     * Cancels this tab's unfinished downloads whose page is gone (reloaded or
     * navigated away). The page now showing is asked which ones it is still
     * sending, because a page start alone isn't proof: a link that turns out
     * to be a download can report one too, and the old page stays. Called at
     * page start and again at page finish, by when any change has happened.
     */
    private fun cancelDownloadsOfLeftPage(view: WebView) {
        val bridge = blobBridgeOf(view) ?: return
        val open = bridge.unfinishedDownloads()
        if (open.isEmpty()) return
        view.evaluateJavascript(
            "Object.keys(window.__kiTavernBlobTransfers || {}).join(',');"
        ) { result ->
            if (result == null || result == "null") return@evaluateJavascript
            val stillSending = result.trim('"').split(',').toSet()
            bridge.cancelDownloads(open - stillSending)
        }
    }

    private fun busyBridgeOf(view: WebView): BusyPageBridge? =
        view.getTag(R.id.kitavern_busy_bridge) as? BusyPageBridge

    /**
     * "Let phone sleep when idle": has the page report its open requests, which
     * hold the wake lock (see WakeLockKeeper). Not installed while that's off.
     */
    private fun installBusyWatcher(view: WebView) {
        if (!KioskPrefs.getSleepWhenIdle(this) || !UrlValidator.isValid(view.url)) return
        val bridge = busyBridgeOf(view) ?: return
        try {
            val script = assets.open("busy_watcher.js").bufferedReader().use { it.readText() }
            view.evaluateJavascript("$script('${bridge.newDocument()}');") { result ->
                if (result != null && result != "null") bridge.showing(result.trim('"'))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Could not install the request watcher", e)
        }
    }

    // Forgets requests of a page that is gone. The page now showing is asked
    // who it is, for the same reason as in cancelDownloadsOfLeftPage.
    private fun forgetRequestsOfLeftPage(view: WebView) {
        val bridge = busyBridgeOf(view) ?: return
        if (!bridge.hasRequests()) return
        view.evaluateJavascript("window.__kiTavernBusyDocument || '';") { result ->
            if (result != null && result != "null") bridge.showing(result.trim('"'))
        }
    }

    private fun handleBlobDownload(targetView: WebView?, blobUrl: String) {
        val quotedUrl = JSONObject.quote(blobUrl)
        targetView?.evaluateJavascript(
            """
            (function() {
                var blob = window.__kiTavernBlobRegistry && window.__kiTavernBlobRegistry[$quotedUrl];
                function saveBlob(b) {
                    if (window.__kiTavernSaveBlob) window.__kiTavernSaveBlob(b, 'download');
                }
                if (blob) saveBlob(blob);
                else fetch($quotedUrl).then(function(r) { return r.blob(); })
                    .then(saveBlob).catch(function(e) { console.warn('Blob fetch failed', e); });
            })();
            """.trimIndent(), null
        )
    }

    private fun handleDataUrlDownload(dataUrl: String) {
        val commaIndex = dataUrl.indexOf(',')
        if (commaIndex <= 0) return
        try {
            val header = dataUrl.substring(0, commaIndex).removePrefix("data:")
            val payload = dataUrl.substring(commaIndex + 1)
            val mimeType = header.substringBefore(';').ifBlank { "text/plain" }
            val name = "download" + mimeToExtension(mimeType)
            if (header.split(';').any { it.equals("base64", ignoreCase = true) }) {
                blobDownloader.downloadBase64(payload, mimeType, name)
            } else {
                blobDownloader.downloadText(Uri.decode(payload), mimeType, name)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Could not process data URL download", e)
            Toast.makeText(this, "Download failed", Toast.LENGTH_SHORT).show()
        }
    }

    private fun injectBlobInterceptor(targetView: WebView) {
        val js = """
            (function() {
                if (window.__kiTavernBlobInterceptorInstalled) return;
                window.__kiTavernBlobInterceptorInstalled = true;
                window.__kiTavernBlobRegistry = window.__kiTavernBlobRegistry || {};
                // Tokens of the downloads this page is still sending.
                var transfers = window.__kiTavernBlobTransfers = {};

                var create = URL.createObjectURL;
                URL.createObjectURL = function(blob) {
                    var url = create.call(this, blob);
                    window.__kiTavernBlobRegistry[url] = blob;
                    return url;
                };
                var revoke = URL.revokeObjectURL;
                URL.revokeObjectURL = function(url) {
                    delete window.__kiTavernBlobRegistry[url];
                    return revoke.call(this, url);
                };

                // Stream Blob slices across the bridge. Do not materialize the whole
                // file as a Base64 string in JavaScript and again in Kotlin.
                window.__kiTavernSaveBlob = function(blob, filename) {
                    var token = KiTavernBlobDownloader.beginDownload(blob.type || 'application/octet-stream',
                        filename || 'download');
                    if (!token) return;
                    transfers[token] = true;
                    var offset = 0;
                    var chunkSize = 192 * 1024;
                    function abort() {
                        delete transfers[token];
                        KiTavernBlobDownloader.cancelDownload(token);
                    }
                    function next() {
                        if (offset >= blob.size) {
                            delete transfers[token];
                            KiTavernBlobDownloader.finishDownload(token);
                            return;
                        }
                        var slice = blob.slice(offset, offset + chunkSize);
                        var reader = new FileReader();
                        reader.onload = function() {
                            var result = reader.result || '';
                            var separator = result.indexOf(',');
                            if (separator < 0 || !KiTavernBlobDownloader.appendChunk(token,
                                    result.substring(separator + 1))) {
                                abort();
                                return;
                            }
                            offset += slice.size;
                            setTimeout(next, 0);
                        };
                        reader.onerror = abort;
                        reader.onabort = abort;
                        reader.readAsDataURL(slice);
                    }
                    next();
                };

                function interceptDownload(element) {
                    var href = element.getAttribute('href');
                    if (!href || href.indexOf('blob:') !== 0) return false;
                    var blob = window.__kiTavernBlobRegistry[href];
                    var filename = element.getAttribute('download') || 'download';
                    function saveBlob(b) { window.__kiTavernSaveBlob(b, filename); }
                    if (blob) saveBlob(blob);
                    else fetch(href).then(function(r) { return r.blob(); })
                        .then(saveBlob).catch(function(e) { console.warn('Blob fetch failed', e); });
                    return true;
                }

                document.addEventListener('click', function(event) {
                    var target = event.target;
                    var el = target && target.closest ? target.closest('a[download]') : null;
                    if (!el || !interceptDownload(el)) return;
                    event.preventDefault();
                    event.stopPropagation();
                }, true);
                var click = HTMLAnchorElement.prototype.click;
                HTMLAnchorElement.prototype.click = function() {
                    if (this.hasAttribute('download') && interceptDownload(this)) return;
                    return click.call(this);
                };
            })();
        """.trimIndent()
        targetView.evaluateJavascript(js, null)
    }

    /** Let scrollbar drags continue horizontally away from the scrollbar's narrow track. */
    private fun installScrollbarDrag(target: WebView) {
        if (!UrlValidator.isValid(target.url)) return
        target.evaluateJavascript(
            """
            (function() {
                if (window.__kiTavernScrollbarDragInstalled) return;
                window.__kiTavernScrollbarDragInstalled = true;

                var active = null;
                var moveFrame = 0;
                var pendingMoveY = null;
                var nativeGeometryFrame = 0;
                // Keep the native hit region aligned with the real scrollbar
                // thumb. No extra visible scrollbar or overlay is created.
                function currentPrimaryTrack() {
                    var chat = document.getElementById('chat');
                    if (chat && chat.isConnected && chat.scrollHeight > chat.clientHeight + 1) {
                        var rect = chat.getBoundingClientRect();
                        var chatStyle = getComputedStyle(chat);
                        var blocked = parseFloat(chatStyle.getPropertyValue(
                            '--kiTavernScrollbarBottomSpace')) || 0;
                        if (rect.right > 0 && rect.top < innerHeight &&
                            rect.bottom > 0 && rect.left < innerWidth &&
                            (chatStyle.overflowY === 'auto' || chatStyle.overflowY === 'scroll')) {
                            return {el: chat, top: rect.top, right: rect.right,
                                height: Math.max(1, rect.height - blocked), isRoot: false};
                        }
                    }
                    var root = document.scrollingElement;
                    if (root && root.scrollHeight > root.clientHeight + 1)
                        return {el: root, top: 0, right: innerWidth,
                            height: innerHeight, isRoot: true};
                    return null;
                }
                function publishNativeGeometry() {
                    nativeGeometryFrame = 0;
                    var bridge = window.KiTavernScrollbarTouch;
                    if (!bridge) return;
                    var track = currentPrimaryTrack();
                    if (!track) { bridge.clear(); return; }
                    var thumb = thumbGeometry(track);
                    var tolerance = thumbVerticalTolerance(track, thumb);
                    var barWidth = parseFloat(getComputedStyle(track.el,
                        '::-webkit-scrollbar').width) || 12;
                    bridge.report(track.isRoot ? 'root' : 'chat', track.right,
                        thumb.top - tolerance,
                        thumb.top + thumb.height + tolerance,
                        innerWidth, innerHeight,
                        track.top, track.top + track.height, barWidth);
                }
                function scheduleNativeGeometry() {
                    if (!nativeGeometryFrame)
                        nativeGeometryFrame = requestAnimationFrame(publishNativeGeometry);
                }
                var scrollStyleBeforeDrag = null;
                // Keep the chosen visible width separate from the larger touch target.
                var style = document.createElement('style');
                style.textContent =
                    '::-webkit-scrollbar { width: 12px; }' +
                    // Reserve the part of the chat scrollbar hidden by the
                    // keyboard/lifted composer as a transparent bottom button.
                    // This moves the native thumb's travel range above both.
                    '#chat::-webkit-scrollbar-button:vertical:end:increment {' +
                    'display: block !important;' +
                    'height: var(--kiTavernScrollbarBottomSpace, 0px) !important;' +
                    'background: transparent !important;' +
                    'border: 0 !important;' +
                    'box-shadow: none !important;' +
                    '}';
                (document.head || document.documentElement).appendChild(style);

                // Colour the actual thumb while pressed, without overlays, keeping
                // its transparent border/shape so it doesn't look wider.
                var pressedClass = '__kiTavernScrollbarPressed';
                var pressedStyle = document.createElement('style');
                pressedStyle.textContent =
                    // Control blue only with our own drag class. Chromium's
                    // scrollbar-thumb:active may remain active after touchend,
                    // leaving the thumb permanently blue on some devices.
                    // Higher specificity preserves the pressed colour over themes.
                    '#chat.__kiTavernScrollbarPressed::-webkit-scrollbar-thumb,' +
                    '.__kiTavernScrollbarPressed.__kiTavernScrollbarPressed::-webkit-scrollbar-thumb {' +
                    'background-color: #2196F3 !important;' +
                    'background-clip: padding-box !important;' +
                    'background-image: none !important;' +
                    'box-shadow: none !important;' +
                    '-webkit-box-shadow: none !important;' +
                    'filter: none !important;' +
                    '-webkit-filter: none !important;' +
                    'outline: 0 !important;' +
                    'transition: none !important;' +
                    '}';
                (document.head || document.documentElement).appendChild(pressedStyle);

                // A wide horizontal tolerance remains useful on touchscreens, but
                // a drag must start ON THE THUMB, never elsewhere in its track.
                var grabZoneWidth = $SCROLLBAR_GRAB_WIDTH; // set in Kotlin (SCROLLBAR_GRAB_WIDTH)
                // Tiny thumbs get more vertical grab tolerance; large thumbs
                // are already easy to hit and get almost none.
                function thumbVerticalTolerance(track, thumb) {
                    return Math.max(2, Math.min(18,
                        20 * (1 - thumb.height / Math.max(1, track.height))));
                }

                function setPressed(el, pressed) {
                    el.classList.toggle(pressedClass, pressed);
                    if (el === document.scrollingElement) {
                        document.documentElement.classList.toggle(pressedClass, pressed);
                    }
                }

                function thumbGeometry(track) {
                    var el = track.el;
                    var range = Math.max(0, el.scrollHeight - el.clientHeight);
                    var height = Math.min(track.height,
                        Math.max(24, track.height * el.clientHeight / el.scrollHeight));
                    var travel = Math.max(0, track.height - height);
                    return {
                        top: track.top + (range ?
                            Math.max(0, Math.min(range, el.scrollTop)) / range * travel : 0),
                        height: height, range: range, travel: travel
                    };
                }

                // Only capture movement while a thumb press is active. Keeping a
                // non-passive touchmove listener on the whole document slows down
                // ordinary compositor-driven chat swipes on Android.
                function restoreScrollStyle() {
                    if (!scrollStyleBeforeDrag) return;
                    var saved = scrollStyleBeforeDrag;
                    scrollStyleBeforeDrag = null;
                    for (var i = 0; i < saved.props.length; i++) {
                        var prop = saved.props[i];
                        if (prop.value) saved.el.style.setProperty(
                            prop.name, prop.value, prop.priority);
                        else saved.el.style.removeProperty(prop.name);
                    }
                }
                function endDrag(cancelled) {
                    if (!active) return;
                    document.removeEventListener('touchmove', onThumbTouchMove, true);
                    if (moveFrame) cancelAnimationFrame(moveFrame);
                    moveFrame = 0;
                    if (!cancelled && pendingMoveY !== null) move(pendingMoveY);
                    pendingMoveY = null;
                    setPressed(active.el, false);
                    active = null;
                    window.__kiTavernScrollbarDragging = false;
                    restoreScrollStyle();
                }

                function findScrollbar(x, y) {
                    var elements = document.elementsFromPoint(x, y);
                    var checked = new Set();
                    for (var i = 0; i < elements.length; i++) {
                        for (var el = elements[i]; el && el.nodeType === 1;
                             el = el.parentElement) {
                            if (checked.has(el)) continue;
                            checked.add(el);
                            if (el === document.body || el === document.documentElement) continue;
                            var rect = el.getBoundingClientRect();
                            if (y < rect.top || y > rect.bottom || x > rect.right) continue;
                            var style = getComputedStyle(el);
                            if (style.overflowY !== 'auto' && style.overflowY !== 'scroll') continue;
                            if (el.scrollHeight <= el.clientHeight + 1) continue;
                            var bar = getComputedStyle(el, '::-webkit-scrollbar');
                            var barWidth = parseFloat(bar.width) ||
                                (style.scrollbarWidth === 'thin' ? 10 : 16);
                            var blocked = el.id === 'chat' ?
                                (parseFloat(style.getPropertyValue('--kiTavernScrollbarBottomSpace')) || 0) : 0;
                            if (y > rect.bottom - blocked) continue;
                            if (x < rect.right - Math.max(grabZoneWidth, barWidth + 4)) continue;
                            var track = {el: el, top: rect.top, right: rect.right,
                                height: Math.max(1, rect.height - blocked),
                                barWidth: barWidth, isRoot: false};
                            var thumb = thumbGeometry(track);
                            var tolerance = thumbVerticalTolerance(track, thumb);
                            if (y >= thumb.top - tolerance &&
                                y <= thumb.top + thumb.height + tolerance) return track;
                        }
                    }
                    var root = document.scrollingElement;
                    if (root && root.scrollHeight > root.clientHeight + 1 &&
                        x >= innerWidth - grabZoneWidth) {
                        var track = {el: root, top: 0, right: innerWidth,
                            height: innerHeight, barWidth: 12, isRoot: true};
                        var thumb = thumbGeometry(track);
                        var tolerance = thumbVerticalTolerance(track, thumb);
                        if (y >= thumb.top - tolerance &&
                            y <= thumb.top + thumb.height + tolerance) return track;
                    }
                    return null;
                }

                function begin(x, y, id, kind, preferredTrack) {
                    if (active) return false;
                    var found = preferredTrack || findScrollbar(x, y);
                    if (!found) return false;
                    var thumb = thumbGeometry(found);
                    active = {
                        id: id, kind: kind, el: found.el, y: y,
                        start: found.el.scrollTop, travel: Math.max(1, thumb.travel),
                        range: thumb.range, isRoot: found.isRoot,
                        barWidth: found.barWidth,
                        // A new thumb press owns the position, even if a fling
                        // was already moving this element on the compositor.
                        lastY: y, expectedTop: found.el.scrollTop
                    };
                    // During a thumb drag neither a site's smooth-scroll CSS nor
                    // scroll snapping should animate our frame-by-frame updates.
                    // Restore exactly what was there on release/cancellation.
                    var names = ['scroll-behavior', 'scroll-snap-type'];
                    scrollStyleBeforeDrag = {el: found.el, props: names.map(function(name) {
                        return {name: name,
                            value: found.el.style.getPropertyValue(name),
                            priority: found.el.style.getPropertyPriority(name)};
                    })};
                    found.el.style.setProperty('scroll-behavior', 'auto', 'important');
                    found.el.style.setProperty('scroll-snap-type', 'none', 'important');
                    setPressed(found.el, true);
                    window.__kiTavernScrollbarDragging = true;
                    if (kind === 'touch') document.addEventListener('touchmove',
                        onThumbTouchMove, {capture: true, passive: false});
                    // Run immediately, including when the finger has not moved:
                    // a previous kinetic fling must not keep carrying the thumb.
                    move(y);
                    scheduleMoveFrame();
                    return true;
                }

                function move(y) {
                    if (!active) return;
                    active.lastY = y;
                    // Do not rebase to compositor momentum. The thumb press
                    // takes priority over an earlier fling; rebasing made the
                    // scrollbar stutter and drift away from the finger.
                    var targetTop = Math.max(0, Math.min(active.range,
                        active.start + (y - active.y) * active.range / active.travel));
                    active.expectedTop = targetTop;
                    if (Math.abs(active.el.scrollTop - targetTop) > 0.25)
                        active.el.scrollTop = targetTop;
                }
                function scheduleMoveFrame() {
                    if (moveFrame || !active) return;
                    moveFrame = requestAnimationFrame(function () {
                        moveFrame = 0;
                        if (!active) return;
                        var latestY = pendingMoveY;
                        pendingMoveY = null;
                        // Continue holding the desired scroll offset even if a
                        // native fling tries to move the page between touchmoves.
                        move(latestY === null ? active.lastY : latestY);
                        scheduleMoveFrame();
                    });
                }
                function queueMove(y) {
                    pendingMoveY = y;
                    scheduleMoveFrame();
                }

                // Android's touch listener claims a thumb press before WebView's
                // compositor. JS handles motion/scrolling, but native owns the
                // gesture, so a second (uncoloured) native thumb drag cannot start.
                window.__kiTavernScrollbarNative = {
                    down: function(x, y, scope) {
                        var track = currentPrimaryTrack();
                        if (track && (scope === (track.isRoot ? 'root' : 'chat')))
                            begin(x, y, -1, 'native', track);
                    },
                    move: function(y) {
                        if (active && active.kind === 'native') queueMove(y);
                    },
                    end: function(cancel, y) {
                        if (!active || active.kind !== 'native') return;
                        if (!cancel && typeof y === 'number') pendingMoveY = y;
                        endDrag(!!cancel);
                    }
                };
                // Passive geometry updates; never add a permanent non-passive
                // touch listener to regular page scrolling.
                document.addEventListener('scroll', scheduleNativeGeometry, true);
                window.addEventListener('resize', scheduleNativeGeometry, {passive: true});
                if (window.visualViewport)
                    window.visualViewport.addEventListener('resize', scheduleNativeGeometry,
                        {passive: true});
                if (window.ResizeObserver) {
                    var sizeObserver = new ResizeObserver(scheduleNativeGeometry);
                    sizeObserver.observe(document.documentElement);
                    var chatForSize = document.getElementById('chat');
                    if (chatForSize) sizeObserver.observe(chatForSize);
                }
                if (window.MutationObserver) {
                    var chatForChanges = document.getElementById('chat');
                    if (chatForChanges) new MutationObserver(scheduleNativeGeometry)
                        .observe(chatForChanges, {childList: true,
                            attributes: true, attributeFilter: ['style', 'class']});
                }
                scheduleNativeGeometry();

                // Touch listeners, rather than only pointer capture, are important on
                // Android: native panning can cancel the pointer event stream.
                document.addEventListener('touchstart', function(e) {
                    // A second finger interrupts a single-finger scrollbar drag.
                    if (active && e.touches.length !== 1) endDrag(true);
                    if (e.touches.length !== 1) return;
                    var t = e.changedTouches[0];
                    // A fresh press on the moving thumb takes ownership of
                    // the scroll immediately, even while the chat is flinging.
                    // An existing finger sliding over the thumb is not a new
                    // press and will continue its original page gesture.
                    if (!e.cancelable) return;
                    if (begin(t.clientX, t.clientY, t.identifier, 'touch')) {
                        e.preventDefault();
                        if (!e.defaultPrevented) endDrag(true);
                        else e.stopImmediatePropagation();
                    }
                }, {capture: true, passive: false});

                function onThumbTouchMove(e) {
                    if (!active || active.kind !== 'touch') return;
                    for (var i = 0; i < e.changedTouches.length; i++) {
                        var t = e.changedTouches[i];
                        if (t.identifier === active.id) {
                            if (!e.cancelable) { endDrag(true); return; }
                            e.preventDefault();
                            if (!e.defaultPrevented) { endDrag(true); return; }
                            queueMove(t.clientY);
                            e.stopImmediatePropagation();
                            break;
                        }
                    }
                }

                function touchEnd(e) {
                    if (!active || active.kind !== 'touch') return;
                    for (var i = 0; i < e.changedTouches.length; i++) {
                        if (e.changedTouches[i].identifier === active.id) {
                            endDrag(e.type === 'touchcancel');
                            break;
                        }
                    }
                }
                document.addEventListener('touchend', touchEnd, true);
                document.addEventListener('touchcancel', touchEnd, true);
                // Some Android WebViews swallow the matching touchend when a
                // native scrollbar takes ownership of the gesture. In that case
                // the corresponding touch pointerup still ends our pressed state.
                document.addEventListener('pointerup', function(e) {
                    if (active && active.kind === 'touch' && e.pointerType === 'touch')
                        endDrag(false);
                }, true);

                // Keep the same behaviour for a mouse or stylus dragging a thumb.
                document.addEventListener('pointerdown', function(e) {
                    if (e.pointerType === 'touch' || e.button !== 0) return;
                    if (begin(e.clientX, e.clientY, e.pointerId, 'pointer')) {
                        try { e.target.setPointerCapture(e.pointerId); } catch (_) {}
                        e.preventDefault();
                    }
                }, true);
                document.addEventListener('pointermove', function(e) {
                    if (!active || active.kind !== 'pointer' || e.pointerId !== active.id)
                        return;
                    e.preventDefault();
                    queueMove(e.clientY);
                }, true);
                function pointerEnd(e) {
                    if (active && active.kind === 'pointer' && e.pointerId === active.id)
                        endDrag();
                }
                document.addEventListener('pointerup', pointerEnd, true);
                document.addEventListener('pointercancel', pointerEnd, true);
                // If the browser loses a gesture or the app backgrounds, always
                // clear its pressed class and discard any pending drag frame.
                document.addEventListener('lostpointercapture', function(e) {
                    if (active && active.kind === 'pointer' && e.pointerId === active.id)
                        endDrag(true);
                }, true);
                document.addEventListener('visibilitychange', function() {
                    if (document.hidden) endDrag(true);
                });
                window.addEventListener('pagehide', function() { endDrag(true); });
                window.addEventListener('blur', function() { endDrag(true); });
            })();
            """.trimIndent(), null
        )
    }

    /** Injects the selection assist script (see SillyTavernSelectionAutoScroller). */
    private fun installSelectionScript(target: WebView) {
        if (!UrlValidator.isValid(target.url)) return
        try {
            tabOf(target)?.selectionAutoScroller?.onPageReady()
            val script = assets.open("native_selection_boundaries.js").bufferedReader().use { it.readText() }
            target.evaluateJavascript(script) { result ->
                if (diagnosticsEnabled) Log.d(TAG, "Selection script: $result")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Could not install native selection boundaries", e)
        }
    }

    /** Development-only timer-delay diagnostics; never a watchdog or reload trigger. */
    private fun installDebugHeartbeat(target: WebView) {
        if (!diagnosticsEnabled || !UrlValidator.isValid(target.url)) return
        target.evaluateJavascript(
            """
            (function() {
                if (window.__kiTavernHeartbeat) return;
                var last = Date.now();
                window.__kiTavernHeartbeat = setInterval(function() {
                    var now = Date.now(), elapsed = now - last;
                    last = now;
                    if (elapsed > 25000)
                        console.warn('[kiTavern-heartbeat] delay=' + elapsed +
                            'ms visibility=' + document.visibilityState);
                }, 10000);
            })();
            """.trimIndent(), null
        )
    }

    private fun mimeToExtension(mime: String): String = when (mime.lowercase()) {
        "text/json", "application/json" -> ".json"
        "text/plain" -> ".txt"
        "text/html" -> ".html"
        "image/png" -> ".png"
        "image/jpeg", "image/jpg" -> ".jpg"
        "image/webp" -> ".webp"
        "image/gif" -> ".gif"
        "application/pdf" -> ".pdf"
        "application/zip" -> ".zip"
        else -> ""
    }

    /**
     * Shows the app's own "No Connection" page instead of Android's built-in
     * error page. Posted, not run inside the error callback: WebView commits its
     * own error page after onReceivedError returns, and a load started inside
     * the callback could lose to it. error: e.g. "net::ERR_CONNECTION_REFUSED".
     * force: Android's error page is known to be showing, so go ahead even if
     * an earlier redirect is still marked as pending (it evidently lost).
     */
    private fun showNoPage(view: WebView, failedUrl: String, error: String?,
                           force: Boolean = false) {
        val tab = tabOf(view) ?: return
        if ((tab.noPageRedirectPending && !force) || isNoPageAssetUrl(failedUrl)) return
        tab.noPageRedirectPending = true
        if (force) coverErrorPage(view)
        // Leaving a working SillyTavern page: it was running until just now.
        val now = System.currentTimeMillis()
        if (tab.workingPageShown) lastWorkingAt = now
        val recentlyRunning = lastWorkingAt > 0 && now - lastWorkingAt < RECENTLY_RUNNING_MS
        val target = buildString {
            append(NO_PAGE_ASSET_URL)
            append("?url=").append(URLEncoder.encode(failedUrl, Charsets.UTF_8.name()))
            if (!error.isNullOrBlank()) {
                append("&error=").append(URLEncoder.encode(error, Charsets.UTF_8.name()))
            }
            if (recentlyRunning) append("&since=").append(lastWorkingAt)
        }
        view.post {
            try {
                if (!isNoPageAssetUrl(view.url)) view.loadUrl(target)
            } finally {
                // Cleared again by onPageStarted for the page; this is only a fallback.
                view.postDelayed({ tab.noPageRedirectPending = false }, 2_000L)
            }
        }
    }

    /**
     * Backstop: if Android's own error page is showing anyway (it lost a race,
     * or came back from saved history), swap it for the "No Connection" page.
     * Android's error page is tiny and states a net::ERR_ code; SillyTavern's
     * pages are far larger, so they can never match.
     */
    private fun replaceAndroidErrorPage(view: WebView) {
        val shownUrl = view.url
        if (shownUrl.isNullOrBlank() || isNoPageAssetUrl(shownUrl) ||
            !(shownUrl.startsWith("http://", true) || shownUrl.startsWith("https://", true))) return
        view.evaluateJavascript(
            """
            (function () {
                try {
                    var b = document.body;
                    if (!b || document.getElementsByTagName('*').length > 40) return '';
                    var m = (b.innerText || '').match(/net::ERR_[A-Z0-9_]+/);
                    return m ? m[0] : '';
                } catch (e) { return ''; }
            })();
            """.trimIndent()
        ) { result ->
            val code = result?.trim()?.removeSurrounding("\"").orEmpty()
            if (code.startsWith("net::ERR_") && view.url == shownUrl) {
                Log.i(TAG, "Android error page detected ($code); showing No Connection page")
                showNoPage(view, shownUrl, code, force = true)
            }
        }
    }

    /**
     * If the page now showing is one that failed to load in the last few
     * seconds, check whether it is Android's own error page and, if so, show
     * ours instead. Returns true when it started that check.
     * A real page (SillyTavern, its login page) runs scripts and has many
     * elements; Android's error page blocks scripts or has only a handful.
     * So the same address loading successfully later is never replaced.
     */
    private fun replaceRecentErrorPage(view: WebView): Boolean {
        val tab = tabOf(view) ?: return false
        val failedUrl = tab.lastMainFrameErrorUrl ?: return false
        val shownUrl = view.url
        if (shownUrl.isNullOrBlank() || isNoPageAssetUrl(shownUrl)) return false
        if (shownUrl == tab.interceptedNoPageUrl) return true // blank stand-in: already switching
        if (SystemClock.uptimeMillis() - tab.lastMainFrameErrorAt > 15_000L) return false
        if (!sameUrl(shownUrl, failedUrl)) return false
        // Only judge a page that has finished loading, never one mid-load
        // (e.g. SillyTavern coming back while it is still starting to appear).
        if (tab.mainFrameLoading || tab.recoveryNavigationPending || view.progress < 100) return false
        view.evaluateJavascript(
            "(function(){try{return document.getElementsByTagName('*').length;}" +
                "catch(e){return 0;}})();"
        ) { result ->
            val elements = result?.trim()?.toIntOrNull() // null: scripts didn't run
            if ((elements == null || elements <= 40) && view.url == shownUrl &&
                !isNoPageAssetUrl(view.url) && !tab.mainFrameLoading && view.progress >= 100) {
                Log.i(TAG, "Android error page still showing for $failedUrl; showing No Connection page")
                showNoPage(view, failedUrl, tab.lastMainFrameErrorText, force = true)
            }
        }
        return true
    }

    /**
     * A file of the current page failed while the page was loading or had
     * just loaded (its scripts, styles or start-up requests). If it came
     * from the page's own server, check whether that server is actually
     * down; only then switch to the "No Connection" page. Any answer from
     * the server, even an error, means it is up, so a missing file never
     * throws you off a working page. Pages that loaded long ago are left alone.
     */
    private fun checkServerAfterResourceFailure(view: WebView, resource: Uri, error: String?) {
        val tab = tabOf(view) ?: return
        val pageUrl = view.url ?: return
        if (!UrlValidator.isValid(pageUrl) || isNoPageAssetUrl(pageUrl)) return
        val loading = tab.mainFrameLoading || view.progress < 100 ||
            SystemClock.uptimeMillis() - tab.pageFinishedAt < 15_000L
        if (!loading) return
        val page = try { Uri.parse(pageUrl) } catch (_: Exception) { return }
        if (!resource.scheme.equals(page.scheme, ignoreCase = true) ||
            !resource.host.equals(page.host, ignoreCase = true) ||
            effectivePort(resource) != effectivePort(page)) return
        if (!tab.serverCheckInFlight.compareAndSet(false, true)) return
        val probe = "${page.scheme}://${page.encodedAuthority}/"
        Thread({
            val serverDown = try {
                val connection = URL(probe).openConnection() as HttpURLConnection
                try {
                    connection.requestMethod = "HEAD"
                    connection.connectTimeout = 1_500
                    connection.readTimeout = 1_500
                    connection.useCaches = false
                    connection.responseCode
                    false
                } finally {
                    connection.disconnect()
                }
            } catch (_: Exception) {
                true
            }
            runOnUiThread {
                tab.serverCheckInFlight.set(false)
                if (serverDown && !isFinishing && !isDestroyed &&
                    view.url == pageUrl && !isNoPageAssetUrl(view.url)) {
                    Log.i(TAG, "Server went down while $pageUrl was loading; showing No Connection page")
                    showNoPage(view, pageUrl, error ?: "net::ERR_CONNECTION_REFUSED", force = true)
                }
            }
        }, "kiTavern-server-check").apply { isDaemon = true }.start()
    }

    private fun effectivePort(uri: Uri): Int = when {
        uri.port != -1 -> uri.port
        uri.scheme.equals("https", ignoreCase = true) -> 443
        else -> 80
    }

    /**
     * A quick TCP connection attempt to the server (background thread only).
     * Returns the Chromium-style error for a definite failure, or null when the
     * server accepted. No answer within timeoutMs counts as down only when
     * timeoutMeansDown (a hosted server); otherwise the normal load decides.
     */
    private fun quickConnectFailure(host: String, port: Int, timeoutMs: Int,
                                    timeoutMeansDown: Boolean): String? = try {
        Socket().use { it.connect(InetSocketAddress(host, port), timeoutMs) }
        null
    } catch (_: SocketTimeoutException) {
        if (timeoutMeansDown) "net::ERR_CONNECTION_TIMED_OUT" else null
    } catch (_: UnknownHostException) {
        "net::ERR_NAME_NOT_RESOLVED"
    } catch (_: NoRouteToHostException) {
        "net::ERR_ADDRESS_UNREACHABLE"
    } catch (e: ConnectException) {
        // "Network is unreachable" (ENETUNREACH) vs a refused connection.
        if (e.message?.contains("unreachable", ignoreCase = true) == true)
            "net::ERR_ADDRESS_UNREACHABLE" else "net::ERR_CONNECTION_REFUSED"
    } catch (_: Exception) {
        null
    }

    /**
     * After a page loads, confirm it is a real SillyTavern page (scripts run,
     * many elements) rather than an error page or the blank stand-in.
     */
    private fun noteWorkingPage(view: WebView) {
        val tab = tabOf(view) ?: return
        val shownUrl = view.url
        if (!UrlValidator.isValid(shownUrl) || shownUrl == tab.interceptedNoPageUrl) return
        view.evaluateJavascript(
            "(function(){try{return document.getElementsByTagName('*').length;}" +
                "catch(e){return 0;}})();"
        ) { result ->
            val elements = result?.trim()?.toIntOrNull() ?: 0
            if (elements > 40 && view.url == shownUrl) tab.workingPageShown = true
        }
    }

    /**
     * Passes the checker's result to the "No Connection" page, when it changes:
     * the server's answer, and whether this phone has a network at all (always
     * "yes" for a server on the phone itself, which works offline).
     */
    private fun showPingStatusOnNoPage(status: Int) {
        if (!hasWebView || !isNoPageAssetUrl(webView.url)) return
        val host = try { Uri.parse(currentNoPageRetryUrl()).host } catch (_: Exception) { null }
        val online = (host != null && (isOnThisPhone(host) || wasOwnAddress(host))) ||
            phoneHasNetwork()
        val key = if (online) status else -status - 1000 // one number per (status, online)
        if (key == activeTab.lastPingStatusShown) return
        activeTab.lastPingStatusShown = key
        webView.evaluateJavascript(
            "window.__kiTavernNoPageStatus && window.__kiTavernNoPageStatus($status,$online);", null
        )
    }

    /** Hides the page area (in nopage.html's colour) until nopage.html is drawn. */
    private fun coverErrorPage(view: WebView) {
        val tab = tabOf(view) ?: return
        if (tab.errorCoverActive || isNoPageAssetUrl(view.url)) return
        tab.errorCoverActive = true
        (view.parent as? View)?.setBackgroundColor(NO_PAGE_COLOUR)
        view.alpha = 0f
        // Never leave the page hidden if the switch somehow doesn't happen.
        view.postDelayed({ uncoverErrorPage(view) }, 3_000L)
    }

    private fun uncoverErrorPage(view: WebView) {
        val tab = tabOf(view) ?: return
        if (!tab.errorCoverActive) return
        tab.errorCoverActive = false
        view.alpha = 1f
    }

    // Reveal only once nopage.html's first frame is ready to be shown.
    private fun uncoverWhenDrawn(view: WebView) {
        if (tabOf(view)?.errorCoverActive != true) return
        try {
            view.postVisualStateCallback(SystemClock.uptimeMillis(),
                object : WebView.VisualStateCallback() {
                    override fun onComplete(requestId: Long) { uncoverErrorPage(view) }
                })
        } catch (_: Exception) {
            uncoverErrorPage(view)
        }
    }

    /**
     * On this phone: localhost / 127.x.x.x / ::1 / 0.0.0.0, or one of the
     * phone's own current addresses (such as its Wi-Fi IP). Only IP addresses
     * are compared, so no name lookups happen here.
     */
    private fun isOnThisPhone(host: String): Boolean {
        if (isLoopbackHost(host)) return true
        val h = host.trim('[', ']').lowercase()
        if (!looksLikeIpAddress(h)) return false
        val own = currentOwnAddresses()
        ownAddressesSeen.addAll(own)
        return h in own
    }

    // An address this phone used to have but no longer does (Wi-Fi now off).
    private fun wasOwnAddress(host: String): Boolean {
        val h = host.trim('[', ']').lowercase()
        return looksLikeIpAddress(h) && h in ownAddressesSeen && h !in currentOwnAddresses()
    }

    private fun looksLikeIpAddress(h: String): Boolean =
        h.matches(Regex("""\d{1,3}(\.\d{1,3}){3}""")) || (h.contains(':') && !h.contains('.'))

    // Re-read at most every 2 seconds (the checker asks several times a second).
    @Volatile private var ownAddressCache: Pair<Long, Set<String>>? = null

    private fun currentOwnAddresses(): Set<String> {
        val now = SystemClock.uptimeMillis()
        ownAddressCache?.let { (at, set) -> if (now - at < 2_000L) return set }
        val fresh = try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .flatMap { it.inetAddresses.toList() }
                .mapNotNull { it.hostAddress?.substringBefore('%')?.lowercase() }
                .toSet()
        } catch (_: Exception) {
            emptySet()
        }
        ownAddressCache = now to fresh
        return fresh
    }

    // A proxy set for the phone (manual proxy or PAC file) carries the app's
    // traffic; the direct connection check would bypass it, so it's skipped.
    private fun systemProxyInUse(): Boolean {
        if (!System.getProperty("http.proxyHost").isNullOrBlank()) return true
        val proxy = try {
            getSystemService(ConnectivityManager::class.java)?.defaultProxy
        } catch (_: Exception) { null } ?: return false
        return !proxy.host.isNullOrBlank() || proxy.pacFileUrl?.let { it != Uri.EMPTY } == true
    }

    // A proxy's "SillyTavern behind me isn't answering" codes.
    private fun isProxyNotReady(status: Int): Boolean =
        status in 502..504 || status in 520..524 || status == 530

    private fun isLoopbackHost(host: String): Boolean {
        val h = host.trim('[', ']').lowercase()
        return h == "localhost" || h.startsWith("127.") || h == "::1" || h == "0.0.0.0"
    }

    // False only when the phone has no network at all (aeroplane mode, no Wi-Fi
    // and no mobile data). Wi-Fi without internet still counts: a server on
    // the same Wi-Fi works then.
    private fun phoneHasNetwork(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return true
        return try { cm.activeNetwork != null } catch (_: Exception) { true }
    }

    // Treat "http://host:8000" and "http://host:8000/" as the same page.
    private fun sameUrl(a: String, b: String): Boolean =
        a.trimEnd('/').equals(b.trimEnd('/'), ignoreCase = true)

    private fun isNoPageAssetUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return try {
            val uri = Uri.parse(url)
            uri.scheme.equals("file", ignoreCase = true) &&
                uri.path?.endsWith("/android_asset/nopage.html") == true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * The fallback page records the URL that actually failed, which may be a
     * SillyTavern deep link rather than the configured homepage. Retry that URL
     * when possible; do not navigate back to the local error asset.
     * This provider is called only on the main thread by NoPagePinger.
     */
    private fun currentNoPageRetryUrl(): String {
        val configuredUrl = KioskPrefs.getUrl(this)
        if (!hasWebView || !isNoPageAssetUrl(webView.url)) return configuredUrl
        return try {
            Uri.parse(webView.url).getQueryParameter("url")
                ?.takeIf { UrlValidator.isValid(it) }
                ?: configuredUrl
        } catch (_: Exception) {
            configuredUrl
        }
    }

    /**
     * Check the server whenever the app is on screen, the settings pane is
     * closed, and the page actually showing is the fully loaded "No
     * Connection" page. Decided from what is on screen now, not from the
     * order page-load events arrived in.
     */
    private fun shouldPingNoPageTarget(): Boolean {
        // Only the tab on screen is checked (all tabs use the same server).
        return activityResumed &&
            settingsFragment == null &&
            !isFinishing &&
            !isDestroyed &&
            hasWebView &&
            !activeTab.recoveryNavigationPending &&
            webView.isAttachedToWindow &&
            webView.progress >= 100 &&
            isNoPageAssetUrl(webView.url) &&
            SystemClock.uptimeMillis() >= activeTab.certRecoveryPausedUntil
    }

    // The checker's target is SillyTavern on this phone (fast checks), rather
    // than a hosted server (slower checks that allow for mobile data).
    private fun isOnPhoneTarget(target: String): Boolean {
        val host = try { Uri.parse(target).host } catch (_: Exception) { null } ?: return false
        return isOnThisPhone(host) || wasOwnAddress(host)
    }

    /** Runs on the UI thread, after an HTTP 2xx/3xx ping finishes. */
    private fun recoverFromNoPageIfIdle(successfulTarget: String) {
        // The fallback URL or configured URL may have changed during the ping.
        // Recheck state after the network callback to prevent stale navigation.
        if (!shouldPingNoPageTarget() || successfulTarget != currentNoPageRetryUrl()) return

        val tab = activeTab
        tab.recoveryNavigationPending = true // close the race before issuing loadUrl()
        tab.noPageAssetPageFinished = false
        updateNoPagePinger() // recoveryNavigationPending now blocks further pings
        try {
            Log.i(TAG, "Fallback page online again; retrying original website URL")
            tab.view.loadUrl(successfulTarget) // never reload the local nopage.html asset
        } catch (e: Exception) {
            tab.recoveryNavigationPending = false
            tab.noPageAssetPageFinished = isNoPageAssetUrl(tab.view.url) &&
                tab.view.progress >= 100 && !tab.mainFrameLoading
            updateNoPagePinger()
            Log.e(TAG, "Failed to start recovery navigation", e)
        }
    }

    // The checker runs whenever the app is on screen and only contacts the
    // server while shouldPingNoPageTarget() is true; leaving the app stops it.
    private fun updateNoPagePinger() {
        if (!::noPagePinger.isInitialized) return
        if (activityResumed && !isFinishing && !isDestroyed) noPagePinger.start()
        else noPagePinger.stop()
    }

    private fun bindSettingsCallbacks(fragment: SettingsFragment) {
        fragment.onDismiss = { closeSettings() }
        fragment.onReload = {
            if (hasWebView) {
                // The user's Reload button is an explicit navigation request.
                // Drop every saved copy of the site's files first, so updated
                // extensions and scripts always come fresh from the server.
                // Chats, settings and logins are stored separately (not touched).
                webView.clearCache(true)
                webView.loadUrl(KioskPrefs.getUrl(this))
            }
        }
        fragment.onSettingsChanged = { applyRuntimeSettings() }
        fragment.onCloseApp = { closeApp() }
        fragment.tabsProvider = { tabInfos() }
        fragment.onSwitchTab = { id -> switchToTab(id) }
        fragment.onNewTab = { openNewTab() }
        fragment.onCloseTab = { id -> closeTab(id) }
        fragment.onMultipleTabsChanged = { enabled ->
            if (enabled) refreshTabTitles() else closeOtherTabs()
        }
    }

    /**
     * Close App (settings): closes the app completely, like a force stop.
     * Keep Alive stops (its setting is unchanged, so it starts again on the
     * next open), the app leaves the recent apps, and once the page is torn
     * down in onDestroy the process ends, which also forgets server logins.
     */
    private fun closeApp() {
        if (closingApp) return
        closingApp = true
        // Stopped first: once stopped, Android won't restart it when the
        // process ends.
        KeepAliveService.stop(this)
        finishAndRemoveTask()
    }

    private fun showSettings() {
        if (settingsFragment != null) return
        val existing = supportFragmentManager.findFragmentByTag(SETTINGS_TAG) as? SettingsFragment
        if (existing != null) {
            settingsFragment = existing
            bindSettingsCallbacks(existing)
            updateNoPagePinger()
            if (KioskPrefs.getMultipleTabs(this)) refreshTabTitles()
            return
        }

        val fragment = SettingsFragment()
        settingsFragment = fragment
        scheduleKeyboardLiftUpdate()
        bindSettingsCallbacks(fragment)
        supportFragmentManager.beginTransaction()
            .add(android.R.id.content, fragment, SETTINGS_TAG)
            .commit()
        updateNoPagePinger()
        // The tabs list shows each tab's current character and chat.
        if (KioskPrefs.getMultipleTabs(this)) refreshTabTitles()
    }

    private fun closeSettings() {
        val fragment = settingsFragment
            ?: (supportFragmentManager.findFragmentByTag(SETTINGS_TAG) as? SettingsFragment)
            ?: return
        settingsFragment = null
        scheduleKeyboardLiftUpdate()
        supportFragmentManager.beginTransaction()
            .remove(fragment)
            .runOnCommit { updateNoPagePinger() }
            .commit()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        settingsFragment?.let { if (it.handleTouchEvent(event)) return true }
        return super.dispatchTouchEvent(event)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent == null) return
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_RELOAD, false)) {
            if (hasWebView) webView.loadUrl(KioskPrefs.getUrl(this))
            intent.removeExtra(EXTRA_RELOAD)
        }
        updateNoPagePinger()
    }

    override fun onResume() {
        super.onResume()
        for (tab in tabs) tab.view.onResume()
        activityResumed = true
        updateNoPagePinger()
        // No loadUrl() here: returning from another app must not reload SillyTavern.
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        activityHasWindowFocus = hasFocus
        updateNoPagePinger()
    }

    override fun onPause() {
        selectionAutoScroller?.cancelDrag()
        activityResumed = false
        updateNoPagePinger()
        // Do not call WebView.pauseTimers(): it globally pauses JS timers for all WebViews.
        // WebView.onPause() does not pause JS but can pause other background processing;
        // we avoid it here to give SillyTavern the best effort to continue working.
        super.onPause()
    }

    override fun onStop() {
        // The browser picker must not still be showing when we return from the browser.
        ExternalBrowserLauncher.dismissPicker()
        activityResumed = false
        updateNoPagePinger()
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (hasWebView) {
            outState.putString(STATE_LAST_URL, webView.url)
            val webViewState = Bundle()
            try {
                if (webView.saveState(webViewState) != null) {
                    outState.putBundle(STATE_WEBVIEW, webViewState)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Unable to save WebView navigation state", e)
            }
        }
        super.onSaveInstanceState(outState)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Diagnostic only: forcing a reload or clearing the cache here would
        // discard exactly the live page state Keep Alive aims to preserve.
        if (diagnosticsEnabled) {
            Log.w("KiTavernDiagnostics", "Android memory trim level=$level")
        }
    }

    override fun onDestroy() {
        if (isChangingConfigurations && !isFinishing && hasWebView) {
            // Keep the same tabs through rotations/recreation so their DOM and
            // JavaScript heaps survive. The new Activity rebinds their clients.
            webViewHandoff.browser = detachTabs()
        } else if (isFinishing && !closingApp && hasWebView && keepPageAllowed()) {
            // Swiped away: park the live tabs for the next open instead of
            // destroying them (Close App never parks).
            parkedTabs = detachTabs()
        }
        httpLogin.dismissAll()
        findOnPageBar?.dismiss()
        findOnPageBar = null
        for (tab in tabs) (tab.view as? FindOnPageWebView)?.onFindOnPageRequested = null
        activityResumed = false
        if (::container.isInitialized) {
            container.removeCallbacks(keyboardLiftUpdate)
            keyboardLiftUpdateScheduled = false
            val observer = container.viewTreeObserver
            if (observer.isAlive) observer.removeOnGlobalLayoutListener(keyboardLayoutListener)
        }
        invalidateKeyboardLift()
        if (::noPagePinger.isInitialized) noPagePinger.close()
        filePathCallback?.onReceiveValue(null)
        filePathCallback = null
        pendingWebPermission?.deny()
        pendingWebPermission = null
        pendingWebPermissionView = null

        if (hasWebView && !handingOffWebView) {
            for (tab in tabs) destroyTab(tab)
            retainedDownloadBridge?.cancelAllDownloads()
        }

        // IMPORTANT: KeepAliveService is intentionally not stopped here.
        super.onDestroy()

        if (closingApp) {
            // A moment for the service and WebView to finish shutting down.
            Handler(Looper.getMainLooper()).postDelayed({
                android.os.Process.killProcess(android.os.Process.myPid())
            }, 300L)
        }
    }

    private fun keepPageAllowed(): Boolean =
        KioskPrefs.getKeepAlive(this) && KioskPrefs.getKeepPageAfterSwipe(this)

    // Takes every tab off this Activity's screen, ready to be handed over.
    private fun detachTabs(): RetainedTabs {
        for (tab in tabs) {
            (tab.view.parent as? ViewGroup)?.removeView(tab.view)
            (tab.view.context as? MutableContextWrapper)?.baseContext = applicationContext
        }
        handingOffWebView = true
        return RetainedTabs(tabs.toMutableList(), activeTab, blobDownloader)
    }

    // The parked tabs, if any. Thrown away if Keep Alive or the option has
    // been turned off since.
    private fun takeParkedTabs(): RetainedTabs? {
        val parked = parkedTabs ?: return null
        parkedTabs = null
        if (keepPageAllowed()) return parked
        for (tab in parked.tabs) destroyTab(tab)
        try {
            parked.downloads.cancelAllDownloads()
        } catch (e: Exception) {
            Log.w(TAG, "Parked tabs cleanup failed", e)
        }
        return null
    }

    // Web SQL is deprecated in WebView (no replacement); kept on for WebView
    // versions that still have it.
    @Suppress("DEPRECATION")
    private fun WebSettings.enableWebSqlOnOlderWebViews() {
        databaseEnabled = true
    }

    // Android 10+ always scans downloads into the media library (the call is
    // deprecated there and does nothing); older Android needs asking.
    @Suppress("DEPRECATION")
    private fun DownloadManager.Request.scanWithMediaScannerOnOlderAndroid() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) allowScanningByMediaScanner()
    }

}
