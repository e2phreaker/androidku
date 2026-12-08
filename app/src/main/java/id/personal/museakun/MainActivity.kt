package id.personal.museakun

import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Message
import android.provider.MediaStore
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.Base64
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import androidx.core.view.ViewCompat
import androidx.webkit.ProfileStore
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.lang.ref.WeakReference
import java.util.Locale

/**
 * Muse Akun: several Muse accounts in one app, each with its own isolated
 * WebView profile (separate cookies and web storage), switched from the
 * account tab bar at the top.
 */
class MainActivity : Activity() {

    private var accent = 0
    private var bg = 0
    private var ink = 0
    private var muted = 0
    private var outline = 0
    private var panel = 0
    private var selected = 0
    private var surface = 0

    private lateinit var accountBar: LinearLayout
    private lateinit var accountCount: TextView
    private lateinit var accountScroll: HorizontalScrollView
    private lateinit var content: FrameLayout
    private lateinit var developerLabel: TextView
    private lateinit var footerLabel: TextView
    private lateinit var header: LinearLayout
    private lateinit var origin: TextView
    private lateinit var progress: ProgressBar
    private lateinit var root: LinearLayout
    private lateinit var titleLabel: TextView

    private var overlay: LinearLayout? = null
    private var overlayAction: TextView? = null
    private var overlayDetail: TextView? = null
    private var overlayHeading: TextView? = null
    private var overlayMark: View? = null

    private var fullScreen: FrameLayout? = null
    private var fullScreenCallback: WebChromeClient.CustomViewCallback? = null
    private var fileCallback: ValueCallback<Array<Uri>>? = null

    private var store: AccountStore? = null
    private var supported = false
    private var darkTheme = false
    private var themeMode: String = "system"
    private var paused = false
    private var pendingLauncherIcon = true

    private val views = LinkedHashMap<String, WebView>(4, 0.75f, true)
    private val toolbarControls = ArrayList<View>()

    // Interactive popup (OAuth/login windows) shown over the active account.
    private var popupView: WebView? = null
    private var popupAccountId: String? = null

    // Saved WebView state (history + scroll) for accounts whose view was
    // trimmed, so reopening them restores where the user left off.
    private val savedStates = HashMap<String, Bundle>()

    // DownloadManager id -> file name, for completion toasts.
    private val downloadNames = HashMap<Long, String>()

    private val downloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
            val name = downloadNames.remove(id) ?: return
            val manager = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
            var ok = false
            manager.query(DownloadManager.Query().setFilterById(id))?.use { cursor ->
                if (cursor.moveToFirst()) {
                    ok = cursor.getInt(
                        cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)
                    ) == DownloadManager.STATUS_SUCCESSFUL
                }
            }
            toast(if (ok) "Unduhan selesai: $name" else "Unduhan gagal: $name")
        }
    }

    // ------------------------------------------------------------------
    // WebView clients
    // ------------------------------------------------------------------

    private inner class BrowserChrome(private val id: String) : WebChromeClient() {

        override fun onCreateWindow(
            view: WebView,
            isDialog: Boolean,
            isUserGesture: Boolean,
            resultMsg: Message
        ): Boolean {
            if (!isUserGesture || !isActive(id)) {
                return false
            }
            val account = store?.find(id) ?: return false
            // Reuse the popup that is already on screen (nested window.open
            // calls from inside a login flow land in the same popup).
            val existing = popupView
            if (existing != null && popupAccountId == id) {
                val transport = resultMsg.obj as WebView.WebViewTransport
                transport.webView = existing
                resultMsg.sendToTarget()
                return true
            }
            closePopup(null)
            val popup = WebView(this@MainActivity)
            return try {
                // Same profile, cookies, user agent, and settings as the main
                // view, so multi-redirect OAuth/postMessage flows behave
                // exactly as they would in the account's own browser.
                configureWebView(popup, account)
                popup.webViewClient = PopupClient(id)
                popup.webChromeClient = this
                popup.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
                    startDownload(popup, url, userAgent, contentDisposition, mimeType)
                }
                popupView = popup
                popupAccountId = id
                content.addView(popup, FrameLayout.LayoutParams(-1, -1))
                val transport = resultMsg.obj as WebView.WebViewTransport
                transport.webView = popup
                resultMsg.sendToTarget()
                true
            } catch (unused: RuntimeException) {
                popup.destroy()
                false
            }
        }

        override fun onCloseWindow(window: WebView) {
            if (window === popupView) {
                closePopup(null)
            }
        }

        override fun onHideCustomView() {
            hideFullScreen()
        }

        override fun onProgressChanged(view: WebView, newProgress: Int) {
            if (isActive(id)) {
                progress.progress = newProgress
                progress.visibility = if (newProgress < 100) View.VISIBLE else View.INVISIBLE
            }
        }

        override fun onShowCustomView(view: View, callback: WebChromeClient.CustomViewCallback) {
            if (!isActive(id) || fullScreen != null) {
                callback.onCustomViewHidden()
                return
            }
            fullScreenCallback = callback
            val container = FrameLayout(this@MainActivity)
            container.setBackgroundColor(Color.BLACK)
            container.addView(view, FrameLayout.LayoutParams(-1, -1))
            fullScreen = container
            (root.parent as ViewGroup).addView(container, ViewGroup.LayoutParams(-1, -1))
            root.visibility = View.GONE
        }

        override fun onShowFileChooser(
            webView: WebView,
            filePathCallback: ValueCallback<Array<Uri>>,
            fileChooserParams: WebChromeClient.FileChooserParams
        ): Boolean {
            if (!isActive(id)) {
                return false
            }
            cancelFileChooser()
            fileCallback = filePathCallback
            return try {
                startActivityForResult(fileChooserParams.createIntent(), FILE_REQUEST)
                true
            } catch (e: Exception) {
                cancelFileChooser()
                toast("Pemilih file tidak tersedia.")
                true
            }
        }
    }

    /**
     * Client for the interactive popup. Internal auth hosts navigate inside
     * the popup; once the flow returns to muse.ai the URL is handed back to
     * the account's main view and the popup closes. External https links go
     * to the external browser and close the popup, matching the main view's
     * policy.
     */
    private inner class PopupClient(private val id: String) : WebViewClient() {

        override fun shouldOverrideUrlLoading(
            view: WebView,
            request: WebResourceRequest
        ): Boolean {
            if (!request.isForMainFrame) {
                return false
            }
            val url = request.url
            val scheme = url.scheme
            if (scheme == "https" && isMuseHost(url.host)) {
                closePopup(url.toString())
                return true
            }
            if ((scheme == "https" && isInternalHost(url.host)) ||
                scheme == "about" || scheme == "blob"
            ) {
                return false
            }
            if (scheme == "http") {
                toast("Tautan tidak aman diblokir.")
                return true
            }
            if (scheme == "intent") {
                handleIntentLink(url)
                closePopup(null)
                return true
            }
            if (scheme == "https") {
                openExternal(url)
                closePopup(null)
            } else if (request.hasGesture() &&
                (scheme == "mailto" || scheme == "tel" || scheme == "market")
            ) {
                openExternal(url)
            }
            return true
        }

        override fun onPageFinished(view: WebView, url: String?) {
            // Server-side redirects back to muse.ai never pass through
            // shouldOverrideUrlLoading, so hand those back here too.
            val uri = Uri.parse(url ?: "")
            if (uri.scheme == "https" && isMuseHost(uri.host)) {
                closePopup(url)
            }
        }

        override fun onReceivedError(
            view: WebView,
            request: WebResourceRequest,
            error: WebResourceError
        ) {
            if (request.isForMainFrame && isActive(id)) {
                closePopup(null)
                progress.visibility = View.INVISIBLE
                showOverlay(
                    "Halaman belum bisa dimuat",
                    "Periksa koneksi internet, lalu coba lagi. Sesi akun tetap tersimpan.",
                    "Muat ulang"
                ) { reloadActive() }
            }
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            handler.cancel()
            if (isActive(id)) {
                closePopup(null)
                progress.visibility = View.INVISIBLE
                showOverlay(
                    "Koneksi tidak aman",
                    "Sertifikat keamanan situs tidak valid, jadi halaman diblokir demi keamanan akun.",
                    "Muat ulang"
                ) { reloadActive() }
            }
        }

        override fun onRenderProcessGone(
            view: WebView,
            detail: RenderProcessGoneDetail
        ): Boolean {
            if (view === popupView) {
                popupView = null
                popupAccountId = null
                (view.parent as? ViewGroup)?.removeView(view)
            }
            view.destroy()
            return true
        }
    }

    /** Closes the popup; when [loadIntoMain] is set, the main view opens it. */
    private fun closePopup(loadIntoMain: String?) {
        val popup = popupView ?: return
        val accountId = popupAccountId
        popupView = null
        popupAccountId = null
        flush(popup)
        destroyBrowser(popup)
        if (loadIntoMain != null && accountId != null && isActive(accountId)) {
            views[accountId]?.loadUrl(loadIntoMain)
        }
    }

    private inner class BrowserClient(private val id: String) : WebViewClient() {

        override fun onPageFinished(view: WebView, url: String?) {
            rememberCleanUrl(url)
            flush(view)
            if (isActive(id)) {
                origin.text = hostLabel(url)
                progress.visibility = View.INVISIBLE
            }
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
            // SPA pushState navigations never finish a page load; remember
            // those routes too so the account reopens where the user left it.
            rememberCleanUrl(url)
            if (isActive(id)) {
                origin.text = hostLabel(url)
            }
        }

        private fun rememberCleanUrl(url: String?) {
            val uri = Uri.parse(url ?: "")
            if (uri.scheme != "https" || !isMuseHost(uri.host)) {
                return
            }
            val path = uri.path ?: ""
            // Remember the route without query/fragment so reopening the
            // account lands on the same page, but never remember a
            // logout page.
            if (path.contains("logout") || path.contains("signout")) {
                return
            }
            val clean = uri.buildUpon().clearQuery().fragment(null).build().toString()
            try {
                store?.rememberUrl(id, clean)
            } catch (unused: IOException) {
                storageError()
            }
        }

        override fun onReceivedHttpError(
            view: WebView,
            request: WebResourceRequest,
            errorResponse: WebResourceResponse
        ) {
            if (request.isForMainFrame && errorResponse.statusCode >= 500 && isActive(id)) {
                progress.visibility = View.INVISIBLE
                showOverlay(
                    "Server sedang bermasalah",
                    "Situs mengembalikan kesalahan server (kode ${errorResponse.statusCode}). " +
                        "Sesi akun tetap tersimpan, coba lagi sebentar lagi.",
                    "Muat ulang"
                ) { reloadActive() }
            }
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            if (isActive(id)) {
                hideOverlay()
                origin.text = hostLabel(url)
                progress.visibility = View.VISIBLE
            }
        }

        override fun onReceivedError(
            view: WebView,
            request: WebResourceRequest,
            error: WebResourceError
        ) {
            if (request.isForMainFrame && isActive(id)) {
                progress.visibility = View.INVISIBLE
                showOverlay(
                    "Halaman belum bisa dimuat",
                    "Periksa koneksi internet, lalu coba lagi. Sesi akun tetap tersimpan.",
                    "Muat ulang"
                ) { reloadActive() }
            }
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            // Never proceed past a certificate error with a logged-in account.
            handler.cancel()
            if (isActive(id)) {
                progress.visibility = View.INVISIBLE
                showOverlay(
                    "Koneksi tidak aman",
                    "Sertifikat keamanan situs tidak valid, jadi halaman diblokir demi keamanan akun.",
                    "Muat ulang"
                ) { reloadActive() }
            }
        }

        override fun onRenderProcessGone(
            view: WebView,
            detail: RenderProcessGoneDetail
        ): Boolean {
            views.remove(id)
            destroyBrowser(view)
            if (!isActive(id)) {
                return true
            }
            showOverlay(
                "Halaman perlu dibuka ulang",
                "Browser berhenti saat memuat halaman. Coba buka kembali akun.",
                "Buka kembali"
            ) { switchAccount(id) }
            return true
        }

        override fun shouldOverrideUrlLoading(
            view: WebView,
            request: WebResourceRequest
        ): Boolean {
            val url = request.url
            if (!request.isForMainFrame) {
                return false
            }
            val scheme = url.scheme
            if ((scheme == "https" && isInternalHost(url.host)) ||
                scheme == "about" || scheme == "blob"
            ) {
                return false
            }
            if (scheme == "http") {
                toast("Tautan tidak aman diblokir.")
                return true
            }
            if (scheme == "intent") {
                handleIntentLink(url)
                return true
            }
            if (scheme == "https") {
                openExternal(url)
            } else if (request.hasGesture() &&
                (scheme == "mailto" || scheme == "tel" || scheme == "market")
            ) {
                openExternal(url)
            }
            return true
        }
    }

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    override fun onCreate(savedInstanceState: Bundle?) {
        configureTheme()
        super.onCreate(savedInstanceState)
        buildLayout()
        val downloadFilter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(downloadReceiver, downloadFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(downloadReceiver, downloadFilter)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                0,
                OnBackInvokedCallback { navigateBack() }
            )
        }
        try {
            store = AccountStore(filesDir)
            store?.onWriteError = { runOnUiThread { storageError() } }
            checkSupport()
            if (supported) {
                cleanDeletedProfiles()
                refreshAccountLabels()
                if (store?.recoveredBackup() == true) {
                    toast("Data akun dipulihkan dari cadangan terakhir.")
                }
                val active = store?.active()
                if (active != null) {
                    switchAccount(active.id)
                } else {
                    showEmpty()
                }
            }
        } catch (e: IOException) {
            showOverlay(
                "Data akun belum bisa dibuka",
                e.message ?: "Data akun rusak.",
                "Coba lagi"
            ) { recreate() }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        navigateBack()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::root.isInitialized) {
            applyThemeInPlace()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != FILE_REQUEST) {
            return
        }
        val callback = fileCallback ?: return
        fileCallback = null
        callback.onReceiveValue(
            WebChromeClient.FileChooserParams.parseResult(resultCode, data)
        )
    }

    override fun onPause() {
        paused = true
        for (webView in views.values) {
            flush(webView)
            mute(webView, true)
            webView.onPause()
        }
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        paused = false
        val active = activeView()
        if (active != null) {
            active.onResume()
            mute(active, false)
        }
    }

    override fun onStop() {
        super.onStop()
        if (pendingLauncherIcon) {
            pendingLauncherIcon = false
            syncLauncherIcon()
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        val active = store?.active() ?: return
        if (level < 10) {
            return
        }
        trimViews(1, active.id)
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(downloadReceiver)
        } catch (unused: IllegalArgumentException) {
            // Receiver was never registered (early destroy).
        }
        cancelFileChooser()
        closePopup(null)
        hideFullScreen()
        for (webView in views.values) {
            flush(webView)
            destroyBrowser(webView)
        }
        views.clear()
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // Layout
    // ------------------------------------------------------------------

    private fun buildLayout() {
        window.setSoftInputMode(16)
        updateSystemColors()
        root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(bg)
        setContentView(root)
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            root.setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(
                    android.view.WindowInsets.Type.systemBars() or
                        android.view.WindowInsets.Type.displayCutout()
                )
                val ime = insets.getInsets(android.view.WindowInsets.Type.ime())
                view.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
                insets
            }
        } else {
            root.fitsSystemWindows = true
        }

        header = LinearLayout(this)
        header.orientation = LinearLayout.VERTICAL
        header.setBackgroundColor(panel)
        header.setPadding(0, dp(8), 0, 0)
        root.addView(header, LinearLayout.LayoutParams(-1, -2))

        val titleRow = row()
        titleRow.setPadding(dp(14), 0, dp(6), 0)
        val titleColumn = LinearLayout(this)
        titleColumn.orientation = LinearLayout.VERTICAL
        titleLabel = text("Muse Multi Akun", 16, ink)
        titleLabel.setTypeface(null, android.graphics.Typeface.BOLD)
        titleLabel.isSingleLine = true
        titleLabel.ellipsize = TextUtils.TruncateAt.END
        titleColumn.addView(titleLabel, LinearLayout.LayoutParams(-1, -2))
        developerLabel = text("Asep Rianto", 11, muted)
        developerLabel.isSingleLine = true
        developerLabel.ellipsize = TextUtils.TruncateAt.END
        developerLabel.isFocusable = true
        developerLabel.contentDescription = "Asep Rianto, ketuk untuk melihat informasi aplikasi"
        developerLabel.setOnClickListener { showAbout() }
        titleColumn.addView(developerLabel, LinearLayout.LayoutParams(-1, -2))
        titleRow.addView(titleColumn, LinearLayout.LayoutParams(0, -2, 1f))

        val themeButton = iconButton(R.drawable.ic_theme, "Pilih tema tampilan") { chooseTheme() }
        themeButton.setPadding(dp(12), dp(12), dp(12), dp(12))
        themeButton.scaleType = ImageView.ScaleType.CENTER_INSIDE
        titleRow.addView(themeButton, LinearLayout.LayoutParams(dp(40), dp(40)))

        val reloadButton = textButton("⟳", "Muat ulang") { reloadActive() }
        reloadButton.textSize = 20f
        titleRow.addView(reloadButton, LinearLayout.LayoutParams(dp(40), dp(40)))

        val homeButton = textButton("⌂", "Beranda Muse") {
            activeView()?.loadUrl(AccountStore.HOME)
        }
        homeButton.textSize = 20f
        titleRow.addView(homeButton, LinearLayout.LayoutParams(dp(40), dp(40)))

        val exitButton = textButton("Keluar", "Keluar dari aplikasi") { exitApp() }
        exitButton.textSize = 12f
        titleRow.addView(exitButton, LinearLayout.LayoutParams(dp(56), dp(40)))

        toolbarControls.add(themeButton)
        toolbarControls.add(reloadButton)
        toolbarControls.add(homeButton)
        toolbarControls.add(exitButton)
        header.addView(titleRow, LinearLayout.LayoutParams(-1, -2))

        accountScroll = HorizontalScrollView(this)
        accountScroll.isHorizontalScrollBarEnabled = false
        accountScroll.isFillViewport = false
        accountBar = row()
        accountBar.setPadding(dp(10), dp(8), dp(10), dp(8))
        accountScroll.addView(accountBar, ViewGroup.LayoutParams(-2, -2))
        header.addView(accountScroll, LinearLayout.LayoutParams(-1, -2))

        accountCount = text("Belum ada akun · Ketuk + Tambah", 12, muted)
        accountCount.setPadding(dp(14), dp(6), dp(14), dp(8))
        accountCount.setOnClickListener { chooseAccount() }
        accountCount.isFocusable = true
        accountCount.contentDescription = "Cari atau pilih akun"
        header.addView(accountCount, LinearLayout.LayoutParams(-1, -2))

        origin = text("muse.ai", 12, muted)
        origin.setPadding(dp(14), 0, dp(14), dp(6))
        header.addView(origin, LinearLayout.LayoutParams(-1, -2))

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        progress.max = 100
        progress.progressTintList = ColorStateList.valueOf(accent)
        progress.visibility = View.INVISIBLE
        header.addView(progress, LinearLayout.LayoutParams(-1, dp(3)))

        content = FrameLayout(this)
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))

        footerLabel = text(
            "Aplikasi independen. Tidak berafiliasi dengan Muse atau Meta.", 10, muted
        )
        footerLabel.gravity = Gravity.CENTER
        footerLabel.setPadding(0, dp(3), 0, dp(3))
        root.addView(footerLabel, LinearLayout.LayoutParams(-1, -2))

        renderAccountTabs()
    }

    // ------------------------------------------------------------------
    // Account UI
    // ------------------------------------------------------------------

    private fun renderAccountTabs() {
        if (!::accountBar.isInitialized) {
            return
        }
        accountBar.removeAllViews()
        var activeTab: TextView? = null
        val currentStore = store
        if (currentStore != null) {
            val active = currentStore.active()
            for (account in currentStore.accounts()) {
                val color = ACCOUNT_COLORS[
                    Math.floorMod(account.id.hashCode(), ACCOUNT_COLORS.size)
                ]
                val isActiveAccount = active != null && account.id == active.id
                val tab = accountTab(account.name, color, isActiveAccount)
                tab.isSelected = isActiveAccount
                tab.contentDescription =
                    account.name + if (isActiveAccount) ", akun aktif" else ", pilih akun"
                tab.setOnClickListener { switchAccount(account.id) }
                tab.setOnLongClickListener {
                    accountMenu(account)
                    true
                }
                accountBar.addView(tab)
                if (isActiveAccount) {
                    activeTab = tab
                }
            }
            val tabToShow = activeTab
            if (tabToShow != null) {
                accountScroll.post {
                    if (tabToShow.parent == accountBar) {
                        val left = tabToShow.left
                        val right = tabToShow.right
                        val scrollX = accountScroll.scrollX
                        val width = accountScroll.width
                        if (left < scrollX) {
                            accountScroll.smoothScrollTo(maxOf(0, left - dp(10)), 0)
                        } else if (right > scrollX + width) {
                            accountScroll.smoothScrollTo(right - width + dp(10), 0)
                        }
                    }
                }
            }
        }
        val addTab = accountTab("+ Tambah", 0, false)
        addTab.setTextColor(muted)
        addTab.contentDescription = "Tambah akun"
        addTab.setOnClickListener { editName(null) }
        accountBar.addView(addTab)
    }

    private fun accountTab(label: String, color: Int, isActiveTab: Boolean): TextView {
        val tab = text(label, 14, ink)
        tab.isSingleLine = true
        tab.gravity = Gravity.CENTER_VERTICAL
        tab.setPadding(dp(12), dp(7), dp(14), dp(7))
        tab.maxWidth = dp(220)
        tab.ellipsize = TextUtils.TruncateAt.END
        val shape = background(if (isActiveTab) selected else surface, 18)
        shape.setStroke(dp(1), if (isActiveTab) color else outline)
        tab.background = RippleDrawable(
            ColorStateList.valueOf(if (darkTheme) 0x22FFFFFF else 0x18000000),
            shape,
            null
        )
        tab.isFocusable = true
        if (color != 0) {
            val dot = GradientDrawable()
            dot.shape = GradientDrawable.OVAL
            dot.setColor(color)
            dot.setSize(dp(10), dp(10))
            tab.setCompoundDrawablesRelativeWithIntrinsicBounds(dot, null, null, null)
            tab.compoundDrawablePadding = dp(8)
        }
        val params = LinearLayout.LayoutParams(-2, -2)
        params.marginEnd = dp(8)
        tab.layoutParams = params
        return tab
    }

    private fun refreshAccountLabels() {
        val currentStore = store ?: return
        renderAccountTabs()
        accountCount.text = if (currentStore.accounts().isEmpty()) {
            "Belum ada akun · Ketuk + Tambah"
        } else {
            currentStore.accounts().size.toString() +
                " akun · Cari akun · Tahan tab untuk opsi"
        }
    }

    private fun accountMenu(account: AccountStore.Account?) {
        if (store == null) {
            return
        }
        if (account == null) {
            editName(null)
            return
        }
        AlertDialog.Builder(this)
            .setTitle(account.name)
            .setItems(
                arrayOf("Ganti nama", "Hapus akun", "Cari akun", "Tentang aplikasi", "Keluar aplikasi")
            ) { _, which ->
                when (which) {
                    0 -> editName(account)
                    1 -> confirmDelete(account)
                    2 -> chooseAccount()
                    4 -> exitApp()
                    else -> showAbout()
                }
            }
            .show()
    }

    private fun editName(account: AccountStore.Account?) {
        val currentStore = store ?: return
        if (!supported) {
            checkSupport()
            return
        }
        val input = EditText(this)
        input.setTextColor(ink)
        input.isSingleLine = true
        input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        input.filters = arrayOf(InputFilter.LengthFilter(80))
        input.setText(account?.name ?: currentStore.nextName())
        input.selectAll()
        val container = FrameLayout(this)
        container.setPadding(dp(22), dp(8), dp(22), 0)
        container.addView(input, FrameLayout.LayoutParams(-1, -2))
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (account == null) "Tambah akun" else "Ganti nama akun")
            .setView(container)
            .setNegativeButton("Batal", null)
            .setPositiveButton(if (account == null) "Tambah" else "Simpan", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                try {
                    if (account == null) {
                        val added = currentStore.add(input.text.toString())
                        dialog.dismiss()
                        switchAccount(added.id)
                    } else {
                        currentStore.rename(account.id, input.text.toString())
                        refreshAccountLabels()
                        dialog.dismiss()
                    }
                } catch (unused: IOException) {
                    storageError()
                } catch (e: IllegalArgumentException) {
                    input.error = e.message
                }
            }
            input.requestFocus()
            dialog.window?.setSoftInputMode(5)
        }
        dialog.show()
    }

    private fun confirmDelete(account: AccountStore.Account) {
        AlertDialog.Builder(this)
            .setTitle("Hapus “" + account.name + "”?")
            .setMessage(
                "Login dan data web akun ini di aplikasi akan dihapus. " +
                    "Akun di layanan Muse tetap ada. Akun lain tidak terpengaruh."
            )
            .setNegativeButton("Batal", null)
            .setPositiveButton("Hapus") { _, _ -> deleteAccount(account) }
            .show()
    }

    private fun deleteAccount(account: AccountStore.Account) {
        val currentStore = store ?: return
        try {
            val wasActive = isActive(account.id)
            if (popupAccountId == account.id) {
                closePopup(null)
            }
            savedStates.remove(account.id)
            currentStore.remove(account.id)
            val removedView = views.remove(account.id)
            val profile = if (removedView != null) {
                WebViewCompat.getProfile(removedView)
            } else {
                ProfileStore.getInstance().getProfile(account.profileName())
            }
            if (profile != null) {
                profile.cookieManager.removeAllCookies(null)
                profile.cookieManager.flush()
                profile.webStorage.deleteAllData()
            }
            if (removedView != null) {
                destroyBrowser(removedView)
            }
            cleanDeletedProfiles()
            refreshAccountLabels()
            if (wasActive) {
                cancelFileChooser()
                val newActive = currentStore.active()
                if (newActive == null) {
                    showEmpty()
                } else {
                    switchAccount(newActive.id)
                }
            }
            toast("Akun dihapus.")
        } catch (unused: IOException) {
            storageError()
        }
    }

    private fun chooseAccount() {
        val currentStore = store ?: return
        if (currentStore.accounts().isEmpty()) {
            editName(null)
            return
        }
        val container = LinearLayout(this)
        container.orientation = LinearLayout.VERTICAL
        container.setPadding(dp(16), 0, dp(16), 0)
        val search = EditText(this)
        search.hint = "Cari nama akun…"
        search.setTextColor(ink)
        search.isSingleLine = true
        container.addView(search, LinearLayout.LayoutParams(-1, dp(56)))
        val list = ListView(this)
        container.addView(list, LinearLayout.LayoutParams(-1, dp(320)))
        val filtered = ArrayList<AccountStore.Account>()
        val adapter = ArrayAdapter<String>(this, android.R.layout.simple_list_item_1)
        list.adapter = adapter
        val applyFilter = Runnable {
            filtered.clear()
            adapter.clear()
            val query = search.text.toString().trim().lowercase(Locale.ROOT)
            val active = currentStore.active()
            for (account in currentStore.accounts()) {
                if (account.name.lowercase(Locale.ROOT).contains(query)) {
                    filtered.add(account)
                    val marker =
                        if (active != null && account.id == active.id) "●  " else "    "
                    adapter.add(marker + account.name)
                }
            }
        }
        applyFilter.run()
        search.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {}
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                applyFilter.run()
            }
        })
        val dialog = AlertDialog.Builder(this)
            .setTitle("Pilih akun")
            .setView(container)
            .setNegativeButton("Tutup", null)
            .setPositiveButton("＋ Tambah") { _, _ -> editName(null) }
            .create()
        list.setOnItemClickListener { _, _, position, _ ->
            val account = filtered[position]
            dialog.dismiss()
            switchAccount(account.id)
        }
        list.setOnItemLongClickListener { _, _, position, _ ->
            val account = filtered[position]
            dialog.dismiss()
            accountMenu(account)
            true
        }
        dialog.show()
    }

    private fun showAbout() {
        val scroll = ScrollView(this)
        val column = LinearLayout(this)
        column.orientation = LinearLayout.VERTICAL
        column.setPadding(dp(24), dp(4), dp(24), dp(8))
        scroll.addView(column, FrameLayout.LayoutParams(-1, -2))
        val description = text(
            "Aplikasi pengelola multiakun Muse dengan sesi login terpisah dalam satu aplikasi.",
            14, ink
        )
        description.setLineSpacing(dp(3).toFloat(), 1f)
        column.addView(description, LinearLayout.LayoutParams(-1, -2))
        val developer = text("Developer: Asep Rianto", 14, ink)
        developer.setTypeface(null, android.graphics.Typeface.BOLD)
        val developerParams = LinearLayout.LayoutParams(-1, -2)
        developerParams.topMargin = dp(20)
        column.addView(developer, developerParams)
        val contact = text("Kontak: @asep283", 14, accent)
        contact.setPadding(0, dp(12), 0, dp(12))
        contact.minHeight = dp(48)
        contact.gravity = Gravity.CENTER_VERTICAL
        contact.isFocusable = true
        contact.contentDescription = "Salin kontak developer @asep283"
        contact.setOnClickListener {
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager
            if (clipboard != null) {
                clipboard.setPrimaryClip(ClipData.newPlainText("Kontak developer", "@asep283"))
                if (Build.VERSION.SDK_INT < 33) {
                    toast("Kontak disalin.")
                }
            }
        }
        column.addView(contact, LinearLayout.LayoutParams(-1, -2))
        val version = try {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (unused: PackageManager.NameNotFoundException) {
            ""
        }
        if (!version.isNullOrEmpty()) {
            column.addView(text("Versi $version", 12, muted), LinearLayout.LayoutParams(-1, -2))
        }
        AlertDialog.Builder(this)
            .setTitle("Tentang Muse Akun")
            .setView(scroll)
            .setPositiveButton("Tutup", null)
            .show()
    }

    // ------------------------------------------------------------------
    // Browser management
    // ------------------------------------------------------------------

    private fun checkSupport() {
        supported = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
        if (supported) {
            return
        }
        showOverlay(
            "Perbarui WebView dulu",
            "Pemisahan sesi akun memerlukan Android System WebView atau Chrome versi terbaru. Perbarui lalu buka ulang aplikasi.",
            "Buka Play Store"
        ) {
            openExternal(
                Uri.parse("https://play.google.com/store/apps/details?id=com.google.android.webview")
            )
        }
    }

    private fun cleanDeletedProfiles() {
        val currentStore = store
        if (!supported || currentStore == null) {
            return
        }
        for (profileName in ArrayList(currentStore.pendingDeletes())) {
            try {
                // deleteProfile returns false while the profile is still in
                // use; only then keep it queued for the next launch instead
                // of dropping the pending deletion.
                val deleted = ProfileStore.getInstance().deleteProfile(profileName)
                if (deleted) {
                    currentStore.deletionComplete(profileName)
                }
            } catch (unused: IOException) {
                storageError()
                return
            } catch (unused: IllegalStateException) {
                // Profile still in use; retried on the next launch.
            }
        }
    }

    /** Profile, cookies, settings, and theme shared by main views and popups. */
    private fun configureWebView(webView: WebView, account: AccountStore.Account) {
        WebViewCompat.setProfile(webView, account.profileName())
        val cookieManager: CookieManager =
            WebViewCompat.getProfile(webView).cookieManager
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)
        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = true
        // All internal hosts are HTTPS-only; never load cleartext
        // subresources into a logged-in page.
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        settings.mediaPlaybackRequiresUserGesture = true
        settings.setSupportMultipleWindows(true)
        settings.javaScriptCanOpenWindowsAutomatically = false
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        settings.setSupportZoom(true)
        // Pinch zoom on, on-screen zoom buttons off.
        settings.builtInZoomControls = true
        settings.displayZoomControls = false
        if (WebViewFeature.isFeatureSupported(WebViewFeature.SAFE_BROWSING_ENABLE)) {
            WebSettingsCompat.setSafeBrowsingEnabled(settings, true)
        }
        settings.userAgentString = settings.userAgentString
            .replace("; wv", "")
            .replace(" Version/4.0", "")
        applyBrowserTheme(webView)
        webView.addJavascriptInterface(DownloadBridge(webView), "MuseAkunDownload")
    }

    private fun createBrowser(account: AccountStore.Account): WebView {
        val webView = WebView(this)
        try {
            configureWebView(webView, account)
            webView.webViewClient = BrowserClient(account.id)
            webView.webChromeClient = BrowserChrome(account.id)
            webView.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
                startDownload(webView, url, userAgent, contentDisposition, mimeType)
            }
            return webView
        } catch (e: RuntimeException) {
            webView.destroy()
            throw e
        }
    }

    private fun destroyBrowser(webView: WebView) {
        webView.removeJavascriptInterface("MuseAkunDownload")
        webView.stopLoading()
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.webChromeClient = null
        webView.webViewClient = WebViewClient()
        webView.destroy()
    }

    private fun switchAccount(id: String) {
        val currentStore = store
        if (currentStore == null || !supported || currentStore.find(id) == null) {
            return
        }
        val previous = activeView()
        try {
            currentStore.activate(id)
            cancelFileChooser()
            closePopup(null)
            hideFullScreen()
            if (previous != null) {
                flush(previous)
            }
            hideOverlay()
            var webView = views[id]
            if (webView == null) {
                trimViews(MAX_RESIDENT_VIEWS - 1, id)
                webView = try {
                    val created = createBrowser(currentStore.find(id)!!)
                    views[id] = created
                    content.addView(created, 0, FrameLayout.LayoutParams(-1, -1))
                    val saved = savedStates.remove(id)
                    if (saved == null || created.restoreState(saved) == null) {
                        created.loadUrl(currentStore.find(id)!!.url)
                    }
                    created
                } catch (unused: RuntimeException) {
                    showOverlay(
                        "Akun belum bisa dibuka",
                        "Coba buka ulang akun. Jika tetap gagal, perbarui Android System WebView.",
                        "Coba lagi"
                    ) { switchAccount(id) }
                    refreshAccountLabels()
                    return
                }
            }
            for ((viewId, view) in views) {
                val isCurrent = viewId == id
                view.visibility = if (isCurrent) View.VISIBLE else View.GONE
                if (!isCurrent || paused) {
                    view.onPause()
                } else {
                    view.onResume()
                }
                mute(view, !isCurrent || paused)
            }
            origin.text = hostLabel(webView.url)
            progress.progress = webView.progress
            progress.visibility = if (webView.progress >= 100) View.INVISIBLE else View.VISIBLE
            refreshAccountLabels()
        } catch (unused: IOException) {
            storageError()
        }
    }

    private fun trimViews(keep: Int, exceptId: String) {
        val iterator = views.entries.iterator()
        while (views.size > keep && iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key != exceptId) {
                flush(entry.value)
                val state = Bundle()
                entry.value.saveState(state)
                savedStates[entry.key] = state
                iterator.remove()
                destroyBrowser(entry.value)
            }
        }
    }

    private fun activeView(): WebView? {
        val active = store?.active() ?: return null
        return views[active.id]
    }

    private fun isActive(id: String): Boolean {
        val active = store?.active() ?: return false
        return active.id == id
    }

    private fun reloadActive() {
        val active = activeView()
        if (active != null) {
            hideOverlay()
            active.reload()
            return
        }
        val account = store?.active() ?: return
        switchAccount(account.id)
    }

    private fun navigateBack() {
        if (fullScreen != null) {
            hideFullScreen()
            return
        }
        val popup = popupView
        if (popup != null) {
            if (popup.canGoBack()) {
                popup.goBack()
            } else {
                closePopup(null)
            }
            return
        }
        val active = activeView()
        if (active == null || !active.canGoBack()) {
            moveTaskToBack(true)
        } else {
            hideOverlay()
            active.goBack()
        }
    }

    private fun flush(webView: WebView) {
        WebViewCompat.getProfile(webView).cookieManager.flush()
    }

    private fun mute(webView: WebView, mutedAudio: Boolean) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MUTE_AUDIO)) {
            WebViewCompat.setAudioMuted(webView, mutedAudio)
        }
    }

    private fun cancelFileChooser() {
        val callback = fileCallback
        if (callback != null) {
            fileCallback = null
            callback.onReceiveValue(null)
        }
    }

    private fun hideFullScreen() {
        val container = fullScreen ?: return
        (container.parent as? ViewGroup)?.removeView(container)
        fullScreen = null
        root.visibility = View.VISIBLE
        val callback = fullScreenCallback
        if (callback != null) {
            fullScreenCallback = null
            callback.onCustomViewHidden()
        }
    }

    private fun exitApp() {
        cancelFileChooser()
        closePopup(null)
        hideFullScreen()
        for (webView in views.values) {
            flush(webView)
        }
        store?.awaitWrites()
        finishAndRemoveTask()
    }

    // ------------------------------------------------------------------
    // Links and downloads
    // ------------------------------------------------------------------

    private fun openExternal(uri: Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (unused: ActivityNotFoundException) {
            toast("Tidak ada aplikasi untuk membuka tautan ini.")
        }
    }

    private fun handleIntentLink(uri: Uri) {
        try {
            val intent = Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)
            if (intent.resolveActivity(packageManager) != null) {
                startActivity(intent)
                return
            }
            val fallback = intent.getStringExtra("browser_fallback_url")
            if (!fallback.isNullOrEmpty()) {
                openExternal(Uri.parse(fallback))
                return
            }
            val targetPackage = intent.`package`
            if (!targetPackage.isNullOrEmpty()) {
                openExternal(Uri.parse("market://details?id=$targetPackage"))
                return
            }
            toast("Tidak ada aplikasi untuk membuka tautan ini.")
        } catch (e: Exception) {
            toast("Tidak ada aplikasi untuk membuka tautan ini.")
        }
    }

    private fun startDownload(
        webView: WebView,
        url: String?,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?
    ) {
        if (url.isNullOrEmpty()) {
            return
        }
        if (url.startsWith("blob:")) {
            downloadBlob(webView, url, contentDisposition, mimeType)
            return
        }
        if (url.startsWith("data:")) {
            downloadDataUrl(url, contentDisposition, mimeType)
            return
        }
        val scheme = Uri.parse(url).scheme
        if (scheme != "https" && scheme != "http") {
            toast("Unduhan jenis ini belum didukung aplikasi.")
            return
        }
        try {
            val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
            val request = DownloadManager.Request(Uri.parse(url))
            if (!mimeType.isNullOrEmpty()) {
                request.setMimeType(mimeType)
            }
            val cookie = WebViewCompat.getProfile(webView).cookieManager.getCookie(url)
            if (!cookie.isNullOrEmpty()) {
                request.addRequestHeader("Cookie", cookie)
            }
            if (!userAgent.isNullOrEmpty()) {
                request.addRequestHeader("User-Agent", userAgent)
            }
            request.setTitle(fileName)
            request.setNotificationVisibility(
                DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
            )
            @Suppress("DEPRECATION")
            request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
            val manager = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
            val id = manager.enqueue(request)
            downloadNames[id] = fileName
            toast("Mengunduh $fileName…")
        } catch (e: Exception) {
            toast("Unduhan belum bisa dimulai.")
        }
    }

    /** blob: URLs only exist inside the page; fetch the bytes via JS. */
    private fun downloadBlob(
        webView: WebView,
        url: String,
        contentDisposition: String?,
        mimeType: String?
    ) {
        val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
        toast("Mengunduh $fileName…")
        val script = """
            (function() {
              var name = ${JSONObject.quote(fileName)};
              var fallbackMime = ${JSONObject.quote(mimeType ?: "application/octet-stream")};
              fetch(${JSONObject.quote(url)}).then(function(r) { return r.blob(); }).then(function(b) {
                if (b.size > 31457280) { MuseAkunDownload.failed(); return; }
                var reader = new FileReader();
                reader.onload = function() {
                  MuseAkunDownload.saveBase64(name, b.type || fallbackMime, reader.result);
                };
                reader.onerror = function() { MuseAkunDownload.failed(); };
                reader.readAsDataURL(b);
              }).catch(function() { MuseAkunDownload.failed(); });
            })();
        """.trimIndent()
        webView.evaluateJavascript(script, null)
    }

    private fun downloadDataUrl(url: String, contentDisposition: String?, mimeType: String?) {
        try {
            val comma = url.indexOf(',')
            if (comma < 0) {
                throw IllegalArgumentException("data URL tidak valid")
            }
            val header = url.substring(5, comma)
            val data = url.substring(comma + 1)
            val mime = header.substringBefore(';').ifEmpty { mimeType ?: "text/plain" }
            val fileName = URLUtil.guessFileName(url, contentDisposition, mime)
            val bytes = if (header.contains("base64")) {
                Base64.decode(data, Base64.DEFAULT)
            } else {
                Uri.decode(data).toByteArray(Charsets.UTF_8)
            }
            saveDownloadBytes(fileName, mime, bytes)
        } catch (e: Exception) {
            toast("Unduhan belum bisa dimulai.")
        }
    }

    /** Saves bytes to the public Downloads folder (app folder before API 29). */
    private fun saveDownloadBytes(fileName: String, mimeType: String?, bytes: ByteArray) {
        val safeName = fileName.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "unduhan" }
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
                    if (!mimeType.isNullOrEmpty()) {
                        put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                    }
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val collection = MediaStore.Downloads.getContentUri(
                    MediaStore.VOLUME_EXTERNAL_PRIMARY
                )
                val item = contentResolver.insert(collection, values)
                    ?: throw IOException("MediaStore menolak berkas")
                contentResolver.openOutputStream(item)?.use { it.write(bytes) }
                    ?: throw IOException("Berkas tidak bisa ditulis")
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                contentResolver.update(item, values, null, null)
            } else {
                val dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                    ?: throw IOException("Folder unduhan tidak tersedia")
                FileOutputStream(File(dir, safeName)).use { it.write(bytes) }
            }
            toast("Unduhan selesai: $safeName")
        } catch (e: Exception) {
            toast("Unduhan gagal disimpan.")
        }
    }

    /**
     * Receives blob download bytes from the page. Only pages on internal
     * hosts may save files; anything else is refused.
     */
    private inner class DownloadBridge(view: WebView) {
        private val viewRef = WeakReference(view)

        @JavascriptInterface
        fun saveBase64(fileName: String, mimeType: String, dataUrl: String) {
            runOnUiThread {
                val host = Uri.parse(viewRef.get()?.url ?: "").host
                if (!isInternalHost(host)) {
                    toast("Unduhan diblokir demi keamanan.")
                    return@runOnUiThread
                }
                try {
                    val base64 = dataUrl.substringAfter(',', dataUrl)
                    val bytes = Base64.decode(base64, Base64.DEFAULT)
                    if (bytes.size > 31_457_280) {
                        toast("Berkas terlalu besar untuk diunduh dari aplikasi.")
                        return@runOnUiThread
                    }
                    saveDownloadBytes(fileName, mimeType, bytes)
                } catch (e: Exception) {
                    toast("Unduhan gagal disimpan.")
                }
            }
        }

        @JavascriptInterface
        fun failed() {
            runOnUiThread { toast("Unduhan belum bisa dimulai.") }
        }
    }

    // ------------------------------------------------------------------
    // Overlay and theme
    // ------------------------------------------------------------------

    private fun showEmpty() {
        refreshAccountLabels()
        origin.text = "muse.ai"
        progress.visibility = View.INVISIBLE
        showOverlay(
            "Belum ada akun",
            "Tambahkan akun Muse pertamamu, lalu login seperti biasa.",
            "+ Tambah akun"
        ) { editName(null) }
    }

    private fun showOverlay(
        heading: String,
        detail: String,
        actionLabel: String,
        action: () -> Unit
    ) {
        hideOverlay()
        val container = LinearLayout(this)
        container.orientation = LinearLayout.VERTICAL
        container.gravity = Gravity.CENTER
        container.setPadding(dp(32), dp(32), dp(32), dp(32))
        container.setBackgroundColor(bg)
        overlay = container
        if (heading == "Belum ada akun") {
            val image = ImageView(this)
            image.setImageResource(
                if (darkTheme) R.drawable.ic_launcher_dark else R.drawable.ic_launcher_light
            )
            image.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            overlayMark = image
            container.addView(image, LinearLayout.LayoutParams(dp(72), dp(72)))
        } else {
            val mark = text("!", 40, accent)
            mark.gravity = Gravity.CENTER
            overlayMark = mark
            container.addView(mark, LinearLayout.LayoutParams(dp(72), dp(72)))
        }
        val headingView = text(heading, 20, ink)
        headingView.gravity = Gravity.CENTER
        headingView.setTypeface(null, android.graphics.Typeface.BOLD)
        headingView.setPadding(0, dp(8), 0, dp(8))
        overlayHeading = headingView
        container.addView(headingView)
        val detailView = text(detail, 14, muted)
        detailView.gravity = Gravity.CENTER
        overlayDetail = detailView
        container.addView(detailView)
        val actionView = button(actionLabel) { action() }
        actionView.background = touchBackground(ACCENT_BUTTON, 16)
        actionView.setTextColor(Color.WHITE)
        actionView.setTypeface(null, android.graphics.Typeface.BOLD)
        actionView.textSize = 15f
        actionView.setPadding(dp(22), dp(12), dp(22), dp(12))
        overlayAction = actionView
        val actionParams = LinearLayout.LayoutParams(-2, dp(50))
        actionParams.topMargin = dp(20)
        container.addView(actionView, actionParams)
        content.addView(container, FrameLayout.LayoutParams(-1, -1))
    }

    private fun hideOverlay() {
        val current = overlay
        if (current != null) {
            content.removeView(current)
            overlay = null
        }
        overlayMark = null
        overlayHeading = null
        overlayDetail = null
        overlayAction = null
    }

    private fun chooseTheme() {
        val modes = arrayOf("system", "light", "dark")
        val checked = when (themeMode) {
            "light" -> 1
            "dark" -> 2
            else -> 0
        }
        AlertDialog.Builder(this)
            .setTitle("Tema tampilan")
            .setSingleChoiceItems(arrayOf("Ikuti sistem", "Terang", "Gelap"), checked) { dialog, which ->
                dialog.dismiss()
                if (modes[which] == themeMode) {
                    return@setSingleChoiceItems
                }
                val saved = getSharedPreferences(THEME_PREFS, MODE_PRIVATE)
                    .edit()
                    .putString(THEME_KEY, modes[which])
                    .commit()
                if (!saved) {
                    storageError()
                } else {
                    pendingLauncherIcon = true
                    applyThemeInPlace()
                }
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun configureTheme() {
        themeMode = getSharedPreferences(THEME_PREFS, MODE_PRIVATE)
            .getString(THEME_KEY, "system") ?: "system"
        val systemDark =
            (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
        darkTheme = themeMode == "dark" || (themeMode != "light" && systemDark)
        val style = if (darkTheme) R.style.AppTheme else R.style.AppThemeLight
        setTheme(style)
        val newTheme = resources.newTheme()
        newTheme.applyStyle(style, true)
        theme.setTo(newTheme)
        if (darkTheme) {
            bg = -15789803
            panel = -15328991
            ink = -1578514
            muted = -7696224
            accent = -9663233
            surface = -14933975
            selected = -14012080
            outline = -14012613
        } else {
            bg = -657412
            panel = -1
            ink = -15195589
            muted = -10983552
            accent = -12166708
            surface = -986118
            selected = -1577473
            outline = -2629649
        }
    }

    private fun applyThemeInPlace() {
        configureTheme()
        updateSystemColors()
        root.setBackgroundColor(bg)
        header.setBackgroundColor(panel)
        titleLabel.setTextColor(ink)
        developerLabel.setTextColor(muted)
        footerLabel.setTextColor(muted)
        accountCount.setTextColor(muted)
        origin.setTextColor(muted)
        progress.progressTintList = ColorStateList.valueOf(accent)
        for (control in toolbarControls) {
            if (control is ImageButton) {
                control.imageTintList = ColorStateList.valueOf(muted)
                control.background = touchBackground(0, 14)
            } else if (control is TextView) {
                control.setTextColor(muted)
                control.background = touchBackground(0, 12)
            }
        }
        renderAccountTabs()
        val currentOverlay = overlay
        if (currentOverlay != null) {
            currentOverlay.setBackgroundColor(bg)
            val mark = overlayMark
            if (mark is ImageView) {
                mark.setImageResource(
                    if (darkTheme) R.drawable.ic_launcher_dark else R.drawable.ic_launcher_light
                )
            } else if (mark is TextView) {
                mark.setTextColor(accent)
            }
            overlayHeading?.setTextColor(ink)
            overlayDetail?.setTextColor(muted)
            overlayAction?.background = touchBackground(ACCENT_BUTTON, 16)
        }
        for (webView in views.values) {
            applyBrowserTheme(webView)
        }
    }

    private fun applyBrowserTheme(webView: WebView) {
        webView.setBackgroundColor(bg)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(webView.settings, darkTheme)
        }
        val configuration = Configuration(resources.configuration)
        configuration.uiMode =
            (configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                if (darkTheme) {
                    Configuration.UI_MODE_NIGHT_YES
                } else {
                    Configuration.UI_MODE_NIGHT_NO
                }
        webView.dispatchConfigurationChanged(configuration)
        webView.invalidate()
    }

    private fun updateSystemColors() {
        window.statusBarColor = bg
        window.navigationBarColor = bg
        window.setBackgroundDrawable(ColorDrawable(bg))
        val controller = ViewCompat.getWindowInsetsController(window.decorView)
        controller?.isAppearanceLightStatusBars = !darkTheme
        controller?.isAppearanceLightNavigationBars = !darkTheme
    }

    private fun syncLauncherIcon() {
        val target = when (themeMode) {
            "light" -> "LauncherLight"
            "dark" -> "LauncherDark"
            else -> "Launcher"
        }
        val aliases = arrayOf("Launcher", "LauncherLight", "LauncherDark")
        val packageManager = packageManager
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                val changes = ArrayList<PackageManager.ComponentEnabledSetting>()
                for (alias in aliases) {
                    val component = ComponentName(this, "$packageName.$alias")
                    val state = if (alias == target) {
                        PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                    } else {
                        PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                    }
                    if (packageManager.getComponentEnabledSetting(component) != state) {
                        changes.add(
                            PackageManager.ComponentEnabledSetting(
                                component,
                                state,
                                PackageManager.DONT_KILL_APP
                            )
                        )
                    }
                }
                if (changes.isNotEmpty()) {
                    packageManager.setComponentEnabledSettings(changes)
                }
                return
            }
            val targetComponent = ComponentName(this, "$packageName.$target")
            if (packageManager.getComponentEnabledSetting(targetComponent) !=
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            ) {
                packageManager.setComponentEnabledSetting(
                    targetComponent,
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP
                )
            }
            for (alias in aliases) {
                if (alias != target) {
                    val component = ComponentName(this, "$packageName.$alias")
                    if (packageManager.getComponentEnabledSetting(component) !=
                        PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                    ) {
                        packageManager.setComponentEnabledSetting(
                            component,
                            PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                            PackageManager.DONT_KILL_APP
                        )
                    }
                }
            }
        } catch (e: RuntimeException) {
            Log.w("MuseAkun", "Launcher icon update unavailable", e)
        }
    }

    // ------------------------------------------------------------------
    // Small view helpers
    // ------------------------------------------------------------------

    private fun text(value: String, sizeSp: Int, color: Int): TextView {
        val view = TextView(this)
        view.text = value
        view.textSize = sizeSp.toFloat()
        view.setTextColor(color)
        return view
    }

    private fun button(label: String, action: () -> Unit): TextView {
        val view = text(label, 14, ink)
        view.gravity = Gravity.CENTER
        view.isSingleLine = true
        view.setPadding(dp(16), 0, dp(16), 0)
        view.background = touchBackground(surface, 14)
        view.minHeight = dp(48)
        view.setOnClickListener { action() }
        view.isFocusable = true
        return view
    }

    private fun textButton(label: String, description: String, action: () -> Unit): TextView {
        val view = text(label, 25, muted)
        view.gravity = Gravity.CENTER
        view.contentDescription = description
        view.isFocusable = true
        view.setOnClickListener { action() }
        view.background = touchBackground(0, 12)
        return view
    }

    private fun iconButton(iconRes: Int, description: String, action: () -> Unit): ImageButton {
        val view = ImageButton(this)
        view.setImageResource(iconRes)
        view.imageTintList = ColorStateList.valueOf(muted)
        view.setPadding(dp(12), dp(12), dp(12), dp(12))
        view.background = touchBackground(0, 14)
        view.contentDescription = description
        view.setOnClickListener { action() }
        return view
    }

    private fun row(): LinearLayout {
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.HORIZONTAL
        layout.gravity = Gravity.CENTER_VERTICAL
        return layout
    }

    private fun background(color: Int, radiusDp: Int): GradientDrawable {
        val drawable = GradientDrawable()
        drawable.setColor(color)
        drawable.cornerRadius = dp(radiusDp).toFloat()
        return drawable
    }

    private fun touchBackground(color: Int, radiusDp: Int): RippleDrawable {
        return RippleDrawable(
            ColorStateList.valueOf(if (darkTheme) 0x22FFFFFF else 0x18000000),
            background(color, radiusDp),
            background(Color.WHITE, radiusDp)
        )
    }

    private fun dp(value: Int): Int {
        return Math.round(value * resources.displayMetrics.density)
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun storageError() {
        toast("Gagal menyimpan data. Periksa ruang penyimpanan HP.")
    }

    private fun hostLabel(url: String?): String {
        val host = if (url == null) null else Uri.parse(url).host
        return host ?: "muse.ai"
    }

    companion object {
        private const val FILE_REQUEST = 100
        private const val MAX_RESIDENT_VIEWS = 3
        private const val THEME_KEY = "mode"
        private const val THEME_PREFS = "appearance"
        private const val ACCENT_BUTTON = -12166708
        private val ACCOUNT_COLORS = intArrayOf(
            -9663233, -8658776, -12422, -30047, -4351233, -9971483
        )

        private fun domain(host: String?, domain: String): Boolean {
            if (host == null) {
                return false
            }
            val lower = host.lowercase(Locale.ROOT)
            return lower == domain || lower.endsWith(".$domain")
        }

        private fun isMuseHost(host: String?): Boolean = domain(host, "muse.ai")

        private fun isInternalHost(host: String?): Boolean {
            return isMuseHost(host) ||
                domain(host, "meta.com") ||
                domain(host, "meta.ai") ||
                domain(host, "facebook.com") ||
                domain(host, "fb.com") ||
                domain(host, "instagram.com") ||
                domain(host, "fbcdn.net") ||
                domain(host, "fbsbx.com") ||
                // Exact auth hosts, so a Google/Apple sign-in redirect (when
                // the site offers one) can finish inside the account instead
                // of being handed to the external browser mid-flow.
                domain(host, "accounts.google.com") ||
                domain(host, "appleid.apple.com")
        }
    }
}
