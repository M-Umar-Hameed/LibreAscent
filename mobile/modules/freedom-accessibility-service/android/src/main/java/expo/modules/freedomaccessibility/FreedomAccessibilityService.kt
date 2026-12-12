package expo.modules.freedomaccessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.UserManager
import android.widget.ImageView
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.localbroadcastmanager.content.LocalBroadcastManager

/**
 * Freedom Accessibility Service - URL monitoring + Reels detection.
 *
 * Layer 2 + Layer 3 of the content blocking architecture:
 * - Layer 2: Monitors browser URL bars to catch content the VPN didn't block
 * - Layer 3: Detects reels/shorts sections in social media apps
 *
 * When harmful content is detected, broadcasts an event to trigger the overlay.
 */
class FreedomAccessibilityService : AccessibilityService() {

    private val browserMonitor = BrowserUrlMonitor()
    private val reelsDetector = ReelsDetector()
    private val contentMatcher = ContentMatcher()
    private val settingsProtector = SettingsProtector()
    private var currentPackage: String = ""
    // Main thread only. Like currentPackage, but never set to a keyboard or
    // System UI window, which report their own package while the app beneath
    // stays foreground. Scan results are applied only while it still matches.
    private var foregroundAppPackage: String = ""
    private var imePackages: Set<String> = emptySet()
    // Main thread only. False until the first unlock after boot.
    private var stateLoaded = false
    private var unlockReceiver: BroadcastReceiver? = null
    private var adminDisabledReceiver: BroadcastReceiver? = null

    // Instant overlay drawn directly by the accessibility service
    private var windowManager: WindowManager? = null
    private var instantOverlay: FrameLayout? = null
    // Written on the main thread, read by the scan thread before an NSFW scan.
    @Volatile private var isInstantOverlayShowing = false
    // Written on the scan thread by applyBlock, on main by the reels and NSFW
    // overlay posts and the overlay buttons; read on main.
    @Volatile private var reelsOverlayPackage: String? = null
    // Set while the sticky overlay was raised by an NSFW scan, so a reels scan
    // that was already in flight cannot dismiss it as "left reels".
    @Volatile private var nsfwOverlayPackage: String? = null
    private val handler = Handler(Looper.getMainLooper())
    private var sysuiDialogUntil = 0L

    // Browser URL extraction, reels detection and the NSFW keyword scan all
    // make cross-process node lookups that each wait up to 5s; on the main
    // thread that produced 20s service-start ANRs and phone-wide lag in reels
    // apps. They run here, each kind in its own slot: one scan in flight and
    // the newest event pending, so a burst of one kind cannot starve another.
    private val scanThread = HandlerThread("FreedomA11yScan").apply { start() }
    private val scanHandler = Handler(scanThread.looper)

    // A pending browser event gets a full handleBrowserEvent pass once the scan
    // in flight finishes, so the whitelist is computed from the page; a trailing
    // full scan without that context blocked a whitelisted site on a keyword in
    // its body text.
    private class BrowserScan(val event: AccessibilityEvent, val packageName: String, val scopeUpgraded: Boolean)
    private val browserSlot = ScanSlot<BrowserScan>()
    private val reelsSlot = ScanSlot<String>()
    private val nsfwSlot = ScanSlot<String>()
    // Main thread only: gates NSFW scans before any root is fetched.
    private val nsfwRateLimit = PerKeyRateLimit(NSFW_SCAN_MIN_INTERVAL_MS)
    // Main thread only: a trailing-scan token per package, so a browser's NSFW
    // scans and an app's never cancel each other's trailing scan.
    private val nsfwTrailingTokens = HashMap<String, Any>()
    // Main thread only: the same pair for reels content changes, which arrive
    // about ten a second while a feed scrolls.
    private val reelsRateLimit = PerKeyRateLimit(REELS_SCAN_MIN_INTERVAL_MS)
    private val reelsTrailingTokens = HashMap<String, Any>()
    private var packageAddedReceiver: PackageAddedReceiver? = null
    @Volatile private var lastUrlCheckTime: Long = 0
    @Volatile private var consecutiveBlockCount = 0
    @Volatile private var lastCheckUrl: String = ""
    @Volatile private var blockCooldownUntil: Long = 0
    @Volatile private var lastFullScanAt: Long = 0
    @Volatile private var fullScanPending = false
    // The last whitelisted URL-bar domain and its browser, so events that cannot
    // read the URL bar still get context. Read and written on the scan thread
    // only; a foreground change clears it through a post to that thread.
    private var whitelistMemory: PageWhitelist.Memory? = null
    // Scan thread only: whether a browser's current page gets the NSFW labels.
    private val browserLabelScan = HashMap<String, Boolean>()
    // Scan thread only: whether a browser's current page is on a manga site.
    private val browserMangaPage = HashMap<String, Boolean>()
    // True while the expensive event/flag set is subscribed. Guards setServiceInfo
    // so it runs on scope transitions only, never per event.
    private var deepInspectionEnabled = false
    private var scopeDowngradePending = false
    // True when the event being handled is the one that raised the scope to deep,
    // and so was itself processed with the old flags.
    private var scopeUpgradedThisEvent = false
    // When an in-app/detached WebView last announced itself. Such packages cannot
    // be known in advance, so the WebView's own events are the only signal, and a
    // timestamp cannot be pointed at the wrong package by a transient window.
    private var webviewSeenAt: Long = 0

    companion object {
        private const val TAG = "FreedomA11y"
        private const val OVERLAY_DURATION_MS = 5000L
        private val OVERLAY_DISMISS_TOKEN = Any()
        private val SCOPE_TOKEN = Any()
        private val REPROBE_TOKEN = Any()
        private val FULL_SCAN_TOKEN = Any()

        // Content-changed stays subscribed for every package: an in-app WebView
        // lives in a package we cannot enumerate, and its events are the only
        // way to discover it. The device-wide tax this task targets is the two
        // node/window flags, so those plus text and focus events are the part
        // that is scoped to the foreground app.
        private val IDLE_EVENT_TYPES = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                AccessibilityEvent.TYPE_WINDOWS_CHANGED or
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        private val DEEP_EVENT_TYPES = IDLE_EVENT_TYPES or
                AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED or
                AccessibilityEvent.TYPE_VIEW_FOCUSED
        private val IDLE_FLAGS = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        private val DEEP_FLAGS = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        private const val NOTIFICATION_TIMEOUT_MS = 100L
        private val USER_SWITCH_KEYS = listOf("user_switcher_enabled", "add_users_when_locked")
        private const val ADMIN_DISABLED_ACTION = "expo.modules.freedomdeviceadmin.ADMIN_DISABLED"
        private const val ADMIN_RECEIVER_CLASS = "expo.modules.freedomdeviceadmin.FreedomDeviceAdminReceiver"
        private const val ADMIN_REACTIVATE_WINDOW_MS = 20_000L
        // Transient windows (IME, shade, recents, edge panels) report their own
        // package while a monitored app stays foreground. Re-resolve the real
        // foreground window this long after such an event instead of trusting it.
        private const val SCOPE_DOWNGRADE_DELAY_MS = 1000L
        // Flags take effect asynchronously, so the event that triggered an
        // upgrade is handled without them. Re-run the tamper check once they land.
        private const val SCOPE_REPROBE_DELAY_MS = 400L
        // How long a sighting of an in-app WebView holds the deep scope. Long
        // enough to ride out a keyboard or shade round trip and a reading pause;
        // short enough that a closed WebView stops costing anything. Expiry is
        // safe because content-changed events are never unsubscribed, so the next
        // WebView event re-arms the hold before anything can be scanned without it.
        private const val WEBVIEW_HOLD_MS = 5000L
        // ponytail: the full-screen text pass reads every node of every browser
        // window and is the only caller that runs the per-indicator node searches,
        // so it is rate limited rather than run on each of up to ten events per
        // second. Ceiling: one leading scan plus one trailing scan per interval,
        // so a page is recognised up to this much late but never skipped. A
        // per-package or per-URL scan budget if that latency ever matters.
        private const val FULL_SCAN_MIN_INTERVAL_MS = 750L
        // Per-event budget for reels detection and the NSFW scan, checked
        // between node searches.
        private const val APP_SCAN_BUDGET_MS = 300L
        // Reddit/X emit up to ten content-changed events a second while
        // scrolling and each scan is one node search per keyword; a missed
        // frame is fine because scrolling keeps producing events.
        private const val NSFW_SCAN_MIN_INTERVAL_MS = 500L
        private const val REELS_SCAN_MIN_INTERVAL_MS = 250L

        // Built-in keywords for NSFW app scanning (Reddit, Twitter labels)
        private val NSFW_BUILTIN_KEYWORDS = listOf(
            "NSFW",
            "18+",
            "\uD83D\uDD1E",
            "Sensitive content",
            "Content warning",
            "Adult content",
            "Mature content"
        )
        private const val MAX_SCAN_NODES = 1500
        private const val ORDINARY_PAGE_KEYWORDS = 2
        internal val UNINSPECTED_PACKAGES = setOf("com.whatsapp", "com.whatsapp.w4b")

        internal fun builtinNsfwLabel(text: String): String? =
            NSFW_BUILTIN_KEYWORDS.firstOrNull { text.contains(it, ignoreCase = true) }

        // An explicit site missing from every list still gates its door; an
        // article about the subject does not. Alcohol, vaping, gambling and game
        // sites gate theirs too, so a gate counts only beside explicit terms.
        private val AGE_GATE_LABELS = listOf(
            "I am 18 or older",
            "I'm 18 or older",
            "I am over 18",
            "I'm over 18",
            "18+ only",
            "website contains adult content",
            "site contains adult content",
            "contains sexually explicit material"
        )

        private val EXPLICIT_TERMS = setOf(
            "porn", "xxx", "sex", "nude", "naked", "hentai", "nsfw", "milf",
            "fetish", "erotic", "onlyfans", "camgirl", "horny", "slut", "pussy", "cock",
            "boobs", "tits", "anal", "blowjob", "cumshot", "creampie", "gangbang"
        )
        // Matched as a word start; every other term only as a word or its
        // plural, so "cocktails" and "analysis" stay clear.
        private val EXPLICIT_PREFIX_TERMS = setOf("porn", "hentai", "erotic", "fetish")
        private const val EXPLICIT_TERMS_FOR_GATE = 2
        private val NON_ALPHANUMERIC = Regex("[^a-z0-9]+")

        internal fun ageGateLabel(text: String): String? {
            val gate = AGE_GATE_LABELS.firstOrNull { text.contains(it, ignoreCase = true) } ?: return null
            val tokens = text.lowercase().split(NON_ALPHANUMERIC)
            val terms = EXPLICIT_TERMS.count { term ->
                if (term in EXPLICIT_PREFIX_TERMS) tokens.any { it.startsWith(term) }
                else tokens.any { it == term || it == term + "s" }
            }
            return gate.takeIf { terms >= EXPLICIT_TERMS_FOR_GATE }
        }

        @Volatile
        var isRunning: Boolean = false
            private set

        // ponytail: single-entry background cache, process-scoped so it survives
        // the service being disabled and re-enabled (banking mode). The theme
        // holds exactly one image; add an LruCache only if that changes.
        @Volatile
        private var cachedBackground: Bitmap? = null
        @Volatile
        private var cachedBackgroundKey: String = ""
        @Volatile
        private var backgroundDecodeInFlight = false

        // Shared instances for config updates from the Module
        var sharedBrowserMonitor: BrowserUrlMonitor? = null
            private set
        var sharedReelsDetector: ReelsDetector? = null
            private set
        var sharedContentMatcher: ContentMatcher? = null
            private set
        var sharedSettingsProtector: SettingsProtector? = null
            private set

        // Pending configs buffer - holds configs sent before service was ready
        var pendingBrowserConfigs: List<BrowserUrlMonitor.BrowserConfig>? = null

        // Broadcast actions
        const val ACTION_URL_BLOCKED = "expo.modules.freedomaccessibility.URL_BLOCKED"
        const val ACTION_REELS_DETECTED = "expo.modules.freedomaccessibility.REELS_DETECTED"
        const val EXTRA_URL = "url"
        const val EXTRA_DOMAIN = "domain"
        const val EXTRA_MATCH_TYPE = "match_type"
        const val EXTRA_MATCHED_VALUE = "matched_value"
        const val EXTRA_APP_NAME = "app_name"
        const val EXTRA_PACKAGE_NAME = "package_name"
        const val EXTRA_IS_IN_REELS = "is_in_reels"

        // Domains that indicate the browser might be showing proxied/AMP content
        private val SEARCH_ENGINE_PATTERNS = listOf(
            "google.", "bing.com", "duckduckgo.com", "yahoo.", "baidu.com",
            "yandex.", "ecosia.org", "startpage.com", "ampproject.org",
            "webcache.googleusercontent.com", "translate.google"
        )

        // Domain-like pattern used to scan the full-screen text blob fallback scan.
        private val FALLBACK_DOMAIN_PATTERN = Regex("[a-z0-9]([a-z0-9-]*[a-z0-9])?\\.[a-z0-9][a-z0-9-]*[a-z0-9](?:\\.[a-z]{2,})?")
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        isRunning = true
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        // directBootAware binds the service before the first unlock, so it is
        // already running when Settings becomes reachable. The config lives in
        // credential-encrypted storage, which cannot be read until then.
        if (getSystemService(UserManager::class.java).isUserUnlocked) {
            loadState()
            return
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = loadState()
        }
        unlockReceiver = receiver
        registerReceiver(receiver, IntentFilter(Intent.ACTION_USER_UNLOCKED))
        // The unlock may have landed between the check and the registration.
        if (getSystemService(UserManager::class.java).isUserUnlocked) loadState()
    }

    private fun loadState() {
        if (stateLoaded) return
        stateLoaded = true
        unregisterUnlockReceiver()

        // Load persisted browser configs immediately so browsers are recognized
        // before JS has a chance to call updateBrowserConfigs
        browserMonitor.loadPersistedConfigs(this)
        reelsDetector.loadPersistedConfigs(this)
        contentMatcher.loadPersistedData(this)
        scanHandler.post { expo.modules.freedomvpn.BankingApps.installed(applicationContext) }

        sharedBrowserMonitor = browserMonitor
        sharedReelsDetector = reelsDetector
        sharedContentMatcher = contentMatcher
        sharedSettingsProtector = settingsProtector

        // Apply any pending configs that arrived before the service was ready
        applyPendingConfigs()
        imePackages = loadImePackages()

        // Initialize SettingsProtector from persisted state
        val prefs = getSharedPreferences("freedom_settings", MODE_PRIVATE)
        val hardcoreEnabled = prefs.getBoolean("hardcore_mode", false)
        val appPkg = prefs.getString("app_package", packageName) ?: packageName
        settingsProtector.updateConfig(hardcoreEnabled, appPkg)
        Log.i(TAG, "SettingsProtector initialized: hardcore=$hardcoreEnabled, pkg=$appPkg")
        USER_SWITCH_KEYS.forEach {
            contentResolver.registerContentObserver(android.provider.Settings.Global.getUriFor(it), false, userSwitchObserver)
        }
        enforceUserSwitchOff()

        // Start in the idle scope; deep inspection is turned on only while a
        // monitored app is foreground.
        applyServiceScope(deep = false, force = true)

        Log.i(TAG, "Freedom Accessibility Service connected, data loaded: ${browserMonitor.getLoadedBrowserCount()} browsers")

        // Insta-stop on resume: reconnect may follow a banking window ending
        // while a blocked app is foreground. rootInActiveWindow can be null at
        // the instant of connect, so probe shortly after. The same probe seeds
        // the scope, since no window-state change may follow a reconnect.
        handler.postDelayed({
            enforceForegroundIfBlocked()
            syncScopeToForegroundWindow()
        }, 300)

        if (adminDisabledReceiver == null) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) = onAdminDisabled()
            }
            val filter = IntentFilter(ADMIN_DISABLED_ACTION)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(receiver, filter)
            }
            adminDisabledReceiver = receiver
        }

        // PACKAGE_ADDED/PACKAGE_REMOVED are not on the implicit-broadcast
        // exception list, so a manifest receiver never fires on API 26+;
        // register at runtime for the service's lifetime instead.
        if (packageAddedReceiver == null) {
            val filter = IntentFilter(Intent.ACTION_PACKAGE_ADDED).apply {
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addDataScheme("package")
            }
            packageAddedReceiver = PackageAddedReceiver().also { registerReceiver(it, filter) }
        }
    }

    // Switching the admin off is the first step of removing the app, so ask for it
    // straight back; the protector clicks the activate button when the page opens.
    private fun onAdminDisabled() {
        if (!settingsProtector.isHardcoreEnabled()) return
        Log.w(TAG, "Device admin disabled in hardcore mode; requesting activation")
        settingsProtector.allowAdminActivationFor(ADMIN_REACTIVATE_WINDOW_MS)
        try {
            startActivity(
                Intent(android.app.admin.DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
                    .putExtra(
                        android.app.admin.DevicePolicyManager.EXTRA_DEVICE_ADMIN,
                        android.content.ComponentName(packageName, ADMIN_RECEIVER_CLASS)
                    )
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            Log.w(TAG, "Could not open the device admin activation page: ${e.message}")
        }
    }

    private fun unregisterUnlockReceiver() {
        unlockReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (e: IllegalArgumentException) {
                // Not registered — nothing to do.
            }
        }
        unlockReceiver = null
    }

    /**
     * Apply any browser configs that were sent before the service was ready.
     */
    private fun applyPendingConfigs() {
        pendingBrowserConfigs?.let { configs ->
            browserMonitor.updateConfigs(configs, this)
            pendingBrowserConfigs = null
            Log.i(TAG, "Applied ${configs.size} pending browser configs")
        }
    }

    /**
     * Packages that need the expensive event/flag set while they are foreground.
     * Derived from live config, so it follows browser, blocked-app, reels, NSFW
     * and hardcore-mode changes without a separate list.
     */
    private fun needsDeepInspection(packageName: String): Boolean {
        return browserMonitor.isBrowser(packageName) ||
                reelsDetector.isReelsApp(packageName) ||
                contentMatcher.isNsfwMonitoredApp(packageName) ||
                SearchQueryGuard.queryId(packageName) != null ||
                contentMatcher.getAppConfig(packageName) != null ||
                (settingsProtector.isHardcoreEnabled() && isSettingsPackage(packageName))
    }

    private fun isSettingsPackage(packageName: String): Boolean {
        return packageName == "com.android.settings" ||
                packageName == "com.google.android.settings" ||
                packageName.contains("packageinstaller") ||
                packageName.contains("settings") ||
                packageName.contains("manageapp")
    }

    /**
     * Switch the subscription scope. Upgrades apply immediately. A request to
     * downgrade is never trusted on its own: it schedules a re-resolution of the
     * real foreground window, because transient windows report their own package
     * while a monitored app is still in front.
     */
    private fun updateEventScope(deep: Boolean) {
        if (deep) {
            if (deepInspectionEnabled && !scopeDowngradePending) return
            handler.removeCallbacksAndMessages(SCOPE_TOKEN)
            scopeDowngradePending = false
            applyServiceScope(true)
            return
        }
        if (!deepInspectionEnabled || scopeDowngradePending) return
        scopeDowngradePending = true
        handler.postAtTime({
            scopeDowngradePending = false
            applyServiceScope(resolveForegroundScope())
        }, SCOPE_TOKEN, android.os.SystemClock.uptimeMillis() + SCOPE_DOWNGRADE_DELAY_MS)
    }

    /**
     * Resolve the scope the currently focused window actually requires. Anything
     * unresolvable — no root, or our own overlay in front — keeps the current
     * scope rather than dropping coverage on a guess.
     */
    private fun resolveForegroundScope(): Boolean {
        if (android.os.SystemClock.uptimeMillis() - webviewSeenAt < WEBVIEW_HOLD_MS) return true
        val root = rootInActiveWindow ?: return deepInspectionEnabled
        val pkg = root.packageName?.toString()
        root.recycle()
        if (pkg.isNullOrEmpty() || pkg == applicationContext.packageName) return deepInspectionEnabled
        return needsDeepInspection(pkg)
    }

    // Event throttling delays the Users page check; Settings runs unthrottled.
    private var fastSettingsEvents = false

    private fun applyServiceScope(deep: Boolean, force: Boolean = false) {
        if (!force && deep == deepInspectionEnabled) return
        if (deep && !deepInspectionEnabled) scopeUpgradedThisEvent = true
        val info = serviceInfo ?: AccessibilityServiceInfo()
        info.eventTypes = if (deep) DEEP_EVENT_TYPES else IDLE_EVENT_TYPES
        info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
        info.notificationTimeout = if (fastSettingsEvents) 0L else NOTIFICATION_TIMEOUT_MS
        info.flags = if (deep) DEEP_FLAGS else IDLE_FLAGS
        serviceInfo = info
        deepInspectionEnabled = deep
        if (deep) {
            handler.removeCallbacksAndMessages(REPROBE_TOKEN)
            handler.postAtTime({ reprobeSettingsProtection() }, REPROBE_TOKEN,
                android.os.SystemClock.uptimeMillis() + SCOPE_REPROBE_DELAY_MS)
        }
    }

    /**
     * A confirmation dialog can be fully rendered before the deep flags land and
     * emit nothing afterwards to retry on, so re-run the tamper check once they
     * have. Only the settings/installer path needs this; the other consumers get
     * a steady stream of content-changed events to retry on.
     */
    private fun reprobeSettingsProtection() {
        if (!settingsProtector.isHardcoreEnabled()) return
        val root = rootInActiveWindow ?: return
        val pkg = root.packageName?.toString()
        if (!pkg.isNullOrEmpty() && isSettingsPackage(pkg)) {
            settingsProtector.checkSettingsScreen(this, pkg, root)
        }
        root.recycle()
    }

    /**
     * Enabled keyboards plus the selected one. The selected one is read from
     * settings as well because package visibility can hide enabled IMEs from
     * the list, never the one serving input. Refreshed on each connect.
     */
    private fun loadImePackages(): Set<String> {
        val packages = mutableSetOf<String>()
        try {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            imm.enabledInputMethodList.mapTo(packages) { it.packageName }
            android.provider.Settings.Secure.getString(contentResolver, android.provider.Settings.Secure.DEFAULT_INPUT_METHOD)
                ?.substringBefore('/')
                ?.takeIf { it.isNotEmpty() }
                ?.let { packages.add(it) }
        } catch (e: Exception) {
            // Runs in onServiceConnected; an empty set only weakens the guard.
            Log.w(TAG, "Failed to list input methods: ${e.message}")
        }
        return packages
    }

    /**
     * Seed the scope from the currently focused window, for the case where the
     * service (re)connects while a monitored app is already foreground.
     */
    private fun syncScopeToForegroundWindow() {
        applyServiceScope(resolveForegroundScope())
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !stateLoaded) return

        val packageName = event.packageName?.toString() ?: return

        // Skip our own app's events
        if (packageName == applicationContext.packageName) return

        scopeUpgradedThisEvent = false

        // Always intercept raw webview events even if the OS attributes them to a different package
        // (Samsung Internet often delegates rendering to Android System Webview in a detached process)
        val classNameStr = event.className?.toString()?.lowercase() ?: ""
        val isDetachedWebview = classNameStr.contains("chromium") || classNameStr.contains("webview") ||
                classNameStr.contains("geckoview") || classNameStr.contains("sandboxed_process")

        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            Log.d(TAG, "WINDOW STATE CHANGED | Pkg: $packageName | Class: $classNameStr")
        }

        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            settingsProtector.isHardcoreEnabled() &&
            SettingsProtector.isIntrusionDetectionScreen(packageName, classNameStr)) {
            Log.w(TAG, "Protection: Intrusion Detection screen. Navigating back.")
            performGlobalAction(GLOBAL_ACTION_BACK)
            return
        }

        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            settingsProtector.isHardcoreEnabled() && browserMonitor.isBrowser(packageName)) {
            rootInActiveWindow?.let { root ->
                try {
                    settingsProtector.checkBrowserExtensionScreen(this, root)
                } finally {
                    root.recycle()
                }
            }
        }

        if (packageName == "com.android.systemui" && settingsProtector.isHardcoreEnabled()) {
            // A dialog's rows render after its window-state event, so keep checking briefly.
            val now = android.os.SystemClock.uptimeMillis()
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                if (classNameStr.contains("createuser")) {
                    performGlobalAction(GLOBAL_ACTION_HOME)
                    return
                }
                if (classNameStr.contains("dialog") || classNameStr.contains("user")) sysuiDialogUntil = now + 2000
            }
            if (now < sysuiDialogUntil) {
                val root = rootInActiveWindow
                try {
                    if (root != null && settingsProtector.checkUserSwitcher(this, root)) {
                        sysuiDialogUntil = 0L
                        return
                    }
                } finally {
                    root?.recycle()
                }
            }
        }

        val isBlockedApp = contentMatcher.getAppConfig(packageName) != null || ExplicitApps.matches(packageName)
        val isSettingsApp = settingsProtector.isHardcoreEnabled() && isSettingsPackage(packageName)

        // Track current foreground app
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            // ponytail: scope follows the foreground package only. A config change
            // made while its own app is already foreground takes effect on the next
            // window-state change; push an update from the module if that ever matters.
            updateEventScope(isDetachedWebview || needsDeepInspection(packageName))
            if (!TransientWindows.isTransient(packageName, imePackages)) {
                val fast = settingsProtector.isHardcoreEnabled() && isSettingsPackage(packageName)
                if (fast != fastSettingsEvents) {
                    fastSettingsEvents = fast
                    applyServiceScope(deepInspectionEnabled, force = true)
                }
            }
            if (packageName != foregroundAppPackage &&
                !TransientWindows.isTransient(packageName, imePackages)) {
                foregroundAppPackage = packageName
                nsfwTrailingTokens.values.forEach(handler::removeCallbacksAndMessages)
                reelsTrailingTokens.values.forEach(handler::removeCallbacksAndMessages)
                // Queued behind any scan of the previous app, ahead of the new app's.
                scanHandler.post { whitelistMemory = null }
            }
            if (packageName != currentPackage) {
                // User switched apps - reset reels state for both old and new app
                // so detection fires fresh when (re-)entering a reels app.
                if (currentPackage.isNotEmpty() && reelsDetector.resetState(currentPackage)) {
                    broadcastReelsDetected(ReelsDetector.DetectionResult("App", currentPackage, false))
                }
                reelsDetector.resetState(packageName)
                currentPackage = packageName
                lastCheckUrl = ""
                lastUrlCheckTime = 0
                consecutiveBlockCount = 0
                // A scan for the previous app must not rate limit the new one's first.
                lastFullScanAt = 0
                scanHandler.removeCallbacksAndMessages(FULL_SCAN_TOKEN)
                fullScanPending = false
                // Dismiss any lingering overlay - but never dismiss a reels
                // overlay here. The reels overlay is dismissed only by the
                // "I understand" button handler, which sends the user home/back.
                if (reelsOverlayPackage == null) {
                    hideInstantOverlay()
                }
            }
        }

        // Until a window-state change names the foreground app, the first
        // non-transient package seen stands in, so a monitored app already in
        // front at connect is not left unguarded.
        foregroundAppPackage = TransientWindows.seed(
            foregroundAppPackage, packageName, applicationContext.packageName, imePackages)

        // Banking apps and WhatsApp are only tracked as the foreground app,
        // never inspected, unless the user blocked them.
        if (!isBlockedApp && packageName in UNINSPECTED_PACKAGES) return
        val banks = expo.modules.freedomvpn.BankingApps.cached()
        if (!isBlockedApp &&
            banks?.contains(packageName) ?: expo.modules.freedomvpn.BankingApps.isKnown(packageName)) {
            // Banks refuse to sign in while any accessibility service is on.
            // A toast is not the bank coming to the front.
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                event.className?.contains("Toast") != true) {
                BankingModeManager.startAuto(this, packageName)
            }
            return
        }

        val isNsfwMonitored = contentMatcher.isNsfwMonitoredApp(packageName) ||
            SearchQueryGuard.queryId(packageName) != null
        val shouldHandleAsBrowser =
            browserMonitor.isBrowser(packageName) || isDetachedWebview

        if (isDetachedWebview) {
            // An in-app WebView in an otherwise unmonitored app is only ever
            // announced by its own events, so upgrade on sight and hold the scope
            // for a while after the last sighting.
            webviewSeenAt = android.os.SystemClock.uptimeMillis()
            updateEventScope(true)
        }

        if (!shouldHandleAsBrowser && !isBlockedApp && !isSettingsApp && !reelsDetector.isReelsApp(packageName) && !isNsfwMonitored) {
            if (classNameStr.contains("browser") || classNameStr.contains("web")) {
                Log.d(TAG, "SAMSUNG DEBUG: Ignored event from non-monitored package | Pkg: $packageName | Class: $classNameStr")
            }
            return
        }

        try {
            // Check Device Admin activity by class name (doesn't need a root)
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                if (settingsProtector.checkActivityClass(this, event)) return
            }

            // Route to appropriate handler
            val appConfig = contentMatcher.getAppConfig(packageName)
            when {
                ExplicitApps.matches(packageName) -> {
                    // Also on content changes: a single-activity reader turning
                    // pages after a reconnect emits nothing else.
                    if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                        foregroundAppPackage == packageName) {
                        showInstantOverlay(packageName, "Explicit app blocked")
                        performGlobalAction(GLOBAL_ACTION_HOME)
                    }
                }
                appConfig != null -> {
                    // Block only on actual foreground launch (window-state change).
                    // System popups that render under a blocked app's package —
                    // e.g. the Play Protect scan dialog layered over the package
                    // installer, attributed to com.android.vending — emit only
                    // content-changed events and must not trip the app block.
                    if ((event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || isScreenPinned()) &&
                        !isSystemServedDialog(classNameStr)) {
                        Log.w(TAG, "Blocking app launch: $packageName (Config: ${appConfig.appName}, surveillance: ${appConfig.surveillanceType})")
                        showInstantOverlay(packageName, "${appConfig.appName} is blocked", appConfig.surveillanceType, appConfig.surveillanceValue)
                        // Only go home for hard blocks - timer/click overlays need user interaction
                        if (appConfig.surveillanceType == "none") {
                            performGlobalAction(GLOBAL_ACTION_HOME)
                        }
                    }
                }
                shouldHandleAsBrowser -> {
                    // The system recycles the event once this returns.
                    val scan = BrowserScan(AccessibilityEvent.obtain(event), packageName, scopeUpgradedThisEvent)
                    postScan(browserSlot, scan, ::runBrowserScan) { it.event.recycle() }
                }
                // Nothing to learn while our block overlay covers the app.
                isInstantOverlayShowing && reelsOverlayPackage == packageName -> {}
                reelsDetector.isReelsApp(packageName) -> {
                    if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                        reelsRateLimit.acquire(packageName, android.os.SystemClock.uptimeMillis())
                        postScan(reelsSlot, packageName, ::handleReelsEvent)
                    } else {
                        requestReelsScan(packageName)
                    }
                    if (isNsfwMonitored) requestNsfwScan(packageName)
                }
                isNsfwMonitored -> {
                    requestNsfwScan(packageName)
                }
                isSettingsApp -> {
                    val rootNode = rootInActiveWindow
                    settingsProtector.checkSettingsScreen(this, packageName, rootNode)
                    rootNode?.recycle()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error processing accessibility event: ${e.message}")
        }
    }

    /**
     * Play Store serves some UIs that aren't the store itself and must not be
     * blocked when Play Store is a blocked app — notably the in-app review
     * (rating) card, which is a transparent finsky/Play Core activity overlaid
     * on the host app. Identify those by activity class so the app block skips
     * them. classNameStr is already lowercased by the caller.
     */
    private fun isSystemServedDialog(classNameStr: String): Boolean {
        return classNameStr.contains("inappreview") ||
                classNameStr.contains("playcoredialogwrapper")
    }

    /**
     * Runs [item] on the scan thread unless a scan of the same kind is in
     * flight, in which case it becomes that slot's pending item. On completion
     * the pending item runs next without the slot ever going idle, so the newest
     * event always gets a full pass and nothing queues beyond it.
     */
    private fun <T : Any> postScan(
        slot: ScanSlot<T>,
        item: T,
        scan: (T) -> Unit,
        onDisplaced: (T) -> Unit = {}
    ) {
        val (runNow, displaced) = slot.offer(item)
        displaced?.let(onDisplaced)
        if (runNow) runScan(slot, item, scan)
    }

    private fun <T : Any> runScan(slot: ScanSlot<T>, item: T, scan: (T) -> Unit) {
        scanHandler.post {
            try {
                scan(item)
            } catch (e: Exception) {
                Log.w(TAG, "Scan failed: ${e.message}")
            } finally {
                slot.finish()?.let { runScan(slot, it, scan) }
            }
        }
    }

    // The root is fetched here rather than on the main thread: during a scroll
    // burst most events end up pending, and a root fetched for them was thrown away.
    private fun runBrowserScan(scan: BrowserScan) {
        val root = rootInActiveWindow
        try {
            handleBrowserEvent(scan.event, root, scan.packageName, scan.scopeUpgraded)
        } finally {
            root?.recycle()
            scan.event.recycle()
        }
    }

    /**
     * Main thread. Rate limited per package before any root is fetched. A
     * rejected event gets one trailing scan when the interval ends, so the
     * screen a scroll burst stops on is still checked.
     */
    private fun requestNsfwScan(packageName: String) =
        requestRateLimitedScan(nsfwRateLimit, nsfwTrailingTokens, nsfwSlot, packageName, ::handleNsfwScan)

    private fun requestReelsScan(packageName: String) =
        requestRateLimitedScan(reelsRateLimit, reelsTrailingTokens, reelsSlot, packageName, ::handleReelsEvent)

    /** Scans now if [limit] allows, else once when it next does, so a burst's last screen is scanned. */
    private fun requestRateLimitedScan(
        limit: PerKeyRateLimit,
        tokens: HashMap<String, Any>,
        slot: ScanSlot<String>,
        packageName: String,
        scan: (String) -> Unit
    ) {
        val wait = limit.acquire(packageName, android.os.SystemClock.uptimeMillis())
        if (wait == 0L) {
            postScan(slot, packageName, scan)
            return
        }
        val token = tokens.getOrPut(packageName) { Any() }
        handler.removeCallbacksAndMessages(token)
        handler.postAtTime({ requestRateLimitedScan(limit, tokens, slot, packageName, scan) }, token,
            android.os.SystemClock.uptimeMillis() + wait)
    }

    /**
     * Handle a browser event - extract URLs and check for blocked content.
     * Scans ALL windows belonging to the browser (not just the active window)
     * to catch AMP bars, secondary URL indicators, etc.
     */
    private fun handleBrowserEvent(
        event: AccessibilityEvent,
        rootNode: android.view.accessibility.AccessibilityNodeInfo?,
        packageName: String,
        scopeUpgraded: Boolean
    ) {
        // After a block, suppress further checks for 3s to let the Home action complete
        // and prevent background CONTENT_CHANGED events from re-triggering the block
        if (System.currentTimeMillis() < blockCooldownUntil) return

        val extraction = browserMonitor.extractUrlCandidatesWithWindows(event, { windows }, rootNode, packageName)
        val candidates = extraction?.candidates.orEmpty()
        val urlBar = extraction?.urlBar

        if (candidates.isEmpty()) {
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                Log.d(TAG, "Browser $packageName: URL extraction returned null")
            }
            // The flags this event just asked for land asynchronously, so it was
            // handled without them. A WebView in a package we do not monitor may
            // emit nothing further to retry on, so queue one pass for once they
            // are live. Null package: the WebView's events carry a different
            // package than the window that hosts it.
            if (scopeUpgraded) scheduleTrailingFullScan(null, null, false)
            return
        }

        // Check if we should perform a broader visual scan (if we only found search engine URLs).
        // An image or video search always gets it: its results carry captions and
        // source sites that read as other URLs, and the query is not checked there.
        val searchWebViews = candidates.all { url ->
            SEARCH_ENGINE_PATTERNS.any { pattern -> url.contains(pattern) }
        } || candidates.any { BrowserUrlMonitor.isSearchMediaVertical(it) }


        val now = System.currentTimeMillis()
        var blockedResult: ContentMatcher.MatchResult? = null
        var blockedCandidate = ""
        var blockMessage: String? = null
        var allowedCandidate = candidates.first()

        // Only the URL bar says which site this is. Page text names other sites
        // in links, captions and footers, and a whitelisted one there switched
        // keyword checks off for the whole page.
        val (contextDomain, memory) = PageWhitelist.resolve(
            packageName, urlBar, contentMatcher::isWhitelisted, whitelistMemory,
            android.os.SystemClock.uptimeMillis())
        whitelistMemory = memory
        val pageWhitelisted = contextDomain != null

        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            if (Math.random() < 0.1) {
                Log.d(TAG, "Raw Candidates from $packageName: $candidates")
            }
        } else {
            Log.d(TAG, "Raw Candidates from $packageName: $candidates")
        }

        // Check ALL candidates against the content matcher
        for (candidate in candidates) {
            val result = contentMatcher.isUrlBlocked(candidate, contextDomain)
            if (result.blocked) {
                blockedResult = result
                blockedCandidate = candidate
                break
            } else if (candidate.length > 5 && !candidate.contains("google.") && !candidate.contains("bing.com")) {
                allowedCandidate = candidate
            }
        }

        // Sites blocked in browsers only. The address bar alone says where the user
        // is: page text names them in footers and links on unrelated sites.
        if (blockedResult == null && urlBar != null) {
            UrlBarOnlyBlocks.hostFor(urlBar)?.let { host ->
                blockedResult = ContentMatcher.MatchResult(true, ContentMatcher.MatchType.DOMAIN, host)
                blockedCandidate = urlBar
            }
        }

        // Shorts and reels on the web, for the apps whose reels the user blocked.
        // URL bar only: a results page links to them without playing them.
        if (blockedResult == null && urlBar != null) {
            reelsDetector.enabledAppForUrl(urlBar)?.let { app ->
                blockedResult = ContentMatcher.MatchResult(true, ContentMatcher.MatchType.DOMAIN, urlBar.substringBefore('/'))
                blockedCandidate = urlBar
                blockMessage = "${app.name} Reels blocked"
            }
        }

        // Secondary fallback for Chrome/Samsung Internet hidden URLs or AMP masks
        // If current URL bar just says "google.com", we scan the entire visible screen
        // as a large string blob and check for any blocked domains or keywords.
        if (blockedResult == null && searchWebViews && rootNode != null) {
            if (now - lastFullScanAt >= FULL_SCAN_MIN_INTERVAL_MS) {
                lastFullScanAt = now
                scanFullScreenForBlock(rootNode, packageName, contextDomain, pageWhitelisted)?.let {
                    blockedResult = it.first
                    blockedCandidate = it.second
                }
            } else {
                // The suppressed event may be the last of its burst, so a page that
                // finishes rendering inside the interval would otherwise never be
                // scanned at all. One trailing pass covers that.
                scheduleTrailingFullScan(packageName, contextDomain, pageWhitelisted)
            }
        }

        val matched = blockedResult
        if (matched == null) {
            // URL is Allowed
            if (allowedCandidate != lastCheckUrl || now - lastUrlCheckTime > 300) {
                lastCheckUrl = allowedCandidate
                lastUrlCheckTime = now
                Log.d(TAG, "URL allowed: $allowedCandidate (from ${candidates.size} candidates)")
            }
            // Every page gets the keyword scan: an explicit site missing from
            // the lists names itself in its text. The NSFW labels apply only on
            // the sites of NSFW-monitored apps, decided by the last URL bar read,
            // since browsers hide it while scrolling. Keyed by the browser
            // package so it and the app never share a slot.
            if (urlBar != null) {
                browserLabelScan[packageName] =
                    NsfwWeb.shouldScan(urlBar, pageWhitelisted, contentMatcher::isNsfwMonitoredApp)
                browserMangaPage[packageName] = MangaPages.isMangaSite(urlBar)
            }
            if (!pageWhitelisted) handler.post { requestNsfwScan(packageName) }
            return
        }

        // We have a Block!
        if (blockedCandidate == lastCheckUrl && now - lastUrlCheckTime < 300) return

        applyBlock(packageName, blockedCandidate, matched, blockMessage ?: "${matched.matchedValue} is blocked")
    }

    /**
     * Scan the whole visible screen as one text blob for a blocked keyword or
     * domain. This is the fallback for hidden URLs and AMP/proxy masks, where the
     * URL bar reads as a search engine throughout.
     *
     * @return the match and the text it was found in, or null if nothing matched.
     */
    private fun scanFullScreenForBlock(
        rootNode: android.view.accessibility.AccessibilityNodeInfo,
        packageName: String,
        contextDomain: String?,
        pageWhitelisted: Boolean
    ): Pair<ContentMatcher.MatchResult, String>? {
        val sb = StringBuilder()
        sb.append(browserMonitor.extractAllText(rootNode))

        // Samsung Internet leaves WebView children unpopulated until an explicit
        // node text search forces them.
        browserMonitor.searchWebViewForUrls(rootNode, deep = true)
            .forEach { sb.append(' ').append(it) }

        try {
            for (window in windows) {
                if (window.id != rootNode.windowId) {
                    val windowRoot = window.root
                    if (windowRoot != null) {
                        if (windowRoot.packageName?.toString() == packageName) {
                            sb.append(" ").append(browserMonitor.extractAllText(windowRoot))
                        }
                        windowRoot.recycle()
                    }
                }
            }
        } catch (_: Exception) {}

        val fullText = sb.toString()
        if (fullText.isBlank()) return null

        // 1. Keyword check on the full blob - skip if page is whitelisted
        if (!pageWhitelisted) {
            val matchedKeyword = contentMatcher.findMatchingKeywordDirectly(fullText)
            if (matchedKeyword != null) {
                Log.w(TAG, "SAMSUNG BLOCK: Found keyword [$matchedKeyword] in visual text")
                return ContentMatcher.MatchResult(true, ContentMatcher.MatchType.KEYWORD, matchedKeyword) to matchedKeyword
            }
        }

        // 2. Regex Scan: Find everything that looks like a domain in the blob
        val lowerText = fullText.lowercase()
        // PASS A: Standard matching
        for (match in FALLBACK_DOMAIN_PATTERN.findAll(lowerText)) {
            val word = match.value
            if (word.length > 5) {
                val result = contentMatcher.isUrlBlocked(word, contextDomain)
                if (result.blocked) {
                    Log.w(TAG, "SAMSUNG BLOCK: Found domain [$word] in visual text via Regex")
                    return result to word
                }
            }
        }

        // PASS B: Compact matching (catch "y o u t u b e . c o m")
        val compactText = lowerText.replace(" ", "")
        for (match in FALLBACK_DOMAIN_PATTERN.findAll(compactText)) {
            val word = match.value
            if (word.length > 5) {
                val result = contentMatcher.isUrlBlocked(word, contextDomain)
                if (result.blocked) {
                    Log.w(TAG, "SAMSUNG BLOCK: Found compact domain [$word] in visual text via Regex")
                    return result to word
                }
            }
        }
        return null
    }

    /**
     * Run one full-screen scan after the rate limit expires, against whatever is
     * foreground then. Only one is ever queued. A null packageName accepts
     * whichever package is foreground at fire time, for callers whose event
     * package is not the package of the window being rendered.
     */
    private fun scheduleTrailingFullScan(
        packageName: String?,
        contextDomain: String?,
        pageWhitelisted: Boolean
    ) {
        if (fullScanPending) return
        fullScanPending = true
        scanHandler.postAtTime({
            fullScanPending = false
            if (System.currentTimeMillis() < blockCooldownUntil) return@postAtTime
            val root = rootInActiveWindow ?: return@postAtTime
            val livePackage = root.packageName?.toString()
            if (livePackage != null && (packageName == null || livePackage == packageName)) {
                lastFullScanAt = System.currentTimeMillis()
                // No extraction ran before this scan, so it starts its own budget.
                browserMonitor.beginBudget()
                scanFullScreenForBlock(root, livePackage, contextDomain, pageWhitelisted)?.let {
                    applyBlock(livePackage, it.second, it.first)
                }
            }
            root.recycle()
        }, FULL_SCAN_TOKEN, android.os.SystemClock.uptimeMillis() + FULL_SCAN_MIN_INTERVAL_MS)
    }

    private fun applyBlock(
        packageName: String,
        blockedCandidate: String,
        blockedResult: ContentMatcher.MatchResult,
        message: String = "${blockedResult.matchedValue} is blocked"
    ) {
        val now = System.currentTimeMillis()
        lastCheckUrl = blockedCandidate
        lastUrlCheckTime = now
        consecutiveBlockCount++

        Log.i(TAG, "Blocked URL: $blockedCandidate (${blockedResult.matchType}: ${blockedResult.matchedValue}) - Attempt $consecutiveBlockCount")

        // Show instant overlay with the actual blocked reason. Held until "I
        // understand", like the reels and NSFW overlays: the navigation below
        // brings the launcher forward, and the app-switch handler used to hide
        // the overlay ~0.3s after it appeared.
        reelsOverlayPackage = packageName
        showInstantOverlay(packageName, message)

        // Suppress further checks for 3s so background events don't re-trigger
        blockCooldownUntil = now + 3000

        // Then navigate away from blocked content
        openBlankPage(packageName)

        // If the user is still on the same blocked URL after multiple attempts, be more aggressive
        if (consecutiveBlockCount > 3) {
            Log.w(TAG, "Block persistent! Performing GLOBAL_ACTION_HOME")
            performGlobalAction(GLOBAL_ACTION_HOME)
            consecutiveBlockCount = 0
        }

        // Also broadcast for JS layer
        broadcastUrlBlocked(blockedCandidate, blockedResult)
    }

    /**
     * Handle a reels app event - detect reels/shorts section.
     */
    private fun handleReelsEvent(packageName: String) {
        val rootNode = rootOf(packageName) ?: return
        val deadline = android.os.SystemClock.uptimeMillis() + APP_SCAN_BUDGET_MS
        val result = try {
            reelsDetector.detectReels(rootNode, packageName, deadline)
        } finally {
            rootNode.recycle()
        } ?: return

        // Applied on main against foregroundAppPackage, which only main writes: a
        // scan of app A can finish after the switch to B, and a sticky overlay
        // raised then would sit over B.
        handler.post {
            if (!isForeground(packageName)) {
                // The switch already reset this package; drop what the stale scan wrote.
                reelsDetector.resetState(packageName)
                return@post
            }
            if (result.isInReels) {
                Log.i(TAG, "Reels detected in ${result.appName}")
                reelsOverlayPackage = packageName
                showInstantOverlay(packageName, "${result.appName} Reels blocked", requireForeground = true)
            } else if (nsfwOverlayPackage != packageName) {
                Log.i(TAG, "User left reels in ${result.appName}")
                reelsOverlayPackage = null
                hideInstantOverlay()
            }
            broadcastReelsDetected(result)
        }
    }

    // Set on main once a block overlay is actually applied, read on the scan thread.
    @Volatile private var lastNsfwBlockTime = 0L

    private fun handleNsfwScan(packageName: String) {
        if (isInstantOverlayShowing) return

        val now = System.currentTimeMillis()
        if (now - lastNsfwBlockTime < 2000) return

        val rootNode = rootOf(packageName) ?: return
        try {
            scanNsfwKeywords(rootNode, packageName, now)
        } finally {
            rootNode.recycle()
        }
    }

    private fun scanNsfwKeywords(
        rootNode: android.view.accessibility.AccessibilityNodeInfo,
        packageName: String,
        now: Long
    ) {
        val queryId = SearchQueryGuard.queryId(packageName)
        if (queryId != null) {
            val query = rootNode.findAccessibilityNodeInfosByViewId(queryId)
                .joinToString("\n") { it.text?.toString().orEmpty() }
            val hit = contentMatcher.findMatchingKeywordDirectly(query) ?: return
            Log.i(TAG, "Search keyword '$hit' found in $packageName")
            blockExplicit(packageName, now)
            return
        }
        // One walk over visible text: Compose screens (X) expose no text to
        // findAccessibilityNodeInfosByText, so a per-keyword search misses them.
        val text = contentMatcher.withoutWhitelistedNames(visibleText(
            rootNode,
            android.os.SystemClock.uptimeMillis() + APP_SCAN_BUDGET_MS,
            ContentSettingGuard.RULES[packageName]
        ))
        if (text.isBlank()) return
        // NSFW labels count only in the monitored social apps and on their
        // sites. Any other page, an app's own web view included (Drive shows
        // documents in one), is ordinary: "18+" in a document is not a tag.
        val monitoredApp = contentMatcher.isNsfwMonitoredApp(packageName)
        val labels = monitoredApp || browserLabelScan[packageName] == true
        val manga = !monitoredApp && browserMangaPage[packageName] == true
        // An ordinary or manga page needs two unrelated keywords: an article
        // or a safe title that names the subject once is not explicit content.
        val keyword = (if (labels) builtinNsfwLabel(text) else null)
            ?: (if (manga) MangaPages.adultGenre(text) else null)
            ?: ageGateLabel(text)
            ?: (if (!labels) contentMatcher.findDistinctKeywords(text, ORDINARY_PAGE_KEYWORDS)
                else contentMatcher.findMatchingKeywordDirectly(text))
            ?: return
        Log.i(TAG, "NSFW keyword '$keyword' found in $packageName")
        blockExplicit(packageName, now)
    }

    private fun blockExplicit(packageName: String, now: Long) {
        // On main against foregroundAppPackage, as for reels. A match
        // dropped as stale must not start the cooldown.
        handler.post {
            if (!isForeground(packageName)) return@post
            lastNsfwBlockTime = now
            reelsOverlayPackage = packageName
            nsfwOverlayPackage = packageName
            showInstantOverlay(packageName, "Explicit content blocked", requireForeground = true)
        }
    }

    private fun holdSetting(label: android.view.accessibility.AccessibilityNodeInfo, rule: ContentSettingGuard.Rule) {
        // A Compose row merges its label into the checkable row itself; only a
        // label that is not checkable looks to its own row, never past a list.
        if (label.isCheckable) {
            if (label.isChecked != rule.safeChecked) {
                Log.i(TAG, "Content setting '${rule.labelPrefix}' reset")
                label.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
            }
            return
        }
        val row = label.parent ?: return
        if (row.isScrollable) {
            row.recycle()
            return
        }
        val toggle = findCheckable(row)
        if (toggle != null && toggle.isChecked != rule.safeChecked) {
            Log.i(TAG, "Content setting '${rule.labelPrefix}' reset")
            toggle.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
        }
        if (toggle !== row) toggle?.recycle()
        row.recycle()
    }

    /** [row] itself when checkable (Compose rows), else its first checkable descendant (a CheckBox or Switch). */
    private fun findCheckable(row: android.view.accessibility.AccessibilityNodeInfo): android.view.accessibility.AccessibilityNodeInfo? {
        if (row.isCheckable) return row
        for (i in 0 until row.childCount) {
            val child = row.getChild(i) ?: continue
            val hit = findCheckable(child)
            if (hit !== child) child.recycle()
            if (hit != null) return hit
        }
        return null
    }

    /**
     * Text and descriptions of on-screen nodes, stopping at [deadline] or
     * [MAX_SCAN_NODES]. An app's own content settings name 18+ content, so a
     * setting in [settings] is flipped back to its safe state and left out of
     * the text, keeping its page open.
     */
    private fun visibleText(
        root: android.view.accessibility.AccessibilityNodeInfo,
        deadline: Long,
        settings: List<ContentSettingGuard.Rule>?
    ): String {
        val sb = StringBuilder()
        var visited = 0
        fun walk(node: android.view.accessibility.AccessibilityNodeInfo) {
            if (++visited > MAX_SCAN_NODES || android.os.SystemClock.uptimeMillis() > deadline) return
            if (!node.isVisibleToUser) return
            val label = node.text?.toString()
            val rule = if (settings != null && label != null) ContentSettingGuard.ruleFor(settings, label) else null
            if (rule != null) {
                holdSetting(node, rule)
            } else if (label != null && label !in ContentSettingGuard.SAFE_LABELS) {
                sb.append(label).append('\n')
            }
            node.contentDescription?.let { sb.append(it).append('\n') }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                walk(child)
                child.recycle()
            }
        }
        try { walk(root) } catch (_: Exception) {}
        return sb.toString()
    }

    /**
     * Navigate browser away from blocked content.
     *
     * Strategy:
     * 1. Bring our own app to the foreground (immediate, reliable block)
     * 2. Then press Back via accessibility to leave the blocked page in the browser
     *
     * This works for ALL browsers including Firefox, which rejects about:blank
     * and data: URI intents.
     */
    private fun openBlankPage(browserPackage: String) {
        if (!browserMonitor.isBrowser(browserPackage)) {
            performGlobalAction(GLOBAL_ACTION_HOME)
            return
        }

        // 1. Immediately press Back to pop the browser stack/history
        performGlobalAction(GLOBAL_ACTION_BACK)
        
        // 2. Safely trigger Home after a short delay so the system registers it.
        // We removed the ACTION_VIEW intent because it was dragging the browser 
        // back to the foreground and canceling the Home action!
        handler.postDelayed({
            performGlobalAction(GLOBAL_ACTION_HOME)
            
            // Backup Home Intent just in case the Global Action fails
            try {
                val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_HOME)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(homeIntent)
            } catch (_: Exception) {}
            
        }, 150)
        
        Log.d(TAG, "Navigating away from $browserPackage (Back + Home)")
    }

    /**
     * Show a full-screen blocking overlay INSTANTLY using the accessibility
     * service's own window manager. This avoids the delay of starting a
     * separate service via startService().
     *
     * The overlay auto-hides after OVERLAY_DURATION_MS.
     */
    private fun loadThemeFromPrefs(): org.json.JSONObject {
        val prefs = getSharedPreferences("freedom_settings", MODE_PRIVATE)
        val json = prefs.getString("overlay_theme", null)
        return if (json != null) {
            try { org.json.JSONObject(json) } catch (_: Exception) { org.json.JSONObject() }
        } else org.json.JSONObject()
    }

    @Synchronized
    private fun showInstantOverlay(
        targetPackage: String,
        message: String,
        surveillanceType: String = "none",
        surveillanceValue: Int = 0,
        requireForeground: Boolean = false
    ) {
        handler.post {
            // A switch queued between the caller's check and this post skipped
            // its hide because the overlay was marked sticky; re-check here.
            if (requireForeground && foregroundAppPackage != targetPackage) {
                if (reelsOverlayPackage == targetPackage) reelsOverlayPackage = null
                return@post
            }
            if (isInstantOverlayShowing) {
                return@post
            }

            try {
                val theme = loadThemeFromPrefs()
                val bgColor = theme.optString("bgColor", "#0B1215")
                val accentColor = theme.optString("accentColor", "#2DD4BF")
                val textColorHex = theme.optString("textColor", "#FFFFFF")
                val mutedTextColor = theme.optString("mutedTextColor", "#CBD5E1")
                val cardBgColor = theme.optString("cardBgColor", "#1A2421")
                val titleStr = theme.optString("title", "Blocked!")
                val subtitleStr = theme.optString("subtitle", "Stay Sharp - Stay Disciplined")
                val headingStr = theme.optString("heading", "You are on a mission to build a better future!")
                val bodyStr = theme.optString("body", "Giving in to cheap dopamine is not an option. Back away right now, get back to the grind, and crush your goals today!")

                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.OPAQUE
                )
                params.gravity = Gravity.CENTER

                val density = resources.displayMetrics.density

                val customImagePath = theme.optString("customImagePath", "")

                val container = object : FrameLayout(this@FreedomAccessibilityService) {
                    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
                        if (event.action == android.view.KeyEvent.ACTION_DOWN && event.keyCode == android.view.KeyEvent.KEYCODE_BACK) {
                            if (staysUntilUnpinned(surveillanceType)) return true
                            if (leavesAppOnDismiss(targetPackage)) {
                                reelsOverlayPackage = null
                                hideInstantOverlay()
                                performGlobalAction(GLOBAL_ACTION_HOME)
                            } else if (reelsDetector.isReelsApp(targetPackage)) {
                                reelsOverlayPackage = null
                                hideInstantOverlay()
                                // Wait for overlay to detach, then press back to return to App's Feed/Camera
                                handler.postDelayed({ performGlobalAction(GLOBAL_ACTION_BACK) }, 150)
                            } else {
                                performGlobalAction(GLOBAL_ACTION_HOME)
                            }
                            return true
                        }
                        return super.dispatchKeyEvent(event)
                    }
                }.apply {
                    setBackgroundColor(Color.parseColor(bgColor))
                    isFocusableInTouchMode = true
                }

                // Background image + scrim
                if (customImagePath.isNotEmpty()) {
                    addBackgroundImage(container, customImagePath)
                }

                val layout = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    setPadding((24 * density).toInt(), (60 * density).toInt(), (24 * density).toInt(), (60 * density).toInt())
                }

                // Accent circle with icon
                val iconRing = FrameLayout(this).apply {
                    val size = (100 * density).toInt()
                    layoutParams = LinearLayout.LayoutParams(size, size).apply { gravity = Gravity.CENTER; bottomMargin = (20 * density).toInt() }
                    background = android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.OVAL
                        setColor(Color.parseColor(accentColor) and 0x1AFFFFFF or 0x1A000000)
                        setStroke((3 * density).toInt(), Color.parseColor(accentColor) and 0x80FFFFFF.toInt() or -0x80000000)
                    }
                }
                val iconInner = TextView(this).apply {
                    text = ""
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 44f)
                    gravity = Gravity.CENTER
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        Gravity.CENTER
                    )
                }
                iconRing.addView(iconInner)

                val title = TextView(this).apply {
                    text = titleStr
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 36f)
                    setTextColor(Color.parseColor(textColorHex))
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    isAllCaps = true
                    letterSpacing = 0.12f
                    setPadding(0, 0, 0, (4 * density).toInt())
                }

                val subtitle = TextView(this).apply {
                    text = subtitleStr
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    setTextColor(Color.parseColor(accentColor))
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    isAllCaps = true
                    letterSpacing = 0.1f
                    setPadding(0, 0, 0, (24 * density).toInt())
                }

                // Card with heading + body
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(Color.parseColor(cardBgColor))
                        cornerRadius = (16 * density)
                    }
                    setPadding((24 * density).toInt(), (20 * density).toInt(), (24 * density).toInt(), (20 * density).toInt())
                }
                val accentBar = android.view.View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (4 * density).toInt()).apply { bottomMargin = (12 * density).toInt() }
                    setBackgroundColor(Color.parseColor(accentColor))
                }
                val cardHeading = TextView(this).apply {
                    text = headingStr
                    setTextColor(Color.parseColor(textColorHex))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    setPadding(0, 0, 0, (6 * density).toInt())
                }
                val cardBody = TextView(this).apply {
                    text = bodyStr
                    setTextColor(Color.parseColor(mutedTextColor))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    gravity = Gravity.CENTER
                }
                card.addView(accentBar)
                card.addView(cardHeading)
                card.addView(cardBody)

                val cardParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (24 * density).toInt() }

                // Dynamic message (what was blocked)
                val blockedInfo = TextView(this).apply {
                    text = message
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setTextColor(Color.parseColor(mutedTextColor))
                    gravity = Gravity.CENTER
                    setPadding(0, 0, 0, (16 * density).toInt())
                }

                val button = TextView(this).apply {
                    text = "I understand"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    setTextColor(Color.parseColor(textColorHex))
                    background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(Color.parseColor(accentColor))
                        cornerRadius = (8 * density)
                    }
                    gravity = Gravity.CENTER
                    setPadding(
                        (32 * density).toInt(), (14 * density).toInt(),
                        (32 * density).toInt(), (14 * density).toInt()
                    )
                }

                var clicksLeft = surveillanceValue
                var secondsLeft = surveillanceValue

                fun updateButtonState() {
                    when (surveillanceType) {
                        "timer" -> {
                            if (secondsLeft > 0) {
                                button.text = "Wait ${secondsLeft}s"
                                button.isEnabled = false
                                button.alpha = 0.5f
                            } else {
                                button.text = "I understand"
                                button.isEnabled = true
                                button.alpha = 1.0f
                            }
                        }
                        "click" -> {
                            if (clicksLeft > 0) {
                                button.text = "Tap $clicksLeft times"
                                button.isEnabled = true
                                button.alpha = 1.0f
                            } else {
                                button.text = "I understand"
                                button.isEnabled = true
                                button.alpha = 1.0f
                            }
                        }
                        else -> {
                            button.text = "I understand"
                            button.isEnabled = true
                        }
                    }
                }

                button.setOnClickListener {
                    if (surveillanceType == "click" && clicksLeft > 0) {
                        clicksLeft--
                        updateButtonState()
                        if (clicksLeft == 0) {
                            // Done!
                        }
                        return@setOnClickListener
                    }

                    if (staysUntilUnpinned(surveillanceType)) return@setOnClickListener

                    if (button.isEnabled) {
                         if (surveillanceType == "timer" || surveillanceType == "click") {
                             // They passed the barrier: Temporarily whitelist for 15 minutes
                             contentMatcher.allowAppTemporarily(targetPackage, 15 * 60 * 1000L)
                             
                             Log.i(TAG, "Unlocking $targetPackage dynamically via Intent...")
                             val launchIntent = packageManager.getLaunchIntentForPackage(targetPackage)
                             if (launchIntent != null) {
                                 launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                                 startActivity(launchIntent)
                             } else {
                                 Log.w(TAG, "Launch intent for $targetPackage is null, unable to reopen.")
                             }
                         } else if (leavesAppOnDismiss(targetPackage)) {
                             // NSFW block: leave the app, so the page cannot be reopened with Back
                             reelsOverlayPackage = null
                             hideInstantOverlay()
                             performGlobalAction(GLOBAL_ACTION_HOME)
                             return@setOnClickListener
                         } else if (reelsDetector.isReelsApp(targetPackage)) {
                             // Reels block: exit reels trap by pressing Back, placing user on the app's Feed/Camera
                             reelsOverlayPackage = null
                             hideInstantOverlay()
                             handler.postDelayed({ performGlobalAction(GLOBAL_ACTION_BACK) }, 150)
                             return@setOnClickListener
                         } else {
                             // Hard block: navigate away
                             if (currentPackage.isNotEmpty()) {
                                 openBlankPage(currentPackage)
                             } else {
                                 performGlobalAction(GLOBAL_ACTION_HOME)
                             }
                         }
                         reelsOverlayPackage = null
                         hideInstantOverlay()
                    }
                }

                updateButtonState()

                layout.addView(iconRing)
                layout.addView(title)
                layout.addView(subtitle)
                layout.addView(card, cardParams)
                layout.addView(blockedInfo)
                layout.addView(button)

                val layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER
                )
                container.addView(layout, layoutParams)

                windowManager?.addView(container, params)
                instantOverlay = container
                isInstantOverlayShowing = true
                Log.i(TAG, "Instant overlay shown: $message")

                if (surveillanceType == "timer" && secondsLeft > 0) {
                    val timerRunnable = object : Runnable {
                        override fun run() {
                            if (!isInstantOverlayShowing) return
                            if (secondsLeft > 0) {
                                secondsLeft--
                                updateButtonState()
                                handler.postDelayed(this, 1000)
                            }
                        }
                    }
                    handler.postDelayed(timerRunnable, 1000)
                } else if (surveillanceType == "none" && reelsOverlayPackage == null) {
                    // Auto-hide after duration only if no interaction needed
                    // and this is NOT a reels overlay (reels overlays persist
                    // until the user clicks "I understand")
                    handler.postAtTime({ hideInstantOverlay() },
                        OVERLAY_DISMISS_TOKEN,
                        android.os.SystemClock.uptimeMillis() + OVERLAY_DURATION_MS)
                }

            } catch (e: Exception) {
                Log.e(TAG, "Failed to show instant overlay: ${e.message}")
            }
        }
    }

    /**
     * Attach the theme background image and its scrim. A cached bitmap is
     * applied immediately; otherwise the decode runs off the main thread and
     * the views are inserted underneath the message when it lands. The overlay
     * itself never waits on the image — it is already opaque without it.
     */
    private fun addBackgroundImage(container: FrameLayout, path: String) {
        val bgImage = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        val scrim = android.view.View(this).apply {
            setBackgroundColor(Color.parseColor("#66000000"))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val key = backgroundKey(path)
        val cached = if (cachedBackgroundKey == key) cachedBackground else null
        if (cached != null) {
            bgImage.setImageBitmap(cached)
            container.addView(bgImage)
            container.addView(scrim)
            return
        }

        if (backgroundDecodeInFlight) return
        backgroundDecodeInFlight = true

        val metrics = resources.displayMetrics
        val reqWidth = metrics.widthPixels
        val reqHeight = metrics.heightPixels

        Thread {
            // Throwable, not Exception: a large image throws OutOfMemoryError,
            // which would otherwise reach the default handler and kill the
            // process, taking this service with it. The overlay is opaque
            // without the image.
            val bitmap = try {
                decodeSampledBackground(path, reqWidth, reqHeight)
            } catch (e: Throwable) {
                Log.w(TAG, "Failed to load overlay background: ${e.message}")
                null
            }
            // Cleared here rather than in the post, which onDestroy can drop.
            backgroundDecodeInFlight = false
            handler.post {
                if (bitmap == null) return@post
                cachedBackground = bitmap
                cachedBackgroundKey = key
                if (container.parent == null) return@post
                bgImage.setImageBitmap(bitmap)
                container.addView(bgImage, 0)
                container.addView(scrim, 1)
            }
        }.start()
    }

    /**
     * Cache key for the theme background. The picker writes every custom image
     * to the same file name, so the path alone would never change and a new
     * image would never be picked up.
     */
    private fun backgroundKey(path: String): String {
        val file = Uri.parse(path).path ?: return path
        return "$path:${java.io.File(file).lastModified()}"
    }

    /**
     * Decode the background at no more resolution than the screen needs.
     */
    private fun decodeSampledBackground(path: String, reqWidth: Int, reqHeight: Int): Bitmap? {
        val uri = Uri.parse(path)

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        // Either dimension still covering the screen is enough to halve again.
        // Requiring both leaves ordinary portrait/landscape photos at full size.
        var sampleSize = 1
        while (bounds.outWidth / (sampleSize * 2) >= reqWidth ||
            bounds.outHeight / (sampleSize * 2) >= reqHeight
        ) {
            sampleSize *= 2
        }

        val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        return contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, options)
        }
    }

    // Facebook's reel viewer can be re-entered and blocked again indefinitely, so a
    // block there ends in the home screen, as an NSFW block does.
    private fun leavesAppOnDismiss(targetPackage: String): Boolean =
        nsfwOverlayPackage == targetPackage || targetPackage.startsWith("com.facebook.")

    // Screen pinning makes Home a no-op, so the app never changes and nothing re-triggers.
    private fun isScreenPinned(): Boolean =
        (getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager).lockTaskModeState !=
            android.app.ActivityManager.LOCK_TASK_MODE_NONE

    // Root of the app's own window. In split screen or right after pinning from Recents the
    // focused window can belong to another app while this one is on screen.
    private fun rootOf(packageName: String): android.view.accessibility.AccessibilityNodeInfo? {
        rootInActiveWindow?.let {
            if (it.packageName?.toString() == packageName) return it
            it.recycle()
        }
        for (window in windows) {
            val root = window.root ?: continue
            if (root.packageName?.toString() == packageName) return root
            root.recycle()
        }
        return null
    }

    // The launcher's window-state event can land after the app's, leaving the tracked
    // foreground on the launcher while the scanned app is in front.
    private fun isForeground(packageName: String): Boolean {
        if (foregroundAppPackage == packageName) return true
        val root = rootOf(packageName) ?: return false
        root.recycle()
        foregroundAppPackage = packageName
        return true
    }

    // Dismissing would leave the blocked app on screen: Home and Back cannot leave a pinned app.
    // Timer and click blocks unlock the app on purpose, so they stay dismissable.
    private fun staysUntilUnpinned(surveillanceType: String): Boolean =
        surveillanceType != "timer" && surveillanceType != "click" && isScreenPinned()

    private val userSwitchObserver = object : android.database.ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) = enforceUserSwitchOff()
    }

    // The Users page can be reached for a moment through gesture Recents, so its
    // switches are held off here instead of relying on the page block alone.
    private fun enforceUserSwitchOff() {
        if (!settingsProtector.isHardcoreEnabled()) return
        for (key in USER_SWITCH_KEYS) {
            try {
                if (android.provider.Settings.Global.getInt(contentResolver, key, 0) != 0) {
                    android.provider.Settings.Global.putInt(contentResolver, key, 0)
                    Log.w(TAG, "Protection: $key turned back off")
                }
            } catch (e: SecurityException) {
                Log.w(TAG, "Cannot reset $key: ${e.message}")
            }
        }
    }

    private fun hideInstantOverlay() {
        handler.post {
            // Drop this overlay's queued auto-dismiss. Left pending, it would
            // fire during a later overlay and cut that one short.
            handler.removeCallbacksAndMessages(OVERLAY_DISMISS_TOKEN)
            nsfwOverlayPackage = null
            if (!isInstantOverlayShowing) return@post
            try {
                instantOverlay?.let { windowManager?.removeView(it) }
            } catch (e: Exception) {
                Log.w(TAG, "Error removing instant overlay: ${e.message}")
            }
            instantOverlay = null
            isInstantOverlayShowing = false
            Log.i(TAG, "Instant overlay hidden")
        }
    }

    /**
     * Broadcast blocked URL event to overlay service and JS layer.
     */
    private fun broadcastUrlBlocked(url: String, result: ContentMatcher.MatchResult) {
        val intent = Intent(ACTION_URL_BLOCKED).apply {
            putExtra(EXTRA_URL, url)
            putExtra(EXTRA_DOMAIN, url.substringBefore('/'))
            putExtra(EXTRA_MATCH_TYPE, result.matchType.name)
            putExtra(EXTRA_MATCHED_VALUE, result.matchedValue)
        }
        LocalBroadcastManager.getInstance(this).sendBroadcast(intent)
    }

    /**
     * Broadcast reels detection event to overlay service and JS layer.
     */
    private fun broadcastReelsDetected(result: ReelsDetector.DetectionResult) {
        val intent = Intent(ACTION_REELS_DETECTED).apply {
            putExtra(EXTRA_APP_NAME, result.appName)
            putExtra(EXTRA_PACKAGE_NAME, result.packageName)
            putExtra(EXTRA_IS_IN_REELS, result.isInReels)
        }
        LocalBroadcastManager.getInstance(this).sendBroadcast(intent)
    }

    /**
     * On (re)connect — e.g. when the banking window ends and the service is
     * re-enabled — redirect home immediately if a blocked app is foregrounded,
     * instead of waiting for the next window-state change. Also seeds the
     * foreground app, since no window-state change may follow a reconnect.
     */
    private fun enforceForegroundIfBlocked() {
        val root = rootInActiveWindow ?: return
        val pkg = root.packageName?.toString()
        root.recycle()
        foregroundAppPackage = TransientWindows.seed(
            foregroundAppPackage, pkg, applicationContext.packageName, imePackages)
        if (pkg.isNullOrEmpty() || pkg == applicationContext.packageName) return
        if (ExplicitApps.matches(pkg)) {
            performGlobalAction(GLOBAL_ACTION_HOME)
            return
        }
        val config = contentMatcher.getAppConfig(pkg) ?: return
        if (config.surveillanceType == "none") {
            Log.w(TAG, "Insta-stop on resume: $pkg blocked, GLOBAL_ACTION_HOME")
            performGlobalAction(GLOBAL_ACTION_HOME)
        }
    }

    override fun onInterrupt() {
        Log.w(TAG, "Accessibility service interrupted")
    }

    override fun onDestroy() {
        isRunning = false
        contentResolver.unregisterContentObserver(userSwitchObserver)
        hideInstantOverlay()
        handler.removeCallbacksAndMessages(null)
        scanHandler.removeCallbacksAndMessages(null)
        scanThread.quitSafely()
        unregisterUnlockReceiver()
        adminDisabledReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (e: IllegalArgumentException) {
                // Not registered — nothing to do.
            }
        }
        adminDisabledReceiver = null
        packageAddedReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (e: IllegalArgumentException) {
                // Not registered — nothing to do.
            }
        }
        packageAddedReceiver = null
        sharedBrowserMonitor = null
        sharedReelsDetector = null
        sharedContentMatcher = null
        sharedSettingsProtector = null
        Log.i(TAG, "Freedom Accessibility Service destroyed")
        super.onDestroy()
    }
}

/**
 * One scan in flight, newest pending wins. [offer] says whether the caller
 * should start the item now, and hands back any pending item it displaced so
 * the caller can release it; [finish] hands back the item to run next, or
 * returns null and goes idle. Synchronized so an offer racing a finish can
 * never strand a pending item behind a slot that has just gone idle.
 */
internal class ScanSlot<T : Any> {
    private var inFlight = false
    private var pending: T? = null

    @Synchronized
    fun offer(item: T): Pair<Boolean, T?> {
        if (inFlight) {
            val displaced = pending
            pending = item
            return false to displaced
        }
        inFlight = true
        return true to null
    }

    @Synchronized
    fun finish(): T? {
        val next = pending
        pending = null
        if (next == null) inFlight = false
        return next
    }
}

/** At most one acquire per [intervalMs] per key. Not thread-safe. */
internal class PerKeyRateLimit(private val intervalMs: Long) {
    private val lastAt = HashMap<String, Long>()

    /** 0 if acquired now, otherwise how long until the next acquire can succeed. */
    fun acquire(key: String, now: Long): Long {
        val last = lastAt[key]
        if (last != null && now - last < intervalMs) return last + intervalMs - now
        lastAt[key] = now
        return 0
    }
}

/**
 * Which whitelisted site a browser page belongs to, decided by the URL bar alone.
 * Page text names other sites, so it never sets or clears this. Browsers hide
 * their toolbar while scrolling, so an event with no readable URL bar keeps the
 * last whitelisted domain seen in the same browser. Each such event extends it
 * by [TTL_MS], so a long read with the toolbar hidden keeps it, while a gap that
 * long with no event from that browser ends it. An event from another package
 * or any URL-bar value that is not a whitelisted host drops it.
 */
internal object PageWhitelist {
    const val TTL_MS = 30_000L

    data class Memory(val packageName: String, val domain: String, val seenAt: Long)

    /**
     * @param urlBar the normalized URL-bar value, or null when it could not be read
     * @param now uptime millis
     * @return the page's whitelisted domain (null if none) and the memory to keep
     */
    fun resolve(
        packageName: String,
        urlBar: String?,
        isWhitelisted: (String) -> Boolean,
        memory: Memory?,
        now: Long
    ): Pair<String?, Memory?> {
        if (urlBar.isNullOrBlank()) {
            val live = memory?.takeIf { it.packageName == packageName && now - it.seenAt < TTL_MS }
            return live?.domain to live?.copy(seenAt = now)
        }
        // A value without a dot is a search term or an edit in progress, not a site.
        val host = urlBar.substringBefore('/').substringBefore('?').substringBefore(' ')
        if (host.contains('.') && isWhitelisted(host)) return host to Memory(packageName, host, now)
        return null to null
    }
}

/**
 * Apps blocked outright: explicit names, and the Tachiyomi family of readers,
 * whose sideloaded extensions serve porn sources with no launcher of their own.
 */
internal object ExplicitApps {
    private val NAME_TOKENS = listOf("porn", "hentai", "nsfw", "xxx", "xvideos", "xnxx", "onlyfans")
    private val READER_PREFIXES = listOf(
        "eu.kanade.tachiyomi", "app.mihon", "org.koitharu.kotatsu", "xyz.jmir.tachiyomi", "app.komikku"
    )

    fun matches(packageName: String): Boolean {
        val p = packageName.lowercase()
        return NAME_TOKENS.any { it in p } || READER_PREFIXES.any { p == it || p.startsWith("$it.") }
    }
}

/** In-app content settings held in their safe state while the settings screen is open. */
internal object ContentSettingGuard {
    data class Rule(val labelPrefix: String, val safeChecked: Boolean)

    val RULES = mapOf(
        "com.reddit.frontpage" to listOf(
            Rule("Show mature content", false),
            Rule("Blur mature", true)
        ),
        "com.twitter.android" to listOf(
            Rule("Display media that may contain sensitive content", false),
            Rule("Hide sensitive content", true)
        ),
        "org.telegram.messenger" to listOf(Rule("Show 18+ Content", false))
    )

    fun ruleFor(rules: List<Rule>, label: String): Rule? = rules.firstOrNull { label.startsWith(it.labelPrefix) }

    // Labels that name NSFW only to say it is hidden, such as the chip on a
    // Reddit profile; matched whole, so a post tagged NSFW still counts.
    val SAFE_LABELS = setOf("Hiding NSFW")
}

/**
 * Apps whose search box is checked for blocked keywords, keyed by the view id
 * of the box. The rest of such an app's screen is not scanned.
 */
internal object SearchQueryGuard {
    private val QUERY_IDS = mapOf(
        "com.google.android.youtube" to "com.google.android.youtube:id/search_edit_text"
    )

    fun queryId(packageName: String): String? = QUERY_IDS[packageName]
}

/**
 * Manga and manhwa sites carry safe and 18+ titles side by side, so a page is
 * judged by the genre tags it shows rather than by the site.
 *
 * ponytail: a chapter page that shows no genres passes; the title page that
 * lists them is where the block lands.
 */
internal object MangaPages {
    private val HOST_HINTS = listOf("manga", "manhwa", "manhua", "webtoon", "toon", "comic")
    private val ADULT_GENRES = setOf("adult", "smut", "hentai", "erotica", "pornographic", "18+")
    private val SEPARATORS = Regex("[,|/:\u00b7\u2022]|\\s[-\u2013]\\s")

    fun isMangaSite(urlBar: String): Boolean {
        val host = urlBar.trim().lowercase().substringAfter("://").substringBefore('/').substringBefore('?')
        return HOST_HINTS.any { host.contains(it) }
    }

    /** A genre tag standing on its own in a tag list, never a word inside a sentence. */
    fun adultGenre(text: String): String? {
        for (line in text.lineSequence()) {
            for (segment in line.split(SEPARATORS)) {
                val tag = segment.trim().lowercase()
                if (tag in ADULT_GENRES) return tag
            }
        }
        return null
    }
}

/** Domains blocked when they are the page the browser is on, while the apps that share them keep working. */
internal object UrlBarOnlyBlocks {
    private val DOMAINS = listOf("x.com", "twitter.com")

    /** The blocked domain [urlBar] is on, or null. */
    fun hostFor(urlBar: String): String? {
        val u = urlBar.trim().lowercase().substringAfter("://").substringBefore(' ')
        val host = u.substring(0, u.indexOfAny(charArrayOf('/', '?', '#')).let { if (it < 0) u.length else it })
            .substringBefore(':')
        return DOMAINS.firstOrNull { host == it || host.endsWith(".$it") }
    }
}

/** Sites of the NSFW-monitored apps, matched on the URL-bar host and its subdomains. */
internal object NsfwWeb {
    private val SITES = mapOf(
        "com.reddit.frontpage" to listOf("reddit.com", "redd.it"),
        "com.twitter.android" to listOf("x.com", "twitter.com"),
        "com.zhiliaoapp.musically" to listOf("tiktok.com"),
        "com.ss.android.ugc.trill" to listOf("tiktok.com"),
        "com.facebook.katana" to listOf("facebook.com"),
        "com.instagram.barcelona" to listOf("threads.net", "threads.com"),
        "org.telegram.messenger" to listOf("t.me", "telegram.me", "web.telegram.org")
    )

    /** Packages whose site [urlBar] is on. */
    fun packagesFor(urlBar: String): List<String> {
        val u = urlBar.trim().lowercase().substringAfter("://").substringBefore(' ')
        val host = u.substring(0, u.indexOfAny(charArrayOf('/', '?', '#')).let { if (it < 0) u.length else it })
            .substringBefore(':')
        return SITES.filterValues { sites -> sites.any { host == it || host.endsWith(".$it") } }.keys.toList()
    }

    /** Whether a browser page with this URL bar gets the NSFW scan. Page text never decides it. */
    fun shouldScan(urlBar: String?, pageWhitelisted: Boolean, isMonitored: (String) -> Boolean): Boolean =
        !urlBar.isNullOrBlank() && !pageWhitelisted && packagesFor(urlBar).any(isMonitored)
}

/** Windows that report their own package while the app beneath stays foreground. */
internal object TransientWindows {
    private const val SYSTEM_UI = "com.android.systemui"

    fun isTransient(packageName: String, imePackages: Set<String>): Boolean =
        packageName == SYSTEM_UI || packageName in imePackages

    /**
     * The foreground app to keep: [candidate] fills an empty [current] when it
     * can be an app, i.e. it is known, not ours and not transient. A non-empty
     * [current] is left to window-state changes.
     */
    fun seed(current: String, candidate: String?, ownPackage: String, imePackages: Set<String>): String =
        if (current.isEmpty() && !candidate.isNullOrEmpty() && candidate != ownPackage &&
            !isTransient(candidate, imePackages)) candidate else current
}
