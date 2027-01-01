package com.fallahibagaskara.museswitcher

import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.net.Uri
import android.Manifest
import android.content.pm.PackageManager
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.animation.DecelerateInterpolator
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.Button
import android.widget.CheckBox
import android.text.Editable
import android.text.TextWatcher
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import android.util.Base64
import kotlin.math.abs

/**
 * Single-activity app: dashboard, account WebViews, account management,
 * cookie tutorial, group chats. Screens are built programmatically (Ui.kt)
 * and swapped into one container; group-chat WebViews live in a layer
 * behind the UI while a round runs, attached at real size so Chromium
 * does not throttle them.
 */
class MainActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var ui: Ui
    private lateinit var store: AppStore
    private lateinit var skillRegistry: SkillRegistry
    private lateinit var vpn: VpnController
    private var accountVpnLabel: TextView? = null
    private var skillQuery = ""
    private var skillFilter = "all"
    private var pendingSkillExport: String? = null
    private val accountSkillDrafts = mutableMapOf<String, String>()
    private val groupDrafts = mutableMapOf<String, String>()
    private lateinit var webViews: WebViewManager
    private lateinit var engine: GroupEngine

    private lateinit var webLayer: FrameLayout
    private lateinit var uiLayer: FrameLayout

    private sealed class Screen {
        /** Bottom tabs: Akun / Monitor / + / Sesi / Pengaturan.
         *  Dashboard = Akun tab, Groups = Sesi tab. */
        object Dashboard : Screen()
        object Monitor : Screen()
        object Settings : Screen()
        object Skills : Screen()
        object Vpn : Screen()
        data class AccountDetail(val id: String) : Screen()
        object AddAccount : Screen()
        object Manage : Screen()
        object Tutorial : Screen()
        object ProxyTutorial : Screen()
        data class Proxy(val id: String) : Screen()
        object Groups : Screen()
        data class Account(val id: String) : Screen()
        data class Thread(val groupId: String) : Screen()
        data class GroupSettings(val groupId: String?) : Screen() // null = new
    }

    private var screen: Screen = Screen.Dashboard
    private var accountOpenJob: Job? = null
    private var accountReadyId: String? = null
    private var navigationGeneration = 0L
    private var manageSelected = mutableSetOf<String>()
    /** Dashboard (Akun) select mode: checkboxes + bottom Export/Delete
     *  bar, iOS parity. Kept in fields so a dashboard rebuild (filter
     *  chip, quota refresh) does not lose the selection. */
    private var dashboardSelectMode = false
    private var dashboardSelected = mutableSetOf<String>()
    // Thread screen pieces kept across streaming updates, so the composer
    // draft and scroll position are never rebuilt under the user.
    private var threadMessages: LinearLayout? = null
    private var threadScroll: ScrollView? = null
    private var threadComposer: EditText? = null
    private var threadChips: LinearLayout? = null
    private var threadActions: LinearLayout? = null
    private val chipTargets = mutableSetOf<String>()
    private var chipAuto = false
    private var chipGroupId: String? = null
    private var discussionRounds = 1
    private var groupSearchText = ""
    private var groupCompareView = false
    private val adoptedGroupMsgIds = mutableSetOf<String>()
    private var quoteMessage: GroupChatMessage? = null
    private val pendingAttachments = mutableListOf<GroupChatAttachment>()
    private var threadExtras: LinearLayout? = null

    private var pendingExport: String? = null
    private var pendingExportName: String = "switchshelf-cookies.json"
    private var pendingExportMime: String = "application/json"
    private var rootView: FrameLayout? = null
    /** Where Manage / Proxy return to (Settings, Akun, or Detail). */
    private var manageReturn: Screen = Screen.Settings
    private var proxyReturn: Screen = Screen.Manage
    /** Akun chip filter: false = Semua, true = Aktif (logged in). */
    private var accountFilterActiveOnly: Boolean = false
    private var accountFilterMuseOnly = false
    private var dashboardShowAll = false
    private fun filteredAccounts(): List<MuseAccount> = store.accounts.filter {
        (!accountFilterActiveOnly || it.cookies.isNotEmpty()) &&
            (!accountFilterMuseOnly || it.isMuse)
    }

    private fun accountMatches(acc: MuseAccount, query: String): Boolean =
        (acc.name + " " + (acc.email ?: "") + " " + acc.serviceLabel + " " + acc.homeHost)
            .lowercase(Locale.ROOT).contains(query.trim().lowercase(Locale.ROOT))

    private fun accountGridColumns(): Int = when {
        resources.configuration.fontScale >= 1.5f || resources.configuration.screenWidthDp < 320 -> 1
        resources.configuration.fontScale >= 1.25f || resources.configuration.screenWidthDp < 350 -> 2
        else -> 3
    }
    /** Where the proxy tutorial returns to (proxy form or add-account). */
    private var proxyTutorialReturn: Screen = Screen.Manage
    private var webFileCallback: ValueCallback<Array<Uri>>? = null
    // Login popup overlay (window.open / target=_blank, BUG 2): the layer and
    // the one popup currently shown in it, if any.
    private var popupLayer: FrameLayout? = null
    private var activePopupAccountId: String? = null
    private var activePopupView: WebView? = null
    // Anti-phishing host labels (auth-flow containment keeps unknown IdP
    // hosts in-app, so the current host is always on screen): one in the
    // popup bar, one under the account bar. Host only, never a full URL.
    private var popupHostLabel: TextView? = null
    private var accountHostLabel: TextView? = null
    private var accountHostAccountId: String? = null
    // Update check (UpdateCheck.kt): cached banner state, the
    // DownloadManager completion receiver, and the round-trip to the
    // "install unknown apps" setting. mainReady guards onResume when
    // onCreate stopped at the blocking WebView screen.
    private var mainReady = false
    private var currentVersion: String? = null
    private var updateInfo: UpdateInfo? = null
    private var updateDownloading = false
    // Manual "Check for updates" row: in-flight flag (loading state
    // + anti double-tap), the last result line shown under the
    // button, and the version a manual check resurfaced after it
    // had been dismissed with Later. The override is in-memory
    // only: the dismissal stays in prefs, so the automatic banner
    // keeps hiding that version on later opens, but the banner the
    // user just asked for is not taken away again by the
    // once-a-day check on the next onResume.
    private var updateChecking = false
    private var updateCheckMessage: String? = null
    private var manualUpdateOverride: String? = null
    private var accountSearchQuery: String = ""
    // Settings global-proxy card: last Test/Save/Clear result line,
    // kept across the screen rebuild a save triggers.
    private var globalProxyMessage: String? = null
    private var globalProxyBusy = false
    // Window width the dashboard cards were sized for; rotation /
    // split-screen does not recreate the activity (configChanges),
    // so a width change rebuilds the dashboard (see below).
    private var dashboardWidthDp: Int = 0
    private var updateCheckButton: Button? = null
    private var updateCheckStatus: TextView? = null
    private var updateReceiver: BroadcastReceiver? = null
    private var updateReceiverRegistered = false
    // Foreground auto-approve watcher: accounts whose hidden pages are
    // mounted behind the UI right now (max 4, rotating every 60s).
    private var aaWatchedIds: List<String> = emptyList()
    private var aaRotation = 0
    private var aaTickCount = 0
    private var awaitingInstallPermission = false
    private var updateAfterPermission: UpdateInfo? = null
    private var activityResumed = false

    companion object {
        private const val REQ_IMPORT_FILE = 41
        private const val REQ_EXPORT_FILE = 42
        private const val REQ_WEB_FILE = 43
        private const val REQ_GROUP_PHOTO = 44
        private const val REQ_SKILL_IMPORT = 45
        private const val REQ_SKILL_EXPORT = 46
        private const val REQ_VPN_IMPORT = 47
        private const val REQ_VPN_PERMISSION = 48
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = Ui(this)
        store = AppStore(this)
        skillRegistry = SkillRegistry(this)
        vpn = VpnController.get(this)

        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            setContentView(blockingScreen())
            return
        }
        // Finish last process's account deletions BEFORE touching any
        // profile: deleteProfile is only clean for untouched profiles.
        val pending = store.pendingProfileDeletions()
        if (pending.isNotEmpty()) {
            val remaining = mutableListOf<String>()
            for (id in pending) {
                try {
                    ProfileStore.getInstance().deleteProfile(id)
                } catch (e: IllegalStateException) {
                    remaining.add(id) // try again next startup
                } catch (e: Exception) { /* gone or unknown: drop it */ }
            }
            store.setPendingProfileDeletions(remaining)
        }

        webViews = WebViewManager(this, store, Scripts(this), scope)
        webViews.networkPermission = { account ->
            vpn.networkAllowed && (!vpn.requested || webViews.effectiveProxy(account).let { !it.isActive && !it.invalid })
        }
        webViews.quota = QuotaService(store, scope) { refreshSoft() }
        engine = GroupEngine(store, webViews, scope) { refreshSoft() }
        engine.onMountChanged = { syncWebLayer() }
        engine.onScreenAccountId = { (screen as? Screen.Account)?.id }
        webViews.protectedIds = {
            val ids = mutableSetOf<String>()
            (screen as? Screen.Account)?.let { ids.add(it.id) }
            // Watched auto-approve accounts stay cached (foreground
            // hidden pages; the background service has its own views).
            ids.addAll(aaWatchedIds)
            store.accounts.forEach { acc ->
                val v = webViews.existing(acc.id)
                if (v != null && engine.mountedWebViews.any { it === v }) ids.add(acc.id)
            }
            ids
        }
        webViews.onRendererGone = { id ->
            if ((screen as? Screen.Account)?.id == id) {
                toast("That account's page was reclaimed by Android. Reopening it…")
                show(Screen.Account(id))
            }
        }
        webViews.onRouteClosed = { id ->
            if ((screen as? Screen.Account)?.id == id && webViews.existing(id) == null) {
                toast("The page was closed because the app's proxy route changed. Open the account again.")
                show(Screen.Dashboard)
            }
        }
        webViews.fileChooserHandler = { callback, params -> openWebFileChooser(callback, params) }
        webViews.onPopupOpened = { accountId, popup -> showPopup(accountId, popup) }
        webViews.onPopupClosed = { accountId, popup -> hidePopup(accountId, popup) }
        webViews.onHostChanged = { accountId, view, host ->
            if (view === activePopupView) {
                popupHostLabel?.text = L10n.tr(host?.let { "Sign in \u00b7 $it" } ?: "Sign in")
            } else if (accountId == accountHostAccountId) {
                val acc = store.account(accountId)
                val route = acc?.let { proxyRouteSuffix(it) } ?: " \u00b7 direct"
                accountHostLabel?.text = (host ?: acc?.homeHost ?: "") +
                    (acc?.let { " \u00b7 " + it.serviceLabel } ?: "") + route
            }
        }

        webLayer = FrameLayout(this)
        uiLayer = FrameLayout(this)
        popupLayer = FrameLayout(this).apply { visibility = View.GONE }
        val root = FrameLayout(this)
        rootView = root
        root.setBackgroundColor(ui.bg)
        applyAppearanceToWindow()
        root.addView(webLayer, FrameLayout.LayoutParams(ui.match, ui.match))
        root.addView(uiLayer, FrameLayout.LayoutParams(ui.match, ui.match))
        root.addView(popupLayer, FrameLayout.LayoutParams(ui.match, ui.match))
        // Upstream v1.9.5 IME inset: keep content above the keyboard
        // even when adjustResize is ignored (edge-to-edge devices).
        root.setOnApplyWindowInsetsListener { v, insets ->
            val imeBottom = if (android.os.Build.VERSION.SDK_INT >= 30) {
                insets.getInsets(android.view.WindowInsets.Type.ime()).bottom
            } else {
                @Suppress("DEPRECATION") insets.systemWindowInsetBottom
            }
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, imeBottom)
            insets
        }
        setContentView(root)
        // Update banner from the cached check (no network yet), then
        // the once-a-day check itself. A pending update download from
        // a previous process is picked up again here; one for a
        // version that is no longer newer (update already installed)
        // is forgotten instead of offering the old .apk again.
        currentVersion = UpdateCheck.installedVersion(this)
        updateInfo = UpdateCheck.cachedInfo(this)
        val pendingId = UpdateCheck.pendingDownloadId(this)
        if (pendingId != -1L) {
            val pendingVersion = UpdateCheck.pendingDownloadVersion(this)
            if (pendingVersion == null ||
                !UpdateCheck.isNewer(pendingVersion, currentVersion)
            ) {
                UpdateCheck.clearPendingDownload(this)
            } else {
                registerUpdateReceiver()
                val status = downloadStatus(pendingId)
                updateDownloading = status == DownloadManager.STATUS_PENDING ||
                    status == DownloadManager.STATUS_RUNNING ||
                    status == DownloadManager.STATUS_PAUSED
            }
        }
        mainReady = true
        // Persist the opted-in gate before the dashboard can mount any
        // watcher pages, even if Android has revoked VPN permission.
        if (vpn.experimentalEnabled && vpn.selected != null && vpn.autoConnect) vpn.requireTunnel()
        show(Screen.Dashboard)
        if (!vpn.requested && !vpn.autoConnect) maybeCheckForUpdate()
        scope.launch {
            vpn.phase.collect {
                if (!mainReady) return@collect
                val current = screen
                if (vpn.requested && !vpn.networkAllowed) {
                    accountOpenJob?.cancel()
                    accountReadyId = null
                    aaWatchedIds = emptyList()
                    if (engine.isRunning) engine.cancel()
                    webViews.close()
                    syncWebLayer()
                }
                accountVpnLabel?.text = vpnStatusText()
                when (current) {
                    Screen.Dashboard, Screen.Vpn, Screen.Settings -> show(current)
                    is Screen.Account -> if (accountReadyId != current.id) show(current)
                    else -> {}
                }
            }
        }
        if (vpn.autoConnect) requestVpnConnect(auto = true)
        // Foreground auto-approve watcher tick: keep hidden pages for
        // ON accounts mounted behind the UI (dashboard included, no
        // need to open each chat), scan them natively every 5s, and
        // collect clicks into the audit log.
        scope.launch {
            while (true) {
                delay(5000)
                aaTickCount++
                if (aaTickCount % 12 == 0) aaRotation++ // rotate / 60s
                refreshAutoApproveWatch()
                val onScreenId = (screen as? Screen.Account)?.id
                for (id in webViews.liveIds()) {
                    val acc = store.account(id)
                    if (acc?.isMuse == true && acc.autoApprove && webViews.proxyRouteReady(id)) {
                        webViews.scanAutoApprove(id, hidden = id != onScreenId)
                    }
                    webViews.drainAutoApproveLog(id)
                    if (id == onScreenId && acc?.isMuse == true) {
                        AutoApproveService.saveLastUrl(
                            this@MainActivity, id, webViews.existing(id)?.url)
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        if (!mainReady) return
        handleUpdateResume()
        // Cheap when not due: UpdateCheck returns without network
        // traffic unless a day has passed since the last attempt.
        if (!vpn.requested && !vpn.autoConnect) maybeCheckForUpdate()
    }

    override fun onPause() {
        activityResumed = false
        super.onPause()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // The manifest keeps the activity across rotation/split-screen
        // (WebViews must not reload), but the dashboard's swipe-card
        // widths are computed from the window width at build time.
        // Rebuild only the dashboard when that width changed, so a
        // landscape-sized card never sits clipped in portrait (or
        // vice versa). Other screens (forms, WebViews) are untouched;
        // the account search query survives in its field.
        if (!mainReady) return
        // System light/dark flipped while open (uiMode is handled,
        // not recreated): rebuild the palette when following system.
        if (Appearance.mode == "system" && ui.dark != Appearance.isDark(this)) {
            ui = Ui(this)
            rootView?.setBackgroundColor(ui.bg)
            applyAppearanceToWindow()
            // Form screens keep their typed input; the new palette
            // applies on the next screen build instead.
            if (screen !is Screen.Account && screen !is Screen.Thread &&
                screen != Screen.AddAccount && screen !is Screen.Proxy &&
                screen !is Screen.GroupSettings
            ) show(screen)
            return
        }
        if ((screen == Screen.Dashboard || screen == Screen.Monitor) &&
            newConfig.screenWidthDp > 0 &&
            newConfig.screenWidthDp != dashboardWidthDp
        ) {
            show(screen)
        }
    }

    override fun onDestroy() {
        updateReceiver?.let { receiver ->
            if (updateReceiverRegistered) {
                try { unregisterReceiver(receiver) } catch (e: Exception) { }
            }
        }
        updateReceiver = null
        updateReceiverRegistered = false
        scope.cancel()
        // Pages left alive would keep using whatever route comes next.
        if (::webViews.isInitialized) webViews.shutdown()
        super.onDestroy()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (::webViews.isInitialized && level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            webViews.trimStandby()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // A login popup closes first; only then does Back mean "leave the page".
        val popupId = activePopupAccountId
        if (popupId != null) { webViews.closePopup(popupId); return }
        when (val s = screen) {
            Screen.Dashboard -> if (dashboardSelectMode) {
                dashboardSelectMode = false
                dashboardSelected.clear()
                show(Screen.Dashboard)
            } else super.onBackPressed()
            Screen.Monitor, Screen.Groups, Screen.Settings -> show(Screen.Dashboard)
            Screen.Skills, Screen.Vpn -> show(Screen.Settings)
            is Screen.AccountDetail -> show(Screen.Dashboard)
            Screen.Manage -> show(manageReturn)
            is Screen.Account -> {
                val view = webViews.existing(s.id)
                if (view != null && view.canGoBack()) view.goBack() else show(Screen.Dashboard)
            }
            is Screen.Thread -> show(Screen.Groups)
            is Screen.GroupSettings ->
                if (s.groupId != null) show(Screen.Thread(s.groupId)) else show(Screen.Groups)
            Screen.Tutorial -> show(Screen.AddAccount)
            is Screen.Proxy -> show(proxyReturn)
            Screen.ProxyTutorial -> show(proxyTutorialReturn)
            else -> show(Screen.Dashboard)
        }
    }

    // ---- Blocking screen: no multi-profile, no app (never cookie-swap) ----

    private fun blockingScreen(): View {
        val pkg = WebViewCompat.getCurrentWebViewPackage(this)
        val version = pkg?.versionName ?: "unknown"
        val name = pkg?.packageName ?: "unknown"
        return ui.page(
            ui.spacer(48),
            ui.title("WebView update needed"),
            ui.spacer(14),
            ui.label(
                "SwitchShelf keeps every account in its own isolated browser " +
                    "profile, which needs the Multi-Profile API in a current " +
                    "Android System WebView. This device's WebView does not " +
                    "support it, and the app will not fall back to swapping " +
                    "cookies — that is exactly how logins get mixed up."
            ),
            ui.spacer(14),
            ui.cardView(ui.column(
                ui.mutedLabel("Current WebView package"),
                ui.label(name, 15f, ui.text, true),
                ui.spacer(6),
                ui.mutedLabel("Version"),
                ui.label(version, 15f, ui.text, true)
            )),
            ui.spacer(18),
            ui.button("Update Android System WebView", primary = true) {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW,
                        Uri.parse("market://details?id=com.google.android.webview")))
                } catch (e: Exception) {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW,
                            Uri.parse("https://play.google.com/store/apps/details?id=com.google.android.webview")))
                    } catch (e2: Exception) { toast("No store or browser found on this device.") }
                }
            },
            ui.spacer(12),
            ui.mutedLabel(
                "On some phones WebView comes from Chrome instead — update Chrome " +
                    "if the store says WebView is already current. Emulators need a " +
                    "recent Google APIs / Play system image; old images ship an old " +
                    "WebView. On HarmonyOS / Droitong-style environments the " +
                    "system WebView may not be updatable \u2014 use a device with " +
                    "Android System WebView 119+. Then reopen SwitchShelf."
            )
        )
    }

    // ---- Screen plumbing ----

    private fun show(sIn: Screen) {
        var s = sIn
        // Android's proxy is process-wide (WebViewManager): opening
        // an account whose route differs while a group round runs
        // would either switch the proxy under the round or load this
        // account through the round's proxy. Refuse honestly instead;
        // same-route accounts open normally.
        if (s is Screen.Account && ::engine.isInitialized && engine.isRunning) {
            val acc = store.account(s.id)
            // An unknown route (null) is one being switched right now.
            if (acc != null && (!engine.sharesRoute(acc.id) ||
                webViews.effectiveProxyKey(acc) != webViews.appliedProxyKey())
            ) {
                alert("Group round running",
                    "A group chat round is running through a different proxy route. " +
                        "Android applies one proxy to the whole app at a time, so this " +
                        "account cannot open until the round finishes (or you cancel it) " +
                        "\u2014 opening it now would send it through the wrong proxy.")
                s = Screen.Dashboard
            }
        }
        val previous = screen as? Screen.Account
        accountOpenJob?.cancel()
        accountOpenJob = null
        navigationGeneration++
        if (previous != null && previous.id != (s as? Screen.Account)?.id &&
            accountReadyId != previous.id) {
            // Pending new views must not resume an abandoned navigation.
            webViews.discard(previous.id)
        }
        accountReadyId = null
        accountVpnLabel = null
        (screen as? Screen.Thread)?.let { thread ->
            threadComposer?.text?.toString()?.let { groupDrafts[thread.groupId] = it }
        }
        screen = s
        threadMessages = null; threadScroll = null; threadComposer = null
        threadChips = null; threadActions = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        uiLayer.removeAllViews()
        val content = when (s) {
            Screen.Dashboard -> dashboardScreen()
            Screen.Monitor -> monitorScreen()
            Screen.Settings -> settingsScreen()
            Screen.Skills -> skillManagerScreen()
            Screen.Vpn -> vpnScreen()
            is Screen.AccountDetail -> accountDetailScreen(s.id)
            Screen.AddAccount -> addAccountScreen()
            Screen.Manage -> manageScreen()
            Screen.Tutorial -> tutorialScreen()
            Screen.ProxyTutorial -> proxyTutorialScreen()
            is Screen.Proxy -> proxyScreen(s.id)
            Screen.Groups -> groupsScreen()
            is Screen.Account -> accountScreen(s.id)
            is Screen.Thread -> threadScreen(s.groupId)
            is Screen.GroupSettings -> groupSettingsScreen(s.groupId)
        }
        // The four tab roots get the bottom tab bar (Akun · Monitor ·
        // + · Sesi · Pengaturan); pushed screens (account WebView,
        // thread, forms) stay full-screen like before.
        val view = if (s == Screen.Dashboard || s == Screen.Monitor ||
            s == Screen.Groups || s == Screen.Settings
        ) {
            val shell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(ui.bg)
            }
            shell.addView(content, LinearLayout.LayoutParams(ui.match, 0, 1f))
            shell.addView(bottomTabBar(s), LinearLayout.LayoutParams(ui.match, ui.wrap))
            shell
        } else content
        uiLayer.addView(view, FrameLayout.LayoutParams(ui.match, ui.match))
        refreshAutoApproveWatch()
        syncWebLayer()
    }

    /**
     * Foreground watcher: mount hidden pages (behind the UI, in
     * webLayer) for auto-approve accounts so approvals are clicked
     * from the dashboard / another account, without opening each
     * chat. Max 4 at a time; when more are ON the batch rotates
     * every 60 seconds (aaRotation, advanced by the tick loop).
     *
     * Android's proxy is process-wide, so only accounts sharing one
     * route can be watched together: with an account on screen that
     * is its route (other-route accounts are paused, never fetched
     * through the wrong proxy); on the dashboard the batch is one
     * route group at a time and the proxy is applied (awaited)
     * before any page in the batch loads. Existing pages are never
     * navigated or reloaded here; a never-opened account loads
     * muse.ai root, whose global Approvals panel the hidden watcher
     * opens itself. Group rounds own the route while they run, so
     * the watcher does not create pages or switch proxy then.
     */
    private fun refreshAutoApproveWatch() {
        if (!::webViews.isInitialized || !::engine.isInitialized) return
        if (vpn.requested && !vpn.networkAllowed) {
            aaWatchedIds = emptyList(); syncWebLayer(); return
        }
        val aa = store.accounts.filter { it.isMuse && it.autoApprove }
        if (aa.isEmpty()) {
            if (aaWatchedIds.isNotEmpty()) { aaWatchedIds = emptyList(); syncWebLayer() }
            return
        }
        if (engine.isRunning) return
        val onScreenId = (screen as? Screen.Account)?.id
        val onScreen = onScreenId?.let { store.account(it) }
        if (onScreen != null && (accountReadyId != onScreen.id || !webViews.proxyRouteReady(onScreen.id))) {
            aaWatchedIds = emptyList()
            syncWebLayer()
            return
        }
        val batch: List<MuseAccount> = if (onScreen != null) {
            val key = webViews.effectiveProxyKey(onScreen)
            aa.filter { webViews.effectiveProxyKey(it) == key }.take(4)
        } else {
            // Route groups in account order, chunked to 4; rotate.
            val groups = aa.groupBy { webViews.effectiveProxyKey(it) }
                .values.flatMap { it.chunked(4) }
            groups[aaRotation % groups.size]
        }
        val batchIds = batch.map { it.id }
        // Pause ON accounts outside the batch (wrong route / rotated
        // out) so their pages cannot fetch through another route;
        // resume the batch. The on-screen page is never paused.
        for (acc in aa) {
            val v = webViews.existing(acc.id) ?: continue
            if (acc.id == onScreenId) continue
            try {
                if (acc.id in batchIds) v.onResume() else v.onPause()
            } catch (e: Exception) { }
        }
        if (batchIds == aaWatchedIds &&
            batch.all { webViews.existing(it.id) != null }) {
            syncWebLayer()
            return
        }
        aaWatchedIds = batchIds
        if (onScreen != null) {
            // Route already applied for the on-screen account; batch
            // shares it, so creating pages cannot leak routes.
            batch.forEach { webViews.webView(it) }
            syncWebLayer()
        } else {
            val first = batch.firstOrNull() ?: return
            scope.launch {
                // Still the wanted batch and still no account open? Asked
                // again before switching: a switch closes other pages.
                val stillWanted = {
                    aaWatchedIds == batchIds && screen !is Screen.Account && !engine.isRunning
                }
                if (webViews.prepareProxyFor(first, stillWanted) && stillWanted()) {
                    batch.forEach { webViews.webView(it) }
                    syncWebLayer()
                }
            }
        }
    }

    /** Streaming/quota updates: patch the thread in place, redraw simple screens. */
    private fun refreshSoft() {
        when (val s = screen) {
            is Screen.Thread -> updateThread(s.groupId)
            Screen.Dashboard, Screen.Monitor ->
                if (!engine.isRunning) show(screen)
            else -> { }
        }
        if (engine.isRunning) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun syncWebLayer() {
        // Group waves and hidden auto-approve watcher pages stay
        // attached behind the UI; the account on screen owns its
        // WebView in the UI layer instead.
        val onScreen = (screen as? Screen.Account)?.let { webViews.existing(it.id) }
        val watched = aaWatchedIds.filter { webViews.proxyRouteReady(it) }.mapNotNull { webViews.existing(it) }
        val wanted = (engine.mountedWebViews + watched)
            .distinct().filter { it !== onScreen }
        val current = (0 until webLayer.childCount).map { webLayer.getChildAt(it) }
        for (child in current) if (wanted.none { it === child }) webLayer.removeView(child)
        for (view in wanted) {
            if (view.parent !== webLayer) {
                (view.parent as? ViewGroup)?.removeView(view)
                webLayer.addView(view, FrameLayout.LayoutParams(ui.match, ui.match))
            }
            view.visibility = View.VISIBLE
        }
        // A busy group member may have been onPause()d earlier as a
        // rotated-out auto-approve watcher page; the watcher does not
        // run while a group round owns the route, so resume mounted
        // group views here or they stay paused for the whole turn.
        for (view in engine.mountedWebViews) {
            try { view.onResume() } catch (e: Exception) { }
        }
    }

    // ---- Login popup (window.open / target=_blank), same-profile ----

    private fun showPopup(accountId: String, popup: WebView) {
        val layer = popupLayer ?: return
        // One popup visible at a time; a replaced popup is destroyed by the
        // manager, which calls hidePopup first, so detach anything stale.
        layer.removeAllViews()
        activePopupAccountId = accountId
        activePopupView = popup
        (popup.parent as? ViewGroup)?.removeView(popup)

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(ui.card)
            setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8))
        }
        val hostLabel = ui.label("Sign in", 16f, ui.text, true)
        popupHostLabel = hostLabel
        bar.addView(hostLabel, ui.lp(0, weight = 1f))
        bar.addView(ui.button("Close") { webViews.closePopup(accountId) }, ui.lp(ui.wrap))

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ui.bg)
        }
        col.addView(bar, LinearLayout.LayoutParams(ui.match, ui.wrap))
        col.addView(popup, LinearLayout.LayoutParams(ui.match, 0, 1f))
        layer.addView(col, FrameLayout.LayoutParams(ui.match, ui.match))
        layer.visibility = View.VISIBLE
    }

    private fun hidePopup(accountId: String, popup: WebView) {
        if (activePopupView !== popup) return
        activePopupAccountId = null
        activePopupView = null
        popupHostLabel = null
        popupLayer?.removeAllViews()
        popupLayer?.visibility = View.GONE
    }

    private fun toast(s: String) =
        Toast.makeText(this, L10n.tr(s), Toast.LENGTH_LONG).show()

    private fun alert(title: String, message: String) {
        AlertDialog.Builder(this).setTitle(L10n.tr(title)).setMessage(L10n.tr(message))
            .setPositiveButton("OK", null).show()
    }

    private fun confirm(title: String, message: String, action: String, onYes: () -> Unit) {
        AlertDialog.Builder(this).setTitle(L10n.tr(title)).setMessage(L10n.tr(message))
            .setNegativeButton(L10n.tr("Cancel"), null)
            .setPositiveButton(L10n.tr(action)) { _, _ -> onYes() }
            .show()
    }

    /** iOS inline navigation bar: 44 tall, centred headline
     *  semibold title, plain accent back button on the left. */
    private fun header(title: String, back: (() -> Unit)? = null): View {
        val row = ui.row()
        row.minimumHeight = ui.dp(44)
        if (back != null) {
            val backBtn = ui.textButton("\u2039 Back") { back() }
            backBtn.contentDescription = L10n.tr("Back")
            row.addView(backBtn, ui.lp(ui.wrap))
            // Balance the back button so the title stays centred.
            val titleView = ui.label(title, 17f, ui.text, semibold = true)
            titleView.gravity = Gravity.CENTER
            titleView.maxLines = 1
            titleView.ellipsize = android.text.TextUtils.TruncateAt.END
            row.addView(titleView, ui.lp(0, weight = 1f))
            row.addView(ui.spacer(0), ui.lp(ui.dp(64), 0))
        } else {
            val titleView = ui.label(title, 17f, ui.text, semibold = true)
            titleView.gravity = Gravity.CENTER
            row.addView(titleView, ui.lp(0, weight = 1f))
        }
        return row
    }

    /** Inline nav title for the four tab roots (Accounts / Monitor /
     *  Sessions / Settings on iOS), with an optional trailing plain
     *  icon button like the iOS toolbar refresh. */
    private fun tabHeader(title: String, trailing: View? = null): View {
        val row = ui.row()
        row.minimumHeight = ui.dp(44)
        row.addView(ui.spacer(0), ui.lp(ui.dp(40), 0))
        val titleView = ui.label(title, 17f, ui.text, semibold = true)
        titleView.gravity = Gravity.CENTER
        row.addView(titleView, ui.lp(0, weight = 1f))
        if (trailing != null) row.addView(trailing)
        else row.addView(ui.spacer(0), ui.lp(ui.dp(40), 0))
        return row
    }

    /** Effective proxy for [acc]: own active proxy, else the
     *  Settings global proxy, else direct (WebViewManager). */
    private fun effectiveProxy(acc: MuseAccount): EffectiveProxy =
        webViews.effectiveProxy(acc)

    /** Badge/health line naming the proxy source + verified exit IP. */
    private fun proxyBadgeLine(acc: MuseAccount): String =
        effectiveProxy(acc).badgeText(webViews.cachedExitIp(acc))

    /** Host-label route suffix naming the proxy source. */
    private fun proxyRouteSuffix(acc: MuseAccount): String {
        val eff = effectiveProxy(acc)
        val settings = eff.settings
        return when {
            eff.invalidAccount -> " \u00b7 account proxy invalid"
            eff.invalidGlobal -> " \u00b7 global proxy invalid"
            settings == null -> " \u00b7 direct"
            eff.source == ProxySource.GLOBAL ->
                " \u00b7 global proxy ${settings.type.label} ${settings.host}:${settings.port}"
            else ->
                " \u00b7 account proxy ${settings.type.label} ${settings.host}:${settings.port}"
        }
    }

    /** SERVICE / AUTO-APPROVE / PROXY capsules. The service badge is
     *  always shown (Muse, ChatGPT, Custom, …); auto-approve only
     *  exists for Muse; the proxy capsule names its source
     *  (ACCOUNT vs GLOBAL) and only shows while a proxy is in
     *  effect (or the wanted proxy is invalid). */
    private fun accountBadges(acc: MuseAccount, onDark: Boolean = false): View {
        val row = ui.row()
        row.addView(ui.accountBadge(
            acc.serviceLabel.uppercase(),
            ui.parseColorOr(acc.preset.colorHex, ui.accent), onDark))
        if (acc.isMuse && acc.autoApprove) {
            row.addView(ui.accountBadge(
                "✓ AUTO-APPROVE · ${acc.autoApproveModeLabel}",
                ui.warn, onDark), ui.lp(ui.wrap, start = 6))
        }
        val eff = effectiveProxy(acc)
        if (eff.invalidAccount) {
            row.addView(ui.accountBadge("◎ ACCOUNT PROXY ✕", ui.danger, onDark),
                ui.lp(ui.wrap, start = 6))
        } else if (eff.invalidGlobal) {
            row.addView(ui.accountBadge("◎ GLOBAL PROXY ✕", ui.danger, onDark),
                ui.lp(ui.wrap, start = 6))
        } else if (eff.isActive) {
            row.addView(ui.accountBadge(
                if (eff.source == ProxySource.GLOBAL) "◎ GLOBAL PROXY"
                else "◎ ACCOUNT PROXY", ui.indigo, onDark),
                ui.lp(ui.wrap, start = 6))
        }
        return row
    }

    /** Non-Muse account body where quota rows would go: its home
     *  host plus the honest Muse-only note. Same two-line shape. */
    private fun serviceInfoRows(acc: MuseAccount): View {
        val col = ui.column()
        col.addView(ui.label(acc.homeHost, 15f, ui.text, semibold = true,
            translate = false).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        col.addView(ui.spacer(6))
        col.addView(ui.mutedLabel(
            "Quota, auto-approve and group chats are Muse-only. " +
                "This account keeps its own isolated session and proxy.",
            12f))
        return col
    }

    // ---- Dashboard ----

    /** The two quota lines, iOS QuotaTwoLinesView + QuotaMeter:
     *  label + "% left" (subheadline semibold/bold), bar, detail
     *  caption; bar and detail are always present (empty track /
     *  blank caption when unknown) so the height never changes
     *  when quota loads. Never merged into one number. */
    private fun quotaRows(acc: MuseAccount): View {
        if (!acc.isMuse) return serviceInfoRows(acc)
        val snap = store.quota[acc.id]
        val col = ui.column()
        fun addRow(label: String, labelIsUserText: Boolean, value: String?,
                   sub: String?, remaining: Int?, first: Boolean) {
            if (!first) col.addView(ui.spacer(12))
            val r = ui.row()
            r.addView(ui.label(label, 15f, ui.text, semibold = true,
                translate = !labelIsUserText).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, ui.lp(0, weight = 1f))
            when {
                remaining != null -> r.addView(
                    ui.label("$remaining% left", 15f, ui.quotaColor(remaining), true),
                    ui.lp(ui.wrap, start = 8))
                !value.isNullOrEmpty() -> r.addView(
                    ui.label(value, 15f, ui.text, semibold = true, translate = false),
                    ui.lp(ui.wrap, start = 8))
            }
            col.addView(r)
            col.addView(ui.spacer(6))
            col.addView(ui.quotaBar(remaining ?: 0))
            val detail = listOfNotNull(
                if (remaining != null) value?.takeIf { it.isNotBlank() } else null,
                sub?.takeIf { it.isNotBlank() }
            ).joinToString(" \u00b7 ")
            col.addView(ui.spacer(6))
            col.addView(ui.mutedLabel(detail.ifEmpty { " " }, 12f, translate = false).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
        }
        if (snap == null) {
            val lastOpened = acc.lastOpenedAt?.let {
                " \u00b7 last opened " + ui.relativeTime(it)
            } ?: ""
            addRow("Free plan", false, "\u2014",
                L10n.tr("Open to check quota" + lastOpened), null, first = true)
            addRow("Additional tokens", false, "\u2014", null, null, first = false)
            return col
        }
        addRow(snap.planLabel, true, snap.planValue, snap.planSubtext,
            snap.planRemainingPercent, first = true)
        if (snap.extraLabel == null && snap.extraValue == null &&
            snap.extraRemainingPercent == null
        ) {
            // Placeholder meter, exactly as tall as a loaded one.
            addRow("Additional tokens", false, "\u2014", null, null, first = false)
        } else {
            addRow(snap.extraLabel ?: "Additional tokens", snap.extraLabel != null,
                snap.extraValue, snap.extraSubtext, snap.extraRemainingPercent,
                first = false)
        }
        col.addView(ui.spacer(12))
        col.addView(ui.mutedLabel(
            "\u25f7 " + (if (webViews.quota.isRefreshing(acc.id)) "Refreshing\u2026 \u00b7 " else "") +
                (if (snap.isStale()) L10n.tr("Quota stale") + " · " else "") +
                    L10n.tr("Checked " + ui.relativeTime(snap.checkedAt)), 12f
        ))
        return col
    }

    // ---- Bottom tab bar: Akun · Monitor · + · Sesi · Pengaturan ----

    /** iOS tab bar: five equal items, SF-symbol-sized glyph over a
     *  10pt label, selected item in accent on a soft accent pill
     *  (the iOS glass selection), the rest secondary. The centre
     *  item is plus.circle.fill + "Add account" like iOS, never a
     *  selected state — it opens the add-account screen. Glyphs
     *  stand in for SF Symbols (person.2 / gauge / plus.circle /
     *  person.3 / gearshape); the glass material cannot match. */
    private fun bottomTabBar(current: Screen): View {
        val wrap = ui.column()
        wrap.addView(ui.hairline(ui.line))
        val bar = ui.row()
        bar.setBackgroundColor(ui.card)
        bar.setPadding(ui.dp(8), ui.dp(4), ui.dp(8), ui.dp(6))
        fun tab(glyph: String, label: String, target: Screen?, glyphSize: Float = 22f) {
            val selected = target != null && current == target
            val item = ui.column()
            item.gravity = Gravity.CENTER_HORIZONTAL
            item.setPadding(ui.dp(2), ui.dp(5), ui.dp(2), ui.dp(5))
            if (selected) {
                item.background = ui.rounded(
                    Color.argb(31, Color.red(ui.accent), Color.green(ui.accent),
                        Color.blue(ui.accent)), 100)
            }
            val color = if (selected) ui.accent else ui.muted
            val icon = ui.label(glyph, glyphSize, color, translate = false)
            icon.gravity = Gravity.CENTER
            if (glyph == "+") {
                // plus.circle: ring drawn, not a glyph that may
                // be missing from the device font.
                icon.textSize = 20f
                icon.layoutParams = LinearLayout.LayoutParams(ui.dp(26), ui.dp(26))
                icon.background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(Color.TRANSPARENT)
                    setStroke(ui.dp(2), color)
                }
            }
            val text = ui.label(label, 10f, color, semibold = selected)
            text.gravity = Gravity.CENTER
            text.maxLines = 1
            text.ellipsize = android.text.TextUtils.TruncateAt.END
            item.addView(icon)
            item.addView(text, ui.lp(ui.match, top = 2))
            item.isClickable = true
            item.contentDescription = L10n.tr(label)
            item.setOnClickListener {
                if (target == null) show(Screen.AddAccount)
                else if (current != target) show(target)
            }
            bar.addView(item, ui.lp(0, weight = 1f, start = 2, end = 2))
        }
        tab("⌂", "Accounts", Screen.Dashboard)
        tab("≋", "Monitor", Screen.Monitor)
        tab("+", "Add account", null, glyphSize = 26f)
        tab("▦", "Sessions", Screen.Groups)
        tab("⚙", "Settings", Screen.Settings)
        wrap.addView(bar)
        return wrap
    }

    /** Status/navigation bars follow the chosen appearance. */
    private fun applyAppearanceToWindow() {
        window.statusBarColor = ui.bg
        window.navigationBarColor = ui.bg
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = if (ui.dark) 0
            else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
                View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
    }

    private fun setAppearance(mode: String) {
        if (Appearance.mode == mode) return
        Appearance.setMode(this, mode)
        // Fresh palette, same screen: applies immediately, saved in
        // prefs, account WebViews behind the UI untouched.
        ui = Ui(this)
        rootView?.setBackgroundColor(ui.bg)
        applyAppearanceToWindow()
        show(Screen.Settings)
    }

    // ---- Quota two-row renderers (Free plan + Additional tokens,
    // always separate, never merged into one number) ----

    /** White-on-account-colour quota rows for the big card: the
     *  same two QuotaMeters as quotaRows, onDark. Placeholder
     *  wording matches iOS exactly (plan detail is "Open to check
     *  quota", additional detail blank), and every row keeps its
     *  bar + detail line so the card height never changes. */
    private fun quotaRowsOnColor(acc: MuseAccount, darkText: Boolean): View {
        if (!acc.isMuse) {
            // Same reserved height as the quota rows (the deck card
            // fixes it), service host + Muse-only note instead.
            val col = ui.column()
            val main = if (darkText) Color.BLACK else Color.WHITE
            val sub = if (darkText) Color.argb(153, 60, 60, 67)
                else Color.argb(217, 255, 255, 255)
            col.addView(ui.label(acc.homeHost, 15f, main, semibold = true,
                translate = false).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            col.addView(ui.spacer(6))
            col.addView(ui.label(
                "Quota, auto-approve and group chats are Muse-only.",
                12f, sub))
            col.addView(ui.spacer(6))
            col.addView(ui.label(
                acc.lastOpenedAt?.let { "Last opened " + ui.relativeTime(it) }
                    ?: "Not opened yet on this phone", 12f, sub))
            return col
        }
        val snap = store.quota[acc.id]
        val col = ui.column()
        val main = if (darkText) Color.BLACK else Color.WHITE
        val sub = if (darkText) Color.argb(153, 60, 60, 67)
            else Color.argb(217, 255, 255, 255)
        fun addRow(label: String, labelIsUserText: Boolean, value: String?,
                   subtext: String?, remaining: Int?, first: Boolean) {
            if (!first) col.addView(ui.spacer(12))
            val r = ui.row()
            r.addView(ui.label(label, 15f, main, semibold = true,
                translate = !labelIsUserText).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, ui.lp(0, weight = 1f))
            val right = when {
                remaining != null -> "$remaining% left"
                !value.isNullOrEmpty() -> value
                else -> "\u2014"
            }
            r.addView(ui.label(right, 15f, main, true,
                translate = remaining != null), ui.lp(ui.wrap, start = 8))
            col.addView(r)
            col.addView(ui.spacer(6))
            col.addView(if (darkText) ui.quotaBar(remaining ?: 0)
                else ui.quotaBarOnColor(remaining ?: 0))
            val detail = listOfNotNull(
                if (remaining != null) value?.takeIf { it.isNotBlank() } else null,
                subtext?.takeIf { it.isNotBlank() }
            ).joinToString(" \u00b7 ")
            col.addView(ui.spacer(6))
            col.addView(ui.label(detail.ifEmpty { " " }, 12f, sub,
                translate = false).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
        }
        if (snap == null) {
            val lastOpened = acc.lastOpenedAt?.let {
                " \u00b7 last opened " + ui.relativeTime(it)
            } ?: ""
            addRow("Free plan", false, "\u2014",
                L10n.tr("Open to check quota" + lastOpened), null, first = true)
            addRow("Additional tokens", false, "\u2014", null, null, first = false)
            return col
        }
        addRow(snap.planLabel, true, snap.planValue, snap.planSubtext,
            snap.planRemainingPercent, first = true)
        if (snap.extraLabel == null && snap.extraValue == null &&
            snap.extraRemainingPercent == null
        ) {
            addRow("Additional tokens", false, "\u2014", null, null, first = false)
        } else {
            addRow(snap.extraLabel ?: "Additional tokens", snap.extraLabel != null,
                snap.extraValue, snap.extraSubtext, snap.extraRemainingPercent,
                first = false)
        }
        return col
    }

    /** Compact grid: one weighted total, never invented from percentages. */
    private fun gridQuotaLines(acc: MuseAccount): View {
        val col = ui.column()
        if (!acc.isMuse) {
            col.addView(ui.mutedLabel(acc.serviceLabel, 11f, translate = false))
            return col
        }
        val snapshot = store.quota[acc.id]
        val total = snapshot?.totalRemainingPercent
        col.addView(ui.label(if (total == null) "—" else "$total%", 16f,
            if (total == null) ui.muted else ui.quotaColor(total), true, translate = false))
        col.addView(ui.spacer(4))
        if (total != null) {
            col.addView(ui.quotaBar(total, heightDp = 6))
        } else {
            col.addView(View(this).apply {
                background = ui.rounded(ui.track, 4)
                contentDescription = L10n.tr("Total quota unavailable")
                layoutParams = LinearLayout.LayoutParams(ui.match, ui.dp(6))
            })
        }
        col.addView(ui.spacer(4))
        col.addView(ui.mutedLabel(
            if (total == null) "Total unavailable" else if (snapshot?.isStale() == true) "Quota stale" else "Total quota",
            10f))
        return col
    }

    // ---- Tab Akun ----

    private fun dashboardScreen(): View {
        val col = ui.column()
        val n = store.accounts.size
        val loggedIn = store.accounts.count { it.cookies.isNotEmpty() }

        // Inline nav title, like iOS DashboardView.
        col.addView(tabHeader("Accounts"))

        // Header: 48 logo (radius 12), title3 bold name, green dot +
        // subheadline "Online \u00b7 n accounts" (logged-in count, as
        // iOS), plain refresh icon button. Add account is the
        // centre + tab.
        val head = ui.row()
        // Same brand mark as the Mac/Windows app icon
        // (icons/icon512.png in the repo), not a generic tile.
        // getIdentifier keeps the no-R.* rule of this codebase.
        val brandLogo = ImageView(this).apply {
            val resId = resources.getIdentifier(
                "brand_logo", "drawable", packageName)
            if (resId != 0) setImageResource(resId)
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = ui.rounded(Color.TRANSPARENT, 12)
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(ui.dp(48), ui.dp(48))
            contentDescription = "SwitchShelf"
        }
        head.addView(brandLogo)
        val headCol = ui.column()
        headCol.addView(ui.title("SwitchShelf", 20f).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        val onlineRow = ui.row()
        val onlineDot = View(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(ui.green)
            }
            layoutParams = LinearLayout.LayoutParams(ui.dp(8), ui.dp(8))
        }
        onlineRow.addView(onlineDot)
        onlineRow.addView(ui.mutedLabel(
            if (L10n.isIndonesian) "$loggedIn sesi tersimpan"
            else "$loggedIn saved sessions", 15f).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }, ui.lp(ui.wrap, start = 5))
        headCol.addView(onlineRow, ui.lp(ui.match, top = 1))
        head.addView(headCol, ui.lp(0, weight = 1f, start = 12))
        val refreshing = store.accounts.any { webViews.quota.isRefreshing(it.id) }
        val refreshBtn = ui.iconButton(
            if (refreshing) "\u2026" else "\u21bb", glyphSize = 20f
        ) { refreshLiveQuota() }
        refreshBtn.contentDescription = L10n.tr("Refresh quota")
        if (refreshing) { refreshBtn.isEnabled = false; refreshBtn.alpha = 0.6f }
        head.addView(refreshBtn)
        col.addView(head)
        col.addView(ui.spacer(12))
        col.addView(quickVpnCard())
        col.addView(ui.spacer(16))

        if (store.accounts.isEmpty()) {
            dashboardSelectMode = false
            dashboardSelected.clear()
            val empty = ui.column()
            empty.gravity = Gravity.CENTER_HORIZONTAL
            empty.addView(ui.gradientTile("\ud83d\udc65", 84, 34f, 42))
            empty.addView(ui.spacer(16))
            empty.addView(ui.label("No accounts yet", 22f, ui.text, true))
            empty.addView(ui.spacer(6))
            val desc = ui.mutedLabel(
                "Add your first account — Muse, Claude, ChatGPT, Instagram, or any https site — " +
                    "and switch between accounts without logging in again. " +
                    "Each one keeps its own isolated session.", 15f)
            desc.gravity = Gravity.CENTER
            empty.addView(desc)
            empty.addView(ui.spacer(16))
            empty.addView(ui.button("+ Add account", primary = true) {
                show(Screen.AddAccount)
            }, ui.lp(ui.match))
            empty.addView(ui.spacer(8))
            empty.addView(ui.textButton("Import a backup instead") { pickImportFile() })
            val emptyCard = ui.cardView(empty)
            emptyCard.setPadding(ui.dp(24), ui.dp(24), ui.dp(24), ui.dp(24))
            col.addView(ui.spacer(8))
            col.addView(emptyCard)
            val page = ui.column(col)
            page.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(32))
            return ui.scroll(page)
        }

        // Select mode (iOS parity): checkboxes on the deck card and
        // grid cells, Select all / Deselect all, and a bottom
        // Export + Delete bar. Toggles patch the views in place —
        // rebuilding the dashboard per tap would reset the deck and
        // scroll position under the user.
        val selectCheckboxes = mutableListOf<Pair<String, CheckBox>>()
        val selectPills = mutableListOf<Pair<String, TextView>>()
        var selectAllBtn: TextView? = null
        var selectCountLabel: TextView? = null
        var selectExportBtn: Button? = null
        var selectDeleteBtn: Button? = null
        fun visibleAccountIds(): List<String> = filteredAccounts().filter { accountMatches(it, accountSearchQuery) }.map { it.id }
        fun refreshSelectUi() {
            // Drop ids that no longer exist (deleted elsewhere).
            dashboardSelected.retainAll(store.accounts.map { it.id }.toSet())
            for ((id, box) in selectCheckboxes) {
                val want = id in dashboardSelected
                if (box.isChecked != want) box.isChecked = want
            }
            for ((id, pill) in selectPills) {
                pill.text = L10n.tr(
                    if (id in dashboardSelected) "✓ Selected" else "Select")
            }
            val count = dashboardSelected.size
            selectCountLabel?.text = L10n.tr("$count selected")
            val vis = visibleAccountIds()
            selectAllBtn?.text = L10n.tr(
                if (vis.isNotEmpty() && vis.all { it in dashboardSelected })
                    "Deselect all" else "Select all")
            selectExportBtn?.apply {
                text = L10n.tr("Export ($count)")
                isEnabled = count > 0
                alpha = if (count > 0) 1f else 0.4f
            }
            selectDeleteBtn?.apply {
                text = L10n.tr("Delete ($count)")
                isEnabled = count > 0
                alpha = if (count > 0) 1f else 0.4f
            }
        }
        fun setDashboardSelected(id: String, checked: Boolean) {
            if (checked) dashboardSelected.add(id)
            else dashboardSelected.remove(id)
            refreshSelectUi()
        }
        fun toggleDashboardSelected(id: String) =
            setDashboardSelected(id, id !in dashboardSelected)
        fun registerSelectCheckbox(id: String, box: CheckBox) {
            selectCheckboxes.add(id to box)
            // Deck cards are rebuilt as the stack rotates; cap the
            // stale refs (syncing a detached box is harmless, but
            // the list must not grow for a whole session).
            while (selectCheckboxes.size > 200) selectCheckboxes.removeAt(0)
        }

        // Chips: All / Active (no counts, iOS) + Select / Manage
        // on the right (Done while selecting).
        val chipRow = ui.row()
        fun chooseFilter(active: Boolean, muse: Boolean) {
            accountFilterActiveOnly = active
            accountFilterMuseOnly = muse
            dashboardShowAll = false
            show(Screen.Dashboard)
        }
        chipRow.addView(ui.chip("All", !accountFilterActiveOnly && !accountFilterMuseOnly) {
            chooseFilter(false, false)
        }, ui.lp(ui.wrap, end = 6))
        chipRow.addView(ui.chip("Active", accountFilterActiveOnly) {
            chooseFilter(true, false)
        }, ui.lp(ui.wrap, end = 6))
        chipRow.addView(ui.chip("Muse", accountFilterMuseOnly) {
            chooseFilter(false, true)
        }, ui.lp(ui.wrap))
        col.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(chipRow)
        })
        val selectionRow = ui.row()
        selectionRow.addView(ui.spacer(0), ui.lp(0, 0, weight = 1f))
        if (dashboardSelectMode) {
            selectionRow.addView(ui.textButton("Done") {
                dashboardSelectMode = false
                dashboardSelected.clear()
                show(Screen.Dashboard)
            })
        } else {
            selectionRow.addView(ui.textButton("Select") {
                dashboardSelectMode = true
                dashboardSelected.clear()
                show(Screen.Dashboard)
            })
            selectionRow.addView(ui.textButton("Manage") {
                manageReturn = Screen.Dashboard
                manageSelected.clear()
                show(Screen.Manage)
            }, ui.lp(ui.wrap, start = 12))
        }
        col.addView(selectionRow)
        if (dashboardSelectMode) {
            // Select toolbar: count, Select all / Deselect all.
            // Select all covers the accounts the All/Active filter
            // shows; Deselect all clears the whole selection.
            col.addView(ui.spacer(10))
            val selectRow = ui.row()
            selectCountLabel = ui.mutedLabel(
                "${dashboardSelected.size} selected", 14f)
            selectRow.addView(selectCountLabel)
            selectRow.addView(ui.spacer(0), ui.lp(0, 0, weight = 1f))
            selectAllBtn = ui.textButton("Select all") {
                val vis = visibleAccountIds()
                if (vis.isNotEmpty() &&
                    vis.all { it in dashboardSelected }) {
                    dashboardSelected.clear()
                } else {
                    dashboardSelected.addAll(vis)
                }
                refreshSelectUi()
            }
            selectRow.addView(selectAllBtn)
            col.addView(selectRow)
        }
        // Update chip on its own row, iOS green capsule + Later.
        // Tapping still goes to Settings, where Android downloads
        // and installs the .apk (iOS opens the release page).
        updateInfo?.let { info ->
            col.addView(ui.spacer(16))
            val updateRow = ui.row()
            val updateChip = ui.label(
                "⬇ Update v${info.version} available", 15f, ui.onAccent,
                semibold = true)
            updateChip.background = ui.rounded(ui.green, 100)
            updateChip.setPadding(ui.dp(14), ui.dp(9), ui.dp(14), ui.dp(9))
            updateChip.maxLines = 1
            updateChip.ellipsize = android.text.TextUtils.TruncateAt.END
            updateChip.isClickable = true
            updateChip.setOnClickListener { show(Screen.Settings) }
            updateRow.addView(updateChip, ui.lp(ui.wrap, end = 10))
            updateRow.addView(ui.textButton("Later") { dismissUpdate(info) })
            col.addView(updateRow)
        }
        col.addView(ui.spacer(16))

        val visible = filteredAccounts()
        dashboardWidthDp = resources.configuration.screenWidthDp

        // Vertical card deck like the reference: ONE front card with
        // the top edges of the next two accounts peeking out above
        // it, swiping UP/DOWN on the card brings the next/previous
        // account to the front (wrapping). Not a horizontal carousel
        // and not just a stacked look — the gesture is the
        // navigation. The deck claims the touch on DOWN
        // (requestDisallowInterceptTouchEvent) so the page ScrollView
        // never scrolls under the card; taps on Open / the card and
        // long-press detail still work because interception only
        // starts after 16dp of mostly-vertical travel.
        var deckAccounts = visible
        var deckIndex = 0
        var deckAnimating = false
        val gridCardViews = mutableListOf<Pair<View, MuseAccount>>()
        val gridContainer = ui.column()
        val columns = accountGridColumns()
        val showAllButton = ui.button(if (dashboardShowAll) "Show first cards" else "View all") {
            dashboardShowAll = !dashboardShowAll
            show(Screen.Dashboard)
        }
        val dotsRow = ui.row()
        val indicator = ui.label("1/${visible.size}", 12f, ui.muted, true, translate = false)
        var deckOffset = 0f
        var indicatorShown = -1
        var indicatorCount = -1
        fun refreshIndicator() {
            val shown = if (deckAccounts.isEmpty()) 0
                else if (deckOffset < -ui.dp(70)) (deckIndex + 1) % deckAccounts.size
                else if (deckOffset > ui.dp(70))
                    (deckIndex - 1 + deckAccounts.size) % deckAccounts.size
                else deckIndex
            // Called per drag frame: do nothing unless the shown
            // index actually changed. Rebuilding the dots every
            // frame was the deck's main jank source.
            if (shown == indicatorShown &&
                deckAccounts.size == indicatorCount) return
            indicatorShown = shown
            indicatorCount = deckAccounts.size
            indicator.text = if (deckAccounts.isEmpty()) "0/0"
                else "${shown + 1}/${deckAccounts.size}"
            if (dotsRow.childCount != deckAccounts.size) {
                dotsRow.removeAllViews()
                deckAccounts.forEach { _ ->
                    val dot = View(this)
                    dot.layoutParams = LinearLayout.LayoutParams(
                        ui.dp(7), ui.dp(7)).apply { marginEnd = ui.dp(5) }
                    dotsRow.addView(dot)
                }
            }
            for (i in 0 until dotsRow.childCount) {
                val dot = dotsRow.getChildAt(i)
                dot.background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(if (i == shown) ui.accent
                        else Color.argb(89, Color.red(ui.muted),
                            Color.green(ui.muted), Color.blue(ui.muted)))
                }
            }
        }

        fun buildDeckCard(acc: MuseAccount, deckIdx: Int): View {
            val darkText = ui.isLightColor(acc.colorHex)
            val inner = ui.column()
            // Header row: 52 gradient avatar with white ring, name
            // headline semibold, email subheadline white 85%.
            val top = ui.row()
            val avatarFrame = FrameLayout(this)
            avatarFrame.layoutParams =
                LinearLayout.LayoutParams(ui.dp(52), ui.dp(52))
            avatarFrame.addView(ui.avatar(acc.name, acc.colorHex, 52),
                FrameLayout.LayoutParams(ui.dp(52), ui.dp(52)))
            avatarFrame.addView(View(this).apply {
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(Color.TRANSPARENT)
                    setStroke(ui.dp(2), Color.argb(128, 255, 255, 255))
                }
            }, FrameLayout.LayoutParams(ui.dp(52), ui.dp(52)))
            top.addView(avatarFrame)
            val names = ui.column()
            val nameColor = if (darkText) Color.BLACK else Color.WHITE
            val subColor = if (darkText) Color.argb(153, 60, 60, 67)
                else Color.argb(217, 255, 255, 255)
            names.addView(ui.label(acc.name, 17f, nameColor, semibold = true,
                translate = false).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            names.addView(ui.label(
                acc.email ?: if (acc.cookies.isNotEmpty()) "Logged in" else "Not logged in",
                15f, subColor, translate = acc.email == null).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, ui.lp(ui.match, top = 2))
            top.addView(names, ui.lp(0, weight = 1f, start = 12))
            if (dashboardSelectMode) {
                val box = ui.check("", acc.id in dashboardSelected)
                box.tag = "deck-select"
                box.contentDescription = L10n.tr("Select ${acc.name}")
                // CompoundButton toggles itself before the click
                // listener runs, so isChecked is the new state.
                box.setOnClickListener {
                    setDashboardSelected(acc.id, box.isChecked)
                }
                registerSelectCheckbox(acc.id, box)
                top.addView(box, ui.lp(ui.wrap, start = 8))
            }
            if (webViews.quota.isRefreshing(acc.id)) {
                top.addView(ui.label("\u2026", 17f, nameColor, true,
                    translate = false), ui.lp(ui.wrap, start = 8))
            }
            inner.addView(top)
            inner.addView(ui.spacer(14))
            // Reserved badge row: same height with or without badges.
            val badgeRow = ui.row()
            badgeRow.minimumHeight = ui.dp(24)
            badgeRow.addView(accountBadges(acc, onDark = !darkText))
            inner.addView(badgeRow, ui.lp(ui.match, ui.dp(24)))
            inner.addView(ui.spacer(14))
            // Reserved quota height (iOS 124) so every deck card is
            // exactly as tall before its quota loads as after.
            inner.addView(quotaRowsOnColor(acc, darkText),
                ui.lp(ui.match, ui.dp(124)))
            inner.addView(ui.spacer(14))
            val openRow = ui.row()
            if (dashboardSelectMode) {
                // No Open/Details while selecting: the pill toggles
                // this account, same as tapping the card/checkbox.
                val pill = ui.whitePillButton(
                    if (acc.id in dashboardSelected) "✓ Selected" else "Select",
                    textColor = ui.scaledColor(acc.colorHex, 0.75)
                ) { toggleDashboardSelected(acc.id) }
                pill.tag = "deck-open"
                selectPills.add(acc.id to pill)
                while (selectPills.size > 200) selectPills.removeAt(0)
                openRow.addView(pill)
            } else {
                openRow.addView(ui.whitePillButton(
                    "Open", textColor = ui.scaledColor(acc.colorHex, 0.75)
                ) { show(Screen.Account(acc.id)) }.apply { tag = "deck-open" })
                openRow.addView(ui.ghostPillButton("Details", darkText = darkText) {
                    show(Screen.AccountDetail(acc.id))
                }.apply { tag = "deck-details" }, ui.lp(ui.wrap, start = 10))
            }
            inner.addView(openRow)
            val card = ui.colorCard(inner, acc.colorHex) {
                if (dashboardSelectMode) toggleDashboardSelected(acc.id)
                else show(Screen.Account(acc.id))
            }
            card.contentDescription = acc.name
            card.setOnLongClickListener { show(Screen.AccountDetail(acc.id)); true }
            return card
        }

        lateinit var deckContainer: FrameLayout
        var deckFront: View? = null
        var deckNext: View? = null
        var deckNext2: View? = null
        var deckPrev: View? = null
        val deckCardHeight = ui.dp(318)
        var deckAnimator: ValueAnimator? = null

        // One offset drives the whole stack: front follows the
        // finger 1:1 going up, previous card follows 1:1 coming
        // from the top going down, behind cards interpolate
        // scale/offset continuously. No jump on release.
        fun applyDeckOffset(dy: Float) {
            deckOffset = dy
            val h = deckCardHeight
            val progress = (abs(dy) / (h * 0.6f)).coerceIn(0f, 1f)
            val up = dy < 0
            deckNext2?.apply {
                val sc = if (up) 0.92f + 0.04f * progress else 0.92f - 0.02f * progress
                scaleX = sc; scaleY = sc
                translationY = if (up) ui.dp(-20) + ui.dp(10) * progress
                    else ui.dp(-20) - ui.dp(6) * progress
                alpha = if (up) 1f else 1f - 0.4f * progress
            }
            deckNext?.apply {
                val sc = if (up) 0.96f + 0.04f * progress else 0.96f - 0.04f * progress
                scaleX = sc; scaleY = sc
                translationY = if (up) ui.dp(-10) + ui.dp(10) * progress
                    else ui.dp(-10) - ui.dp(10) * progress
            }
            deckFront?.apply {
                val sc = if (up) 1f else 1f - 0.04f * progress
                scaleX = sc; scaleY = sc
                translationY = if (up) dy else -ui.dp(10) * progress
            }
            deckPrev?.apply {
                visibility = if (dy > 0) View.VISIBLE else View.GONE
                translationY = dy - h - ui.dp(24)
            }
            refreshIndicator()
        }

        fun showDeck() {
            deckAnimator?.cancel()
            deckContainer.removeAllViews()
            deckFront = null; deckNext = null; deckNext2 = null; deckPrev = null
            if (deckAccounts.isEmpty()) {
                deckContainer.visibility = View.GONE
                deckOffset = 0f
                refreshIndicator()
                return
            }
            deckContainer.visibility = View.VISIBLE
            deckIndex = deckIndex.coerceIn(0, deckAccounts.size - 1)
            val n = deckAccounts.size
            // Every deck card is exactly deckCardHeight tall from
            // the first frame (quota placeholder rows included),
            // so nothing resizes when info loads or cards swap.
            deckContainer.layoutParams =
                (deckContainer.layoutParams ?: FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    deckCardHeight + ui.dp(24))).apply {
                    height = deckCardHeight + ui.dp(24)
                }
            fun addCard(idx: Int): View {
                val card = buildDeckCard(deckAccounts[idx], idx)
                // Flat: elevation shadows re-render on every
                // scale/translate frame of the swipe.
                card.elevation = 0f
                card.layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    deckCardHeight
                ).apply { gravity = Gravity.BOTTOM }
                deckContainer.addView(card)
                return card
            }
            if (n > 2) deckNext2 = addCard((deckIndex + 2) % n)
            if (n > 1) deckNext = addCard((deckIndex + 1) % n)
            deckFront = addCard(deckIndex)
            if (n > 1) deckPrev = addCard((deckIndex - 1 + n) % n)
            deckPrev?.visibility = View.GONE
            fun disableTree(v: View) {
                v.isClickable = false; v.isLongClickable = false
                if (v is ViewGroup) {
                    for (i in 0 until v.childCount) disableTree(v.getChildAt(i))
                }
            }
            listOfNotNull(deckNext, deckNext2, deckPrev).forEach { disableTree(it) }
            deckOffset = 0f
            indicatorShown = -1
            applyDeckOffset(0f)
            refreshIndicator()
        }

        // After a settle, rotate the existing card views instead
        // of rebuilding all four: building ~40 TextViews in the
        // swap frame dropped frames right at the landing. Only
        // the one card entering the window is built.
        fun rotateDeck(step: Int) {
            val n = deckAccounts.size
            if (n <= 3 || deckFront == null) { showDeck(); return }
            fun disableTree(v: View) {
                v.isClickable = false; v.isLongClickable = false
                if (v is ViewGroup) {
                    for (i in 0 until v.childCount) disableTree(v.getChildAt(i))
                }
            }
            fun enableTree(v: View, root: Boolean = true) {
                // Only the card itself and its Open button take
                // taps; other children must not swallow them.
                v.isClickable = root || v.tag == "deck-open" ||
                    v.tag == "deck-details" || v.tag == "deck-select"
                v.isLongClickable = root
                if (v is ViewGroup) {
                    for (i in 0 until v.childCount) enableTree(v.getChildAt(i), false)
                }
            }
            fun entering(idx: Int): View {
                val card = buildDeckCard(deckAccounts[idx], idx)
                card.elevation = 0f
                card.layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    deckCardHeight
                ).apply { gravity = Gravity.BOTTOM }
                deckContainer.addView(card)
                disableTree(card)
                return card
            }
            if (step > 0) {
                deckPrev?.let { deckContainer.removeView(it) }
                deckPrev = deckFront
                deckFront = deckNext
                deckNext = deckNext2
                deckNext2 = entering((deckIndex + 2) % n)
            } else {
                deckNext2?.let { deckContainer.removeView(it) }
                deckNext2 = deckNext
                deckNext = deckFront
                deckFront = deckPrev
                deckPrev = entering((deckIndex - 1 + n) % n)
            }
            listOfNotNull(deckNext2, deckNext, deckFront, deckPrev)
                .forEach { it.bringToFront() }
            listOfNotNull(deckNext, deckNext2, deckPrev)
                .forEach { disableTree(it) }
            deckFront?.let { enableTree(it) }
            deckPrev?.visibility = View.GONE
            deckOffset = 0f
            indicatorShown = -1
            applyDeckOffset(0f)
            refreshIndicator()
        }

        // Animate the drag to completion, then swap the front
        // account with no animation: the card visible at the end
        // IS the new front card.
        fun settleDeck(step: Int) {
            if (deckAccounts.size <= 1 || deckAnimating) return
            deckAnimating = true
            val h = deckCardHeight
            val target = if (step > 0) -(h + ui.dp(24)).toFloat()
                else (h + ui.dp(24)).toFloat()
            deckAnimator = ValueAnimator.ofFloat(deckOffset, target).apply {
                duration = 280
                interpolator = DecelerateInterpolator(1.6f)
                addUpdateListener { applyDeckOffset(it.animatedValue as Float) }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        deckAnimating = false
                        deckIndex = (deckIndex + step + deckAccounts.size) %
                            deckAccounts.size
                        rotateDeck(step)
                    }
                })
                start()
            }
        }
        fun advanceDeck(step: Int) {
            if (deckOffset == 0f) settleDeck(step)
        }
        fun springDeckBack() {
            deckAnimator = ValueAnimator.ofFloat(deckOffset, 0f).apply {
                duration = 220
                interpolator = DecelerateInterpolator(1.6f)
                addUpdateListener { applyDeckOffset(it.animatedValue as Float) }
                start()
            }
        }
        deckContainer = object : FrameLayout(this) {
            private var downX = 0f
            private var downY = 0f
            private var claimed = false
            private var tracker: VelocityTracker? = null
            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = ev.x; downY = ev.y; claimed = false
                        tracker?.recycle()
                        tracker = VelocityTracker.obtain()
                        tracker?.addMovement(ev)
                        // Claim before the page ScrollView can move:
                        // it must never scroll under the deck.
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    MotionEvent.ACTION_MOVE -> {
                        tracker?.addMovement(ev)
                        val dx = ev.x - downX
                        val dy = ev.y - downY
                        if (!claimed && abs(dy) > ui.dp(8) && abs(dy) > abs(dx)) {
                            claimed = true
                            return true
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                        parent?.requestDisallowInterceptTouchEvent(false)
                }
                return false
            }
            override fun onTouchEvent(ev: MotionEvent): Boolean {
                tracker?.addMovement(ev)
                when (ev.actionMasked) {
                    MotionEvent.ACTION_MOVE -> {
                        if (claimed && !deckAnimating) {
                            applyDeckOffset(ev.y - downY)
                        }
                    }
                    MotionEvent.ACTION_UP -> {
                        val dy = ev.y - downY
                        tracker?.computeCurrentVelocity(1000)
                        val vy = tracker?.yVelocity ?: 0f
                        if (claimed && (dy < -ui.dp(70) || vy < -1200f)) {
                            settleDeck(1)
                        } else if (claimed && (dy > ui.dp(70) || vy > 1200f)) {
                            settleDeck(-1)
                        } else if (claimed) {
                            springDeckBack()
                        }
                        claimed = false
                        parent?.requestDisallowInterceptTouchEvent(false)
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        if (claimed) springDeckBack()
                        claimed = false
                        parent?.requestDisallowInterceptTouchEvent(false)
                    }
                }
                return true
            }
        }
        deckContainer.clipChildren = true
        deckContainer.clipToPadding = true
        showDeck()
        col.addView(deckContainer)
        if (visible.isEmpty()) {
            col.addView(ui.cardView(ui.mutedLabel(
                "No active accounts yet. Open an account and sign in, or switch to All.", 14f)))
            col.addView(ui.spacer(8))
        }
        col.addView(ui.spacer(16))
        val indRow = ui.row()
        indRow.addView(dotsRow)
        indRow.addView(indicator, ui.lp(ui.wrap, start = 3))
        indRow.addView(ui.spacer(0), ui.lp(0, 0, weight = 1f))
        // Same navigation as the swipe: down = previous, up = next.
        // iOS chevron capsules, 32x28 on the card surface.
        fun chevron(glyph: String, step: Int): TextView =
            ui.label(glyph, 12f, ui.accent, true, translate = false).apply {
                gravity = Gravity.CENTER
                background = ui.rounded(ui.card, 100, ui.line)
                layoutParams = LinearLayout.LayoutParams(ui.dp(32), ui.dp(28))
                isClickable = true
                setOnClickListener { advanceDeck(step) }
            }
        indRow.addView(chevron("\u2304", -1))
        indRow.addView(chevron("\u2303", 1), ui.lp(ui.wrap, start = 8))
        col.addView(indRow)
        col.addView(ui.spacer(16))

        // Search filters big cards + grid in place (focus/keyboard
        // untouched, same as the old dashboard).
        val noSearchLabel = ui.mutedLabel("", 13f)
        noSearchLabel.gravity = Gravity.CENTER
        // Visible way out of the empty state, same as iOS: not
        // only the small clear circle in the search bar. The
        // search field itself is created below and wired in via
        // this reference (Android never hid the bar, but the
        // deck/grid chrome stayed behind — see applyAccountSearch).
        var searchInputRef: android.widget.EditText? = null
        val noSearchClear = ui.textButton("Clear search") {
            searchInputRef?.setText("")
        }
        noSearchClear.gravity = Gravity.CENTER
        val noSearchInner = ui.column(noSearchLabel, ui.spacer(8), noSearchClear)
        noSearchInner.gravity = Gravity.CENTER_HORIZONTAL
        val noSearchResults = ui.cardView(noSearchInner)
        noSearchResults.visibility = View.GONE
        val noSearchSpacer = ui.spacer(16)
        noSearchSpacer.visibility = View.GONE
        var gridHeadRef: View? = null
        var gridHeadSpacerRef: View? = null
        val allCardsTitle = ui.title("All cards", 20f)
        val allCardsCount = ui.countPill("${visible.size}")
        fun applyAccountSearch() {
            val query = accountSearchQuery.trim()
            deckAccounts = visible.filter { accountMatches(it, query) }
            deckIndex = 0
            showDeck()
            val shown = deckAccounts.size
            // Repack matches; hiding individual cells leaves gaps and
            // makes a sole match stretch to the width of the screen.
            for ((card, _) in gridCardViews) (card.parent as? ViewGroup)?.removeView(card)
            gridContainer.removeAllViews()
            val matches = gridCardViews.filter { (_, account) -> accountMatches(account, query) }
            val displayed = if (dashboardShowAll || dashboardSelectMode) matches else matches.take(9)
            for (chunk in displayed.chunked(columns)) {
                val row = ui.row().apply { gravity = Gravity.TOP }
                for ((card, _) in chunk) {
                    row.addView(card, LinearLayout.LayoutParams(0, ui.wrap, 1f).apply {
                        marginStart = ui.dp(3); marginEnd = ui.dp(3)
                    })
                }
                repeat(columns - chunk.size) {
                    row.addView(ui.spacer(0), LinearLayout.LayoutParams(0, 0, 1f).apply {
                        marginStart = ui.dp(3); marginEnd = ui.dp(3)
                    })
                }
                gridContainer.addView(row)
                gridContainer.addView(ui.spacer(8))
            }
            showAllButton.visibility = if (!dashboardSelectMode && shown > 9) View.VISIBLE else View.GONE
            refreshSelectUi()
            allCardsCount.text = if (shown == n) "$n" else L10n.tr("$shown of $n")
            if (shown == 0 && query.isNotEmpty()) {
                noSearchLabel.text = L10n.tr(
                    "No accounts match \"${accountSearchQuery.trim()}\". " +
                        "Try a different name or email, or clear the search " +
                        "to see all $n accounts.")
                noSearchResults.visibility = View.VISIBLE
            } else {
                noSearchResults.visibility = View.GONE
            }
            noSearchSpacer.visibility = noSearchResults.visibility
            // No-match chrome parity with iOS: hide the deck
            // indicator (0/0 + dead chevrons) and the titled
            // empty grid; the search bar above always stays.
            val chrome = if (shown == 0) View.GONE else View.VISIBLE
            indRow.visibility = chrome
            gridHeadRef?.visibility = chrome
            gridHeadSpacerRef?.visibility = chrome
            gridContainer.visibility = chrome
        }
        // iOS searchBar: card surface radius 20, padding 12x10,
        // magnifier, placeholder, clear circle only with text.
        val searchRow = ui.row()
        searchRow.background = ui.rounded(ui.card, 20, ui.line)
        searchRow.elevation = ui.dp(1).toFloat()
        searchRow.setPadding(ui.dp(12), ui.dp(4), ui.dp(12), ui.dp(4))
        searchRow.addView(ui.searchIcon())
        val searchInput = ui.input(
            "Search accounts by name or email", accountSearchQuery)
        searchInputRef = searchInput
        searchInput.background = null
        searchInput.textSize = 17f
        searchInput.setPadding(ui.dp(8), ui.dp(6), ui.dp(4), ui.dp(6))
        searchInput.imeOptions = EditorInfo.IME_ACTION_SEARCH
        searchInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE)
                    as InputMethodManager
                imm.hideSoftInputFromWindow(searchInput.windowToken, 0)
                searchInput.clearFocus()
                true
            } else false
        }
        val clearSearchBtn = ui.label("\u2715", 10f, Color.WHITE, true,
            translate = false).apply {
            gravity = Gravity.CENTER
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(ui.muted)
            }
            layoutParams = LinearLayout.LayoutParams(ui.dp(18), ui.dp(18))
            isClickable = true
            contentDescription = L10n.tr("Clear search")
            setOnClickListener { searchInput.setText("") }
        }
        clearSearchBtn.visibility =
            if (accountSearchQuery.isEmpty()) View.GONE else View.VISIBLE
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                accountSearchQuery = s?.toString() ?: ""
                clearSearchBtn.visibility =
                    if (accountSearchQuery.isEmpty()) View.GONE
                    else View.VISIBLE
                applyAccountSearch()
            }
        })
        searchRow.addView(searchInput, ui.lp(0, weight = 1f))
        searchRow.addView(clearSearchBtn)
        col.addView(searchRow)
        col.addView(ui.spacer(16))
        col.addView(noSearchResults)
        col.addView(noSearchSpacer)

        // Compact, responsive three-column grid. Tap opens details.
        val gridHead = ui.row()
        gridHead.addView(allCardsTitle)
        gridHead.addView(allCardsCount, ui.lp(ui.wrap, start = 8))
        col.addView(gridHead)
        gridHeadRef = gridHead
        val gridHeadSpacer = ui.spacer(12)
        col.addView(gridHeadSpacer)
        gridHeadSpacerRef = gridHeadSpacer
        for (acc in visible) {
            val cellInner = ui.column()
            cellInner.gravity = Gravity.START
            val headRow = ui.row()
            headRow.addView(ui.avatarWithStatus(acc.name, acc.colorHex, 28, acc.cookies.isNotEmpty()))
            if (dashboardSelectMode) {
                val box = ui.check("", acc.id in dashboardSelected)
                box.contentDescription = L10n.tr("Select ${acc.name}")
                box.setOnClickListener { setDashboardSelected(acc.id, box.isChecked) }
                registerSelectCheckbox(acc.id, box)
                headRow.addView(box, ui.lp(ui.wrap, start = 4))
            }
            cellInner.addView(headRow)
            cellInner.addView(ui.spacer(5))
            cellInner.addView(ui.label(acc.name, 13f, ui.text, semibold = true,
                translate = false).apply {
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            cellInner.addView(ui.mutedLabel(
                if (acc.cookies.isNotEmpty()) "Saved session" else "Not logged in", 10f))
            cellInner.addView(ui.spacer(7))
            cellInner.addView(gridQuotaLines(acc))
            val cell = ui.cardView(cellInner).apply {
                setPadding(ui.dp(9), ui.dp(9), ui.dp(9), ui.dp(9))
                minimumHeight = ui.dp(132)
                isClickable = true
                setOnClickListener {
                    if (dashboardSelectMode) toggleDashboardSelected(acc.id)
                    else show(Screen.AccountDetail(acc.id))
                }
                setOnLongClickListener { show(Screen.AccountDetail(acc.id)); true }
            }
            gridCardViews.add(cell to acc)
        }
        col.addView(gridContainer)
        col.addView(showAllButton)
        applyAccountSearch()
        refreshIndicator()

        val page = ui.column(col)
        page.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(32))
        if (!dashboardSelectMode) return ui.scroll(page)

        // Bottom action bar above the tab bar: Export + Delete for
        // the selection, both disabled at 0 selected.
        val bar = ui.row()
        bar.setBackgroundColor(ui.card)
        bar.setPadding(ui.dp(16), ui.dp(10), ui.dp(16), ui.dp(10))
        selectExportBtn = ui.button(
            "Export (${dashboardSelected.size})", primary = true) {
            if (dashboardSelected.isEmpty()) return@button
            exportSelectedDialog(dashboardSelected.toSet())
        }
        bar.addView(selectExportBtn, ui.lp(0, weight = 1f, end = 12))
        selectDeleteBtn = ui.button(
            "Delete (${dashboardSelected.size})", dangerBtn = true) {
            if (dashboardSelected.isEmpty()) return@button
            val ids = dashboardSelected.toSet()
            val names = store.accounts.filter { it.id in ids }
                .joinToString(", ") { it.name }
            confirm("Delete ${ids.size} account(s)?",
                "$names\n\nTheir saved sessions on this phone are wiped. The accounts themselves stay. This cannot be undone.",
                "Delete") { deleteAccounts(ids, Screen.Dashboard) }
        }
        bar.addView(selectDeleteBtn, ui.lp(0, weight = 1f))
        refreshSelectUi()
        val shell = ui.column()
        shell.addView(ui.scroll(page), LinearLayout.LayoutParams(ui.match, 0, 1f))
        shell.addView(bar, LinearLayout.LayoutParams(ui.match, ui.wrap))
        return shell
    }

    // ---- Tab Monitor ----

    private fun monitorScreen(): View {
        val col = ui.column()
        val refreshing = store.accounts.any { webViews.quota.isRefreshing(it.id) }
        val refreshBtn = ui.iconButton(
            if (refreshing) "\u2026" else "\u21bb", glyphSize = 20f
        ) { refreshLiveQuota() }
        refreshBtn.contentDescription = L10n.tr("Refresh quota")
        if (refreshing) { refreshBtn.isEnabled = false; refreshBtn.alpha = 0.6f }
        col.addView(tabHeader("Monitor", refreshBtn))
        col.addView(ui.spacer(16))

        if (store.accounts.isEmpty()) {
            col.addView(ui.cardView(
                ui.label("No accounts yet", 17f, ui.text, semibold = true)))
            col.addView(ui.spacer(16))
        } else {
            // Most quota left hero (iOS mostQuotaCard): bolt circle,
            // caption + name, Open pill, then the two quota lines.
            val best = store.accounts.mapNotNull { acc ->
                store.quota[acc.id]?.planRemainingPercent?.let { acc to it }
            }.maxByOrNull { it.second }
            val heroInner = ui.column()
            val r = ui.row()
            r.addView(ui.ghostCircle("\u26a1", 36, 15f))
            val bestCol = ui.column()
            bestCol.addView(ui.whiteLabel("Most quota left", 12f, alpha = 217, bold = true))
            bestCol.addView(ui.label(best?.first?.name ?: "\u2014", 17f,
                Color.WHITE, semibold = true, translate = false).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, ui.lp(ui.match, top = 1))
            r.addView(bestCol, ui.lp(0, weight = 1f, start = 12))
            if (best != null) {
                r.addView(ui.whitePillButton("Open", padH = 14, padV = 7) {
                    show(Screen.Account(best.first.id))
                })
            }
            heroInner.addView(r)
            heroInner.addView(ui.spacer(12))
            if (best != null) {
                heroInner.addView(quotaRowsOnColor(best.first, darkText = false))
            } else {
                heroInner.addView(ui.whiteLabel(
                    "Open an account and its quota will show up here.",
                    15f, alpha = 230))
            }
            col.addView(ui.heroCard(heroInner))
            col.addView(ui.spacer(16))
            col.addView(ui.mutedLabel(
                "Sorted by Free plan remaining. Additional tokens are shown separately per account, never merged into one number.", 12f))
            col.addView(ui.spacer(16))

            // Per account: Muse first by Free plan remaining (two
            // quota rows), then other services (service info rows).
            val sorted = store.accounts.sortedWith(
                compareByDescending<MuseAccount> { it.isMuse }
                    .thenByDescending {
                        store.quota[it.id]?.planRemainingPercent ?: -1
                    })
            for (acc in sorted) {
                val inner = ui.column()
                val row = ui.row()
                row.addView(ui.avatarWithStatus(
                    acc.name, acc.colorHex, 44, acc.cookies.isNotEmpty()))
                val names = ui.column()
                names.addView(ui.label(acc.name, 17f, ui.text, semibold = true,
                    translate = false).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
                names.addView(ui.mutedLabel(
                    acc.email ?: if (acc.cookies.isNotEmpty()) "Logged in"
                    else "Not logged in",
                    15f, translate = acc.email == null).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }, ui.lp(ui.match, top = 2))
                row.addView(names, ui.lp(0, weight = 1f, start = 12))
                row.addView(ui.label(
                    if (webViews.quota.isRefreshing(acc.id)) "\u2026" else "\u203a",
                    15f, ui.muted, true, translate = false),
                    ui.lp(ui.wrap, start = 8))
                inner.addView(row)
                inner.addView(ui.spacer(12))
                inner.addView(accountBadges(acc))
                inner.addView(ui.spacer(6))
                inner.addView(ui.mutedLabel(proxyBadgeLine(acc), 12f))
                inner.addView(ui.spacer(12))
                inner.addView(quotaRows(acc))
                val card = ui.cardView(inner) { show(Screen.Account(acc.id)) }
                card.setOnLongClickListener { show(Screen.AccountDetail(acc.id)); true }
                col.addView(card)
                col.addView(ui.spacer(16))
            }
        }

        // Hourly usage 24h (observed plan-quota deltas) + scheduled tasks.
        val hourlyInner = ui.column()
        hourlyInner.addView(ui.title("Usage, last 24 hours", 20f))
        hourlyInner.addView(ui.spacer(8))
        val series = store.hourlySeries24h()
        val maxDelta = maxOf(series.maxOfOrNull { it.second } ?: 0.0, 0.1)
        val totalDelta = series.sumOf { it.second }
        hourlyInner.addView(ui.mutedLabel(
            "+${totalDelta.toInt()}% plan quota observed on this phone. " +
                "A reset or a missed reading is never counted as usage.", 12f))
        hourlyInner.addView(ui.spacer(10))
        val bars = ui.row()
        bars.gravity = Gravity.BOTTOM
        val hourFmt = SimpleDateFormat("HH", Locale.getDefault())
        for ((hourMs, delta) in series) {
            val barCol = ui.column()
            barCol.gravity = Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM
            val bar = View(this).apply {
                setBackgroundColor(if (delta > 0) ui.accent else ui.muted)
                alpha = if (delta > 0) 1f else 0.25f
            }
            barCol.addView(bar, LinearLayout.LayoutParams(
                ui.dp(8), ui.dp(maxOf(4, (64 * delta / maxDelta).toInt()))))
            val hour = java.util.Calendar.getInstance().apply {
                timeInMillis = hourMs
            }.get(java.util.Calendar.HOUR_OF_DAY)
            barCol.addView(ui.mutedLabel(
                if (hour % 6 == 0) hourFmt.format(Date(hourMs)) else " ", 8f,
                translate = false))
            bars.addView(barCol, ui.lp(0, weight = 1f))
        }
        hourlyInner.addView(bars)
        col.addView(ui.cardView(hourlyInner))
        col.addView(ui.spacer(16))

        val schedInner = ui.column()
        schedInner.addView(ui.title("Scheduled tasks", 20f))
        schedInner.addView(ui.spacer(8))
        var schedCount = 0
        for (acc in store.accounts.filter { it.isMuse }) {
            for (task in store.scheduledByAccount[acc.id].orEmpty()) {
                schedCount++
                schedInner.addView(ui.label(task.title, 14f, ui.text, true,
                    translate = false))
                val detail = listOf(acc.name, task.schedule, task.nextRun, task.status)
                    .filter { it.isNotEmpty() }.joinToString(" · ")
                schedInner.addView(ui.mutedLabel(detail, 12f, translate = false))
                schedInner.addView(ui.spacer(8))
            }
        }
        if (schedCount == 0) {
            schedInner.addView(ui.mutedLabel(
                "None detected yet. Open an account — tasks the page itself loads are listed here, per account.", 12f))
        }
        col.addView(ui.cardView(schedInner))
        col.addView(ui.spacer(16))

        // Auto-approve status + background service + log (moved
        // verbatim from the old dashboard card).
        val aaInner = ui.column()
        aaInner.addView(ui.title("Auto-approve status", 20f))
        aaInner.addView(ui.spacer(10))
        aaInner.addView(ui.mutedLabel(
            "${store.accounts.count { it.isMuse && it.autoApprove }} of ${store.accounts.count { it.isMuse }} Muse accounts have auto-approve on", 15f))
        aaInner.addView(ui.spacer(10))
        aaInner.addView(ui.mutedLabel(
            "Off by default, per account (Manage accounts): Filtered clicks one-time “Allow” " +
                "buttons but keeps payment, sending email/messages to people, delete-purpose, " +
                "password/security and “Always allow” cards manual — publish/post/upload/schedule " +
                "content is allowed. Full clicks every standard one-time “Allow”/“Approve” card " +
                "whatever the task, payment/delete/password included; only “Always allow” is never " +
                "clicked. While the app is in front, up to 4 auto-approve accounts are watched in " +
                "hidden pages (rotating every 60 seconds when more are on), so you do not need to " +
                "open each chat. The setting is local to this phone and is not included in cookie backups.", 13f))
        aaInner.addView(ui.spacer(10))
        val bgOn = AutoApproveService.isEnabled(this)
        val aaAccounts = store.accounts.filter { it.isMuse && it.autoApprove }
        aaInner.addView(ui.label(
            if (bgOn) "🌙 Background mode ON — approvals keep working with the app closed"
            else "🌙 Background mode OFF", 14f, if (bgOn) ui.warn else ui.text, true))
        aaInner.addView(ui.spacer(4))
        aaInner.addView(ui.mutedLabel(
            "Keeps the pages of auto-approve accounts alive in a foreground service " +
                "(persistent notification, Stop button included), so approvals are clicked " +
                "while you are away — even after closing the app from recents. It loads the " +
                "muse.ai home page and opens the Approvals panel itself. Accounts with an active " +
                "effective proxy (their own or the global one) are skipped in background mode " +
                "(Android proxy is app-wide; their " +
                "page is never fetched direct). Max ${AutoApproveService.MAX_ACCOUNTS} accounts. " +
                "Uses some battery while on.", 13f))
        aaInner.addView(ui.spacer(8))
        aaInner.addView(ui.button(
            if (bgOn) "Turn off background mode" else "Turn on background mode"
        ) { toggleBackgroundAutoApprove() }, ui.lp(ui.match))
        if (aaAccounts.isEmpty()) {
            aaInner.addView(ui.spacer(6))
            aaInner.addView(ui.mutedLabel(
                "No account has auto-approve on yet — turn it on per account in Manage first.", 13f))
        } else {
            aaInner.addView(ui.spacer(6))
            for (acc in aaAccounts) {
                aaInner.addView(ui.label(
                    "🛡 Auto-approve ${acc.autoApproveModeLabel} — ${acc.name}",
                    13f, ui.warn, true))
                aaInner.addView(ui.spacer(4))
            }
        }
        if (store.autoApproveLog.isEmpty()) {
            aaInner.addView(ui.spacer(8))
            aaInner.addView(ui.mutedLabel("No auto-approvals logged yet.", 13f))
        } else {
            val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
            for (entry in store.autoApproveLog.takeLast(10).reversed()) {
                aaInner.addView(ui.spacer(8))
                aaInner.addView(ui.label(
                    "🛡 ${entry.accountName} · “${entry.label}” · ${fmt.format(Date(entry.at))}",
                    13f, ui.text, translate = false))
            }
        }
        col.addView(ui.cardView(aaInner))

        val page = ui.column(col)
        page.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(32))
        return ui.scroll(page)
    }

    // ---- Detail akun (long-press grid / big card) ----

    private fun accountDetailScreen(id: String): View {
        val acc = store.account(id) ?: return dashboardScreen()
        val col = ui.column()
        col.addView(header("Account detail") { show(Screen.Dashboard) })
        col.addView(ui.spacer(16))
        val detailHead = ui.column()
        val r = ui.row()
        r.addView(ui.avatarWithStatus(
            acc.name, acc.colorHex, 60, acc.cookies.isNotEmpty()))
        val names = ui.column()
        names.addView(ui.label(acc.name, 20f, ui.text, true, translate = false).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        names.addView(ui.mutedLabel(
            acc.email ?: if (acc.cookies.isNotEmpty()) "Logged in" else "Not logged in",
            15f, translate = acc.email == null).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }, ui.lp(ui.match, top = 2))
        names.addView(ui.mutedLabel(
            acc.lastOpenedAt?.let { "Last opened " + ui.relativeTime(it) }
                ?: "Never opened on this phone", 12f),
            ui.lp(ui.match, top = 2))
        r.addView(names, ui.lp(0, weight = 1f, start = 14))
        detailHead.addView(r)
        detailHead.addView(ui.spacer(12))
        detailHead.addView(accountBadges(acc))
        detailHead.addView(ui.spacer(6))
        detailHead.addView(ui.mutedLabel(acc.homeUrl, 12f, translate = false))
        detailHead.addView(ui.spacer(10))
        detailHead.addView(ui.badge(
            proxyBadgeLine(acc), effectiveProxy(acc).isActive), ui.lp(ui.wrap))
        if (acc.proxy != null && acc.proxy?.enabled != true) {
            detailHead.addView(ui.spacer(6))
            detailHead.addView(ui.mutedLabel(
                if (effectiveProxy(acc).source == ProxySource.GLOBAL) {
                    "Its own account proxy is off, so the global proxy applies."
                } else {
                    "Its own account proxy is off."
                }, 12f))
        }
        col.addView(ui.cardView(detailHead))
        col.addView(ui.spacer(16))
        col.addView(ui.cardView(quotaRows(acc)))
        col.addView(ui.spacer(16))
        col.addView(ui.button("Open account", primary = true) {
            show(Screen.Account(acc.id))
        }, ui.lp(ui.match))
        col.addView(ui.spacer(10))
        if (acc.isMuse) {
            col.addView(ui.button(
                if (acc.autoApprove) "Auto-approve ${acc.autoApproveModeLabel} — change…"
                else "Turn on auto-approve…"
            ) { toggleAutoApprove(acc, Screen.AccountDetail(acc.id)) }, ui.lp(ui.match))
            col.addView(ui.spacer(10))
        } else {
            col.addView(ui.mutedLabel(
                "Auto-approve, quota and group chats are Muse-only. " +
                    "Proxy and the isolated session work for this service too.", 13f))
            col.addView(ui.spacer(10))
        }
        col.addView(ui.button("Proxy") {
            proxyReturn = Screen.AccountDetail(acc.id)
            show(Screen.Proxy(acc.id))
        }, ui.lp(ui.match))
        val detailEff = effectiveProxy(acc)
        if (detailEff.isActive) {
            col.addView(ui.spacer(10))
            val checkLabel = ui.mutedLabel(
                webViews.cachedExitIp(acc)?.let {
                    "${detailEff.sourceLabel} \u00b7 Exit IP $it"
                } ?: "", 13f)
            lateinit var checkBtn: Button
            checkBtn = ui.button("Check IP") {
                val settings = detailEff.settings ?: return@button
                checkBtn.isEnabled = false
                checkLabel.text = L10n.tr("Checking\u2026")
                scope.launch {
                    val exitIp = webViews.checkExitIp(
                        settings,
                        ProxyPasswordCrypto.decrypt(settings.passwordCipher))
                    if (exitIp != null) {
                        webViews.rememberExitIp(acc, exitIp)
                        checkLabel.text = L10n.tr(
                            "${detailEff.sourceLabel} \u00b7 Exit IP $exitIp" +
                                " \u00b7 ${settings.maskedLabel}")
                    } else {
                        checkLabel.text = L10n.tr(
                            "${detailEff.sourceLabel} \u00b7 Exit IP check failed" +
                                " \u2014 the proxy may be down. Nothing was fetched direct.")
                    }
                    checkBtn.isEnabled = true
                }
            }
            col.addView(checkBtn, ui.lp(ui.match))
            col.addView(ui.spacer(6))
            col.addView(checkLabel)
        }
        col.addView(ui.spacer(10))
        col.addView(ui.button("Manage accounts") {
            manageReturn = Screen.AccountDetail(acc.id)
            manageSelected.clear()
            show(Screen.Manage)
        }, ui.lp(ui.match))
        val page = ui.column(col)
        page.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(32))
        return ui.scroll(page)
    }

    // ---- Tab Pengaturan ----

    private fun settingsScreen(): View {
        val col = ui.column()
        col.addView(tabHeader("Settings"))
        col.addView(ui.spacer(16))
        col.addView(ui.mutedLabel("SwitchShelf v${currentVersion ?: ""} · Android", 12f))
        col.addView(ui.spacer(16))

        updateInfo?.let { info ->
            col.addView(updateBanner(info))
            col.addView(ui.spacer(16))
        }

        col.addView(languageCard())
        col.addView(ui.spacer(16))
        col.addView(appearanceCard())
        col.addView(ui.spacer(16))
        col.addView(ui.label("AI & Skills", 17f, ui.text, semibold = true))
        col.addView(ui.spacer(8))
        val skillsCard = ui.column(
            ui.title("Skill Manager", 17f),
            ui.mutedLabel("Manage local instructions, scopes and active skills.", 13f))
        col.addView(ui.cardView(skillsCard) { show(Screen.Skills) })
        col.addView(ui.spacer(16))


        col.addView(ui.label("Updates", 17f, ui.text, semibold = true))
        col.addView(ui.spacer(8))
        col.addView(updateCheckCard())
        col.addView(ui.spacer(16))
        col.addView(healthCard())
        col.addView(ui.spacer(16))
        col.addView(ui.label("Network & security", 17f, ui.text, semibold = true))
        col.addView(ui.spacer(8))
        col.addView(ui.cardView(ui.column(
            ui.title("Proton VPN", 17f),
            ui.mutedLabel(vpnStatusText(), 12f, translate = false))) { show(Screen.Vpn) })
        col.addView(ui.spacer(12))
        col.addView(globalProxyCard())
        col.addView(ui.spacer(16))

        // Encrypted backup (.musebackup, desktop format).
        val encInner = ui.column()
        encInner.addView(ui.label("Encrypted backup", 17f, ui.text, semibold = true))
        encInner.addView(ui.spacer(4))
        encInner.addView(ui.mutedLabel(
            "Password-protected backup, same format as Mac/Windows. Old Muse Switcher backups import here too. Auto-approve and proxy settings (including the global proxy) stay on this phone and are not included.", 13f))
        encInner.addView(ui.spacer(10))
        val encRow = ui.row()
        encRow.addView(ui.button("Export .musebackup…", primary = true) {
            exportEncryptedDialog()
        }, ui.lp(0, weight = 1f, end = 8))
        encRow.addView(ui.button("Import .musebackup…") { pickImportFile() },
            ui.lp(0, weight = 1f))
        encInner.addView(encRow)
        col.addView(ui.cardView(encInner))
        col.addView(ui.spacer(16))

        // Plain JSON backup (existing format, kept as its own choice).
        val plainInner = ui.column()
        plainInner.addView(ui.label("Backup cookies (JSON)", 17f, ui.text, semibold = true))
        plainInner.addView(ui.spacer(4))
        plainInner.addView(ui.mutedLabel(
            "Warning: this file contains full login sessions — anyone who gets it can open your accounts. Prefer the encrypted backup above.", 13f))
        plainInner.addView(ui.spacer(10))
        val plainRow = ui.row()
        plainRow.addView(ui.button("Export all") { exportBackup() },
            ui.lp(0, weight = 1f, end = 8))
        plainRow.addView(ui.button("Import file…") { pickImportFile() },
            ui.lp(0, weight = 1f))
        plainInner.addView(plainRow)
        col.addView(ui.cardView(plainInner))
        col.addView(ui.spacer(16))

        // Kelola akun.
        val manageInner = ui.column()
        val manageRow = ui.row()
        val manageCol = ui.column()
        manageCol.addView(ui.label("Manage accounts", 17f, ui.text, semibold = true))
        manageCol.addView(ui.mutedLabel("Sort, select, delete accounts", 13f))
        manageRow.addView(manageCol, ui.lp(0, weight = 1f))
        manageRow.addView(ui.label("›", 22f, ui.muted))
        manageInner.addView(manageRow)
        col.addView(ui.cardView(manageInner) {
            manageReturn = Screen.Settings
            manageSelected.clear()
            show(Screen.Manage)
        })
        col.addView(ui.spacer(16))

        // Tentang & lisensi.
        val aboutInner = ui.column()
        aboutInner.addView(ui.label("About & licence", 17f, ui.text, semibold = true))
        aboutInner.addView(ui.spacer(4))
        aboutInner.addView(ui.mutedLabel(
            "Open-source fork · MIT · upstream credited", 13f))
        aboutInner.addView(ui.spacer(8))
        aboutInner.addView(ui.mutedLabel(
            "SwitchShelf is the successor to Muse Switcher, an open-source fork of lucaisgrowing/muse-switcher (MIT licence, original copyright kept). It keeps many accounts — Muse and other services — each in its own isolated session, with per-account proxy, Muse quota/auto-approve/group chats, and English/Bahasa Indonesia.", 13f))
        aboutInner.addView(ui.spacer(10))
        aboutInner.addView(ui.button("Open GitHub repository") {
            try {
                startActivity(Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://github.com/fallahibagaskara/switchshelf")))
            } catch (e: Exception) { toast("No browser found on this device.") }
        }, ui.lp(ui.match))
        col.addView(ui.cardView(aboutInner))

        val page = ui.column(col)
        page.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(32))
        return ui.scroll(page)
    }


    /**
     * Settings global proxy (desktop parity): one proxy for every
     * account without its own; account proxy always wins. Input is
     * masked, the saved endpoint is shown without credentials, and
     * Save/Clear apply immediately to affected accounts via
     * WebViewManager.onGlobalProxyChanged. Local only: never in
     * backups/exports (GlobalProxyStore).
     */
    private fun globalProxyCard(): View {
        if (vpn.requested) return ui.cardView(ui.column(
            ui.title("Global proxy", 17f),
            ui.mutedLabel("Disconnect VPN before changing proxies.")))
        val inner = ui.column()
        inner.addView(ui.label("Global proxy", 17f, ui.text, semibold = true))
        inner.addView(ui.spacer(4))
        inner.addView(ui.mutedLabel(
            "One proxy for every account that has no proxy of its own. " +
                "An account's own proxy always wins; with no global proxy, " +
                "blank accounts stay direct. Saving applies immediately \u2014 " +
                "open pages of accounts without their own proxy are closed and " +
                "load through it next time (login kept, unsent drafts are not), " +
                "accounts with their own proxy are untouched. " +
                "A dead global proxy fails closed instead of silently using " +
                "your real IP. Stored on this phone only: never included " +
                "in backups or exports.", 13f))
        inner.addView(ui.spacer(10))
        val saved = GlobalProxyStore.settings(this)
        val invalid = GlobalProxyStore.hasInvalidStored(this)
        val useIt = store.accounts.count { it.proxy?.enabled != true }
        val keepOwn = store.accounts.count { it.proxy?.enabled == true }
        inner.addView(ui.label(
            when {
                invalid -> "Saved global proxy is invalid \u2014 fix or clear it. " +
                    "Accounts without their own proxy will not load instead " +
                    "of using your real IP."
                saved != null -> "Saved: ${saved.maskedLabel} \u00b7 " +
                    "$useIt account(s) use it, $keepOwn keep their own proxy"
                else -> "Not set \u2014 accounts without their own proxy are direct."
            }, 14f, if (invalid) ui.danger else ui.text, semibold = true))
        inner.addView(ui.spacer(4))
        inner.addView(ui.mutedLabel(
            "Credentials are never shown. Type a new proxy to replace the " +
                "saved one; leave the box empty to keep it. Supports " +
                "HTTP / SOCKS5, host:port, or host:port:user:pass. The " +
                "password is stored encrypted with a key in this phone's " +
                "keystore.", 12f))
        inner.addView(ui.spacer(10))
        val input = ui.passwordInput(
            if (saved != null) "${saved.maskedLabel} \u2014 type to replace"
            else "socks5://user:pass@host:port / host:port:user:pass")
        inner.addView(input)
        inner.addView(ui.spacer(10))
        val msgLabel = ui.mutedLabel(globalProxyMessage ?: "", 13f)
        fun setMsg(message: String) {
            globalProxyMessage = message
            msgLabel.text = L10n.tr(message)
        }
        val row = ui.row()
        lateinit var testBtn: Button
        lateinit var saveBtn: Button
        testBtn = ui.button("Test") {
            if (globalProxyBusy) return@button
            val draft = input.text.toString().trim()
            var settings: AccountProxySettings? = null
            var password: String? = null
            var testingSaved = false
            if (draft.isNotEmpty()) {
                val parsed = ProxyLogic.parse(draft)
                if (parsed == null) {
                    alert("Proxy address not recognised",
                        "Use protocol://user:pass@host:port (protocol is http or socks5), " +
                            "host:port, or host:port:user:pass. Nothing was saved; " +
                            "the previous global proxy is unchanged.")
                    return@button
                }
                settings = parsed.first; password = parsed.second
            } else if (saved != null) {
                settings = saved
                password = ProxyPasswordCrypto.decrypt(saved.passwordCipher)
                testingSaved = true
            } else {
                setMsg("Type a proxy first, then Test.")
                return@button
            }
            val target = settings ?: return@button
            globalProxyBusy = true
            testBtn.isEnabled = false
            setMsg("Testing\u2026")
            scope.launch {
                val result = webViews.testProxy(target, password)
                val exitIp = webViews.checkExitIp(target, password)
                if (exitIp != null && testingSaved) {
                    store.accounts
                        .filter { it.proxy?.enabled != true }
                        .forEach { webViews.rememberExitIp(it, exitIp) }
                }
                setMsg("Global proxy \u00b7 ${target.maskedLabel} \u00b7 $result" +
                    if (exitIp != null) " \u00b7 Exit IP $exitIp"
                    else " \u00b7 Exit IP check failed")
                globalProxyBusy = false
                testBtn.isEnabled = true
            }
        }
        row.addView(testBtn, ui.lp(0, weight = 1f, end = 8))
        saveBtn = ui.button("Save", primary = true) {
            if (globalProxyBusy) return@button
            if (engine.isRunning) {
                alert("Group round running",
                    "Wait for the group round to finish (or cancel it) before changing " +
                        "a proxy \u2014 Android's proxy is app-wide while it runs.")
                return@button
            }
            val draft = input.text.toString().trim()
            if (draft.isEmpty()) {
                setMsg(
                    if (GlobalProxyStore.hasStored(this@MainActivity)) {
                        "Nothing typed \u2014 the saved global proxy is unchanged. " +
                            "Use Clear to remove it."
                    } else {
                        "Type a proxy first, then Save."
                    })
                return@button
            }
            val parsed = ProxyLogic.parse(draft)
            if (parsed == null) {
                alert("Proxy address not recognised",
                    "Use protocol://user:pass@host:port (protocol is http or socks5), " +
                        "host:port, or host:port:user:pass. Nothing was saved; " +
                        "the previous global proxy is unchanged.")
                return@button
            }
            if (!GlobalProxyStore.save(this@MainActivity, parsed.first, parsed.second)) {
                alert("Could not save",
                    "The password could not be encrypted with this phone's " +
                        "keystore, so nothing was changed.")
                return@button
            }
            webViews.onGlobalProxyChanged(store.accounts)
            globalProxyMessage =
                "Global proxy saved \u2014 accounts without their own proxy " +
                    "now use it; their open pages were closed and load " +
                    "through it next time. Use Test or Check IP to verify the exit IP."
            toast(globalProxyMessage!!)
            show(Screen.Settings)
        }
        row.addView(saveBtn, ui.lp(0, weight = 1f,
            end = if (GlobalProxyStore.hasStored(this)) 8 else 0))
        if (GlobalProxyStore.hasStored(this)) {
            row.addView(ui.button("Clear", dangerBtn = true) {
                if (globalProxyBusy) return@button
                if (engine.isRunning) {
                    alert("Group round running",
                        "Wait for the group round to finish (or cancel it) before changing " +
                            "a proxy \u2014 Android's proxy is app-wide while it runs.")
                    return@button
                }
                GlobalProxyStore.clear(this@MainActivity)
                webViews.onGlobalProxyChanged(store.accounts)
                globalProxyMessage =
                    "Global proxy cleared \u2014 accounts without their own " +
                        "proxy are back to direct."
                toast(globalProxyMessage!!)
                show(Screen.Settings)
            }, ui.lp(0, weight = 1f))
        }
        inner.addView(row)
        inner.addView(ui.spacer(8))
        inner.addView(msgLabel)
        return ui.cardView(inner)
    }

    private fun healthCard(): View {
        val inner = ui.column()
        inner.addView(ui.label("Health check", 17f, ui.text, semibold = true))
        inner.addView(ui.spacer(4))
        val pkg = WebViewCompat.getCurrentWebViewPackage(this)
        val upd = updateInfo?.let { " · Update v${it.version} available" } ?: ""
        inner.addView(ui.mutedLabel(
            "WebView ${pkg?.versionName ?: "unknown"} · SwitchShelf v${currentVersion ?: "?"}$upd", 13f))
        if (store.accounts.isEmpty()) {
            inner.addView(ui.spacer(8))
            inner.addView(ui.mutedLabel("No accounts yet", 13f))
        }
        for (acc in store.accounts) {
            inner.addView(ui.spacer(10))
            inner.addView(ui.label(acc.name, 15f, ui.text, semibold = true, translate = false))
            val login = if (acc.cookies.isEmpty()) "Not logged in" else "Logged in"
            val snap = if (acc.isMuse) store.quota[acc.id] else null
            val quota = if (!acc.isMuse) acc.serviceLabel + " · " + acc.homeHost
                else if (snap == null || snap.checkedAt <= 0L) "Quota not checked yet"
                else {
                    val stale = snap.isStale()
                    val whenText = java.text.DateFormat.getDateTimeInstance(
                        java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
                        .format(java.util.Date(snap.checkedAt))
                    (if (stale) "Quota stale" else "Quota fresh") + " · " + whenText
                }
            val proxy = proxyBadgeLine(acc)
            // Translate per part: the joined two-line string would
            // not match any L10n template as a whole.
            inner.addView(ui.mutedLabel(
                L10n.tr("$login · $quota") + "\n" + L10n.tr(proxy) +
                    if (acc.isMuse) {
                        " · " + L10n.tr("Auto-approve: ${acc.autoApproveModeLabel}")
                    } else "", 13f, translate = false))
        }
        return ui.cardView(inner)
    }

    private fun appearanceCard(): View {
        val inner = ui.column()
        inner.addView(ui.label("Appearance", 17f, ui.text, semibold = true))
        inner.addView(ui.spacer(4))
        inner.addView(ui.mutedLabel(
            "Follow the phone's light/dark setting, or force one. Applies immediately and is saved on this phone.", 13f))
        inner.addView(ui.spacer(10))
        val row = ui.row()
        row.addView(ui.chip("Light", Appearance.mode == "light") {
            setAppearance("light")
        }, ui.lp(0, weight = 1f, end = 8))
        row.addView(ui.chip("Dark", Appearance.mode == "dark") {
            setAppearance("dark")
        }, ui.lp(0, weight = 1f, end = 8))
        row.addView(ui.chip("System", Appearance.mode == "system") {
            setAppearance("system")
        }, ui.lp(0, weight = 1f))
        inner.addView(row)
        // Preview like iOS appearanceSection: 36 avatar + name,
        // then the two quota lines on the neutral surface.
        val previewAcc = store.accounts.firstOrNull()
        if (previewAcc != null) {
            inner.addView(ui.spacer(14))
            val previewHead = ui.row()
            previewHead.addView(ui.avatarWithStatus(
                previewAcc.name, previewAcc.colorHex, 36,
                previewAcc.cookies.isNotEmpty()))
            previewHead.addView(ui.label(previewAcc.name, 15f, ui.text,
                semibold = true, translate = false).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, ui.lp(0, weight = 1f, start = 10))
            inner.addView(previewHead)
            inner.addView(ui.spacer(10))
            inner.addView(quotaRows(previewAcc))
        }
        return ui.cardView(inner)
    }

    // ---- Encrypted backup dialogs (.musebackup) ----

    /**
     * Dashboard select-mode export: ONLY the selected accounts,
     * encrypted .musebackup (recommended, passphrase) or plain
     * JSON (warning shown before the file is written). Both reuse
     * the all-account formats exactly, so the file imports on every
     * platform; proxy/auto-approve never travel.
     */
    private fun exportSelectedDialog(ids: Set<String>) {
        val selected = store.accounts.filter { it.id in ids }
        if (selected.isEmpty()) { toast("No accounts to export yet."); return }
        lateinit var dialog: AlertDialog
        val box = ui.column()
        box.addView(ui.label("Encrypted .musebackup (recommended)", 16f,
            ui.text, semibold = true))
        box.addView(ui.spacer(4))
        box.addView(ui.mutedLabel(
            "Password-protected backup, same format as Mac/Windows. Auto-approve and proxy settings (including the global proxy) stay on this phone and are not included.", 13f))
        box.addView(ui.spacer(10))
        box.addView(ui.button("Export .musebackup…", primary = true) {
            dialog.dismiss()
            exportEncryptedDialog(ids)
        }, ui.lp(ui.match))
        box.addView(ui.spacer(18))
        box.addView(ui.label("Plain JSON (not protected)", 16f, ui.text,
            semibold = true))
        box.addView(ui.spacer(4))
        box.addView(ui.mutedLabel(
            "Warning: this file contains full login sessions — anyone who gets it can open your accounts. Prefer the encrypted backup above.", 13f))
        box.addView(ui.spacer(10))
        box.addView(ui.button("Export plain JSON…", dangerBtn = true) {
            dialog.dismiss()
            exportBackup(selected)
        }, ui.lp(ui.match))
        box.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(4))
        dialog = AlertDialog.Builder(this)
            .setTitle(L10n.tr("Export ${selected.size} account(s)"))
            .setView(box)
            .setNegativeButton(L10n.tr("Cancel"), null)
            .create()
        dialog.show()
    }

    private fun exportEncryptedDialog(onlyIds: Set<String>? = null) {
        val targets = if (onlyIds == null) store.accounts
            else store.accounts.filter { it.id in onlyIds }
        if (targets.isEmpty()) { toast("No accounts to export yet."); return }
        val password = ui.passwordInput("Backup password")
        val confirmPw = ui.passwordInput("Repeat password")
        val includeGroups = ui.check("Include group chats", true)
        val box = ui.column(
            ui.mutedLabel(
                "Password-protected backup, same format as Mac/Windows. Auto-approve and proxy settings (including the global proxy) stay on this phone and are not included.", 13f),
            ui.spacer(10), password, ui.spacer(10), confirmPw,
            ui.spacer(6), includeGroups)
        box.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(4))
        AlertDialog.Builder(this).setTitle(L10n.tr("Export encrypted backup"))
            .setView(box)
            .setNegativeButton(L10n.tr("Cancel"), null)
            .setPositiveButton(L10n.tr("Export .musebackup…")) { _, _ ->
                val pass = password.text.toString()
                if (pass != confirmPw.text.toString()) {
                    toast("Passwords do not match.")
                    return@setPositiveButton
                }
                exportEncryptedBackup(pass, includeGroups.isChecked, onlyIds)
            }.show()
    }

    private fun exportEncryptedBackup(
        password: String, includeGroups: Boolean,
        onlyIds: Set<String>? = null
    ) {
        var live = 0
        for (acc in store.accounts) {
            if (onlyIds != null && acc.id !in onlyIds) continue
            if (webViews.syncMirror(acc.id)) live++
        }
        toast("Working…")
        scope.launch {
            try {
                val payload = EncryptedBackup.buildPayload(
                    store, includeGroups, onlyIds)
                // PBKDF2 150k off the main thread.
                val text = withContext(Dispatchers.Default) {
                    EncryptedBackup.encrypt(payload, password)
                }
                pendingExport = text
                pendingExportName = "switchshelf-backup.musebackup"
                pendingExportMime = "application/octet-stream"
                val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = pendingExportMime
                    putExtra(Intent.EXTRA_TITLE, pendingExportName)
                }
                if (live > 0) toast("Read live cookies for $live account(s).")
                try { startActivityForResult(intent, REQ_EXPORT_FILE) }
                catch (e: Exception) { toast("No file picker on this device.") }
            } catch (e: EncryptedBackup.BackupException) {
                alert("Encrypted backup", e.message ?: "Backup file data is corrupted")
            }
        }
    }

    private fun importEncryptedDialog(text: String) {
        val password = ui.passwordInput("Backup password")
        val box = ui.column(
            ui.mutedLabel(
                "Enter the backup password. Accounts already on this phone (same name or email) are skipped; auto-approve and proxy (including the global proxy) stay as set on this phone.", 13f),
            ui.spacer(10), password)
        box.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(4))
        AlertDialog.Builder(this).setTitle(L10n.tr("Import encrypted backup"))
            .setView(box)
            .setNegativeButton(L10n.tr("Cancel"), null)
            .setPositiveButton(L10n.tr("Import")) { _, _ ->
                importEncryptedBackup(text, password.text.toString())
            }.show()
    }

    private fun importEncryptedBackup(text: String, password: String) {
        toast("Working…")
        scope.launch {
            try {
                val payload = withContext(Dispatchers.Default) {
                    EncryptedBackup.decrypt(text, password)
                }
                val result = EncryptedBackup.mergePayload(store, payload)
                store.saveAccounts(); store.saveGroups(); store.saveQuota()
                var accepted = 0; var expired = 0; var rejected = 0
                for (acc in result.added + result.updated) {
                    if (acc.cookies.isEmpty()) continue
                    val r = webViews.importCookies(acc.id, acc.cookies)
                    accepted += r.accepted; expired += r.expired.size
                    rejected += r.rejected.size
                }
                alert("Backup imported",
                    "${result.added.size} account(s) added, ${result.updated.size} updated, " +
                        "${result.skipped} duplicate(s) skipped, ${result.groupsAdded} group(s) added. " +
                        "$accepted cookies accepted, $expired already expired, $rejected rejected by WebView.")
                show(Screen.Dashboard)
            } catch (e: EncryptedBackup.BackupException) {
                alert("Encrypted backup", e.message ?: "Backup file data is corrupted")
            }
        }
    }

    // ---- Language (English / Bahasa Indonesia, L10n in Ui.kt) ----

    private fun languageCard(): View {
        val inner = ui.column()
        inner.addView(ui.label("Language", 17f, ui.text, semibold = true))
        inner.addView(ui.spacer(4))
        inner.addView(ui.mutedLabel(
            "App language. Applies immediately, no restart needed.", 13f))
        inner.addView(ui.spacer(10))
        val row = ui.row()
        row.addView(ui.chip("English", !L10n.isIndonesian) {
            setAppLanguage("en")
        }, ui.lp(0, weight = 1f, end = 8))
        row.addView(ui.chip("Bahasa Indonesia", L10n.isIndonesian) {
            setAppLanguage("id")
        }, ui.lp(0, weight = 1f))
        inner.addView(row)
        return ui.cardView(inner)
    }

    private fun setAppLanguage(lang: String) {
        if (L10n.language == lang) return
        L10n.setLanguage(this, lang)
        // A result line worded in the previous language would linger.
        updateCheckMessage = null
        // Rebuild the current screen in place: no process restart,
        // and the account WebViews behind the UI are not touched.
        show(screen)
        toast(if (lang == "id") "Language set to Bahasa Indonesia"
            else "Language set to English")
    }

    // ---- Update check banner, download, install (UpdateCheck.kt) ----

    private fun updateBanner(info: UpdateInfo): View {
        val inner = ui.column()
        inner.addView(ui.label("Update v${info.version} available", 17f, ui.text, semibold = true))
        inner.addView(ui.spacer(4))
        inner.addView(ui.mutedLabel(
            "You have v${currentVersion ?: "?"}." +
                if (info.apkUrl != null) {
                    " Tap Update to download the Android .apk from GitHub Releases " +
                        "and install it over this copy \u2014 your accounts stay on this phone."
                } else {
                    " No .apk was found in that release, so Update opens the release page instead."
                }, 13f))
        inner.addView(ui.spacer(10))
        val row = ui.row()
        val updateButton = ui.button(
            if (updateDownloading) "Downloading\u2026" else "Update",
            primary = true
        ) { startUpdate(info) }
        if (updateDownloading) {
            updateButton.isEnabled = false
            updateButton.alpha = 0.6f
        }
        row.addView(updateButton, ui.lp(0, weight = 1f, end = 8))
        row.addView(ui.button("Later") { dismissUpdate(info) }, ui.lp(0, weight = 1f))
        inner.addView(row)
        return ui.cardView(inner)
    }

    /** Once-a-day check; redraws the dashboard only if the banner changed. */
    private fun maybeCheckForUpdate() {
        scope.launch {
            val before = updateInfo
            UpdateCheck.checkIfDue(this@MainActivity)
            val after = UpdateCheck.cachedInfo(this@MainActivity)
            // cachedInfo hides a dismissed version; a banner the
            // user resurfaced with a manual check stays until they
            // dismiss it again or a different version takes over.
            val override = manualUpdateOverride
            if (after == null && override != null &&
                before?.version == override &&
                UpdateCheck.isNewer(override, currentVersion)
            ) {
                return@launch
            }
            if (after?.version != override) manualUpdateOverride = null
            updateInfo = after
            if (after != before &&
                (screen == Screen.Dashboard || screen == Screen.Settings)) show(screen)
        }
    }

    /**
     * Settings "Check for updates" card: installed version, the
     * button, and the last manual result. The button/status views
     * are kept in fields so a check can update them in place —
     * rebuilding the whole screen would reset the scroll
     * position and take this row (and its result) off screen.
     */
    private fun updateCheckCard(): View {
        // Compact single row: tile, title + installed version, and
        // the check button beside them (full width, so the button
        // text never squeezes the labels off the card). The result
        // line appears under the row only when there is one.
        val inner = ui.column()
        val row = ui.row()
        row.addView(ui.colorTile("↻", "#34C759", 36, 18f, 9))
        val textCol = ui.column()
        textCol.addView(ui.label("Check for updates", 15f, ui.text, true))
        textCol.addView(ui.mutedLabel(
            "Installed version v${currentVersion ?: "?"}", 12f))
        row.addView(textCol, ui.lp(0, weight = 1f, start = 12))
        val button = ui.button(
            if (updateChecking) "Checking…" else "Check"
        ) { manualCheckForUpdate() }
        if (updateChecking) {
            button.isEnabled = false
            button.alpha = 0.6f
        }
        updateCheckButton = button
        row.addView(button, ui.lp(ui.wrap, start = 12))
        inner.addView(row)
        val status = ui.mutedLabel(updateCheckMessage ?: "", 13f)
        status.visibility =
            if (updateCheckMessage.isNullOrEmpty()) View.GONE else View.VISIBLE
        updateCheckStatus = status
        inner.addView(status, ui.lp(ui.match, top = 8))
        return ui.cardView(inner)
    }

    /** Refreshes the check row in place (no dashboard rebuild). */
    private fun refreshUpdateCheckRow() {
        updateCheckButton?.let { button ->
            button.text = L10n.tr(if (updateChecking) "Checking…" else "Check")
            button.isEnabled = !updateChecking
            button.alpha = if (updateChecking) 0.6f else 1f
        }
        updateCheckStatus?.let { status ->
            status.text = L10n.tr(updateCheckMessage ?: "")
            status.visibility =
                if (updateCheckMessage.isNullOrEmpty()) View.GONE else View.VISIBLE
        }
    }

    /**
     * Manual check: bypasses the once-a-day throttle (same public
     * GitHub endpoint, no token/cookies/account proxy — see
     * UpdateCheck). A newer release shows the existing banner at
     * the top of the dashboard, including a version previously
     * dismissed with Later; its Update button follows the existing
     * download/install flow. Up-to-date and failure are reported
     * on the row itself (and by toast if the user navigated away
     * while the check ran).
     */
    private fun manualCheckForUpdate() {
        if (vpn.requested) { toast("Disconnect VPN before checking for updates."); return }
        if (updateChecking) return
        updateChecking = true
        updateCheckMessage = null
        refreshUpdateCheckRow()
        scope.launch {
            try {
                when (val result = UpdateCheck.checkNow(this@MainActivity)) {
                    is UpdateCheck.ManualResult.UpdateAvailable -> {
                        updateInfo = result.info
                        manualUpdateOverride = result.info.version
                        updateCheckMessage =
                            "Update v${result.info.version} available — see the Accounts tab."
                        toast("Update v${result.info.version} available")
                        // Banner is on this Settings screen; the chip
                        // appears on the Akun tab. Rebuild either.
                        if (screen == Screen.Settings || screen == Screen.Dashboard) {
                            show(screen)
                        }
                    }
                    UpdateCheck.ManualResult.UpToDate -> {
                        updateInfo = null
                        manualUpdateOverride = null
                        updateCheckMessage =
                            "You're on the latest version (v${currentVersion ?: "?"})"
                        if (screen != Screen.Settings) toast(updateCheckMessage!!)
                    }
                    UpdateCheck.ManualResult.Failed -> {
                        updateCheckMessage =
                            "Couldn't check for updates. Check your connection and try again."
                        if (screen != Screen.Settings) toast(updateCheckMessage!!)
                    }
                    UpdateCheck.ManualResult.Busy -> {
                        updateCheckMessage =
                            "A check is already in progress — try again in a moment."
                    }
                }
            } finally {
                updateChecking = false
                if (screen == Screen.Settings) refreshUpdateCheckRow()
            }
        }
    }

    private fun dismissUpdate(info: UpdateInfo) {
        // Later also stops an in-flight update download: dismissing
        // the version and then being offered its installer anyway
        // would contradict the tap.
        val pendingId = UpdateCheck.pendingDownloadId(this)
        if (pendingId != -1L) {
            try {
                (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager)
                    .remove(pendingId)
            } catch (e: Exception) { }
            UpdateCheck.clearPendingDownload(this)
        }
        updateDownloading = false
        UpdateCheck.dismiss(this, info.version)
        if (manualUpdateOverride == info.version) manualUpdateOverride = null
        if (updateInfo?.version == info.version) updateInfo = null
        toast("Update v${info.version} hidden. The next version will show again.")
        if (screen == Screen.Dashboard || screen == Screen.Settings) show(screen)
    }

    private fun canInstallPackages(): Boolean =
        packageManager.canRequestPackageInstalls()

    private fun startUpdate(info: UpdateInfo) {
        if (vpn.requested) { toast("Disconnect VPN before downloading updates."); return }
        // A download from an earlier tap (or a previous process) may
        // already be running or finished: reuse it, never queue the
        // same .apk twice.
        val pendingId = UpdateCheck.pendingDownloadId(this)
        if (pendingId != -1L) {
            when (downloadStatus(pendingId)) {
                DownloadManager.STATUS_SUCCESSFUL -> {
                    tryInstallDownloaded(pendingId, info)
                    return
                }
                DownloadManager.STATUS_PENDING,
                DownloadManager.STATUS_RUNNING,
                DownloadManager.STATUS_PAUSED -> {
                    updateDownloading = true
                    toast("Update v${info.version} is already downloading\u2026")
                    if (screen == Screen.Dashboard || screen == Screen.Settings) show(screen)
                    return
                }
                else -> {
                    UpdateCheck.clearPendingDownload(this)
                    updateDownloading = false
                }
            }
        }
        if (info.apkUrl == null) {
            openReleasePage(info)
            return
        }
        // Ask for the install permission before downloading, so the
        // user is not left holding an .apk Android will not install.
        // It is checked again at install time in case it was revoked
        // while the download ran.
        if (!canInstallPackages()) {
            requestInstallPermission(info, afterDownload = false)
            return
        }
        startUpdateDownload(info)
    }

    /**
     * Android 8+ "install unknown apps" is per app: send the user to
     * this app's setting and continue automatically on return
     * (handleUpdateResume) once it is granted.
     */
    private fun requestInstallPermission(info: UpdateInfo, afterDownload: Boolean) {
        confirm(
            "Allow installing updates?",
            "Android asks once per app before it may install an update. " +
                "On the next screen, allow SwitchShelf to install unknown apps, " +
                "then come back \u2014 the update continues from here. " +
                "Your accounts are not touched.",
            "Open setting"
        ) {
            awaitingInstallPermission = true
            updateAfterPermission = if (afterDownload) null else info
            try {
                startActivity(Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:$packageName")))
            } catch (e: Exception) {
                awaitingInstallPermission = false
                updateAfterPermission = null
                toast("Could not open that setting \u2014 opening the release page instead.")
                openReleasePage(info)
            }
        }
    }

    private fun startUpdateDownload(info: UpdateInfo) {
        val url = info.apkUrl
        if (url == null) {
            openReleasePage(info)
            return
        }
        registerUpdateReceiver()
        try {
            val fileName = info.apkName ?: "SwitchShelf-${info.version}.apk"
            // DownloadManager is a system process fetching direct: it
            // does not use the WebView ProxyController account proxy,
            // and no account cookies are attached \u2014 this is a
            // public GitHub asset. Same public Downloads destination
            // as chat downloads, no storage permission needed.
            val request = DownloadManager.Request(Uri.parse(url))
                .setTitle(fileName)
                .setDescription(L10n.tr("SwitchShelf update v${info.version}"))
                .setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(
                    Environment.DIRECTORY_DOWNLOADS, fileName)
                .setMimeType(UpdateCheck.APK_MIME)
            request.addRequestHeader("User-Agent", "SwitchShelf-Android")
            val manager =
                getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val id = manager.enqueue(request)
            UpdateCheck.setPendingDownload(this, id, info.version)
            updateDownloading = true
            Log.d(UpdateCheck.TAG,
                "decision=update-download-started version=${info.version}")
            toast("Downloading update v${info.version}\u2026")
            if (screen == Screen.Dashboard || screen == Screen.Settings) show(screen)
        } catch (e: Exception) {
            updateDownloading = false
            toast("Update download could not start \u2014 opening the release page.")
            openReleasePage(info)
        }
    }

    private fun registerUpdateReceiver() {
        if (updateReceiverRegistered) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val id = intent?.getLongExtra(
                    DownloadManager.EXTRA_DOWNLOAD_ID, -1L) ?: -1L
                if (id != -1L) handleUpdateDownloadFinished(id)
            }
        }
        updateReceiver = receiver
        val filter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                // DownloadManager broadcasts from the system process,
                // so the receiver must be exported on Android 13+.
                // A spoofed broadcast gains nothing: the handler only
                // trusts DownloadManager's own status query and the
                // pending id this app recorded.
                registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(receiver, filter)
            }
            updateReceiverRegistered = true
        } catch (e: Exception) {
            // Registration refused: handleUpdateResume still notices
            // the finished download when the user returns to the app.
            updateReceiver = null
            updateReceiverRegistered = false
        }
    }

    private fun downloadStatus(id: Long): Int? = try {
        val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val cursor: Cursor? = manager.query(
            DownloadManager.Query().setFilterById(id))
        cursor?.use {
            if (it.moveToFirst()) {
                it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            } else {
                null
            }
        }
    } catch (e: Exception) {
        null
    }

    private fun handleUpdateDownloadFinished(id: Long) {
        if (id != UpdateCheck.pendingDownloadId(this)) return
        if (!activityResumed) {
            // Finished while the user is in another app: do not pop
            // the installer (or a dialog/browser) from the
            // background. The pending id stays recorded and
            // handleUpdateResume offers the installer on return.
            // A failed download is forgotten and the banner's
            // Update button retries; anything still running (only
            // reachable via a spoofed broadcast) is left alone.
            val status = downloadStatus(id)
            if (status == DownloadManager.STATUS_FAILED || status == null) {
                UpdateCheck.clearPendingDownload(this)
                updateDownloading = false
            } else if (status == DownloadManager.STATUS_SUCCESSFUL) {
                updateDownloading = false
            }
            return
        }
        when (downloadStatus(id)) {
            DownloadManager.STATUS_SUCCESSFUL -> {
                updateDownloading = false
                val info = updateInfo
                if (info != null) {
                    tryInstallDownloaded(id, info)
                } else {
                    // Banner state is gone (dismissed or already
                    // updated): do not offer an installer for it.
                    UpdateCheck.clearPendingDownload(this)
                }
            }
            DownloadManager.STATUS_PENDING,
            DownloadManager.STATUS_RUNNING,
            DownloadManager.STATUS_PAUSED -> updateDownloading = true
            else -> {
                // FAILED, or the download vanished (removed in the
                // Downloads app): fall back to the release page.
                UpdateCheck.clearPendingDownload(this)
                updateDownloading = false
                toast("Update download failed \u2014 opening the release page.")
                if (screen == Screen.Dashboard || screen == Screen.Settings) show(screen)
                updateInfo?.let { openReleasePage(it) }
            }
        }
    }

    private fun tryInstallDownloaded(id: Long, info: UpdateInfo) {
        if (!canInstallPackages()) {
            // Keep the pending download: granting the permission and
            // coming back installs this file, no re-download.
            requestInstallPermission(info, afterDownload = true)
            return
        }
        val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val uri = try {
            manager.getUriForDownloadedFile(id)
        } catch (e: Exception) {
            null
        }
        // Claim before opening anything, so the receiver and the
        // on-resume recovery cannot both open the installer, and so
        // cancelling the installer does not re-offer it on resume.
        if (!UpdateCheck.claimPendingDownload(this, id)) return
        updateDownloading = false
        if (screen == Screen.Dashboard || screen == Screen.Settings) show(screen)
        if (uri == null) {
            toast("Downloaded update could not be opened \u2014 opening the release page.")
            openReleasePage(info)
            return
        }
        try {
            // content:// URI from DownloadManager plus the read grant
            // is what the package installer needs on modern Android;
            // installing over this copy keeps accounts and settings
            // (same applicationId, same release signing key).
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, UpdateCheck.APK_MIME)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            Log.d(UpdateCheck.TAG,
                "decision=update-install-opened version=${info.version}")
            startActivity(intent)
        } catch (e: Exception) {
            toast("Could not open the installer \u2014 opening the release page.")
            openReleasePage(info)
        }
    }

    /**
     * Returning to the app: continue an update that was waiting on
     * the install permission, or notice a download that finished
     * while the app was closed (the receiver dies with the process,
     * the pending download id in preferences does not).
     */
    private fun handleUpdateResume() {
        if (awaitingInstallPermission) {
            awaitingInstallPermission = false
            val next = updateAfterPermission
            updateAfterPermission = null
            if (canInstallPackages()) {
                if (next != null) {
                    startUpdateDownload(next)
                    return
                }
                val pendingId = UpdateCheck.pendingDownloadId(this)
                val info = updateInfo
                if (pendingId != -1L && info != null &&
                    downloadStatus(pendingId) == DownloadManager.STATUS_SUCCESSFUL
                ) {
                    tryInstallDownloaded(pendingId, info)
                    return
                }
            } else {
                toast("Install permission not granted yet. Tap Update again when ready.")
                return
            }
        }
        val pendingId = UpdateCheck.pendingDownloadId(this)
        if (pendingId == -1L) return
        when (downloadStatus(pendingId)) {
            DownloadManager.STATUS_SUCCESSFUL -> {
                updateDownloading = false
                val info = updateInfo
                if (info != null) tryInstallDownloaded(pendingId, info)
                else UpdateCheck.clearPendingDownload(this)
            }
            DownloadManager.STATUS_PENDING,
            DownloadManager.STATUS_RUNNING,
            DownloadManager.STATUS_PAUSED -> {
                registerUpdateReceiver()
                updateDownloading = true
            }
            else -> {
                UpdateCheck.clearPendingDownload(this)
                updateDownloading = false
            }
        }
    }

    private fun openReleasePage(info: UpdateInfo) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(info.releaseUrl)))
        } catch (e: Exception) {
            toast("No browser found. Release page: ${info.releaseUrl}")
        }
    }

    private fun toggleBackgroundAutoApprove() {
        if (AutoApproveService.isEnabled(this)) {
            AutoApproveService.stop(this)
            toast("Background auto-approve off.")
            show(Screen.Monitor)
            return
        }
        if (vpn.requested) {
            toast("Background auto-approve is unavailable while the VPN is in use.")
            return
        }
        if (store.accounts.none { it.isMuse && it.autoApprove }) {
            toast("Turn on auto-approve for at least one account first (Manage accounts).")
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 51)
        }
        AutoApproveService.start(this)
        toast("Background auto-approve on. A persistent notification shows it is running.")
        // Battery optimisation can still kill the service on some phones.
        val pm = getSystemService(PowerManager::class.java)
        if (pm != null && !pm.isIgnoringBatteryOptimizations(packageName)) {
            confirm(
                "Allow unrestricted battery?",
                "Android may stop background auto-approve to save battery. " +
                    "Allow SwitchShelf to ignore battery optimisation so approvals " +
                    "keep working while you are away?",
                "Open setting"
            ) {
                try {
                    startActivity(Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:$packageName")))
                } catch (e: Exception) {
                    toast("Could not open the battery setting on this phone.")
                }
            }
        }
        show(Screen.Monitor)
    }

    private fun refreshLiveQuota() {
        // Quota is Muse-only. Only live WebViews, like iOS: the
        // dashboard never opens pages itself.
        val live = webViews.liveIds().filter {
            store.account(it)?.isMuse == true
        }
        if (live.isEmpty()) {
            toast("No Muse account page is open yet. Open a Muse account once and its quota fills in.")
            return
        }
        // Android's proxy is app-wide: refreshing an account whose
        // page is not on its own route would fetch its quota through
        // another account's proxy. Skip those honestly instead.
        // Draining the auto-approve log is local-only, so it still
        // runs for every live account, skipped or not.
        var skipped = 0
        for (id in live) {
            webViews.drainAutoApproveLog(id)
            if (webViews.proxyRouteReady(id)) {
                webViews.existing(id)?.let { webViews.quota.refresh(id, it, force = true) }
            } else skipped++
        }
        if (skipped > 0) {
            toast("$skipped account(s) skipped: open the account to refresh its quota " +
                "through its effective proxy.")
        }
        if (screen == Screen.Dashboard || screen == Screen.Monitor) show(screen)
    }

    // ---- Account WebView + quick switch ----

    private fun accountScreen(id: String): View {
        val acc = store.account(id) ?: return dashboardScreen()
        val generation = navigationGeneration
        val col = ui.column().apply { setBackgroundColor(ui.bg) }
        val bar = ui.row().apply {
            setBackgroundColor(ui.card)
            setPadding(ui.dp(8), ui.dp(8), ui.dp(8), ui.dp(8))
        }
        bar.addView(ui.button("‹") { show(Screen.Dashboard) }, ui.lp(ui.wrap, end = 6))
        val labels = ui.column()
        labels.addView(ui.label(acc.name, 16f, ui.text, true, translate = false))
        val hostLabel = ui.mutedLabel(acc.homeHost + " · " + acc.serviceLabel, 11f, translate = false)
        labels.addView(hostLabel)
        labels.addView(ui.mutedLabel(vpnStatusText(), 11f, translate = false).also { accountVpnLabel = it })
        accountHostLabel = hostLabel
        accountHostAccountId = id
        bar.addView(labels, ui.lp(0, weight = 1f))
        val reload = ui.button("↻") {
            if (accountReadyId == id && webViews.proxyRouteReady(id)) {
                webViews.existing(id)?.let { view ->
                    if (acc.isMuse) webViews.quota.refresh(id, view, force = true) else view.reload()
                }
            }
        }.apply { isEnabled = false }
        val home = ui.button("⌂") {
            if (accountReadyId == id && webViews.proxyRouteReady(id))
                webViews.existing(id)?.loadUrl(acc.homeUrl)
        }.apply { isEnabled = false }
        bar.addView(reload, ui.lp(ui.wrap, end = 6))
        bar.addView(home)
        col.addView(bar)

        val frame = FrameLayout(this)
        val loading = ui.column().apply {
            gravity = Gravity.CENTER
            setPadding(ui.dp(20), ui.dp(20), ui.dp(20), ui.dp(20))
        }
        val state = ui.label("Preparing secure session…", 15f, ui.text, true)
        loading.addView(state)
        val retry = ui.button("Retry", primary = true) { show(Screen.Account(id)) }.apply {
            visibility = View.GONE
        }
        loading.addView(ui.spacer(12))
        loading.addView(retry)
        frame.addView(loading, FrameLayout.LayoutParams(ui.match, ui.match))
        col.addView(frame, LinearLayout.LayoutParams(ui.match, 0, 1f))

        val actions = ui.row().apply {
            setBackgroundColor(ui.card)
            setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8))
        }
        actions.addView(ui.button("Switch account", primary = true) { quickSwitch(id) },
            ui.lp(0, weight = 1f))
        if (acc.isMuse) actions.addView(ui.button("/ Skills") {
            if (accountSkillDrafts[id].isNullOrBlank()) showAccountSkills(id)
            else AlertDialog.Builder(this).setTitle(L10n.tr("/ Skills"))
                .setItems(arrayOf(L10n.tr("Add skill"), L10n.tr("Local draft"))) { _, which ->
                    if (which == 0) showAccountSkills(id) else editAccountSkillDraft(id)
                }.show()
        }, ui.lp(ui.wrap, start = 8))
        col.addView(actions)

        val wanted = { navigationGeneration == generation && (screen as? Screen.Account)?.id == id }
        accountOpenJob = scope.launch {
            // Let show() install the loading shell before any WebView mounts.
            delay(1)
            if (vpn.requested && (!vpn.networkAllowed || vpnProxyConflict())) {
                state.text = L10n.tr("VPN must be verified before opening account pages.")
                retry.visibility = View.VISIBLE
                loading.addView(ui.button("VPN settings") { show(Screen.Vpn) })
                return@launch
            }
            if (!webViews.prepareProxyFor(acc, wanted)) {
                if (wanted()) {
                    state.text = L10n.tr(webViews.proxyApplyFailedMessage(acc))
                    retry.visibility = View.VISIBLE
                }
                return@launch
            }
            if (!wanted()) return@launch
            val view = webViews.webView(acc)
            val ready = kotlinx.coroutines.withTimeoutOrNull(15_000) {
                while (wanted() && webViews.existing(id) === view && !webViews.proxyRouteReady(id)) delay(50)
                wanted() && webViews.existing(id) === view && webViews.proxyRouteReady(id)
            } == true
            if (!wanted()) return@launch
            if (!ready) {
                webViews.discard(id)
                state.text = L10n.tr("Session not ready. Try again.")
                retry.visibility = View.VISIBLE
                return@launch
            }
            accountReadyId = id
            acc.lastOpenedAt = System.currentTimeMillis()
            store.saveAccounts()
            (view.parent as? ViewGroup)?.removeView(view)
            frame.removeAllViews()
            frame.addView(view, FrameLayout.LayoutParams(ui.match, ui.match))
            view.onResume()
            hostLabel.text = (view.url?.let { Uri.parse(it).host } ?: acc.homeHost) +
                " · " + acc.serviceLabel + L10n.tr(proxyRouteSuffix(acc))
            reload.isEnabled = true
            home.isEnabled = true
            refreshAutoApproveWatch()
            syncWebLayer()
        }
        return col
    }

    private fun quickSwitch(currentId: String) {
        val dialog = Dialog(this)
        val body = ui.column().apply {
            setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(16))
            background = ui.rounded(ui.card, 24, ui.line)
        }
        val titleRow = ui.row()
        titleRow.addView(ui.title("Switch account", 20f), ui.lp(0, weight = 1f))
        titleRow.addView(ui.textButton("Cancel") { dialog.dismiss() })
        body.addView(titleRow)
        val search = ui.input("Search accounts by name or email")
        body.addView(search)
        body.addView(ui.spacer(10))
        val grid = ui.column()
        val scroll = ui.scroll(grid)
        body.addView(scroll, LinearLayout.LayoutParams(ui.match, 0, 1f))
        fun draw() {
            grid.removeAllViews()
            val accounts = store.accounts.filter { accountMatches(it, search.text.toString()) }
            val columns = accountGridColumns()
            if (accounts.isEmpty()) grid.addView(ui.mutedLabel("No accounts found"))
            for (chunk in accounts.chunked(columns)) {
                val row = ui.row().apply { gravity = Gravity.TOP }
                for (acc in chunk) {
                    val inner = ui.column()
                    inner.addView(ui.avatarWithStatus(acc.name, acc.colorHex, 28, acc.cookies.isNotEmpty()))
                    inner.addView(ui.spacer(5))
                    inner.addView(ui.label(acc.name, 13f, ui.text, true, translate = false).apply {
                        maxLines = 2
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    })
                    inner.addView(ui.mutedLabel(acc.serviceLabel, 11f, translate = false))
                    inner.addView(ui.mutedLabel(if (acc.id == currentId) "Current account"
                        else if (acc.cookies.isNotEmpty()) "Saved session" else "Not logged in", 10f))
                    val card = ui.cardView(inner) {
                        dialog.dismiss()
                        if (acc.id != currentId && store.account(acc.id) != null) show(Screen.Account(acc.id))
                    }.apply {
                        minimumHeight = ui.dp(104)
                        setPadding(ui.dp(9), ui.dp(9), ui.dp(9), ui.dp(9))
                        if (acc.id == currentId) background = ui.rounded(ui.fill, 16, ui.accent)
                    }
                    row.addView(card, LinearLayout.LayoutParams(0, ui.wrap, 1f).apply {
                        marginStart = ui.dp(3); marginEnd = ui.dp(3)
                    })
                }
                repeat(columns - chunk.size) {
                    row.addView(ui.spacer(0), LinearLayout.LayoutParams(0, 0, 1f))
                }
                grid.addView(row)
                grid.addView(ui.spacer(8))
            }
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) = draw()
        })
        body.addView(ui.button("Dashboard") { dialog.dismiss(); show(Screen.Dashboard) })
        draw()
        dialog.setContentView(body)
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setGravity(Gravity.BOTTOM)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        }
        dialog.show()
        dialog.window?.setLayout(ui.match, (resources.displayMetrics.heightPixels * 0.72f).toInt())
    }

    // ---- Experimental app-only VPN ----

    private fun vpnProxyConflict(): Boolean = store.accounts.any {
        webViews.effectiveProxy(it).let { e -> e.isActive || e.invalid }
    }

    private fun vpnStatusText(): String = when {
        vpn.selected == null -> L10n.tr("No VPN profile")
        !vpn.experimentalEnabled -> L10n.tr("Development build required")
        vpn.requested && vpn.phase.value == VpnPhase.DISCONNECTED -> L10n.tr("VPN required — reconnect")
        else -> L10n.tr(vpn.phase.value.label)
    }

    private fun quickVpnCard(): View {
        val row = ui.row()
        val details = ui.column(
            ui.label("Proton VPN · WireGuard", 15f, ui.text, true, translate = false),
            ui.mutedLabel(vpnStatusText(), 12f, translate = false))
        vpn.selected?.let { details.addView(ui.mutedLabel(it.label, 11f, translate = false)) }
        row.addView(details, ui.lp(0, weight = 1f, end = 8))
        val label = when {
            !vpn.experimentalEnabled || vpn.selected == null -> "Set up"
            vpn.busy -> vpn.phase.value.label
            vpn.connected -> "Disconnect"
            vpn.requested -> "Reconnect"
            else -> "Connect"
        }
        row.addView(ui.button(label, primary = vpn.experimentalEnabled && vpn.selected != null) {
            if (!vpn.experimentalEnabled || vpn.selected == null) show(Screen.Vpn)
            else if (vpn.connected) disconnectVpn() else requestVpnConnect()
        }.apply { isEnabled = !vpn.busy }, ui.lp(ui.wrap))
        val card = ui.cardView(row)
        details.setOnClickListener { show(Screen.Vpn) }
        details.isClickable = true
        details.contentDescription = L10n.tr("VPN settings")
        return card
    }

    private fun vpnScreen(): View {
        val col = ui.column()
        col.addView(header("Proton VPN") { show(Screen.Settings) })
        col.addView(ui.cardView(ui.column(
            ui.title(vpnStatusText(), 22f),
            ui.mutedLabel("WireGuard · SwitchShelf only · Experimental", 13f),
            ui.spacer(10),
            ui.mutedLabel(
                "Import a configuration from your own Proton VPN account. This client is not Proton's official app. Switching VPNs can replace another active Android VPN. DNS, IPv6 and kill switch are not yet device-verified.", 13f)
        )))
        col.addView(ui.spacer(12))
        if (!vpn.experimentalEnabled) {
            col.addView(ui.mutedLabel("VPN connection is available only in the isolated development APK until safety testing is complete."))
        } else {
            val primary = ui.button(when {
                vpn.busy -> vpn.phase.value.label
                vpn.connected -> "Disconnect"
                vpn.requested -> "Reconnect"
                else -> "Connect"
            }, primary = true) {
                if (vpn.connected) disconnectVpn() else requestVpnConnect()
            }.apply { isEnabled = !vpn.busy && vpn.selected != null }
            col.addView(primary)
            if (vpn.requested && !vpn.connected && !vpn.busy) {
                col.addView(ui.spacer(8))
                col.addView(ui.button("Allow normal networking") { disconnectVpn() })
            }
            col.addView(ui.spacer(12))
        }
        col.addView(ui.title("VPN profiles", 18f))
        col.addView(ui.mutedLabel("The location is the label you assign to your imported provider configuration, not a detected server location.", 12f))
        col.addView(ui.spacer(8))
        if (vpn.profiles.value.isEmpty()) col.addView(ui.mutedLabel("No VPN profile"))
        for (profile in vpn.profiles.value) {
            val row = ui.row()
            val profileText = ui.column(
                ui.label(profile.label, 15f, ui.text, true, translate = false),
                ui.mutedLabel(if (profile.id == vpn.selectedId) "Selected profile" else "Saved profile", 11f))
            row.addView(profileText, ui.lp(0, weight = 1f, end = 6))
            row.addView(ui.button("Select") {
                if (vpn.select(profile.id)) show(Screen.Vpn) else toast("Disconnect before changing profiles.")
            }.apply { isEnabled = !vpn.requested && !vpn.busy && profile.id != vpn.selectedId }, ui.lp(ui.wrap, end = 6))
            row.addView(ui.button("Delete", dangerBtn = true) {
                confirm("Delete VPN profile?", profile.label, "Delete") {
                    if (vpn.remove(profile.id)) show(Screen.Vpn) else toast("Disconnect before changing profiles.")
                }
            }.apply { isEnabled = !vpn.requested && !vpn.busy }, ui.lp(ui.wrap))
            col.addView(ui.cardView(row)); col.addView(ui.spacer(8))
        }
        col.addView(ui.button("Import WireGuard .conf") { pickVpnProfile() }
            .apply { isEnabled = !vpn.requested && !vpn.busy })
        col.addView(ui.spacer(8))
        col.addView(ui.button("Get Proton VPN configuration") {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://account.protonvpn.com/downloads")))
            } catch (_: Exception) { toast("No browser found on this device.") }
        })
        col.addView(ui.spacer(16))
        val policy = ui.column()
        policy.addView(ui.title("Connection policy", 17f))
        policy.addView(ui.spacer(6))
        policy.addView(ui.mutedLabel("Account pages are closed and new loads paused during an unverified tunnel. This is not an operating-system kill switch.", 13f))
        policy.addView(ui.spacer(8))
        val autoConnect = ui.check("Auto connect when opening SwitchShelf", vpn.autoConnect)
        autoConnect.isEnabled = vpn.experimentalEnabled && vpn.selected != null
        autoConnect.setOnClickListener {
            if (autoConnect.isChecked) {
                autoConnect.isChecked = false
                confirm("Enable auto connect?", "SwitchShelf will try the selected VPN on startup if Android permission is already granted. Account loading pauses until handshake verification.",
                    "Enable") {
                    if (vpn.setAutoConnect(true)) show(Screen.Vpn) else toast("Settings could not be saved.")
                }
            } else if (!vpn.setAutoConnect(false)) {
                autoConnect.isChecked = true; toast("Settings could not be saved.")
            }
        }
        policy.addView(autoConnect)
        policy.addView(ui.mutedLabel("Kill switch: not verified. System always-on/lockdown, proxy + VPN and automatic reconnect after service loss are deferred to device testing.", 12f))
        policy.addView(ui.spacer(8))
        policy.addView(ui.mutedLabel("Profile keys are encrypted on this device and excluded from SwitchShelf backups. Remove the original .conf file yourself if you no longer need it.", 12f))
        col.addView(ui.cardView(policy))
        return ui.page(col)
    }

    private fun pickVpnProfile() {
        try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
            }, REQ_VPN_IMPORT)
        } catch (_: Exception) { toast("That file could not be read.") }
    }

    private fun reviewVpnProfile(raw: String) {
        val name = ui.input("Profile name or location", "Proton VPN")
        val content = ui.column(
            ui.mutedLabel("Use only a configuration you obtained from your trusted VPN provider. The private key is not shown.", 13f),
            ui.spacer(10), name)
        val dialog = AlertDialog.Builder(this).setTitle(L10n.tr("Import WireGuard .conf"))
            .setView(ui.page(content))
            .setNegativeButton(L10n.tr("Cancel"), null)
            .setPositiveButton(L10n.tr("Save"), null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (vpn.importProfile(name.text.toString().trim(), raw)) {
                    dialog.dismiss(); show(Screen.Vpn)
                } else toast("Could not securely save VPN profile.")
            }
        }
        dialog.show()
    }

    private fun requestVpnConnect(auto: Boolean = false) {
        if (!vpn.experimentalEnabled || vpn.selected == null || vpn.busy || vpn.connected) {
            if (!auto && vpn.selected == null) show(Screen.Vpn)
            return
        }
        if (engine.isRunning || vpnProxyConflict()) {
            if (!auto) alert("VPN not started", "Finish the group round and disable active proxies first. VPN plus proxy has not been verified.")
            return
        }
        val permission = try { android.net.VpnService.prepare(this) } catch (_: Exception) {
            toast("VPN permission unavailable."); return
        }
        if (permission != null) {
            if (auto) return // never silently request OS permission on startup
            vpn.markPermission()
            try { startActivityForResult(permission, REQ_VPN_PERMISSION) }
            catch (_: Exception) { vpn.permissionDenied() }
        } else beginVpnConnect()
    }

    private fun beginVpnConnect() {
        if (engine.isRunning || vpnProxyConflict() || !vpn.requireTunnel()) {
            vpn.permissionDenied()
            return
        }
        AutoApproveService.stopForRouteChange(this)
        aaWatchedIds = emptyList()
        webViews.close()
        syncWebLayer()
        accountReadyId = null
        vpn.startConnection()
    }

    private fun disconnectVpn() {
        if (vpn.busy || engine.isRunning) return
        confirm("Disconnect and allow normal networking?",
            "New requests can use your normal IP again. Existing account pages will be closed.",
            "Disconnect") {
            aaWatchedIds = emptyList()
            webViews.close(); syncWebLayer(); accountReadyId = null
            vpn.stopConnection()
        }
    }

    // ---- Local Skill Manager: instructions, never execution ----

    private fun skillManagerScreen(): View {
        val content = ui.column()
        content.addView(header("Skill Manager") { show(Screen.Settings) })
        val summary = ui.title("", 18f)
        content.addView(summary)
        content.addView(ui.mutedLabel(
            "Local instructions only. Enabled skills can be selected for a draft; they never run or send automatically.", 12f))
        content.addView(ui.spacer(12))
        val buttons = ui.row()
        buttons.addView(ui.button("Create skill", primary = true) { editLocalSkill(null) },
            ui.lp(0, weight = 1f, end = 6))
        buttons.addView(ui.button("Import .md") { pickSkillFile() }, ui.lp(0, weight = 1f))
        content.addView(buttons)
        content.addView(ui.spacer(8))
        content.addView(ui.button("Copy existing group skills") {
            confirm("Copy existing group skills?",
                "Copies old group snippets into the local library with their group scope. The originals are unchanged.",
                "Copy") {
                if (skillRegistry.importGroupCopies(store.groups)) show(Screen.Skills)
                else toast("Skills could not be saved.")
            }
        })
        content.addView(ui.spacer(12))
        val search = ui.input("Search skills", skillQuery)
        content.addView(search)
        val filters = ui.row()
        val list = ui.column()
        fun draw() {
            val all = skillRegistry.all
            summary.text = if (L10n.isIndonesian)
                "${all.size} terpasang · ${all.count { it.enabled }} aktif"
            else "${all.size} installed · ${all.count { it.enabled }} active"
            filters.removeAllViews()
            for ((value, label) in listOf("all" to "All", "on" to "Active", "off" to "Inactive")) {
                filters.addView(ui.chip(label, skillFilter == value) {
                    skillFilter = value; draw()
                }, ui.lp(ui.wrap, end = 6))
            }
            list.removeAllViews()
            if (skillRegistry.loadFailed) {
                list.addView(ui.mutedLabel("The skills file could not be read. It has not been overwritten."))
                return
            }
            val q = skillQuery.trim().lowercase(Locale.ROOT)
            val matches = all.filter { item ->
                (skillFilter == "all" || (skillFilter == "on") == item.enabled) &&
                    (item.name + " " + item.description + " " + item.slug + " " +
                        item.scope.label + " " + skillTargetLabel(item)).lowercase(Locale.ROOT).contains(q)
            }
            if (matches.isEmpty()) list.addView(ui.mutedLabel("No skills found"))
            for (skill in matches) {
                val row = ui.row()
                val details = ui.column()
                details.addView(ui.label(skill.name, 16f, ui.text, true, translate = false))
                if (skill.description.isNotBlank()) details.addView(ui.mutedLabel(skill.description, 12f, translate = false).apply { maxLines = 2 })
                details.addView(ui.label(skillTargetLabel(skill), 11f, ui.accent, translate = false))
                details.addView(ui.textButton("Edit") { editLocalSkill(skill) })
                row.addView(details, ui.lp(0, weight = 1f, end = 6))
                val toggle = android.widget.Switch(this).apply {
                    isChecked = skill.enabled
                    contentDescription = skill.name + " · " + L10n.tr("Enabled")
                    minimumHeight = ui.dp(48)
                }
                toggle.setOnCheckedChangeListener { _, checked ->
                    if (skillRegistry.save(skill.copy(enabled = checked,
                            revision = skill.revision + 1, updatedAt = System.currentTimeMillis()))) {
                        draw()
                    } else {
                        toggle.setOnCheckedChangeListener(null)
                        toggle.isChecked = skill.enabled
                        toast("Skills could not be saved.")
                        draw()
                    }
                }
                row.addView(toggle)
                list.addView(ui.cardView(row))
                list.addView(ui.spacer(8))
            }
        }
        content.addView(ui.spacer(8))
        content.addView(HorizontalScrollView(this).apply { addView(filters); isHorizontalScrollBarEnabled = false })
        content.addView(ui.spacer(10))
        content.addView(list)
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) { skillQuery = s?.toString().orEmpty(); draw() }
        })
        draw()
        return ui.page(content)
    }

    private fun skillTargetLabel(skill: LocalSkill): String {
        val target = when (skill.scope) {
            LocalSkillScope.ACCOUNT -> store.account(skill.targetId)?.name
            LocalSkillScope.GROUP_CHAT -> store.group(skill.targetId)?.name
            else -> null
        }
        return L10n.tr(skill.scope.label) +
            if (skill.scope == LocalSkillScope.ACCOUNT || skill.scope == LocalSkillScope.GROUP_CHAT)
                " · " + (target ?: L10n.tr("Target unavailable")) else ""
    }

    private fun editLocalSkill(existing: LocalSkill?, imported: Triple<String, String, String>? = null) {
        val body = ui.column().apply { setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(16)) }
        val name = ui.input("Skill name", existing?.name ?: imported?.first.orEmpty())
        val description = ui.input("Description", existing?.description ?: imported?.second.orEmpty(), true, 2)
        val instructions = ui.input("Instructions (Markdown)", existing?.content ?: imported?.third.orEmpty(), true, 7)
        // Do not let Android offer the instructions to its autofill provider.
        instructions.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        body.addView(name)
        body.addView(ui.spacer(8)); body.addView(description)
        body.addView(ui.spacer(8)); body.addView(instructions)
        var selectedScope = existing?.scope ?: LocalSkillScope.MANUAL
        var targetId = existing?.targetId
        val scopeButton = ui.button("") {}
        val targetButton = ui.button("") {}
        fun drawScope() {
            scopeButton.text = L10n.tr(selectedScope.label)
            targetButton.visibility = if (selectedScope == LocalSkillScope.ACCOUNT ||
                selectedScope == LocalSkillScope.GROUP_CHAT) View.VISIBLE else View.GONE
            targetButton.text = if (selectedScope == LocalSkillScope.ACCOUNT)
                store.account(targetId)?.name ?: L10n.tr("Choose target")
            else store.group(targetId)?.name ?: L10n.tr("Choose target")
        }
        scopeButton.setOnClickListener {
            val options = LocalSkillScope.values()
            AlertDialog.Builder(this).setTitle(L10n.tr("Scope"))
                .setItems(options.map { L10n.tr(it.label) }.toTypedArray()) { _, which ->
                    if (selectedScope != options[which]) targetId = null
                    selectedScope = options[which]; drawScope()
                }.show()
        }
        targetButton.setOnClickListener {
            val targets = if (selectedScope == LocalSkillScope.ACCOUNT)
                store.accounts.filter { it.isMuse }.map { it.id to it.name }
            else store.groups.map { it.id to it.name }
            if (targets.isEmpty()) { toast("No targets found"); return@setOnClickListener }
            AlertDialog.Builder(this).setTitle(L10n.tr("Choose target"))
                .setItems(targets.map { it.second }.toTypedArray()) { _, which ->
                    targetId = targets[which].first; drawScope()
                }.show()
        }
        body.addView(ui.spacer(8)); body.addView(ui.mutedLabel("Scope")); body.addView(scopeButton)
        body.addView(targetButton); drawScope()
        val enabled = ui.check("Enabled", existing?.enabled ?: false)
        if (imported != null) {
            enabled.isEnabled = false
            body.addView(ui.mutedLabel("Review the imported instructions. Imports are saved disabled; only name, description and Markdown are imported."))
        }
        body.addView(enabled)
        if (existing != null) body.addView(ui.button("Export .md") { exportSkill(existing) })
        val title = if (imported != null) "Review imported skill" else if (existing == null) "Create skill" else "Edit skill"
        val dialog = AlertDialog.Builder(this).setTitle(L10n.tr(title))
            .setView(ui.scroll(body))
            .setNegativeButton(L10n.tr("Cancel"), null)
            .setPositiveButton(L10n.tr("Save"), null)
        if (existing != null) dialog.setNeutralButton(L10n.tr("Delete"), null)
        val shown = dialog.create()
        shown.setOnShowListener {
            shown.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val n = name.text.toString().trim()
                val d = description.text.toString().trim()
                val c = instructions.text.toString()
                val scoped = selectedScope == LocalSkillScope.ACCOUNT || selectedScope == LocalSkillScope.GROUP_CHAT
                val validTarget = when (selectedScope) {
                    LocalSkillScope.ACCOUNT -> store.account(targetId)?.isMuse == true
                    LocalSkillScope.GROUP_CHAT -> store.group(targetId) != null
                    else -> true
                }
                if (n.isBlank() || n.length > 80 || d.length > 500 || c.isBlank() ||
                    c.toByteArray(Charsets.UTF_8).size > SkillRegistry.MAX_CONTENT_BYTES || !validTarget) {
                    toast("Enter a name, valid target and instructions (maximum 64 KB).")
                    return@setOnClickListener
                }
                val slug = skillRegistry.uniqueSlug(n, existing?.id)
                val now = System.currentTimeMillis()
                val item = LocalSkill(id = existing?.id ?: java.util.UUID.randomUUID().toString(),
                    name = n, slug = slug, description = d, content = c,
                    enabled = imported == null && enabled.isChecked, scope = selectedScope,
                    targetId = targetId.takeIf { scoped }, source = existing?.source ?: if (imported != null) "imported" else "created",
                    revision = (existing?.revision ?: 0) + 1,
                    createdAt = existing?.createdAt ?: now, updatedAt = now)
                // A colliding name is saved as a distinct shortcut; never overwrite another skill.
                fun save() {
                    if (skillRegistry.save(item)) {
                        shown.dismiss(); show(Screen.Skills)
                    } else toast("Skills could not be saved.")
                }
                if (skillRegistry.all.any { it.id != item.id && it.name.equals(n, ignoreCase = true) })
                    confirm("Duplicate skill name", "Save as a separate skill with shortcut /$slug?", "Save") { save() }
                else save()
            }
            if (existing != null) shown.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                confirm("Delete skill?", existing.name, "Delete") {
                    if (skillRegistry.remove(existing.id)) { shown.dismiss(); show(Screen.Skills) }
                    else toast("Skills could not be saved.")
                }
            }
        }
        shown.show()
    }

    private fun pickSkillFile() {
        try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
            }, REQ_SKILL_IMPORT)
        } catch (_: Exception) { toast("That file could not be read.") }
    }

    private fun exportSkill(skill: LocalSkill) {
        pendingSkillExport = SkillRegistry.exportMarkdown(skill)
        try {
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE); type = "text/markdown"
                putExtra(Intent.EXTRA_TITLE, skill.slug + ".md")
            }, REQ_SKILL_EXPORT)
        } catch (_: Exception) { pendingSkillExport = null; toast("Skill could not be exported.") }
    }

    private fun chooseSkill(accountId: String? = null, groupId: String? = null, insert: (LocalSkill) -> Unit) {
        val dialog = AlertDialog.Builder(this)
        val body = ui.column().apply { setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(8)) }
        val search = ui.input("Search skills")
        body.addView(search)
        val list = ui.column(); body.addView(list)
        val shown = dialog.setTitle(L10n.tr("/ Skills")).setView(ui.scroll(body))
            .setNegativeButton(L10n.tr("Cancel"), null).create()
        fun draw() {
            list.removeAllViews()
            val q = search.text.toString().trim().lowercase(Locale.ROOT)
            val matches = skillRegistry.all.filter {
                it.eligible(accountId, groupId) &&
                    (it.name + " " + it.slug + " " + it.description).lowercase(Locale.ROOT).contains(q)
            }
            if (matches.isEmpty()) list.addView(ui.mutedLabel("No eligible enabled skills"))
            for (skill in matches) {
                list.addView(ui.button(skill.name) {
                    val preview = ui.mutedLabel(skill.content, 14f, translate = false)
                    val padded = ui.page(preview)
                    AlertDialog.Builder(this).setTitle(skill.name).setView(padded)
                        .setNegativeButton(L10n.tr("Cancel"), null)
                        .setPositiveButton(L10n.tr("Add to draft")) { _, _ ->
                            val latest = skillRegistry.all.firstOrNull { it.id == skill.id }
                            if (latest == null || latest.revision != skill.revision || !latest.eligible(accountId, groupId)) {
                                toast("Skill changed; select it again.")
                            } else {
                                shown.dismiss(); insert(latest)
                            }
                        }.show()
                }.apply { text = skill.name })
                list.addView(ui.spacer(4))
            }
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) = draw()
        })
        draw()
        shown.show()
    }

    private fun showAccountSkills(id: String) {
        if (store.account(id)?.isMuse != true || (screen as? Screen.Account)?.id != id) return
        chooseSkill(accountId = id) { skill ->
            if ((screen as? Screen.Account)?.id != id) return@chooseSkill
            val previous = accountSkillDrafts[id].orEmpty()
            val draft = (previous + if (previous.isNotBlank()) "\n\n" else "") + skill.content
            if (draft.length > 64 * 1024) { toast("Draft is too large."); return@chooseSkill }
            accountSkillDrafts[id] = draft
            editAccountSkillDraft(id)
        }
    }

    private fun editAccountSkillDraft(id: String) {
        val input = ui.input("Local draft", accountSkillDrafts[id].orEmpty(), true, 6).apply {
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        val section = ui.column(ui.mutedLabel("Review your draft before adding it to Muse. Nothing is sent automatically."), ui.spacer(8), input)
        val dialog = AlertDialog.Builder(this).setTitle(L10n.tr("Local draft"))
            .setView(ui.page(section))
            .setNegativeButton(L10n.tr("Cancel"), null)
            .setNeutralButton(L10n.tr("Save draft"), null)
            .setPositiveButton(L10n.tr("Insert into Muse"), null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val draft = input.text.toString()
                if (draft.length > 64 * 1024) { toast("Draft is too large."); return@setOnClickListener }
                accountSkillDrafts[id] = draft; dialog.dismiss()
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val draft = input.text.toString()
                if (draft.isBlank() || draft.length > 64 * 1024) {
                    toast("Draft is empty or too large."); return@setOnClickListener
                }
                accountSkillDrafts[id] = draft
                val view = webViews.existing(id)
                if ((screen as? Screen.Account)?.id != id || accountReadyId != id ||
                    view == null || !webViews.proxyRouteReady(id)) {
                    toast("Session not ready. Try again."); return@setOnClickListener
                }
                // Use a unique visible editable Muse composer only. No
                // click, keyboard submit, form submit or general DOM fallback.
                val script = """
                    (() => {
                      if (location.protocol !== 'https:' ||
                          !(location.hostname === 'muse.ai' || location.hostname.endsWith('.muse.ai'))) return false;
                      const nodes = Array.from(document.querySelectorAll('textarea#prompt-textarea, textarea[data-testid="prompt-textarea"], [contenteditable="true"][data-testid="prompt-textarea"]'))
                        .filter(e => e.getClientRects().length > 0 && !e.disabled && !e.readOnly);
                      if (nodes.length !== 1) return false;
                      const el = nodes[0], addition = ${JSONObject.quote(draft)};
                      if (el.tagName === 'TEXTAREA') {
                        const old = el.value;
                        const next = old + (old ? '\n\n' : '') + addition;
                        const setter = Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype, 'value').set;
                        setter.call(el, next);
                        el.dispatchEvent(new Event('input', { bubbles: true }));
                        return el.value === next;
                      }
                      // Contenteditable frameworks can have complex state.
                      // Do not overwrite them without a tested adapter.
                      return false;
                    })()
                """.trimIndent()
                val generation = navigationGeneration
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
                view.evaluateJavascript(script) { result ->
                    if (generation != navigationGeneration || webViews.existing(id) !== view) return@evaluateJavascript
                    if (result == "true") {
                        accountSkillDrafts.remove(id); dialog.dismiss(); toast("Added to draft")
                    } else {
                        dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
                        toast("Muse composer not supported. Your local draft is kept; you can copy it manually.")
                    }
                }
            }
        }
        dialog.show()
    }

    // ---- Add account ----

    private fun addAccountScreen(): View {
        val nameInput = ui.input("Account name (e.g. Main, Work 2)")
        val emailInput = ui.input("Email (optional, only a label)")
        val proxyInput = ui.input("Proxy (optional) protocol://user:pass@host:port")
        val cookieInput = ui.input("Paste cookies…", multiline = true, minLines = 5)
        val customUrlInput = ui.input("Custom home URL (https://example.com/)")

        // Service picker: every preset plus Custom. Muse is the
        // default; quota/auto-approve/group chats stay Muse-only,
        // the isolated session and proxy work for every service.
        var selectedService: ServicePreset =
            ServiceCatalog.preset(ServiceCatalog.MUSE_ID)
        val serviceChips = mutableListOf<Pair<ServicePreset, Button>>()
        val homeLabel = ui.mutedLabel("", 12f, translate = false)
        val signInLabel = ui.mutedLabel("")
        fun refreshServiceUi() {
            for ((preset, chip) in serviceChips) {
                val selected = preset.id == selectedService.id
                chip.background = if (selected) {
                    ui.gradient(ui.heroStart, ui.heroEnd, 100)
                } else {
                    ui.rounded(ui.card, 100, ui.line)
                }
                chip.setTextColor(if (selected) Color.WHITE else ui.text)
            }
            customUrlInput.visibility =
                if (selectedService.isCustom) View.VISIBLE else View.GONE
            homeLabel.text = if (selectedService.isCustom) {
                L10n.tr("Any https site. It opens in its own isolated view; " +
                    "sign-in hosts stay in-app, other links open in your browser.")
            } else {
                selectedService.homeUrl
            }
            signInLabel.text = L10n.tr(
                "After creating the account, ${selectedService.label} opens " +
                    "in its own isolated view. Sign in once — your session " +
                    "is saved automatically.")
        }

        /** (serviceId, homeUrl), or null after alerting on a bad URL. */
        fun selectedHome(): Pair<String, String>? {
            if (!selectedService.isCustom) {
                return selectedService.id to selectedService.homeUrl
            }
            val normalized =
                ServiceCatalog.normalizeHomeUrl(customUrlInput.text.toString())
            if (normalized == null) {
                alert("Check the custom URL",
                    "Enter an https address like https://example.com/ — " +
                        "a real host name, no username or password in the URL.")
                return null
            }
            return ServiceCatalog.CUSTOM_ID to normalized
        }

        // Optional dedicated proxy, desktop create-account parity:
        // set it here and even the first sign-in uses it. Returns
        // (settings, password), (null, null) for an empty field, or
        // null after alerting when the text does not parse.
        fun parsedProxy(): Pair<AccountProxySettings?, String?>? {
            val text = proxyInput.text.toString().trim()
            if (text.isEmpty()) return null to null
            val parsed = ProxyLogic.parse(text)
            if (parsed == null) {
                alert("Proxy address not recognised",
                    "Use protocol://user:pass@host:port (protocol is http or socks5), " +
                        "host:port, or host:port:user:pass \u2014 or clear the field " +
                        "to use the global proxy from Settings (direct when none " +
                        "is set). The proxy tutorial shows examples.")
                return null
            }
            return parsed.first to parsed.second
        }
        fun withProxy(acc: MuseAccount, parsed: Pair<AccountProxySettings?, String?>) {
            val settings = parsed.first ?: return
            val password = parsed.second
            if (!password.isNullOrEmpty()) {
                settings.passwordCipher = ProxyPasswordCrypto.encrypt(password)
            }
            acc.proxy = settings
        }

        fun named(serviceId: String): String? {
            val n = nameInput.text.toString().trim()
            if (n.isEmpty()) { toast("Give the account a name first."); return null }
            if (store.accounts.any {
                    it.preset.id == serviceId && it.name.equals(n, true)
                }) {
                toast("An account with that name already exists for this service.")
                return null
            }
            return n
        }

        val col = ui.column()
        col.addView(header("Add account") { show(Screen.Dashboard) })
        col.addView(ui.spacer(16))
        col.addView(ui.label("Service", 16f, ui.text, true))
        col.addView(ui.spacer(8))
        for (rowPresets in ServiceCatalog.presets.chunked(3)) {
            val row = ui.row()
            rowPresets.forEachIndexed { index, preset ->
                val chip = ui.chip(preset.label, preset.isMuse,
                    translate = false) {
                    selectedService = preset
                    refreshServiceUi()
                }
                serviceChips.add(preset to chip)
                row.addView(chip, ui.lp(0, weight = 1f,
                    end = if (index < rowPresets.size - 1) 8 else 0))
            }
            col.addView(row)
            col.addView(ui.spacer(8))
        }
        col.addView(customUrlInput)
        col.addView(ui.spacer(6))
        col.addView(homeLabel)
        col.addView(ui.spacer(6))
        col.addView(ui.mutedLabel(
            "Quota, auto-approve and group chats are Muse-only. Every " +
                "service gets its own isolated session and can use a " +
                "dedicated proxy.", 12f))
        col.addView(ui.spacer(16))
        col.addView(nameInput); col.addView(ui.spacer(10)); col.addView(emailInput)
        col.addView(ui.spacer(10)); col.addView(proxyInput)
        col.addView(ui.spacer(6))
        val addGlobal = GlobalProxyStore.settings(this)
        col.addView(ui.mutedLabel(
            when {
                GlobalProxyStore.hasInvalidStored(this) ->
                    "Optional proxy for this account only \u2014 it wins over the " +
                        "global proxy. The saved global proxy in Settings is " +
                        "invalid, so leaving this blank will not load instead " +
                        "of using your real IP. Never use a free proxy for a " +
                        "logged-in account."
                addGlobal != null ->
                    "Optional proxy for this account only \u2014 it wins over the " +
                        "global proxy. Leave blank to use the global proxy " +
                        "(${addGlobal.maskedLabel}) from Settings. Never use a " +
                        "free proxy for a logged-in account."
                else ->
                    "Optional dedicated proxy for this account only. Leave empty " +
                        "for your normal connection (no global proxy is set in " +
                        "Settings). Never use a free proxy for a logged-in account."
            }, 12f))
        col.addView(ui.spacer(6))
        col.addView(ui.button("How do I get a proxy?") {
            proxyTutorialReturn = Screen.AddAccount
            show(Screen.ProxyTutorial)
        }, ui.lp(ui.match))
        col.addView(ui.spacer(20))
        col.addView(ui.label("Sign in here", 16f, ui.text, true))
        col.addView(ui.spacer(6))
        col.addView(signInLabel)
        col.addView(ui.spacer(10))
        col.addView(ui.button("Create and sign in", primary = true) {
            val (serviceId, homeUrl) = selectedHome() ?: return@button
            val n = named(serviceId) ?: return@button
            val parsed = parsedProxy() ?: return@button
            val acc = MuseAccount(
                name = n, email = emailInput.text.toString().trim().ifEmpty { null },
                colorHex = accountPalette[store.accounts.size % accountPalette.size],
                serviceId = serviceId, homeUrl = homeUrl
            )
            withProxy(acc, parsed)
            store.accounts.add(acc); store.saveAccounts()
            // The user explicitly asked to sign in: arm auth-flow
            // containment so the login's first hop stays in-app whatever
            // IdP host the service sends it to.
            webViews.armAuthFlow(acc.id)
            show(Screen.Account(acc.id))
        })
        col.addView(ui.spacer(24))
        col.addView(ui.label("Or import cookies", 16f, ui.text, true))
        col.addView(ui.spacer(6))
        col.addView(ui.mutedLabel("JSON array, Netscape cookies.txt, or a raw name=value; header. Cookies without a domain are bound to this service's home host. Cookies are your login — never send them to anyone."))
        col.addView(ui.spacer(10))
        col.addView(cookieInput)
        col.addView(ui.spacer(10))
        col.addView(ui.button("Import cookies", primary = true) {
            val (serviceId, homeUrl) = selectedHome() ?: return@button
            val n = named(serviceId) ?: return@button
            val cookies = CookieLogic.parseCookieInput(
                cookieInput.text.toString(),
                CookieLogic.defaultDomainFor(homeUrl))
            if (cookies.isEmpty()) {
                alert("No cookies found",
                    "That text did not contain cookies in JSON, Netscape, or raw header form. The tutorial shows exactly what to copy.")
                return@button
            }
            val parsed = parsedProxy() ?: return@button
            createImportedAccount(
                n, emailInput.text.toString().trim().ifEmpty { null },
                cookies, parsed, serviceId, homeUrl)
        })
        col.addView(ui.spacer(10))
        val r = ui.row()
        r.addView(ui.button("Choose a file…") { pickImportFile() }, ui.lp(0, weight = 1f, end = 8))
        r.addView(ui.button("How do I get cookies?") { show(Screen.Tutorial) }, ui.lp(0, weight = 1f))
        col.addView(r)
        col.addView(ui.spacer(10))
        col.addView(ui.button("Import a backup file…") { pickImportFile() }, ui.lp(ui.match))
        col.addView(ui.spacer(10))
        col.addView(ui.mutedLabel("A file can be an encrypted .musebackup (Mac/Windows/Android), a plain SwitchShelf or Muse Switcher backup (all accounts, duplicates skipped), or one account's cookies."))
        refreshServiceUi()
        val page = ui.column(col)
        page.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(32))
        return ui.scroll(page)
    }

    private fun createImportedAccount(
        name: String, email: String?, cookies: List<StoredCookie>,
        proxy: Pair<AccountProxySettings?, String?> = null to null,
        serviceId: String = ServiceCatalog.MUSE_ID,
        homeUrl: String = ServiceCatalog.DEFAULT_HOME_URL
    ) {
        val (resolvedService, resolvedHome) =
            ServiceCatalog.resolve(serviceId, homeUrl)
        val acc = MuseAccount(
            name = name, email = email,
            colorHex = accountPalette[store.accounts.size % accountPalette.size],
            serviceId = resolvedService, homeUrl = resolvedHome,
            cookies = cookies.toMutableList()
        )
        proxy.first?.let { settings ->
            if (!proxy.second.isNullOrEmpty()) {
                settings.passwordCipher = ProxyPasswordCrypto.encrypt(proxy.second!!)
            }
            acc.proxy = settings
        }
        store.accounts.add(acc); store.saveAccounts()
        scope.launch {
            val report = webViews.importCookies(acc.id, cookies)
            alert("Account added", report.summary() +
                if (report.accepted == 0) "\n\nNothing usable was imported — the cookies may be expired. Copy fresh ones or sign in here once."
                else "\n\nOpening the account now.")
            if (report.accepted > 0) show(Screen.Account(acc.id)) else show(Screen.Dashboard)
        }
    }

    // ---- Manage: rename, reorder, multi-select delete ----

    private fun manageScreen(): View {
        val col = ui.column()
        col.addView(header("Manage accounts") { show(manageReturn) })
        col.addView(ui.spacer(8))
        col.addView(ui.mutedLabel("Rename, set a dedicated proxy, move accounts up or down, or tick several and delete them together. Deleting wipes that account's isolated profile on this phone; the account itself is untouched."))
        col.addView(ui.spacer(14))
        val top = ui.row()
        top.addView(ui.button(if (manageSelected.size == store.accounts.size && store.accounts.isNotEmpty()) "Select none" else "Select all") {
            manageSelected = if (manageSelected.size == store.accounts.size) mutableSetOf()
            else store.accounts.map { it.id }.toMutableSet()
            show(Screen.Manage)
        }, ui.lp(0, weight = 1f, end = 8))
        top.addView(ui.button("Delete selected (${manageSelected.size})", dangerBtn = true) {
            if (manageSelected.isEmpty()) { toast("Tick at least one account first."); return@button }
            val names = store.accounts.filter { it.id in manageSelected }.joinToString(", ") { it.name }
            confirm("Delete ${manageSelected.size} account(s)?",
                "$names\n\nTheir saved sessions on this phone are wiped. The accounts themselves stay. This cannot be undone.",
                "Delete") { deleteAccounts(manageSelected.toSet()) }
        }, ui.lp(0, weight = 1f))
        col.addView(top)
        col.addView(ui.spacer(14))

        store.accounts.forEachIndexed { index, acc ->
            val inner = ui.column()
            val r = ui.row()
            val box = ui.check("", acc.id in manageSelected)
            box.setOnCheckedChangeListener { _, checked ->
                if (checked) manageSelected.add(acc.id) else manageSelected.remove(acc.id)
            }
            r.addView(box)
            r.addView(ui.avatar(acc.name, acc.colorHex, 38))
            val nameCol = ui.column()
            nameCol.addView(ui.label("  ${acc.name}", 16f, ui.text, true, translate = false))
            nameCol.addView(accountBadges(acc), ui.lp(ui.wrap, start = 6, top = 3))
            val manageEff = effectiveProxy(acc)
            if (manageEff.isActive || manageEff.invalid) {
                nameCol.addView(ui.badge(proxyBadgeLine(acc), manageEff.isActive),
                    ui.lp(ui.wrap, start = 6, top = 3))
            }
            acc.proxy?.takeIf { !it.enabled }?.let { proxy ->
                nameCol.addView(ui.badge(proxy.badgeText, false),
                    ui.lp(ui.wrap, start = 6, top = 3))
            }
            r.addView(nameCol, ui.lp(0, weight = 1f))
            r.addView(ui.button("↑") { moveAccount(index, -1) }, ui.lp(ui.wrap, end = 6))
            r.addView(ui.button("↓") { moveAccount(index, 1) }, ui.lp(ui.wrap))
            inner.addView(r)
            if (acc.isMuse) {
                if (acc.autoApprove) {
                    inner.addView(ui.spacer(8))
                    inner.addView(ui.label(
                        "🛡 Auto-approve ${acc.autoApproveModeLabel}", 13f, ui.warn, true))
                }
                inner.addView(ui.spacer(8))
                inner.addView(ui.button(
                    if (acc.autoApprove) "Auto-approve ${acc.autoApproveModeLabel} — change…"
                    else "Turn on auto-approve…"
                ) { toggleAutoApprove(acc) }, ui.lp(ui.match))
            } else {
                inner.addView(ui.spacer(8))
                inner.addView(ui.mutedLabel(
                    "Auto-approve, quota and group chats are Muse-only.", 12f))
            }
            inner.addView(ui.spacer(8))
            val r2 = ui.row()
            r2.addView(ui.button("Rename") { renameAccount(acc) }, ui.lp(0, weight = 1f, end = 8))
            r2.addView(ui.button("Proxy") {
                proxyReturn = Screen.Manage; show(Screen.Proxy(acc.id))
            }, ui.lp(0, weight = 1f, end = 8))
            r2.addView(ui.button("Delete", dangerBtn = true) {
                confirm("Delete ${acc.name}?",
                    "Its saved session on this phone is wiped. The account itself stays.",
                    "Delete") { deleteAccounts(setOf(acc.id)) }
            }, ui.lp(0, weight = 1f))
            inner.addView(r2)
            col.addView(ui.cardView(inner))
            col.addView(ui.spacer(10))
        }
        if (store.accounts.isEmpty()) col.addView(ui.mutedLabel("No accounts yet."))
        val page = ui.column(col)
        page.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(32))
        return ui.scroll(page)
    }

    private fun toggleAutoApprove(acc: MuseAccount, returnTo: Screen = Screen.Manage) {
        if (!acc.isMuse) {
            toast("Auto-approve is Muse-only.")
            return
        }
        val items = if (acc.autoApprove) {
            arrayOf("Filtered — danger cards stay manual",
                "Full — allow everything", "Turn off")
        } else {
            arrayOf("Filtered — danger cards stay manual",
                "Full — allow everything")
        }
        // The explanation goes in a height-capped scroll view, not
        // setMessage(), and the choices are real buttons below it, not
        // setItems(): message + items in one dialog lets some OEM skins
        // (seen on HyperOS) squeeze the item list to zero height, leaving
        // only Cancel and no way to turn auto-approve on.
        val explanation = ui.label(
            "Filtered: one-time tool “Allow” buttons for this account are clicked " +
            "automatically, including publish/post/upload/schedule content. " +
            "Payment/purchase, sending email or messages to people, cards whose main " +
            "purpose is deleting, password/credential/security changes, “Always allow”, " +
            "and anything ambiguous stay manual.\n\n" +
            "Full: EVERY standard one-time “Allow”/“Approve” card is clicked " +
            "automatically, whatever the task — including payment, deleting and " +
            "password cards. Only “Always allow” (permanent permission) is never " +
            "clicked. Full is dangerous: only choose it for an account where that is " +
            "really what you want. Detection is text-based and cannot be perfect " +
            "in either mode.", 15f).apply {
            setPadding(ui.dp(24), ui.dp(8), ui.dp(24), ui.dp(8))
        }
        val explanationScroll = object : ScrollView(this) {
            override fun onMeasure(widthSpec: Int, heightSpec: Int) {
                super.onMeasure(widthSpec, View.MeasureSpec.makeMeasureSpec(
                    ui.dp(240), View.MeasureSpec.AT_MOST))
            }
        }.apply { addView(explanation) }
        val box = ui.column(explanationScroll)
        box.setPadding(0, 0, 0, ui.dp(8))
        val dialog = AlertDialog.Builder(this)
            .setTitle(L10n.tr("Auto-approve for ${acc.name}?"))
            .setView(box)
            .setNegativeButton(L10n.tr("Cancel"), null)
            .create()
        items.forEachIndexed { which, label ->
            // Filtered is the recommended choice (primary); Full is
            // styled as dangerous so it does not look like the default.
            val choice = ui.button(label,
                primary = which == 0, dangerBtn = which == 1) {
                when {
                    acc.autoApprove && which == 2 -> {
                        acc.autoApprove = false
                        acc.autoApproveFull = false
                        store.saveAccounts()
                        webViews.applyAutoApprove(acc.id, false)
                        toast("Auto-approve off for ${acc.name}. Approvals wait for you again.")
                    }
                    else -> {
                        acc.autoApprove = true
                        acc.autoApproveFull = which == 1
                        store.saveAccounts()
                        webViews.applyAutoApprove(acc.id, true, acc.autoApproveFull)
                        toast("Auto-approve ${acc.autoApproveModeLabel} for ${acc.name}.")
                    }
                }
                refreshAutoApproveWatch()
                dialog.dismiss()
                show(returnTo)
            }
            choice.layoutParams = ui.lp(top = 10, start = 24, end = 24)
            box.addView(choice)
        }
        dialog.show()
    }

    private fun moveAccount(index: Int, delta: Int) {
        val target = index + delta
        if (target !in store.accounts.indices) return
        val acc = store.accounts.removeAt(index)
        store.accounts.add(target, acc)
        store.saveAccounts()
        show(Screen.Manage)
    }

    private fun renameAccount(acc: MuseAccount) {
        val input = ui.input("Name", acc.name)
        val email = ui.input("Email (optional)", acc.email ?: "")
        val box = ui.column(input, ui.spacer(10), email)
        box.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(4))
        AlertDialog.Builder(this).setTitle(L10n.tr("Rename account")).setView(box)
            .setNegativeButton(L10n.tr("Cancel"), null)
            .setPositiveButton(L10n.tr("Save")) { _, _ ->
                val n = input.text.toString().trim()
                if (n.isNotEmpty()) {
                    acc.name = n
                    acc.email = email.text.toString().trim().ifEmpty { null }
                    store.saveAccounts()
                }
                show(Screen.Manage)
            }.show()
    }

    private fun deleteAccounts(
        ids: Set<String>, returnTo: Screen = Screen.Manage
    ) {
        for (id in ids) { webViews.purgeAccount(id); accountSkillDrafts.remove(id) }
        webViews.quota.forget(ids)
        store.accounts.removeAll { it.id in ids }
        // Group members are left in place on purpose, like iOS: the engine
        // skips accounts that no longer exist and transcripts keep names.
        manageSelected.removeAll(ids)
        dashboardSelected.removeAll(ids)
        if (store.accounts.isEmpty()) dashboardSelectMode = false
        store.saveAccounts()
        toast("Deleted. Profile data finishes clearing at next app start.")
        show(returnTo)
    }

    // ---- Dedicated proxy (per account; Android route is process-wide) ----

    private fun proxyScreen(id: String): View {
        if (vpn.requested) return ui.page(header("Proxy") { show(proxyReturn) },
            ui.mutedLabel("Disconnect VPN before changing proxies."))
        val acc = store.account(id) ?: return manageScreen()
        val existing = acc.proxy
        var type = existing?.type ?: ProxyType.HTTP

        val col = ui.column()
        col.addView(header("Proxy \u2014 ${acc.name}") { show(proxyReturn) })
        col.addView(ui.spacer(10))
        col.addView(ui.mutedLabel(
            "Only this account uses this proxy \u2014 sign-in, pages and downloads " +
                "included" +
                (if (acc.isMuse) ", quota and group chats too" else "") +
                ". If the proxy is down, this account will not load " +
                "instead of silently using your real IP."))
        col.addView(ui.spacer(8))
        val editorGlobal = GlobalProxyStore.settings(this)
        col.addView(ui.mutedLabel(
            when {
                GlobalProxyStore.hasInvalidStored(this) ->
                    "Blank or off uses the global proxy from Settings \u2014 but " +
                        "the saved global proxy is invalid, so this account " +
                        "will not load until you fix or clear it there. A " +
                        "proxy saved here wins over the global one."
                editorGlobal != null ->
                    "Blank or off uses the global proxy (${editorGlobal.maskedLabel}) " +
                        "from Settings. A proxy saved here wins over the " +
                        "global one for this account only."
                else ->
                    "Blank or off means direct: no global proxy is set in " +
                        "Settings. A proxy saved here applies to this " +
                        "account only."
            }, 13f))
        col.addView(ui.spacer(8))
        col.addView(ui.cardView(ui.mutedLabel(
            "Honest Android limit: Android applies one proxy to the whole app at a time, " +
                "not per account profile. This app switches it to the account in use " +
                "before that account loads or sends, closes pages that were loaded " +
                "under another route (unsent drafts in them are lost), and runs group turns with different proxies one " +
                "at a time so no account ever sends through another's proxy. On iPhone " +
                "and desktop each account truly has its own.", 13f)))
        col.addView(ui.spacer(14))

        val enabledCheck = ui.check(
            "Use a dedicated proxy for this account", existing?.enabled ?: false)
        col.addView(enabledCheck)
        col.addView(ui.spacer(12))

        val typeRow = ui.row()
        lateinit var httpChip: android.widget.Button
        lateinit var socksChip: android.widget.Button
        fun drawTypeChips() {
            httpChip.background = if (type == ProxyType.HTTP) {
                ui.rounded(ui.accent, 20)
            } else ui.rounded(ui.card, 20, ui.line)
            httpChip.setTextColor(
                if (type == ProxyType.HTTP) android.graphics.Color.WHITE else ui.text)
            socksChip.background = if (type == ProxyType.SOCKS5) {
                ui.rounded(ui.accent, 20)
            } else ui.rounded(ui.card, 20, ui.line)
            socksChip.setTextColor(
                if (type == ProxyType.SOCKS5) android.graphics.Color.WHITE else ui.text)
        }
        httpChip = ui.chip("HTTP", type == ProxyType.HTTP) {
            type = ProxyType.HTTP; drawTypeChips()
        }
        socksChip = ui.chip("SOCKS5", type == ProxyType.SOCKS5) {
            type = ProxyType.SOCKS5; drawTypeChips()
        }
        typeRow.addView(httpChip, ui.lp(0, weight = 1f, end = 8))
        typeRow.addView(socksChip, ui.lp(0, weight = 1f))
        col.addView(typeRow)
        col.addView(ui.spacer(6))
        col.addView(ui.mutedLabel(
            "Android note: HTTP and SOCKS5 proxies with a username/password are " +
                "bridged through a local loopback relay inside the app, so both work " +
                "per account. The proxy applies to the account in use and switches " +
                "when you switch accounts.", 12f))
        col.addView(ui.spacer(12))

        val hostInput = ui.input("Host (gate.example.com)", existing?.host ?: "")
        val portInput = ui.input(
            "Port (8080)", existing?.let { it.port.toString() } ?: "")
        portInput.inputType = android.text.InputType.TYPE_CLASS_NUMBER
        val userInput = ui.input("Username (optional)", existing?.username ?: "")
        val passInput = ui.passwordInput(
            if (existing?.hasPassword == true) {
                "Password (saved \u2014 leave blank to keep)"
            } else "Password (optional)")
        col.addView(hostInput); col.addView(ui.spacer(10))
        col.addView(portInput); col.addView(ui.spacer(10))
        col.addView(userInput); col.addView(ui.spacer(10))
        col.addView(passInput)
        col.addView(ui.spacer(6))
        col.addView(ui.mutedLabel(
            "Leave username and password empty if your provider whitelists your IP. " +
                "The password is stored encrypted with a key in this phone's keystore " +
                "\u2014 never in the cookie backup.", 12f))
        col.addView(ui.spacer(16))

        val pasteInput = ui.input("Paste protocol://user:pass@host:port")
        col.addView(pasteInput)
        col.addView(ui.spacer(8))
        val pasteRow = ui.row()
        pasteRow.addView(ui.button("Fill the fields from this") {
            val parsed = ProxyLogic.parse(pasteInput.text.toString())
            if (parsed == null) {
                alert("Proxy address not recognised",
                    "Use protocol://user:pass@host:port (protocol is http or socks5) " +
                        "or host:port:user:pass \u2014 the tutorial shows examples.")
            } else {
                enabledCheck.isChecked = true
                type = parsed.first.type; drawTypeChips()
                hostInput.setText(parsed.first.host)
                portInput.setText(parsed.first.port.toString())
                userInput.setText(parsed.first.username ?: "")
                passInput.setText(parsed.second ?: "")
                pasteInput.setText("")
                toast("Filled in. Test the connection, then Save.")
            }
        }, ui.lp(0, weight = 1f, end = 8))
        pasteRow.addView(ui.button("How do I get a proxy?") {
            proxyTutorialReturn = Screen.Proxy(acc.id)
            show(Screen.ProxyTutorial)
        }, ui.lp(0, weight = 1f))
        col.addView(pasteRow)
        col.addView(ui.spacer(16))

        val testLabel = ui.mutedLabel("", 14f)
        // Validates the fields; null after alerting. [forTest] ignores
        // the on/off switch. Returns settings + effective password.
        fun validated(forTest: Boolean): Pair<AccountProxySettings?, String?>? {
            val host = hostInput.text.toString().trim()
            val portText = portInput.text.toString().trim()
            val username = userInput.text.toString().trim()
            val password = passInput.text.toString()
            if (!enabledCheck.isChecked && !forTest && host.isEmpty() &&
                portText.isEmpty() && username.isEmpty() && password.isEmpty()
            ) {
                return null to null
            }
            val port = portText.toIntOrNull()
            if (port == null) {
                alert("Check the proxy", "The port must be a number between 1 and 65535, like 8080 or 1080.")
                return null
            }
            val problem = ProxyLogic.validate(
                host, port, username.ifEmpty { null })
            if (problem != null) {
                alert("Check the proxy", problem)
                return null
            }
            if (username.isEmpty() && password.isNotEmpty()) {
                alert("Check the proxy",
                    "You typed a password but no username. Fill in both, or clear both " +
                        "if your provider whitelists your IP.")
                return null
            }
            if (username.isNotEmpty() && password.isEmpty() &&
                existing?.hasPassword != true
            ) {
                alert("Check the proxy",
                    "You typed a username but no password. Fill in both, or clear both " +
                        "if your provider whitelists your IP.")
                return null
            }
            val settings = AccountProxySettings(
                enabled = if (forTest) true else enabledCheck.isChecked,
                type = type, host = host, port = port,
                username = username.ifEmpty { null },
                passwordCipher = existing?.passwordCipher)
            val effectivePassword = when {
                password.isNotEmpty() -> password
                username.isNotEmpty() -> ProxyPasswordCrypto.decrypt(existing?.passwordCipher)
                else -> null
            }
            return settings to effectivePassword
        }

        col.addView(ui.button("Test connection") {
            val checked = validated(forTest = true) ?: return@button
            val settings = checked.first ?: return@button
            testLabel.text = L10n.tr("Testing\u2026")
            scope.launch {
                val result = webViews.testProxy(settings, checked.second, acc.homeUrl)
                val exitIp = webViews.checkExitIp(settings, checked.second)
                if (exitIp != null &&
                    settings.effectiveKey == webViews.effectiveProxyKey(acc)) {
                    webViews.rememberExitIp(acc, exitIp)
                }
                var message = "Account proxy \u00b7 $result" +
                    if (exitIp != null) " \u00b7 Exit IP $exitIp"
                    else " \u00b7 Exit IP check failed"
                if (!webViews.proxySupported()) {
                    message +=
                        "\nWarning: this device's WebView does not support proxy " +
                            "override, so the account page cannot use any proxy here."
                }
                testLabel.text = L10n.tr(message)
            }
        }, ui.lp(ui.match))
        col.addView(ui.spacer(8))
        col.addView(ui.button("Check IP") {
            // Blank fields check the effective route: the global
            // proxy when one is set, named as such. Filled fields
            // check this account's proxy as typed.
            val blank = hostInput.text.toString().trim().isEmpty() &&
                portInput.text.toString().trim().isEmpty()
            var settings: AccountProxySettings? = null
            var password: String? = null
            var sourceLabel = "Account proxy"
            if (blank && editorGlobal != null) {
                settings = editorGlobal
                password = ProxyPasswordCrypto.decrypt(editorGlobal.passwordCipher)
                sourceLabel = "Global proxy"
            } else {
                val checked = validated(forTest = true) ?: return@button
                settings = checked.first; password = checked.second
            }
            val target = settings ?: return@button
            testLabel.text = L10n.tr("Checking\u2026")
            scope.launch {
                val exitIp = webViews.checkExitIp(target, password)
                if (exitIp != null &&
                    target.effectiveKey == webViews.effectiveProxyKey(acc)) {
                    webViews.rememberExitIp(acc, exitIp)
                }
                testLabel.text = L10n.tr(
                    if (exitIp != null) {
                        "$sourceLabel \u00b7 Exit IP $exitIp \u00b7 ${target.maskedLabel}"
                    } else {
                        "$sourceLabel \u00b7 Exit IP check failed \u2014 the proxy " +
                            "may be down. Nothing was fetched direct."
                    })
            }
        }, ui.lp(ui.match))
        col.addView(ui.spacer(8))
        col.addView(testLabel)
        col.addView(ui.spacer(16))

        var duplicateProxyConfirmed = false
        lateinit var saveProxyBtn: android.widget.Button
        saveProxyBtn = ui.button("Save", primary = true) {
            if (engine.isRunning) {
                alert("Group round running",
                    "Wait for the group round to finish (or cancel it) before changing " +
                        "a proxy \u2014 Android's proxy is app-wide while it runs.")
                return@button
            }
            val checked = validated(forTest = false) ?: return@button
            val settings = checked.first
            if (!duplicateProxyConfirmed && settings != null && settings.enabled) {
                val duplicates = store.accounts.filter { other ->
                    other.id != acc.id && other.proxy?.enabled == true &&
                        other.proxy?.type == settings.type &&
                        other.proxy?.host?.lowercase() == settings.host.lowercase() &&
                        other.proxy?.port == settings.port &&
                        (other.proxy?.username ?: "") == (settings.username ?: "")
                }
                if (duplicates.isNotEmpty()) {
                    confirm("Share this proxy with another account?",
                        "Account(s) " + duplicates.joinToString(", ") { it.name } +
                            " already use this proxy. Sharing one exit IP can link the accounts.",
                        "Share anyway") {
                        duplicateProxyConfirmed = true
                        saveProxyBtn.performClick()
                    }
                    return@button
                }
            }
            if (settings != null) {
                val typedPassword = passInput.text.toString()
                settings.passwordCipher = when {
                    settings.username.isNullOrEmpty() -> null
                    typedPassword.isNotEmpty() -> {
                        val cipher = ProxyPasswordCrypto.encrypt(typedPassword)
                        if (cipher == null) {
                            alert("Could not save",
                                "The password could not be encrypted with this phone's " +
                                    "keystore, so nothing was changed.")
                            return@button
                        }
                        cipher
                    }
                    else -> existing?.passwordCipher
                }
            }
            acc.proxy = settings
            store.saveAccounts()
            webViews.onProxySaved(acc)
            toast(
                when {
                    settings?.enabled == true ->
                        "Proxy saved. The account reloads under it next time it opens."
                    editorGlobal != null && settings != null ->
                        "Proxy saved but off. This account uses the global proxy from Settings."
                    editorGlobal != null ->
                        "Proxy removed. This account uses the global proxy from Settings."
                    settings != null ->
                        "Proxy saved but off. The account uses your normal connection."
                    else ->
                        "Proxy removed. The account uses your normal connection."
                })
            show(proxyReturn)
        }
        col.addView(saveProxyBtn, ui.lp(ui.match))
        if (existing != null) {
            col.addView(ui.spacer(10))
            col.addView(ui.button("Remove proxy from this account", dangerBtn = true) {
                if (engine.isRunning) {
                    alert("Group round running",
                        "Wait for the group round to finish (or cancel it) before " +
                            "changing a proxy.")
                    return@button
                }
                confirm("Remove this account's proxy?",
                    if (editorGlobal != null) {
                        "The saved password is deleted too, and the account goes " +
                            "back to the global proxy from Settings."
                    } else {
                        "The saved password is deleted too, and the account goes " +
                            "back to your normal connection."
                    },
                    "Remove") {
                    acc.proxy = null
                    store.saveAccounts()
                    webViews.onProxySaved(acc)
                    toast(
                        if (editorGlobal != null) {
                            "Proxy removed. This account uses the global proxy from Settings."
                        } else "Proxy removed.")
                    show(proxyReturn)
                }
            }, ui.lp(ui.match))
        }
        col.addView(ui.spacer(10))
        col.addView(ui.mutedLabel(
            "Saving closes this account's open page; it loads through the new route next " +
                "time you open it. The login itself is kept.", 12f))

        val page = ui.column(col)
        page.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(32))
        return ui.scroll(page)
    }

    // ---- Backup / files ----

    /** Plain JSON export; [accounts] defaults to all (Settings),
     *  select mode passes only the selected accounts. */
    private fun exportBackup(accounts: List<MuseAccount> = store.accounts) {
        if (accounts.isEmpty()) { toast("No accounts to export yet."); return }
        var live = 0
        for (acc in accounts) if (webViews.syncMirror(acc.id)) live++
        pendingExport = CookieLogic.exportBackup(accounts)
        val stamp = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        pendingExportName = "switchshelf-cookies-$stamp.json"
        pendingExportMime = "application/json"
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = pendingExportMime
            putExtra(Intent.EXTRA_TITLE, pendingExportName)
        }
        toast(if (live > 0) "Read live cookies for $live account(s)."
              else "WebView gave no live cookies; exporting the saved mirror.")
        try { startActivityForResult(intent, REQ_EXPORT_FILE) }
        catch (e: Exception) { toast("No file picker on this device.") }
    }

    private fun pickImportFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try { startActivityForResult(intent, REQ_IMPORT_FILE) }
        catch (e: Exception) { toast("No file picker on this device.") }
    }

    private fun handleImportedText(text: String) {
        val trimmed = text.trim()
        if (EncryptedBackup.isEnvelope(trimmed)) {
            importEncryptedDialog(trimmed)
            return
        }
        if (trimmed.startsWith("{")) {
            val result = CookieLogic.importBackup(trimmed, store.accounts)
            if (!result.valid) {
                alert("Not a backup file",
                    "That JSON has no accounts list. A SwitchShelf or Muse Switcher plain backup, an encrypted .musebackup, or one account's cookies works here.")
                return
            }
            store.accounts.addAll(result.added); store.saveAccounts()
            scope.launch {
                var accepted = 0; var expired = 0; var rejected = 0
                for (acc in result.added) {
                    val r = webViews.importCookies(acc.id, acc.cookies)
                    accepted += r.accepted; expired += r.expired.size; rejected += r.rejected.size
                }
                alert("Backup imported",
                    "${result.added.size} account(s) added, ${result.skipped} duplicate(s) skipped. " +
                        "$accepted cookies accepted, $expired already expired, $rejected rejected by WebView.")
                show(Screen.Dashboard)
            }
            return
        }
        val cookies = CookieLogic.parseCookieInput(trimmed)
        if (cookies.isEmpty()) {
            alert("No cookies found", "That file did not contain cookies in JSON, Netscape, or raw header form.")
            return
        }
        // No picker on this path: guess the service from the cookie
        // domains (Muse when nothing matches, the old behaviour) and
        // say which service the account will be created as.
        val serviceId = CookieLogic.inferServiceId(cookies)
        val preset = ServiceCatalog.preset(serviceId)
        val input = ui.input("Account name")
        val box = ui.column(input)
        box.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(4))
        AlertDialog.Builder(this).setTitle(L10n.tr("Name this account"))
            .setMessage(L10n.tr(
                "${cookies.size} cookies found in the file. " +
                    "Service: ${preset.label} (${preset.homeHost})."))
            .setView(box)
            .setNegativeButton(L10n.tr("Cancel"), null)
            .setPositiveButton(L10n.tr("Import")) { _, _ ->
                val n = input.text.toString().trim()
                if (n.isEmpty() || store.accounts.any {
                        it.preset.id == serviceId && it.name.equals(n, true)
                    }) {
                    toast("That name is empty or already used for this service.")
                } else createImportedAccount(
                    n, null, cookies, null to null, serviceId, preset.homeUrl)
            }.show()
    }

    private fun openWebFileChooser(
        callback: ValueCallback<Array<Uri>>,
        params: WebChromeClient.FileChooserParams
    ): Boolean {
        webFileCallback?.onReceiveValue(null)
        webFileCallback = callback
        return try {
            startActivityForResult(params.createIntent(), REQ_WEB_FILE); true
        } catch (e: Exception) {
            webFileCallback = null; false
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_IMPORT_FILE -> {
                val uri = data?.data ?: return
                if (resultCode != RESULT_OK) return
                val text = try {
                    contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                } catch (e: Exception) { null }
                if (text.isNullOrEmpty()) toast("That file could not be read.") else handleImportedText(text)
            }
            REQ_EXPORT_FILE -> {
                val uri = data?.data; val text = pendingExport
                pendingExport = null
                if (resultCode != RESULT_OK || uri == null || text == null) return
                try {
                    contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                    toast(if (pendingExportName.endsWith(".musebackup"))
                        "Encrypted backup saved. Keep the password safe — without it the file cannot be opened."
                    else "Backup saved. Keep it like a password, delete copies you do not need.")
                } catch (e: Exception) { toast("The backup could not be written.") }
            }
            REQ_VPN_PERMISSION -> {
                if (resultCode == RESULT_OK) beginVpnConnect()
                else { vpn.permissionDenied(); toast("VPN permission denied.") }
            }
            REQ_VPN_IMPORT -> {
                if (resultCode != RESULT_OK) return
                val uri = data?.data ?: return
                scope.launch {
                    val raw = withContext(Dispatchers.IO) {
                        try {
                            val conf = contentResolver.openInputStream(uri)?.use {
                                SkillRegistry.readUtf8(it, VpnController.MAX_CONFIG_BYTES)
                            } ?: return@withContext null
                            vpn.validate(conf)
                            conf
                        } catch (_: Exception) { null }
                    }
                    if (raw == null) toast("Invalid or unsupported WireGuard configuration.")
                    else if (screen == Screen.Vpn) reviewVpnProfile(raw)
                }
            }
            REQ_SKILL_IMPORT -> {
                if (resultCode != RESULT_OK) return
                val uri = data?.data ?: return
                scope.launch {
                    val parsed = withContext(Dispatchers.IO) {
                        try {
                            val markdown = contentResolver.openInputStream(uri)?.use {
                                SkillRegistry.readUtf8(it, SkillRegistry.MAX_IMPORT_BYTES)
                            } ?: return@withContext null
                            SkillRegistry.parseMarkdown(markdown)
                        } catch (_: Exception) { null }
                    }
                    if (parsed == null) toast("Invalid or oversized skill file.")
                    else if (screen == Screen.Skills) editLocalSkill(null, parsed)
                }
            }
            REQ_SKILL_EXPORT -> {
                val text = pendingSkillExport; pendingSkillExport = null
                val uri = data?.data
                if (resultCode != RESULT_OK || uri == null || text == null) return
                scope.launch {
                    val ok = withContext(Dispatchers.IO) {
                        try {
                            contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray(Charsets.UTF_8)); true } ?: false
                        } catch (_: Exception) { false }
                    }
                    toast(if (ok) "Skill exported." else "Skill could not be exported.")
                }
            }
            REQ_GROUP_PHOTO -> {
                if (resultCode != RESULT_OK) return
                val uris = mutableListOf<Uri>()
                data?.clipData?.let { clip ->
                    for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { uris.add(it) }
                }
                if (uris.isEmpty()) data?.data?.let { uris.add(it) }
                var added = 0
                for (uri in uris.take(4)) {
                    loadGroupPhoto(uri)?.let {
                        if (pendingAttachments.size < 4) { pendingAttachments.add(it); added++ }
                    }
                }
                if (added > 0) toast("$added photo(s) attached")
                (screen as? Screen.Thread)?.let { updateThread(it.groupId) }
            }
            REQ_WEB_FILE -> {
                val callback = webFileCallback; webFileCallback = null
                // Upstream df3a147: some pickers (multi-image / drag-drop
                // style selection) return the chosen images ONLY in
                // ClipData — parseResult/data.data miss them and the
                // upload silently got nothing. Fork hardening on top:
                // ClipData items can carry text (uri == null) and an
                // empty ClipData must fall back to data.data, then to
                // null (cancelled) — never an empty array, which leaves
                // the page's file input stuck.
                val clipUris = data?.clipData?.let { clip ->
                    (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
                }.orEmpty()
                val uris = when {
                    resultCode != RESULT_OK -> null
                    clipUris.isNotEmpty() -> clipUris.toTypedArray()
                    data?.data != null -> arrayOf(data.data!!)
                    else -> null
                }
                callback?.onReceiveValue(uris)
            }
        }
    }

    // ---- Cookie tutorial (iOS text, phone wording adapted to Android) ----

    private fun tutorialScreen(): View {
        val col = ui.column()
        fun section(title: String) {
            col.addView(ui.spacer(20)); col.addView(ui.label(L10n.tr(title), 17f, ui.text, true)); col.addView(ui.spacer(8))
        }
        fun step(n: Int, s: String) { col.addView(ui.label("$n.  ${L10n.tr(s)}", 14f)); col.addView(ui.spacer(8)) }
        fun bullet(s: String) { col.addView(ui.label("•  ${L10n.tr(s)}", 14f)); col.addView(ui.spacer(6)) }
        fun note(s: String) {
            col.addView(ui.cardView(ui.label(L10n.tr(s), 13f, ui.muted))); col.addView(ui.spacer(8))
        }
        col.addView(header("How to get cookies") { show(Screen.AddAccount) })
        col.addView(ui.spacer(10))
        col.addView(ui.mutedLabel("Cookies are what keep you logged in. Copy them from a place where the account already works, paste them here once, and this phone is logged in too. Signing in directly in the app also works and needs none of this."))

        section("Easiest: from SwitchShelf on your Mac")
        step(1, "Open SwitchShelf on your Mac. Click the account you want, so it opens and its card expands. Check that it is logged in — you can see its chats or feed.")
        step(2, "On that account's card, click the small cookie icon in the bottom row. When you hover over it, it says “Copy Cookie (Netscape)”. The cookies are now copied — you will not see them yet.")
        step(3, "Get the copy to your phone in a way only you control: paste it into a text file and move that file to your own phone (USB, or your own private storage), then open it and copy everything. Do not send cookies through chats or websites.")
        step(4, "Back here: type a name for the account, tap the “Paste cookies” box, and paste. Long lines of gibberish are normal. Do not edit or shorten them.")
        step(5, "Tap “Import cookies”. The account is added and opened.")
        note("The cookie icon only shows on the account that is currently open, so always click the right account first.")

        section("All accounts at once: the backup file")
        step(1, "In SwitchShelf on your Mac, click the cloud icon at the top (“Encrypted backup & WebDAV sync”).")
        step(2, "Find “Plain cookies backup (JSON)” and click “Export all cookies”. Save the file.")
        step(3, "Move that file to your own phone.")
        step(4, "Back here, tap “Choose a file…” and pick it. Every account in the file is added, and accounts you already have are skipped.")
        note("Do not paste a backup file into the text box — always use “Choose a file…”. Note: the encrypted .musebackup file also works here — use “Choose a file…” and enter its password. The plain JSON file is unprotected, so treat it like a password and delete it when you are done.")

        section("From a desktop browser")
        step(1, "On your computer, open the service site (for example muse.ai or chatgpt.com) in your browser and log in. Check that your chats or feed load. Make sure it is the account you want.")
        step(2, "Install a cookie exporter extension, for example Cookie Editor. Only get it from your browser's official extension store.")
        step(3, "Keep the service tab open and in front, then open the extension. Export or copy ALL cookies for this site, as JSON.")
        step(4, "Move the text or file to your own phone, then paste it into the “Paste cookies” box here — or, if it is a .json file, use “Choose a file…”.")
        step(5, "Type a name and tap “Import cookies”.")
        note("Export while you are on the service site, not on another site. One browser profile holds one account per service, so repeat this per account. In SwitchShelf, pick the same service before pasting.")

        section("What the paste box accepts")
        bullet("A JSON array — text that starts with [ — like a browser extension export.")
        bullet("Netscape cookies.txt — lines separated by tabs. This is what the Mac app's cookie icon copies.")
        bullet("A raw cookie header, like name=value; name2=value2. This works, but it leaves out details, so JSON or Netscape is better.")

        section("If it still asks you to log in")
        bullet("The cookies were expired or cut off in the middle — copy fresh ones, or just sign in once in this app.")
        bullet("The cookies came from a different account or browser profile. On the Mac, click the right account before the cookie icon.")
        bullet("The import report tells you how many cookies were accepted, expired, or rejected — if the login cookie expired, fresh cookies are the only fix.")
        note("Important: cookies are your login. Anyone who has them can enter your account without a password, so never send them to anyone and never paste them into a website or chat.")

        // Indonesian summary for English mode; in Indonesian mode
        // the full tutorial above is already translated.
        if (!L10n.isIndonesian) {
            section("Ringkasan (Bahasa Indonesia)")
            step(1, "Paling gampang dari SwitchShelf di Mac: klik akun yang mau dipindah sampai kartunya terbuka dan pastikan sudah login, lalu klik ikon cookie kecil di kartu itu (“Copy Cookie (Netscape)”). Cookies langsung ter-copy.")
            step(2, "Pindahkan ke HP sendiri lewat cara yang cuma kamu yang pegang — file teks via USB atau penyimpanan pribadi sendiri. Jangan lewat chat atau website.")
            step(3, "Di app ini: isi nama, paste ke kotak “Paste cookies” tanpa diedit, lalu tap “Import cookies”. Teks panjang kayak acak-acakan itu normal.")
            bullet("Semua akun sekaligus: di Mac klik ikon awan di atas, cari “Plain cookies backup (JSON)”, klik “Export all cookies”, pindahkan file .json-nya ke HP, lalu di sini pakai “Choose a file…” — jangan di-paste ke kotak teks.")
            bullet("Dari browser: login dulu di situs layanannya (misalnya muse.ai atau chatgpt.com), lalu pakai ekstensi cookie exporter (misalnya Cookie Editor) untuk ekspor SEMUA cookie situs itu sebagai JSON, baru paste di sini setelah memilih layanan yang sama.")
            bullet("Kalau tetap diminta login, cookies-nya sudah kedaluwarsa atau kepotong — login sekali di app ini, atau copy ulang yang masih segar.")
            note("Penting: cookies itu sama dengan login kamu. Siapa pun yang punya bisa masuk akunmu tanpa password, jadi jangan kirim ke siapa pun dan jangan paste ke website atau chat.")
        }

        val page = ui.column(col)
        page.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(32))
        return ui.scroll(page)
    }

    // ---- Proxy tutorial (iOS text, Android limits stated honestly) ----

    private fun proxyTutorialScreen(): View {
        val col = ui.column()
        fun section(title: String) {
            col.addView(ui.spacer(20)); col.addView(ui.label(L10n.tr(title), 17f, ui.text, true)); col.addView(ui.spacer(8))
        }
        fun step(n: Int, s: String) { col.addView(ui.label("$n.  ${L10n.tr(s)}", 14f)); col.addView(ui.spacer(8)) }
        fun bullet(s: String) { col.addView(ui.label("\u2022  ${L10n.tr(s)}", 14f)); col.addView(ui.spacer(6)) }
        fun note(s: String) {
            col.addView(ui.cardView(ui.label(L10n.tr(s), 13f, ui.muted))); col.addView(ui.spacer(8))
        }
        col.addView(header("How to get a proxy") { show(proxyTutorialReturn) })
        col.addView(ui.spacer(10))
        col.addView(ui.mutedLabel(
            "A dedicated proxy is a go-between server for one account: that account's " +
                "traffic leaves through the proxy's address (its IP) instead of your " +
                "phone's, like the account is sitting in another city or country. Give " +
                "each account its own proxy and they no longer share one IP. Accounts " +
                "without a proxy keep using your normal connection."))
        col.addView(ui.spacer(10))
        note("Never use a free proxy for a logged-in account. Whoever runs it can see " +
            "which sites the account connects to and when, a dishonest one can tamper " +
            "with unencrypted traffic or harvest sessions, and free IPs are shared by " +
            "thousands of strangers so they are usually already flagged, slow, or banned.")

        section("Buying one (residential is the usual choice)")
        step(1, "Pick a proxy provider and a plan. For logged-in accounts most people buy residential proxies \u2014 addresses that look like normal home internet \u2014 ideally static (the same IP every day) rather than rotating, so the account's location does not jump around.")
        step(2, "Choose the country or city you want the account to appear from, and how many proxies you need \u2014 one per account you want to separate.")
        step(3, "The provider gives you a host, a port, and usually a username and password, often as one line:")
        bullet("http://user:pass@gate.example.com:8080")
        bullet("socks5://user:pass@gate.example.com:1080")
        bullet("gate.example.com:8080:user:pass")
        step(4, "On Android, HTTP and SOCKS5 proxies with a username/password both work: the app bridges them through a local loopback relay, per account.")
        note("Some providers authenticate by IP whitelist instead of a password: you register your own IP with them and leave username and password empty here. That breaks when your IP changes (mobile data changes it often), so username + password over HTTP is easier on a phone.")

        section("Putting it on an account")
        step(1, "Tap Manage on the dashboard, then Proxy on the account's row. You can also paste a proxy address while adding a new account, so even the first sign-in uses it.")
        step(2, "Paste the whole line from your provider into the paste box and tap \u201cFill the fields from this\u201d. Check the filled host, port, type and username look right.")
        step(3, "Tap \u201cTest connection\u201d. \u201cProxy reachable\u201d with a time in ms means the address and password work. Anything else, fix the fields before saving.")
        step(4, "Make sure the switch at the top is ticked, then Save. The account's card now shows a \u201cDedicated proxy\u201d badge with the endpoint.")
        step(5, "Open the account. Its page reloads once so everything \u2014 sign-in, pages, downloads (and quota/group chats for Muse) \u2014 goes through the proxy from then on. Your login is kept.")
        note("The password is stored encrypted with a key in this phone's keystore. It is not in the cookie backup file, so after moving accounts to another device you type the proxy password there once more.")

        section("The Android limit, honestly")
        bullet("Android applies one proxy to the whole app at a time; there is no per-account-profile proxy like on iPhone or desktop.")
        bullet("This app switches the proxy to the account in use before that account loads or sends, and reloads a page that was loaded under another route \u2014 so switching accounts with different proxies can take a reload.")
        bullet("Group chats still work: members whose proxies differ take their turns one at a time (the rest show Queued) so nobody sends through another account's proxy. Members on the same proxy, or all direct, still run in parallel.")
        bullet("While a group round runs, opening an account on a different route waits until the round finishes.")

        section("If something goes wrong")
        bullet("Test says \u201cProxy unavailable\u201d: the host, port, username or password is wrong, the plan expired, or the provider only allows whitelisted IPs. Copy the line again exactly and check the type matches the port.")
        bullet("The account page will not load at all: the app refuses to fall back to your real IP when the proxy is down, by design. Fix the proxy, or untick its switch to use your normal connection.")
        bullet("SOCKS5 with a password tests OK but the page fails: that is the Android WebView limit above. Switch to the provider's HTTP host/port.")
        bullet("It asks you to sign in again: a new IP can look like a new location, so one fresh sign-in or security check is normal. Avoid switching one account between many IPs.")
        bullet("Everything is slow: pick a proxy city closer to you, or static residential instead of rotating. The test button's ms number compares quickly.")

        // Indonesian summary for English mode; in Indonesian mode
        // the full tutorial above is already translated.
        if (!L10n.isIndonesian) {
            section("Ringkasan (Bahasa Indonesia)")
            step(1, "Proxy itu server perantara buat satu akun: trafik akun itu keluar lewat IP proxy, bukan IP HP kamu. Tiap akun bisa punya proxy sendiri, jadi IP-nya nggak campur.")
            step(2, "Beli di provider proxy, biasanya yang residential dan static (IP tetap), pilih negara/kota dan jumlahnya sesuai akun yang mau dipisah.")
            step(3, "Provider ngasih host, port, username, password \u2014 sering dalam satu baris kayak http://user:pass@gate.example.com:8080 atau gate.example.com:8080:user:pass. Di Android pilih endpoint HTTP kalau pakai password; SOCKS5 ber-password nggak bisa dikirim WebView Android.")
            step(4, "Di app: Manage \u2192 Proxy di baris akun, paste baris itu, tap \u201cFill the fields from this\u201d, lalu \u201cTest connection\u201d. Kalau \u201cProxy reachable\u201d, tap Save.")
            step(5, "Buka akunnya, halamannya reload sekali, setelah itu semua trafik akun itu lewat proxy. Login tetap aman.")
            bullet("Jangan pakai proxy gratis buat akun yang sudah login: yang punya proxy bisa lihat kamu connect ke mana, IP-nya dipakai ribuan orang dan biasanya sudah kena flag/banned.")
            bullet("Limit Android: proxy berlaku buat seluruh app, jadi app ini ganti proxy mengikuti akun yang lagi dipakai, dan group chat yang proxynya beda-beda jalan gantian (Queued), bukan barengan \u2014 biar nggak ada akun yang nyasar lewat proxy akun lain.")
            note("Kalau proxy mati, akunnya sengaja tidak bisa load daripada diam-diam pakai IP asli kamu. Perbaiki proxynya, atau matikan switch-nya buat balik ke koneksi biasa.")
        }

        val page = ui.column(col)
        page.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(32))
        return ui.scroll(page)
    }

    // ---- Group chats ----

    private fun groupsScreen(): View {
        val col = ui.column()
        col.addView(tabHeader("Sessions"))
        col.addView(ui.spacer(16))
        col.addView(ui.label("Group chats", 17f, ui.text, semibold = true))
        col.addView(ui.spacer(8))
        col.addView(ui.mutedLabel("Group chats work with Muse accounts only. One prompt to several Muse accounts, answers side by side. Prompts go into each account's chat that is already open, like the Mac app — a group does not start new muse.ai chats. At most ${GroupEngine.MAX_CONCURRENT} accounts run at once; the rest queue."))
        col.addView(ui.spacer(8))
        col.addView(ui.mutedLabel("Mention @all for everyone, @Name for one member, or @Muse to let the app pick the account with the most quota left."))
        col.addView(ui.spacer(14))
        col.addView(ui.button("+ New group", primary = true) {
            if (store.accounts.none { it.isMuse }) {
                toast("Add at least one Muse account first. Group chats are Muse-only.")
            } else show(Screen.GroupSettings(null))
        })
        col.addView(ui.spacer(16))
        if (store.groups.isEmpty()) col.addView(ui.mutedLabel("No groups yet."))
        for (group in store.groups) {
            val inner = ui.column()
            val r = ui.row()
            r.addView(ui.label(group.name.ifEmpty { "Group" }, 17f, ui.text, true,
                translate = group.name.isEmpty()), ui.lp(0, weight = 1f))
            r.addView(ui.chip(group.workflowMode.label, false) { show(Screen.Thread(group.id)) })
            inner.addView(r)
            inner.addView(ui.spacer(6))
            val names = group.members.mapNotNull {
                store.account(it.accountId)?.takeIf { acc -> acc.isMuse }?.name
            }
            inner.addView(ui.mutedLabel(
                "${names.size} member(s)" + if (names.isNotEmpty()) ": " + names.joinToString(", ") else ""))
            inner.addView(ui.mutedLabel("${group.messages.size} message(s)" +
                if (engine.runningGroupId == group.id) " · round running…" else "", 12f))
            col.addView(ui.cardView(inner) { show(Screen.Thread(group.id)) })
            col.addView(ui.spacer(12))
        }
        val page = ui.column(col)
        page.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(32))
        return ui.scroll(page)
    }

    private fun threadScreen(groupId: String): View {
        val group = store.group(groupId) ?: return groupsScreen()
        if (chipGroupId != groupId) {
            chipGroupId = groupId; chipTargets.clear(); chipAuto = false
            // Attachments and quotes are not shared across groups.
            pendingAttachments.clear()
            quoteMessage = null
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(ui.bg)
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(ui.card); setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8))
        }
        bar.addView(ui.button("‹") { show(Screen.Groups) }, ui.lp(ui.wrap, end = 8))
        val titles = ui.column()
        titles.addView(ui.label(group.name.ifEmpty { "Group" }, 17f, ui.text, true,
            translate = group.name.isEmpty()))
        titles.addView(ui.mutedLabel(
            "${group.workflowMode.label} · ${group.members.count { store.account(it.accountId)?.isMuse == true }} members · max ${GroupEngine.MAX_CONCURRENT} at once", 11f))
        bar.addView(titles, ui.lp(0, weight = 1f))
        bar.addView(ui.button("Share") { shareGroupMenu(groupId) }, ui.lp(ui.wrap, end = 6))
        bar.addView(ui.button("Settings") { show(Screen.GroupSettings(groupId)) }, ui.lp(ui.wrap))
        col.addView(bar)

        val messages = ui.column()
        messages.setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(14))
        threadMessages = messages
        val scroll = ScrollView(this).apply { addView(messages); isFillViewport = true }
        threadScroll = scroll
        col.addView(scroll, LinearLayout.LayoutParams(ui.match, 0, 1f))

        val extras = ui.column()
        extras.setPadding(ui.dp(12), ui.dp(4), ui.dp(12), ui.dp(2))
        threadExtras = extras
        col.addView(extras)

        val chips = ui.row()
        threadChips = chips
        val chipScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(2))
            addView(chips)
        }
        col.addView(chipScroll)

        val composer = ui.input("Message…  @all, @name, or @Muse", groupDrafts[groupId].orEmpty(),
            multiline = true, minLines = 2)
        threadComposer = composer
        val inputRow = ui.row()
        inputRow.setPadding(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(4))
        inputRow.addView(ui.button("@") { mentionPicker(groupId) }, ui.lp(ui.wrap, end = 8))
        inputRow.addView(composer, ui.lp(0, weight = 1f))
        col.addView(inputRow)
        col.addView(ui.button("/ Skills") {
            chooseSkill(groupId = groupId) { skill ->
                if ((screen as? Screen.Thread)?.groupId == groupId) {
                    val separator = if (composer.text.isNotEmpty()) "\n\n" else ""
                    if (composer.text.length + separator.length + skill.content.length <= 64 * 1024)
                        composer.append(separator + skill.content)
                    else toast("Draft is too large.")
                }
            }
        })

        val actions = ui.row()
        actions.setPadding(ui.dp(12), ui.dp(4), ui.dp(12), ui.dp(14))
        threadActions = actions
        col.addView(actions)

        updateThread(groupId, scrollToBottom = true)
        return col
    }

    private fun updateThread(groupId: String, scrollToBottom: Boolean = false) {
        val group = store.group(groupId) ?: return
        val messages = threadMessages ?: return
        messages.removeAllViews()
        if (group.messages.isEmpty()) {
            messages.addView(ui.mutedLabel(
                "No rounds yet. Write a prompt below. No mention sends to everyone; @name picks members, @Muse picks the account with the healthiest quota."))
        }
        var visible = group.messages.toList()
        if (groupCompareView) {
            val lastUser = visible.indexOfLast { it.isUser }
            if (lastUser >= 0) visible = visible.drop(lastUser + 1).filter { !it.isUser }
        }
        val query = groupSearchText.trim().lowercase()
        if (query.isNotEmpty()) {
            visible = visible.filter {
                it.content.lowercase().contains(query) ||
                    it.senderName.lowercase().contains(query)
            }
        }
        for (m in visible) {
            messages.addView(messageView(groupId, m))
            messages.addView(ui.spacer(10))
        }
        // Chips: targets used only when the text names nobody (iOS rule).
        threadChips?.let { chips ->
            chips.removeAllViews()
            chips.addView(ui.chip("@Muse auto", chipAuto) {
                chipAuto = !chipAuto; if (chipAuto) chipTargets.clear(); updateThread(groupId)
            }, ui.lp(ui.wrap, end = 6))
            for (member in group.members) {
                val acc = store.account(member.accountId)
                    ?.takeIf { it.isMuse } ?: continue
                chips.addView(ui.chip(acc.name, acc.id in chipTargets, translate = false) {
                    if (acc.id in chipTargets) chipTargets.remove(acc.id) else chipTargets.add(acc.id)
                    chipAuto = false; updateThread(groupId)
                }, ui.lp(ui.wrap, end = 6))
            }
        }
        threadExtras?.let { extras ->
            extras.removeAllViews()
            quoteMessage?.let { q ->
                val row = ui.row()
                row.addView(ui.mutedLabel(
                    "Replying to ${q.senderName}: " + q.content.take(120), 12f,
                    translate = false), ui.lp(0, weight = 1f))
                row.addView(ui.button("✕") {
                    quoteMessage = null; updateThread(groupId)
                }, ui.lp(ui.wrap))
                extras.addView(row)
            }
            if (pendingAttachments.isNotEmpty()) {
                val row = ui.row()
                row.addView(ui.mutedLabel(
                    "${pendingAttachments.size} photo(s) attached", 12f),
                    ui.lp(0, weight = 1f))
                row.addView(ui.button("Clear") {
                    pendingAttachments.clear(); updateThread(groupId)
                }, ui.lp(ui.wrap))
                extras.addView(row)
            }
            val searchRow = ui.row()
            val searchInput = ui.input("Search messages", groupSearchText)
            searchRow.addView(searchInput, ui.lp(0, weight = 1f, end = 8))
            searchRow.addView(ui.button("Search") {
                groupSearchText = searchInput.text.toString(); updateThread(groupId)
            }, ui.lp(ui.wrap, end = 6))
            searchRow.addView(ui.chip(
                if (groupCompareView) "List view" else "Compare view", groupCompareView) {
                groupCompareView = !groupCompareView; updateThread(groupId)
            }, ui.lp(ui.wrap))
            extras.addView(searchRow)
            extras.addView(ui.spacer(6))
            val toolRow = ui.row()
            toolRow.addView(ui.chip("Photo", false) { pickGroupPhoto() },
                ui.lp(ui.wrap, end = 6))
            for (rounds in 1..3) {
                toolRow.addView(ui.chip(
                    if (rounds == 1) "1 round" else "$rounds rounds",
                    discussionRounds == rounds) {
                    discussionRounds = rounds; updateThread(groupId)
                }, ui.lp(ui.wrap, end = 6))
            }
            if (discussionRounds > 1) {
                toolRow.addView(ui.mutedLabel("Quota multiplies.", 11f), ui.lp(ui.wrap))
            }
            extras.addView(toolRow)
        }
        threadActions?.let { actions ->
            actions.removeAllViews()
            if (engine.isRunning) {
                actions.addView(ui.button("Stop", dangerBtn = true) { engine.cancel() },
                    ui.lp(0, weight = 1f))
            } else {
                actions.addView(ui.button("Send", primary = true) {
                    if (vpn.requested && (!vpn.networkAllowed || vpnProxyConflict())) {
                        toast("VPN must be verified before opening account pages.")
                        return@button
                    }
                    val text = threadComposer?.text?.toString() ?: ""
                    val refusal = engine.send(
                        groupId, text, chipTargets.toList(), chipAuto,
                        discussionRounds = if (group.workflowMode ==
                            GroupWorkflowMode.A2A_RELAY) 1 else discussionRounds,
                        quote = quoteMessage,
                        attachments = pendingAttachments.toList())
                    if (refusal != null) alert("Not sent", refusal)
                    else {
                        threadComposer?.setText("")
                        groupDrafts.remove(groupId)
                        quoteMessage = null
                        pendingAttachments.clear()
                        updateThread(groupId, scrollToBottom = true)
                    }
                }, ui.lp(0, weight = 1f))
            }
        }
        if (scrollToBottom || engine.isRunning) {
            threadScroll?.post { threadScroll?.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun messageView(groupId: String, m: GroupChatMessage): View {
        val inner = ui.column()
        val r = ui.row()
        if (m.isUser) {
            r.addView(ui.label("Me", 14f, ui.accent, true), ui.lp(0, weight = 1f))
        } else {
            r.addView(ui.avatar(m.senderName, m.colorHex ?: "#2462EA", 30))
            var head = "  " + m.senderName
            m.stageLabel?.let { head += " · " + L10n.tr(it) }
            if (m.autoRouted) head += " · @Muse"
            r.addView(ui.label(head, 14f, ui.text, true, translate = false), ui.lp(0, weight = 1f))
            val statusColor = when (m.status) {
                GroupChatStatus.DONE -> ui.muted
                GroupChatStatus.FAILED, GroupChatStatus.NEEDS_LOGIN,
                GroupChatStatus.TIMED_OUT -> ui.danger
                else -> ui.accent
            }
            r.addView(ui.label(m.status.label, 12f, statusColor, true))
        }
        inner.addView(r)
        m.quoteSnippet?.takeIf { it.isNotEmpty() }?.let { quote ->
            inner.addView(ui.spacer(6))
            inner.addView(ui.mutedLabel(
                "Replying to ${m.quoteSenderName ?: ""}: " + quote.take(200), 12f,
                translate = false))
        }
        if (m.attachments.isNotEmpty()) {
            inner.addView(ui.spacer(6))
            inner.addView(ui.mutedLabel("${m.attachments.size} photo(s)", 12f))
        }
        val progress = engine.progressByMessage[m.id]
        if (m.content.isNotEmpty()) {
            inner.addView(ui.spacer(6))
            inner.addView(richTextView(m.content))
        } else if (!m.isUser && !m.status.isTerminal) {
            inner.addView(ui.spacer(6))
            inner.addView(ui.mutedLabel(progress ?: when (m.status) {
                GroupChatStatus.QUEUED -> "Queued — starts when a slot frees up."
                else -> "Working…"
            }, 13f))
        }
        m.error?.let {
            inner.addView(ui.spacer(6))
            inner.addView(ui.label(it, 13f, ui.danger))
        }
        val card = ui.cardView(inner)
        card.setOnLongClickListener { messageMenu(groupId, m); true }
        if (!m.isUser && m.status in listOf(
                GroupChatStatus.FAILED, GroupChatStatus.NEEDS_LOGIN, GroupChatStatus.TIMED_OUT,
                GroupChatStatus.STOPPED)
        ) {
            val wrapCol = ui.column()
            wrapCol.addView(card)
            wrapCol.addView(ui.spacer(6))
            val r2 = ui.row()
            r2.addView(ui.button("Retry") {
                engine.retry(groupId, m.id)?.let { alert("Not retried", it) }
            }, ui.lp(0, weight = 1f, end = 8))
            r2.addView(ui.button("Open account") {
                m.accountId?.let { if (store.account(it) != null) show(Screen.Account(it)) }
            }, ui.lp(0, weight = 1f))
            wrapCol.addView(r2)
            return wrapCol
        }
        return card
    }

    private fun messageMenu(groupId: String, m: GroupChatMessage) {
        val options = mutableListOf("Copy text", "Quote")
        if (!m.isUser && m.content.isNotEmpty() && m.id !in adoptedGroupMsgIds) {
            options.add("Adopt")
        }
        if (!m.isUser && store.account(m.accountId) != null) options.add("Continue in account")
        if (!m.isUser && m.status in listOf(
                GroupChatStatus.FAILED, GroupChatStatus.NEEDS_LOGIN, GroupChatStatus.TIMED_OUT,
                GroupChatStatus.STOPPED)
        ) options.add("Retry")
        AlertDialog.Builder(this)
            .setTitle(m.senderName.ifEmpty { L10n.tr("Message") })
            .setItems(options.map { L10n.tr(it) }.toTypedArray()) { _, which ->
                when (options[which]) {
                    "Copy text" -> {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("SwitchShelf", m.content))
                        toast("Copied.")
                    }
                    "Quote" -> {
                        quoteMessage = m
                        updateThread(groupId)
                        threadComposer?.requestFocus()
                    }
                    "Adopt" -> {
                        val group = store.group(groupId)
                        if (group != null) {
                            adoptedGroupMsgIds.add(m.id)
                            val snippet = "[Adopted baseline \u00b7 ${m.senderName}] " +
                                m.content.take(1200)
                            group.sharedContext =
                                (group.sharedContext.trim() + "\n\n" + snippet)
                                    .trim().take(8000)
                            store.saveGroups()
                            engine.invalidateKnowledge(groupId)
                            toast("Adopted as next-round baseline.")
                            updateThread(groupId)
                        }
                    }
                    "Continue in account" -> m.accountId?.let { show(Screen.Account(it)) }
                    "Retry" -> engine.retry(groupId, m.id)?.let { alert("Not retried", it) }
                }
            }.show()
    }

    private fun richTextView(text: String): View {
        val col = ui.column()
        var rest = text
        while (true) {
            val open = rest.indexOf("```mermaid")
            if (open < 0) break
            val before = rest.substring(0, open)
            if (before.isNotBlank()) {
                col.addView(ui.label(before.trim(), 14f, translate = false)
                    .apply { setTextIsSelectable(true) })
                col.addView(ui.spacer(8))
            }
            val afterOpen = rest.substring(open + "```mermaid".length)
            val close = afterOpen.indexOf("```")
            val source = (if (close >= 0) afterOpen.substring(0, close) else afterOpen).trim()
            col.addView(mermaidView(source))
            col.addView(ui.spacer(8))
            rest = if (close >= 0) afterOpen.substring(close + 3) else ""
        }
        if (rest.isNotBlank()) {
            col.addView(ui.label(rest.trim(), 14f, translate = false)
                .apply { setTextIsSelectable(true) })
        }
        if (col.childCount == 0) {
            col.addView(ui.label(text, 14f, translate = false)
                .apply { setTextIsSelectable(true) })
        }
        return col
    }

    private fun mermaidView(source: String): View {
        val inner = ui.column()
        val head = ui.row()
        head.addView(ui.label("Diagram", 13f, ui.accent, true), ui.lp(0, weight = 1f))
        head.addView(ui.button("Copy") {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Mermaid", source))
            toast("Copied.")
        }, ui.lp(ui.wrap))
        inner.addView(head)
        val edges = GroupLogic.mermaidEdges(source)
        if (edges.isEmpty()) {
            inner.addView(ui.label(source, 12f, translate = false)
                .apply { setTextIsSelectable(true) })
        } else {
            for (edge in edges) {
                inner.addView(ui.spacer(6))
                val label = edge.second?.takeIf { it.isNotEmpty() }
                    ?.let { " —$it→ " } ?: " → "
                inner.addView(ui.label(
                    "[${edge.first}]$label[${edge.third}]", 13f, translate = false)
                    .apply { setTextIsSelectable(true) })
            }
        }
        return ui.cardView(inner)
    }

    private fun pickGroupPhoto() {
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            type = "image/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            addCategory(Intent.CATEGORY_OPENABLE)
        }
        try {
            startActivityForResult(
                Intent.createChooser(intent, L10n.tr("Photo")), REQ_GROUP_PHOTO)
        } catch (e: Exception) {
            toast("No photo picker available.")
        }
    }

    private fun loadGroupPhoto(uri: Uri): GroupChatAttachment? {
        return try {
            val raw = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: return null
            val bitmap = BitmapFactory.decodeByteArray(raw, 0, raw.size) ?: return null
            val maxSide = 1280f
            val scale = minOf(1f, maxSide / maxOf(bitmap.width, bitmap.height, 1))
            val resized = if (scale < 1f) Bitmap.createScaledBitmap(
                bitmap, (bitmap.width * scale).toInt().coerceAtLeast(1),
                (bitmap.height * scale).toInt().coerceAtLeast(1), true) else bitmap
            var quality = 72
            var bytes: ByteArray
            do {
                val out = ByteArrayOutputStream()
                resized.compress(Bitmap.CompressFormat.JPEG, quality, out)
                bytes = out.toByteArray()
                quality -= 14
            } while (bytes.size > 620_000 && quality >= 30)
            if (bytes.size > 900_000) return null
            GroupChatAttachment(
                mimeType = "image/jpeg",
                dataUrl = "data:image/jpeg;base64," +
                    Base64.encodeToString(bytes, Base64.NO_WRAP),
                name = "image-${pendingAttachments.size + 1}.jpg")
        } catch (e: Exception) {
            null
        }
    }

    private fun shareGroupMenu(groupId: String) {
        val group = store.group(groupId) ?: return
        if (group.messages.isEmpty()) { toast("No messages yet."); return }
        val options = arrayOf(
            L10n.tr("Share latest round as PNG"),
            L10n.tr("Share all as long PNG"),
            L10n.tr("Export as Markdown"),
            L10n.tr("Apply scenario template"))
        AlertDialog.Builder(this).setTitle(group.name.ifEmpty { "Group" })
            .setItems(options) { _, which ->
                when (which) {
                    0 -> shareGroupPng(group, latestRoundOnly = true)
                    1 -> shareGroupPng(group, latestRoundOnly = false)
                    2 -> shareGroupMarkdown(group)
                    else -> templatePicker(group)
                }
            }.show()
    }

    private fun shareGroupMarkdown(group: GroupChatGroup) {
        val md = buildString {
            append("# ").append(group.name).append("\n\n")
            for (m in group.messages) {
                append("## ").append(m.senderName).append("\n\n")
                append(m.content).append("\n\n")
            }
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/markdown"
            putExtra(Intent.EXTRA_SUBJECT, group.name)
            putExtra(Intent.EXTRA_TEXT, md)
        }
        try {
            startActivity(Intent.createChooser(send, L10n.tr("Export as Markdown")))
        } catch (e: Exception) {
            toast("No app found to share with.")
        }
    }

    private fun templatePicker(group: GroupChatGroup) {
        val lang = if (L10n.isIndonesian) "id" else "en"
        val names = GroupTemplates.all.map { it.name(lang) }.toTypedArray()
        AlertDialog.Builder(this).setTitle(L10n.tr("Apply scenario template"))
            .setItems(names) { _, which ->
                val template = GroupTemplates.all[which]
                group.workflowMode = GroupWorkflowMode.COMMANDER
                val roles = template.roles(lang)
                group.members.forEachIndexed { index, member ->
                    member.role = roles[minOf(index, roles.size - 1)]
                }
                group.sharedContext = template.context(lang)
                store.saveGroups()
                engine.invalidateKnowledge(group.id)
                toast("Template applied: ${template.name(lang)}")
                show(Screen.Thread(group.id))
            }.show()
    }

    /** Long PNG, emails/keys always redacted. Saved to Pictures via
     *  MediaStore (API 29+ shareable Uri); older Android gets the file
     *  in app storage and a toast, since file:// sharing is blocked. */
    private fun shareGroupPng(group: GroupChatGroup, latestRoundOnly: Boolean) {
        var messages = group.messages.toList()
        if (latestRoundOnly) {
            val lastUser = messages.indexOfLast { it.isUser }
            if (lastUser >= 0) messages = messages.subList(lastUser, messages.size)
        }
        messages = messages.takeLast(60)
        if (messages.isEmpty()) return
        val width = 900
        val padding = 44f
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 34f; typeface = Typeface.DEFAULT_BOLD; color = Color.BLACK
        }
        val namePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 24f; typeface = Typeface.DEFAULT_BOLD; color = Color.rgb(63, 81, 181)
        }
        val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 23f; color = Color.BLACK
        }
        fun wrap(text: String, paint: Paint): List<String> {
            val maxWidth = width - padding * 2
            val lines = mutableListOf<String>()
            for (paragraph in text.split("\n")) {
                if (paragraph.isEmpty()) { lines.add(""); continue }
                var line = ""
                for (word in paragraph.split(" ")) {
                    val candidate = if (line.isEmpty()) word else "$line $word"
                    if (paint.measureText(candidate) <= maxWidth || line.isEmpty()) {
                        line = candidate
                    } else {
                        lines.add(line); line = word
                    }
                }
                lines.add(line)
            }
            return lines
        }
        data class Block(val name: List<String>, val body: List<String>)
        val title = wrap(GroupLogic.redactSensitiveText(group.name), titlePaint)
        val blocks = messages.map { m ->
            val name = GroupLogic.redactSensitiveText(
                if (m.isUser) L10n.tr("Me") else m.senderName) +
                (m.stageLabel?.let { " · " + L10n.tr(it) } ?: "")
            var body = GroupLogic.redactSensitiveText(m.content.take(2400))
            m.quoteSnippet?.takeIf { it.isNotEmpty() }?.let {
                body = "> " + GroupLogic.redactSensitiveText(it.take(300)) + "\n\n" + body
            }
            if (m.attachments.isNotEmpty()) body += "\n[${m.attachments.size} photo(s)]"
            Block(wrap(name, namePaint), wrap(body, bodyPaint))
        }
        var height = padding * 2 + title.size * 42f + 28f
        for (block in blocks) {
            height += block.name.size * 30f + 6f + block.body.size * 29f + 30f
        }
        val cappedHeight = minOf(height, 16000f).toInt().coerceAtLeast(200)
        val bitmap = Bitmap.createBitmap(width, cappedHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        var y = padding + 34f
        for (line in title) { canvas.drawText(line, padding, y, titlePaint); y += 42f }
        y += 28f
        for (block in blocks) {
            if (y > cappedHeight - 80) break
            for (line in block.name) { canvas.drawText(line, padding, y, namePaint); y += 30f }
            y += 6f
            for (line in block.body) { canvas.drawText(line, padding, y, bodyPaint); y += 29f }
            y += 30f
        }
        val fileName = "group-share-${System.currentTimeMillis() / 1000}.png"
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = android.content.ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
                    put(MediaStore.MediaColumns.RELATIVE_PATH,
                        Environment.DIRECTORY_PICTURES + "/SwitchShelf")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("MediaStore insert failed")
                contentResolver.openOutputStream(uri)?.use { out ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                }
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "image/png"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(send, L10n.tr("Share")))
            } else {
                val dir = getExternalFilesDir(Environment.DIRECTORY_PICTURES)
                val file = File(dir, fileName)
                file.outputStream().use { out ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                }
                toast("PNG saved: ${file.absolutePath}")
            }
        } catch (e: Exception) {
            toast("Share failed.")
        }
    }

    private fun mentionPicker(groupId: String) {
        val group = store.group(groupId) ?: return
        val options = mutableListOf("@all — everyone", "@Muse — healthiest quota")
        val tokens = mutableListOf("@all ", "@Muse ")
        for (member in group.members) {
            val acc = store.account(member.accountId)
                ?.takeIf { it.isMuse } ?: continue
            options.add("@" + acc.name); tokens.add("@" + acc.name + " ")
        }
        AlertDialog.Builder(this).setTitle(L10n.tr("Mention"))
            .setItems(options.map { L10n.tr(it) }.toTypedArray()) { _, which ->
                val composer = threadComposer ?: return@setItems
                val at = composer.selectionStart.coerceAtLeast(0)
                composer.text.insert(at, tokens[which])
                composer.requestFocus()
            }.show()
    }

    // ---- Group settings: members, roles, context, skills, mode ----

    private fun groupSettingsScreen(groupId: String?): View {
        val existing = groupId?.let { store.group(it) }
        val group = existing ?: GroupChatGroup()
        val col = ui.column()
        col.addView(header(if (existing == null) "New group" else "Group settings") {
            if (existing != null) show(Screen.Thread(group.id)) else show(Screen.Groups)
        })
        col.addView(ui.spacer(14))
        val nameInput = ui.input("Group name", group.name)
        col.addView(nameInput)
        col.addView(ui.spacer(18))
        col.addView(ui.label("Workflow", 16f, ui.text, true))
        col.addView(ui.spacer(6))
        col.addView(ui.mutedLabel("Parallel: everyone answers the same prompt. Review: draft, cross-review, final synthesis. A2A relay: members can hand off to each other by @mention. Commander: first member assigns sub-tasks, others execute in parallel, commander synthesizes."))
        col.addView(ui.spacer(8))
        var mode = group.workflowMode
        var pendingTemplate: GroupScenarioTemplate? = null
        val modeRow = ui.row()
        fun drawModes() {
            modeRow.removeAllViews()
            for (m in GroupWorkflowMode.values()) {
                modeRow.addView(ui.chip(m.label, mode == m) { mode = m; drawModes() },
                    ui.lp(ui.wrap, end = 6))
            }
        }
        drawModes()
        // Horizontal scroll: four mode chips do not fit every phone.
        col.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(modeRow)
        })
        col.addView(ui.spacer(8))
        col.addView(ui.button("Apply scenario template") {
            val lang = if (L10n.isIndonesian) "id" else "en"
            val names = GroupTemplates.all.map { it.name(lang) }.toTypedArray()
            AlertDialog.Builder(this).setTitle(L10n.tr("Apply scenario template"))
                .setItems(names) { _, which ->
                    val template = GroupTemplates.all[which]
                    mode = GroupWorkflowMode.COMMANDER
                    drawModes()
                    if (nameInput.text.toString().isBlank()) {
                        nameInput.setText(template.name(lang))
                    }
                    pendingTemplate = template
                    toast("Template applied: ${template.name(lang)}")
                }.show()
        })
        col.addView(ui.spacer(10))
        var hops = group.maxRelayHops
        val hopRow = ui.row()
        fun drawHops() {
            hopRow.removeAllViews()
            hopRow.addView(ui.mutedLabel("A2A hops:  "), ui.lp(ui.wrap))
            for (h in 1..3) {
                hopRow.addView(ui.chip(h.toString(), hops == h) { hops = h; drawHops() },
                    ui.lp(ui.wrap, end = 6))
            }
        }
        drawHops()
        col.addView(hopRow)

        col.addView(ui.spacer(18))
        col.addView(ui.label("Members", 16f, ui.text, true))
        col.addView(ui.mutedLabel("Muse accounts only. No upper limit — but every member is a full desktop muse.ai, run in waves of ${GroupEngine.MAX_CONCURRENT}, and every account spends its own quota. Two to five is the sweet spot on a phone.", 12f))
        col.addView(ui.spacer(8))
        val museAccounts = store.accounts.filter { it.isMuse }
        if (museAccounts.isEmpty()) {
            col.addView(ui.mutedLabel(
                "No Muse accounts yet. Add a Muse account first — " +
                    "other services cannot join a group chat."))
            col.addView(ui.spacer(8))
        }
        val memberBoxes = mutableListOf<Triple<MuseAccount, android.widget.CheckBox, EditText>>()
        for (acc in museAccounts) {
            val member = group.members.firstOrNull { it.accountId == acc.id }
            val box = ui.check(acc.name, member != null, translate = false)
            val role = ui.input("Role (optional, e.g. skeptical reviewer)", member?.role ?: "")
            col.addView(box)
            col.addView(role)
            col.addView(ui.spacer(8))
            memberBoxes.add(Triple(acc, box, role))
        }

        col.addView(ui.spacer(10))
        col.addView(ui.label("Shared context", 16f, ui.text, true))
        col.addView(ui.mutedLabel("Sent with a member's first turn (and again when it changes). Up to 8000 characters.", 12f))
        col.addView(ui.spacer(8))
        val contextInput = ui.input("What this group should know…", group.sharedContext,
            multiline = true, minLines = 4)
        col.addView(contextInput)

        col.addView(ui.spacer(18))
        col.addView(ui.label("Skills (this group)", 16f, ui.text, true))
        col.addView(ui.mutedLabel("Manual snippets shared with the group. To add a local library skill explicitly, use / Skills in the group composer.", 12f))
        col.addView(ui.spacer(8))
        val skillsCol = ui.column()
        col.addView(skillsCol)
        fun drawSkills() {
            skillsCol.removeAllViews()
            for (skill in group.skills) {
                val r = ui.row()
                val box = ui.check(skill.name.ifEmpty { "Skill" }, skill.enabled,
                    translate = skill.name.isEmpty())
                box.setOnCheckedChangeListener { _, checked -> skill.enabled = checked }
                r.addView(box, ui.lp(0, weight = 1f))
                r.addView(ui.button("Edit") { editSkill(skill) { drawSkills() } }, ui.lp(ui.wrap, end = 6))
                r.addView(ui.button("✕", dangerBtn = true) {
                    group.skills.remove(skill); drawSkills()
                }, ui.lp(ui.wrap))
                skillsCol.addView(r)
                skillsCol.addView(ui.spacer(6))
            }
            if (group.skills.isEmpty()) skillsCol.addView(ui.mutedLabel("No skills yet."))
        }
        drawSkills()
        col.addView(ui.spacer(6))
        col.addView(ui.button("+ Add skill") {
            val skill = GroupSharedSkill()
            editSkill(skill) {
                if (skill.name.isNotEmpty() || skill.content.isNotEmpty()) group.skills.add(skill)
                drawSkills()
            }
        })

        col.addView(ui.spacer(22))
        col.addView(ui.button(if (existing == null) "Create group" else "Save", primary = true) {
            val members = memberBoxes
                .filter { it.second.isChecked && it.first.isMuse }.map {
                    GroupChatMember(it.first.id,
                        it.third.text.toString().trim().ifEmpty { null })
                }
            if (members.isEmpty()) {
                toast("Pick at least one Muse member."); return@button
            }
            group.name = nameInput.text.toString().trim().ifEmpty { "Group" }
            group.workflowMode = mode
            group.maxRelayHops = hops.coerceIn(1, 3)
            group.members = members.toMutableList()
            group.sharedContext = contextInput.text.toString().take(8000)
            pendingTemplate?.let { template ->
                val lang = if (L10n.isIndonesian) "id" else "en"
                group.workflowMode = GroupWorkflowMode.COMMANDER
                val roles = template.roles(lang)
                group.members.forEachIndexed { index, member ->
                    member.role = roles[minOf(index, roles.size - 1)]
                }
                group.sharedContext = template.context(lang)
            }
            if (existing == null) store.groups.add(group)
            store.saveGroups()
            engine.invalidateKnowledge(group.id)
            show(Screen.Thread(group.id))
        })

        if (existing != null) {
            col.addView(ui.spacer(22))
            col.addView(ui.button("Add last round summary to shared context") {
                val summary = GroupLogic.summarizeLatestRound(group.messages)
                if (summary == null) toast("No finished round to summarize yet.")
                else {
                    group.sharedContext =
                        (group.sharedContext.trim() + "\n\n" + summary).trim().take(8000)
                    store.saveGroups(); engine.invalidateKnowledge(group.id)
                    toast("Summary added. Members get it on the next round.")
                    show(Screen.GroupSettings(group.id))
                }
            })
            col.addView(ui.spacer(10))
            col.addView(ui.button("New topic (clear messages)") {
                confirm("Clear this group's messages?",
                    "“${group.name}” starts over: its messages here are cleared and every member is re-briefed on the next send. Members, roles and skills stay. Nothing is deleted inside the accounts' own muse.ai chats.",
                    "Clear") {
                    group.messages.clear(); store.saveGroups()
                    engine.invalidateKnowledge(group.id)
                    show(Screen.Thread(group.id))
                }
            })
            col.addView(ui.spacer(10))
            col.addView(ui.button("Delete group", dangerBtn = true) {
                confirm("Delete “${group.name}”?",
                    "The group and its whole message history (${group.messages.size} message(s)), shared context and skills are removed from this phone. The accounts themselves, and the chats inside muse.ai, are untouched. This cannot be undone.",
                    "Delete") {
                    store.groups.remove(group); store.saveGroups()
                    show(Screen.Groups)
                }
            })
        }
        val page = ui.column(col)
        page.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(32))
        return ui.scroll(page)
    }

    private fun editSkill(skill: GroupSharedSkill, done: () -> Unit) {
        val name = ui.input("Skill name", skill.name)
        val desc = ui.input("Description (optional)", skill.description)
        val content = ui.input("Skill content…", skill.content, multiline = true, minLines = 5)
        val box = ui.column(name, ui.spacer(10), desc, ui.spacer(10), content)
        box.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(4))
        val scroll = ScrollView(this).apply { addView(box) }
        AlertDialog.Builder(this).setTitle(L10n.tr("Skill")).setView(scroll)
            .setNegativeButton(L10n.tr("Cancel")) { _, _ -> done() }
            .setPositiveButton(L10n.tr("Save")) { _, _ ->
                skill.name = name.text.toString().trim()
                skill.description = desc.text.toString().trim()
                skill.content = content.text.toString()
                done()
            }.show()
    }
}
