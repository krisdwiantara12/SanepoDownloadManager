package com.sanepo.download.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.TimePickerDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.sanepo.download.R
import com.sanepo.download.SanepoDmApp
import com.sanepo.download.engine.AppUpdateManager
import com.sanepo.download.engine.DownloadStore
import com.sanepo.download.engine.DownloadUtils
import com.sanepo.download.engine.HttpConnectionHelper
import com.sanepo.download.engine.SocialMediaExtractor
import com.sanepo.download.engine.StorageExportHelper
import com.sanepo.download.engine.YtDlpEngine
import com.sanepo.download.engine.ZipArchiveHelper
import com.sanepo.download.model.DownloadCategory
import com.sanepo.download.model.DownloadSortMode
import com.sanepo.download.model.DownloadStatus
import com.sanepo.download.model.DownloadTask
import com.sanepo.download.model.GlobalDmSettings
import com.sanepo.download.model.GrabbedMediaItem
import com.sanepo.download.model.PageLinkItem
import com.sanepo.download.model.UrlProbeResult
import com.sanepo.download.service.DownloadService
import org.json.JSONArray
import java.net.URLEncoder
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity(), DownloadStore.Observer {

    private enum class Tab { DOWNLOADS, BROWSER, CATEGORIES }

    private val uiHandler = Handler(Looper.getMainLooper())
    private val probeExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "SanepoDmUiWorker").apply { isDaemon = true }
    }

    private var currentTab = Tab.DOWNLOADS
    private var selectedCategoryFilter: DownloadCategory? = null
    private var searchQuery: String = ""
    private var sortMode: DownloadSortMode = DownloadSortMode.NEWEST
    private var lastClipboardPrompted: String? = null
    private var lastCategoryStatsSig: String? = null
    private var downloadService: DownloadService? = null
    private var serviceBound = false
    private var browserInitialized = false
    private var activityResumed = false
    private var pendingRefreshTaskId: String? = null

    @Volatile
    private var browserUserAgent: String = HttpConnectionHelper.DEFAULT_USER_AGENT

    @Volatile
    private var currentBrowserPageUrl: String? = null

    private lateinit var taskAdapter: DownloadTaskAdapter

    // Views
    private lateinit var tvHeaderSpeedSummary: TextView
    private lateinit var viewUpdateBadge: View
    private lateinit var panelDownloads: View
    private lateinit var panelBrowser: View
    private lateinit var panelSettings: View

    private lateinit var btnAddUrl: Button
    private lateinit var btnAddBatch: Button
    private lateinit var btnPauseResumeAll: Button
    private lateinit var tvRuleStatusLine: TextView
    private lateinit var etSearchDownloads: EditText
    private lateinit var btnSortDownloads: Button
    private lateinit var categoryChipContainer: LinearLayout
    private lateinit var rvDownloads: RecyclerView
    private lateinit var emptyDownloadsState: View
    private lateinit var tvEmptyTitle: TextView
    private lateinit var tvEmptySubtitle: TextView

    private lateinit var etBrowserUrl: EditText
    private lateinit var btnToggleDesktopMode: Button
    private lateinit var progressWebLoad: ProgressBar
    private lateinit var bannerRefreshLinkMode: View
    private lateinit var tvRefreshLinkInfo: TextView
    private lateinit var btnCancelRefreshMode: Button
    private lateinit var bannerWebError: View
    private lateinit var tvWebErrorMsg: TextView
    private lateinit var webViewGrabber: WebView
    private lateinit var tvGrabberCount: TextView
    private lateinit var btnScanAllPageLinks: Button
    private lateinit var btnOpenGrabbedList: Button

    private lateinit var tvStorageFreeInfo: TextView
    private lateinit var categoryStatsContainer: LinearLayout
    private lateinit var tvSetSegVal: TextView
    private lateinit var tvSetConcVal: TextView
    private lateinit var cbDynamicSplit: CheckBox
    private lateinit var btnSpeedLimitPicker: Button
    private lateinit var cbWifiOnly: CheckBox
    private lateinit var cbBatteryGuard: CheckBox
    private lateinit var cbChargingOnly: CheckBox
    private lateinit var cbClipboardWatch: CheckBox
    private lateinit var cbStopQueueDone: CheckBox
    private lateinit var cbPopupBlocker: CheckBox
    private lateinit var btnPickStopSchedule: Button
    private lateinit var btnClearStopSchedule: Button
    private lateinit var btnImportTxt: Button
    private lateinit var btnExportTxt: Button
    private lateinit var tvYtDlpVersionStatus: TextView
    private lateinit var btnUpdateYtDlpStable: Button
    private lateinit var btnUpdateYtDlpNightly: Button
    private var ytDlpVersionChecked = false

    private lateinit var tabViews: Map<Tab, Triple<View, ImageView, TextView>>

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {}

    private val exportTxtLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        probeExecutor.execute {
            val content = DownloadUtils.formatUrlExportList(DownloadStore.getTasksSorted(), onlyIncomplete = false)
            val ok = runCatching {
                contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use { it.write(content) }
            }.isSuccess
            uiHandler.post {
                val msg = if (ok) "Daftar tautan berhasil diekspor ke berkas .txt" else "Gagal menulis berkas ekspor .txt"
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private val importTxtLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        probeExecutor.execute {
            val rawText = runCatching {
                contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            }.getOrNull().orEmpty()
            val urls = DownloadUtils.expandBatchUrls(rawText, maxUrls = 100)
            uiHandler.post {
                if (urls.isEmpty()) {
                    Toast.makeText(this, "Tidak ditemukan URL HTTP/HTTPS di dalam berkas tersebut.", Toast.LENGTH_SHORT).show()
                } else {
                    val count = DownloadStore.createBatchTasks(
                        context = this,
                        urls = urls,
                        connections = DownloadStore.getSettings().defaultSegments
                    )
                    DownloadService.wakeup(this)
                    selectTab(Tab.DOWNLOADS)
                    Toast.makeText(this, "$count tautan berhasil diimpor ke antrean.", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            downloadService = (binder as? DownloadService.LocalBinder)?.getService()
            serviceBound = true
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            downloadService = null
            serviceBound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DownloadStore.init(this)
        WindowCompat.setDecorFitsSystemWindows(window, true)
        setContentView(R.layout.activity_main)

        bindViews()
        setupInsets()
        setupAdapters()
        setupCategoryChips()
        setupInteractions()
        selectTab(Tab.DOWNLOADS)

        // Zero-Idle-Drain: only wake foreground service if runnable tasks exist
        DownloadService.wakeupIfNeeded(this)
        requestNecessaryPermissions()
        handleIncomingIntent(intent)
        checkSilentOtaBadge()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (currentTab == Tab.BROWSER && browserInitialized && webViewGrabber.canGoBack()) {
                    webViewGrabber.goBack()
                } else if (currentTab != Tab.DOWNLOADS) {
                    selectTab(Tab.DOWNLOADS)
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        bindService(Intent(this, DownloadService::class.java), serviceConnection, Context.BIND_AUTO_CREATE)
        DownloadStore.addObserver(this)
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        syncWebViewLifecycle()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && DownloadStore.getSettings().clipboardMonitorEnabled) {
            uiHandler.postDelayed({
                if (!isFinishing && !isDestroyed) {
                    checkClipboardForNewUrl()
                }
            }, 180L)
        }
    }

    override fun onPause() {
        activityResumed = false
        syncWebViewLifecycle()
        super.onPause()
    }

    override fun onStop() {
        DownloadStore.removeObserver(this)
        if (serviceBound) {
            unbindService(serviceConnection)
            serviceBound = false
            downloadService = null
        }
        super.onStop()
    }

    override fun onDestroy() {
        uiHandler.removeCallbacksAndMessages(null)
        probeExecutor.shutdownNow()
        if (browserInitialized) {
            webViewGrabber.destroy()
        }
        super.onDestroy()
    }

    override fun onDownloadsUpdated(
        tasks: List<DownloadTask>,
        settings: GlobalDmSettings,
        grabbedMedia: List<GrabbedMediaItem>
    ) {
        val activeTasks = tasks.filter {
            it.status == DownloadStatus.DOWNLOADING ||
                it.status == DownloadStatus.ASSEMBLING ||
                it.status == DownloadStatus.PROBING
        }
        val totalSpeed = activeTasks.sumOf { it.speedBytesPerSec }
        tvHeaderSpeedSummary.text = "${activeTasks.size} aktif · ${DownloadUtils.formatSpeed(totalSpeed)}"

        val netMode = when {
            settings.chargingOnly -> "Hanya Saat Dicas"
            settings.wifiOnly -> "Hanya Wi-Fi"
            else -> "Semua Jaringan"
        }
        val limitText = if (settings.speedLimitKbps > 0) "${settings.speedLimitKbps} KB/s" else "Tanpa Batas"
        tvRuleStatusLine.text =
            "Segmen: ${settings.defaultSegments} | Antrean: ${settings.maxConcurrentDownloads} | $netMode | Batas: $limitText"

        val hasRunningOrQueued = tasks.any {
            it.status == DownloadStatus.DOWNLOADING ||
                it.status == DownloadStatus.QUEUED ||
                it.status == DownloadStatus.PROBING
        }
        btnPauseResumeAll.text = if (hasRunningOrQueued) "Jeda Semua" else "Lanjut Semua"

        val categoryFiltered = if (selectedCategoryFilter == null) {
            tasks
        } else {
            tasks.filter { it.category == selectedCategoryFilter }
        }
        val q = searchQuery.trim().lowercase(Locale.ROOT)
        val queryFiltered = if (q.isEmpty()) {
            categoryFiltered
        } else {
            categoryFiltered.filter {
                it.fileName.lowercase(Locale.ROOT).contains(q) ||
                    it.url.lowercase(Locale.ROOT).contains(q) ||
                    it.category.label.lowercase(Locale.ROOT).contains(q)
            }
        }
        val filtered = when (sortMode) {
            DownloadSortMode.NEWEST -> queryFiltered
            DownloadSortMode.NAME_ASC -> queryFiltered.sortedBy { it.fileName.lowercase(Locale.ROOT) }
            DownloadSortMode.SIZE_DESC -> queryFiltered.sortedByDescending { maxOf(it.totalBytes, it.downloadedBytes) }
            DownloadSortMode.PROGRESS_DESC -> queryFiltered.sortedByDescending { it.overallPercent() }
        }
        taskAdapter.submitList(filtered)

        if (filtered.isEmpty()) {
            emptyDownloadsState.visibility = View.VISIBLE
            if (q.isNotEmpty()) {
                tvEmptyTitle.text = "Tidak ditemukan \"$searchQuery\""
                tvEmptySubtitle.text = "Coba kata kunci lain atau hapus teks pencarian."
            } else if (selectedCategoryFilter == null) {
                tvEmptyTitle.text = "Belum ada antrean unduhan"
                tvEmptySubtitle.text =
                    "Ketuk + Tambah URL, Bagikan link dari Chrome/Telegram/Sosmed, atau buka tab Browser."
            } else {
                tvEmptyTitle.text = "Belum ada berkas ${selectedCategoryFilter?.label}"
                tvEmptySubtitle.text = "Unduh berkas kategori ini lewat + Tambah URL atau tab Browser."
            }
        } else {
            emptyDownloadsState.visibility = View.GONE
        }

        refreshGrabberTrayControls(grabbedMedia)

        renderSettingsAndCategoryStats(tasks, settings)
    }

    private fun bindViews() {
        tvHeaderSpeedSummary = findViewById(R.id.tvHeaderSpeedSummary)
        viewUpdateBadge = findViewById(R.id.viewUpdateBadge)
        panelDownloads = findViewById(R.id.panelDownloads)
        panelBrowser = findViewById(R.id.panelBrowser)
        panelSettings = findViewById(R.id.panelSettings)

        btnAddUrl = findViewById(R.id.btnAddUrl)
        btnAddBatch = findViewById(R.id.btnAddBatch)
        btnPauseResumeAll = findViewById(R.id.btnPauseResumeAll)
        tvRuleStatusLine = findViewById(R.id.tvRuleStatusLine)
        etSearchDownloads = findViewById(R.id.etSearchDownloads)
        btnSortDownloads = findViewById(R.id.btnSortDownloads)
        categoryChipContainer = findViewById(R.id.categoryChipContainer)
        rvDownloads = findViewById(R.id.rvDownloads)
        emptyDownloadsState = findViewById(R.id.emptyDownloadsState)
        tvEmptyTitle = findViewById(R.id.tvEmptyTitle)
        tvEmptySubtitle = findViewById(R.id.tvEmptySubtitle)

        etBrowserUrl = findViewById(R.id.etBrowserUrl)
        btnToggleDesktopMode = findViewById(R.id.btnToggleDesktopMode)
        progressWebLoad = findViewById(R.id.progressWebLoad)
        bannerRefreshLinkMode = findViewById(R.id.bannerRefreshLinkMode)
        tvRefreshLinkInfo = findViewById(R.id.tvRefreshLinkInfo)
        btnCancelRefreshMode = findViewById(R.id.btnCancelRefreshMode)
        bannerWebError = findViewById(R.id.bannerWebError)
        tvWebErrorMsg = findViewById(R.id.tvWebErrorMsg)
        webViewGrabber = findViewById(R.id.webViewGrabber)
        tvGrabberCount = findViewById(R.id.tvGrabberCount)
        btnScanAllPageLinks = findViewById(R.id.btnScanAllPageLinks)
        btnOpenGrabbedList = findViewById(R.id.btnOpenGrabbedList)

        tvStorageFreeInfo = findViewById(R.id.tvStorageFreeInfo)
        categoryStatsContainer = findViewById(R.id.categoryStatsContainer)
        tvSetSegVal = findViewById(R.id.tvSetSegVal)
        tvSetConcVal = findViewById(R.id.tvSetConcVal)
        cbDynamicSplit = findViewById(R.id.cbDynamicSplit)
        btnSpeedLimitPicker = findViewById(R.id.btnSpeedLimitPicker)
        cbWifiOnly = findViewById(R.id.cbWifiOnly)
        cbBatteryGuard = findViewById(R.id.cbBatteryGuard)
        cbChargingOnly = findViewById(R.id.cbChargingOnly)
        cbClipboardWatch = findViewById(R.id.cbClipboardWatch)
        cbStopQueueDone = findViewById(R.id.cbStopQueueDone)
        cbPopupBlocker = findViewById(R.id.cbPopupBlocker)
        btnPickStopSchedule = findViewById(R.id.btnPickStopSchedule)
        btnClearStopSchedule = findViewById(R.id.btnClearStopSchedule)
        btnImportTxt = findViewById(R.id.btnImportTxt)
        btnExportTxt = findViewById(R.id.btnExportTxt)
        tvYtDlpVersionStatus = findViewById(R.id.tvYtDlpVersionStatus)
        btnUpdateYtDlpStable = findViewById(R.id.btnUpdateYtDlpStable)
        btnUpdateYtDlpNightly = findViewById(R.id.btnUpdateYtDlpNightly)

        tabViews = mapOf(
            Tab.DOWNLOADS to Triple(findViewById(R.id.tabDownloads), findViewById(R.id.ivTabDownloads), findViewById(R.id.tvTabDownloads)),
            Tab.BROWSER to Triple(findViewById(R.id.tabBrowser), findViewById(R.id.ivTabBrowser), findViewById(R.id.tvTabBrowser)),
            Tab.CATEGORIES to Triple(findViewById(R.id.tabCategories), findViewById(R.id.ivTabCategories), findViewById(R.id.tvTabCategories))
        )
    }

    private fun setupInsets() {
        val root = findViewById<View>(R.id.mainRoot)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars: Insets = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }

    private fun setupAdapters() {
        taskAdapter = DownloadTaskAdapter(
            onPrimaryAction = { task ->
                when (task.status) {
                    DownloadStatus.DOWNLOADING, DownloadStatus.QUEUED, DownloadStatus.PROBING, DownloadStatus.SCHEDULED -> {
                        val svc = downloadService
                        if (svc != null) {
                            svc.pauseTask(task.id)
                        } else {
                            DownloadStore.mutateTask(task.id, saveToDisk = true, forceUi = true) {
                                copy(status = DownloadStatus.PAUSED, nextRetryAtMs = null, speedBytesPerSec = 0L, activeConnections = 0)
                            }
                            DownloadService.syncSystemAlarmsAndWakeJobs(this)
                        }
                    }
                    DownloadStatus.PAUSED,
                    DownloadStatus.PAUSED_WAITING_WIFI,
                    DownloadStatus.PAUSED_WAITING_NETWORK,
                    DownloadStatus.PAUSED_LOW_BATTERY -> {
                        val svc = downloadService
                        if (svc != null) {
                            svc.resumeTask(task.id)
                        } else {
                            DownloadStore.mutateTask(task.id, saveToDisk = true, forceUi = true) {
                                copy(status = DownloadStatus.QUEUED, errorMessage = null, retryCount = 0, nextRetryAtMs = null)
                            }
                            DownloadService.wakeup(this)
                        }
                    }
                    DownloadStatus.FAILED ->
                        showRefreshExpiredAddressDialog(task)
                    DownloadStatus.COMPLETED ->
                        handlePrimaryCompletedAction(task)
                    DownloadStatus.ASSEMBLING -> {}
                }
            },
            onDetailAction = { task -> showTaskDetailDialog(task) }
        )
        rvDownloads.apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = taskAdapter
        }
    }

    private fun setupCategoryChips() {
        categoryChipContainer.removeAllViews()
        val entries: List<Pair<String, DownloadCategory?>> = listOf("Semua" to null) +
            DownloadCategory.entries.map { it.label to it }
        val padH = dp(14)
        val gap = dp(8)
        val minH = dp(48)

        for ((label, category) in entries) {
            val active = (selectedCategoryFilter == category)
            val btn = Button(this).apply {
                text = label
                textSize = 12f
                isAllCaps = false
                minHeight = minH
                setPadding(padH, 0, padH, 0)
                setBackgroundResource(if (active) R.drawable.bg_accent_btn else R.drawable.bg_keycap_btn)
                setTextColor(ContextCompat.getColor(this@MainActivity, if (active) R.color.ink_on_accent else R.color.ink_primary))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = gap }
                setOnClickListener {
                    selectedCategoryFilter = category
                    setupCategoryChips()
                    onDownloadsUpdated(
                        DownloadStore.getTasksSorted(),
                        DownloadStore.getSettings(),
                        DownloadStore.getGrabbedMedia()
                    )
                }
            }
            categoryChipContainer.addView(btn)
        }
    }

    private fun setupInteractions() {
        findViewById<View>(R.id.btnToggleTheme).setOnClickListener {
            SanepoDmApp.setDarkModePreferred(this, !SanepoDmApp.isDarkModePreferred(this))
        }
        findViewById<View>(R.id.btnOpenAbout).setOnClickListener {
            startActivity(Intent(this, AboutActivity::class.java))
        }

        btnAddUrl.setOnClickListener { showNewDownloadDialog(initialUrl = "") }
        findViewById<View>(R.id.btnEmptyAddUrl).setOnClickListener { showNewDownloadDialog(initialUrl = "") }
        findViewById<View>(R.id.btnEmptyOpenBrowser).setOnClickListener { selectTab(Tab.BROWSER) }
        btnAddBatch.setOnClickListener { showBatchDownloadDialog() }

        etSearchDownloads.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString().orEmpty()
                onDownloadsUpdated(
                    DownloadStore.getTasksSorted(),
                    DownloadStore.getSettings(),
                    DownloadStore.getGrabbedMedia()
                )
            }
        })
        btnSortDownloads.setOnClickListener {
            val allModes = DownloadSortMode.entries
            sortMode = allModes[(sortMode.ordinal + 1) % allModes.size]
            btnSortDownloads.text = "Urut: ${sortMode.label}"
            onDownloadsUpdated(
                DownloadStore.getTasksSorted(),
                DownloadStore.getSettings(),
                DownloadStore.getGrabbedMedia()
            )
        }

        btnPauseResumeAll.setOnClickListener {
            val anyActive = DownloadStore.getTasksSorted().any {
                it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.QUEUED || it.status == DownloadStatus.PROBING
            }
            val svc = downloadService
            if (anyActive) {
                if (svc != null) {
                    svc.pauseAllDownloads()
                } else {
                    DownloadService.wakeup(this, DownloadService.ACTION_PAUSE_ALL)
                }
            } else {
                if (svc != null) {
                    svc.resumeAllDownloads()
                } else {
                    for (t in DownloadStore.getTasksSorted()) {
                        if (t.status == DownloadStatus.PAUSED ||
                            t.status == DownloadStatus.PAUSED_WAITING_WIFI ||
                            t.status == DownloadStatus.PAUSED_WAITING_NETWORK ||
                            t.status == DownloadStatus.PAUSED_LOW_BATTERY
                        ) {
                            DownloadStore.mutateTask(t.id, saveToDisk = false, forceUi = false) {
                                copy(status = DownloadStatus.QUEUED, errorMessage = null, retryCount = 0, nextRetryAtMs = null)
                            }
                        }
                    }
                    DownloadStore.flushToDiskNow()
                    DownloadService.wakeup(this)
                }
            }
        }

        findViewById<View>(R.id.btnWebBack).setOnClickListener {
            if (browserInitialized && webViewGrabber.canGoBack()) {
                webViewGrabber.goBack()
            }
        }
        findViewById<View>(R.id.btnWebRefresh).setOnClickListener {
            navigateBrowserFromInput()
        }
        btnToggleDesktopMode.setOnClickListener {
            val nextDesktop = !DownloadStore.getSettings().desktopBrowserMode
            DownloadStore.updateSettings { copy(desktopBrowserMode = nextDesktop) }
            applyBrowserUserAgent(nextDesktop, reloadCurrent = true)
            val label = if (nextDesktop) "Mode Browser Desktop (PC) aktif" else "Mode Browser Seluler (HP) aktif"
            Toast.makeText(this, label, Toast.LENGTH_SHORT).show()
        }
        findViewById<View>(R.id.btnWebRetry).setOnClickListener {
            bannerWebError.visibility = View.GONE
            if (browserInitialized) webViewGrabber.reload()
        }
        btnCancelRefreshMode.setOnClickListener {
            exitRefreshLinkMode()
        }
        etBrowserUrl.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_SEARCH) {
                navigateBrowserFromInput()
                true
            } else false
        }
        btnScanAllPageLinks.setOnClickListener { scanAllLinksAndShowModal() }
        btnOpenGrabbedList.setOnClickListener { showGrabbedMediaModal() }

        findViewById<View>(R.id.btnSetSegMinus).setOnClickListener {
            DownloadStore.updateSettings { copy(defaultSegments = (defaultSegments - 1).coerceIn(1, 16)) }
        }
        findViewById<View>(R.id.btnSetSegPlus).setOnClickListener {
            DownloadStore.updateSettings { copy(defaultSegments = (defaultSegments + 1).coerceIn(1, 16)) }
        }
        findViewById<View>(R.id.btnSetConcMinus).setOnClickListener {
            DownloadStore.updateSettings { copy(maxConcurrentDownloads = (maxConcurrentDownloads - 1).coerceIn(1, 5)) }
            downloadService?.applySettingsChanged()
        }
        findViewById<View>(R.id.btnSetConcPlus).setOnClickListener {
            DownloadStore.updateSettings { copy(maxConcurrentDownloads = (maxConcurrentDownloads + 1).coerceIn(1, 5)) }
            downloadService?.applySettingsChanged()
        }
        cbDynamicSplit.setOnClickListener {
            val checked = cbDynamicSplit.isChecked
            DownloadStore.updateSettings { copy(dynamicSegmentSplit = checked) }
        }
        btnSpeedLimitPicker.setOnClickListener { showSpeedLimitDialog() }

        cbWifiOnly.setOnClickListener {
            val checked = cbWifiOnly.isChecked
            DownloadStore.updateSettings { copy(wifiOnly = checked) }
            notifyServiceSettingsChanged()
        }
        cbBatteryGuard.setOnClickListener {
            val checked = cbBatteryGuard.isChecked
            DownloadStore.updateSettings { copy(batteryGuardEnabled = checked) }
            notifyServiceSettingsChanged()
        }
        cbChargingOnly.setOnClickListener {
            val checked = cbChargingOnly.isChecked
            DownloadStore.updateSettings { copy(chargingOnly = checked) }
            notifyServiceSettingsChanged()
        }
        cbClipboardWatch.setOnClickListener {
            val checked = cbClipboardWatch.isChecked
            DownloadStore.updateSettings { copy(clipboardMonitorEnabled = checked) }
        }
        cbStopQueueDone.setOnClickListener {
            val checked = cbStopQueueDone.isChecked
            DownloadStore.updateSettings { copy(stopWhenQueueDone = checked) }
        }
        cbPopupBlocker.setOnClickListener {
            val checked = cbPopupBlocker.isChecked
            DownloadStore.updateSettings { copy(popupBlockerEnabled = checked) }
        }
        btnPickStopSchedule.setOnClickListener {
            val curMin = DownloadStore.getSettings().scheduledStopMinutesOfDay
            val cal = Calendar.getInstance()
            val initH = if (curMin >= 0) curMin / 60 else cal.get(Calendar.HOUR_OF_DAY)
            val initM = if (curMin >= 0) curMin % 60 else cal.get(Calendar.MINUTE)
            TimePickerDialog(this, { _, hourOfDay, minute ->
                DownloadStore.updateSettings { copy(scheduledStopMinutesOfDay = hourOfDay * 60 + minute) }
                DownloadService.syncSystemAlarmsAndWakeJobs(this)
                Toast.makeText(this, "Jadwal berhenti otomatis disetel ke %02d:%02d".format(hourOfDay, minute), Toast.LENGTH_SHORT).show()
            }, initH, initM, true).show()
        }
        btnClearStopSchedule.setOnClickListener {
            DownloadStore.updateSettings { copy(scheduledStopMinutesOfDay = -1) }
            DownloadService.syncSystemAlarmsAndWakeJobs(this)
        }
        btnImportTxt.setOnClickListener {
            importTxtLauncher.launch(arrayOf("text/*", "application/octet-stream"))
        }
        btnExportTxt.setOnClickListener {
            if (DownloadStore.getTasksSorted().isEmpty()) {
                Toast.makeText(this, "Daftar antrean masih kosong.", Toast.LENGTH_SHORT).show()
            } else {
                exportTxtLauncher.launch("sanepo_daftar_url.txt")
            }
        }
        findViewById<View>(R.id.btnClearCompletedList).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Bersihkan Riwayat Selesai")
                .setMessage("Hapus semua item berstatus Selesai dari daftar? Berkas di folder Download/SanepoDM tetap aman.")
                .setPositiveButton("Bersihkan") { _, _ -> DownloadStore.clearCompleted() }
                .setNegativeButton("Batal", null)
                .show()
        }
        findViewById<View>(R.id.btnClearFailedList).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Bersihkan Tugas Gagal")
                .setMessage("Hapus semua antrean berstatus Gagal beserta sisa berkas sementaranya?")
                .setPositiveButton("Bersihkan") { _, _ -> DownloadStore.clearFailed() }
                .setNegativeButton("Batal", null)
                .show()
        }
        btnUpdateYtDlpStable.setOnClickListener { triggerYtDlpCoreUpdate(useNightly = false) }
        btnUpdateYtDlpNightly.setOnClickListener { triggerYtDlpCoreUpdate(useNightly = true) }

        for ((tab, triple) in tabViews) {
            triple.first.setOnClickListener { selectTab(tab) }
        }
    }

    private fun triggerYtDlpCoreUpdate(useNightly: Boolean) {
        btnUpdateYtDlpStable.isEnabled = false
        btnUpdateYtDlpNightly.isEnabled = false
        val chLabel = if (useNightly) "Nightly" else "Stabil"
        tvYtDlpVersionStatus.text = "Mengunduh pembaruan yt-dlp ($chLabel)..."
        probeExecutor.execute {
            val outcome = runCatching { YtDlpEngine.updateCore(this, useNightly = useNightly) }
            uiHandler.post {
                btnUpdateYtDlpStable.isEnabled = true
                btnUpdateYtDlpNightly.isEnabled = true
                outcome.onSuccess { res ->
                    val statusMsg = when {
                        res.updated -> "Diperbarui ke yt-dlp ${res.versionLabel} ($chLabel)"
                        res.alreadyLatest -> "Sudah versi terbaru (${res.versionLabel})"
                        else -> "Status: ${res.versionLabel}"
                    }
                    tvYtDlpVersionStatus.text = "$statusMsg · QuickJS + FFmpeg"
                    Toast.makeText(this, statusMsg, Toast.LENGTH_LONG).show()
                }.onFailure { err ->
                    tvYtDlpVersionStatus.text = "Gagal update yt-dlp: ${err.message ?: err.javaClass.simpleName}"
                    Toast.makeText(this, "Gagal update yt-dlp: ${err.message ?: "Periksa koneksi"}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun refreshGrabberTrayControls(grabbedMedia: List<GrabbedMediaItem> = DownloadStore.getGrabbedMedia()) {
        val mediaCount = grabbedMedia.size
        val pageSupported = YtDlpEngine.shouldRouteDirectToYtDlp(currentBrowserPageUrl.orEmpty())
        tvGrabberCount.text = when {
            mediaCount > 0 -> "Terdeteksi $mediaCount media siap unduh"
            pageSupported -> "Halaman video didukung yt-dlp + QuickJS + FFmpeg"
            else -> "Putar media atau ketuk Pindai Link halaman"
        }
        val activeReady = mediaCount > 0 || pageSupported
        btnOpenGrabbedList.isEnabled = activeReady
        btnOpenGrabbedList.text = when {
            mediaCount > 0 -> "Media ($mediaCount)"
            pageSupported -> "Unduh yt-dlp"
            else -> "Media (0)"
        }
        btnOpenGrabbedList.setBackgroundResource(if (activeReady) R.drawable.bg_accent_btn else R.drawable.bg_keycap_btn)
        btnOpenGrabbedList.setTextColor(
            ContextCompat.getColor(this, if (activeReady) R.color.ink_on_accent else R.color.ink_primary)
        )
    }

    private fun notifyServiceSettingsChanged() {
        val svc = downloadService
        if (svc != null) {
            svc.applySettingsChanged()
        } else {
            DownloadService.wakeupIfNeeded(this)
        }
    }

    private fun selectTab(tab: Tab) {
        currentTab = tab
        panelDownloads.visibility = if (tab == Tab.DOWNLOADS) View.VISIBLE else View.GONE
        panelBrowser.visibility = if (tab == Tab.BROWSER) View.VISIBLE else View.GONE
        panelSettings.visibility = if (tab == Tab.CATEGORIES) View.VISIBLE else View.GONE

        if (tab == Tab.BROWSER && !browserInitialized) {
            initWebViewGrabber()
        }
        if (tab == Tab.CATEGORIES && !ytDlpVersionChecked) {
            ytDlpVersionChecked = true
            tvYtDlpVersionStatus.text = "Memeriksa versi yt-dlp + QuickJS + FFmpeg..."
            probeExecutor.execute {
                val ver = YtDlpEngine.getInstalledVersion(this)
                uiHandler.post {
                    tvYtDlpVersionStatus.text = "Versi aktif: yt-dlp $ver · QuickJS + FFmpeg"
                }
            }
        }
        syncWebViewLifecycle()

        for ((t, triple) in tabViews) {
            val active = (t == tab)
            triple.first.isSelected = active
            val tint = ContextCompat.getColor(this, if (active) R.color.ink_on_accent else R.color.ink_primary)
            triple.second.setColorFilter(tint)
            triple.third.setTextColor(tint)
        }
    }

    /** Freezes WebView timers and JS execution whenever Browser tab is hidden or app is backgrounded. */
    private fun syncWebViewLifecycle() {
        if (!browserInitialized) return
        if (activityResumed && currentTab == Tab.BROWSER) {
            webViewGrabber.onResume()
            webViewGrabber.resumeTimers()
        } else {
            webViewGrabber.onPause()
            webViewGrabber.pauseTimers()
        }
    }

    private fun renderSettingsAndCategoryStats(tasks: List<DownloadTask>, settings: GlobalDmSettings) {
        tvSetSegVal.text = settings.defaultSegments.toString()
        tvSetConcVal.text = settings.maxConcurrentDownloads.toString()
        cbDynamicSplit.isChecked = settings.dynamicSegmentSplit
        btnSpeedLimitPicker.text = if (settings.speedLimitKbps <= 0) {
            "Batas Kecepatan: Tanpa Batas"
        } else {
            "Batas Kecepatan: ${settings.speedLimitKbps} KB/s"
        }
        cbWifiOnly.isChecked = settings.wifiOnly
        cbBatteryGuard.isChecked = settings.batteryGuardEnabled
        cbChargingOnly.isChecked = settings.chargingOnly
        cbClipboardWatch.isChecked = settings.clipboardMonitorEnabled
        cbStopQueueDone.isChecked = settings.stopWhenQueueDone
        cbPopupBlocker.isChecked = settings.popupBlockerEnabled
        applyBrowserUserAgent(settings.desktopBrowserMode, reloadCurrent = false)
        val freeBytes = StorageExportHelper.getAvailableDiskBytes(this)
        tvStorageFreeInfo.text = if (freeBytes != Long.MAX_VALUE) {
            "Download/SanepoDM · Tersedia ${DownloadUtils.formatBytes(freeBytes)}"
        } else {
            "Disimpan di folder Download/SanepoDM/"
        }

        if (settings.scheduledStopMinutesOfDay >= 0) {
            val hh = settings.scheduledStopMinutesOfDay / 60
            val mm = settings.scheduledStopMinutesOfDay % 60
            btnPickStopSchedule.text = "Jadwal Berhenti: %02d:%02d".format(hh, mm)
            btnClearStopSchedule.visibility = View.VISIBLE
        } else {
            btnPickStopSchedule.text = "Jadwal Berhenti: Nonaktif"
            btnClearStopSchedule.visibility = View.GONE
        }

        val statsSig = DownloadCategory.entries.joinToString("|") { cat ->
            val catTasks = tasks.filter { it.category == cat }
            val completedBytes = catTasks.filter { it.status == DownloadStatus.COMPLETED }.sumOf { maxOf(0L, it.totalBytes) }
            "${cat.name}:${catTasks.size}:$completedBytes"
        }
        if (statsSig == lastCategoryStatsSig) return
        lastCategoryStatsSig = statsSig

        categoryStatsContainer.removeAllViews()
        val gap = dp(6)
        for (cat in DownloadCategory.entries) {
            val catTasks = tasks.filter { it.category == cat }
            val completedBytes = catTasks.filter { it.status == DownloadStatus.COMPLETED }.sumOf { maxOf(0L, it.totalBytes) }
            val rowBtn = Button(this).apply {
                text = "${cat.label}: ${catTasks.size} berkas (${DownloadUtils.formatBytes(completedBytes)})"
                textSize = 12f
                isAllCaps = false
                textAlignment = View.TEXT_ALIGNMENT_VIEW_START
                minHeight = dp(48)
                setBackgroundResource(R.drawable.bg_keycap_btn)
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.ink_primary))
                val pad = dp(12)
                setPadding(pad, 0, pad, 0)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = gap }
                setOnClickListener {
                    selectedCategoryFilter = cat
                    setupCategoryChips()
                    onDownloadsUpdated(DownloadStore.getTasksSorted(), DownloadStore.getSettings(), DownloadStore.getGrabbedMedia())
                    selectTab(Tab.DOWNLOADS)
                }
            }
            categoryStatsContainer.addView(rowBtn)
        }
    }

    private fun showNewDownloadDialog(
        initialUrl: String,
        initialFileName: String? = null,
        referer: String? = null,
        cookieHeader: String? = null,
        userAgent: String? = null
    ) {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_new_download, null)
        val etUrl = view.findViewById<EditText>(R.id.etNewDlUrl)
        val etFileName = view.findViewById<EditText>(R.id.etNewDlFileName)
        val tvProbe = view.findViewById<TextView>(R.id.tvProbeStatus)
        val btnProbe = view.findViewById<Button>(R.id.btnProbeUrl)
        val btnBrowserSniff = view.findViewById<Button>(R.id.btnOpenInBrowserSniffer)
        val tvQualityNote = view.findViewById<TextView>(R.id.tvNewDlQualityNote)
        val spinnerVariants = view.findViewById<Spinner>(R.id.spinnerHlsVariants)
        val tvSegCount = view.findViewById<TextView>(R.id.tvSegCountVal)
        val cbSchedule = view.findViewById<CheckBox>(R.id.cbScheduleDelay)

        var chosenSegments = DownloadStore.getSettings().defaultSegments
        var lastProbeResult: UrlProbeResult? = null
        var scheduledStartMs: Long? = null
        var userEditedName = !initialFileName.isNullOrBlank()

        tvSegCount.text = chosenSegments.toString()
        etUrl.setText(initialUrl)
        if (!initialFileName.isNullOrBlank()) {
            etFileName.setText(initialFileName)
        } else if (DownloadUtils.isHttpUrl(initialUrl)) {
            etFileName.setText(DownloadUtils.resolveFileName(initialUrl, null, null, DownloadUtils.isHlsUrlOrMime(initialUrl, null)))
        }

        etFileName.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (etFileName.hasFocus()) {
                    userEditedName = true
                }
            }
        })

        var dialogRef: AlertDialog? = null
        btnBrowserSniff.setOnClickListener {
            val targetPage = etUrl.text?.toString()?.trim().orEmpty()
            dialogRef?.dismiss()
            if (DownloadUtils.isHttpUrl(targetPage)) {
                openUrlInBrowserSniffer(targetPage)
            }
        }

        view.findViewById<View>(R.id.btnSegDown).setOnClickListener {
            chosenSegments = (chosenSegments - 1).coerceIn(1, 16)
            tvSegCount.text = chosenSegments.toString()
        }
        view.findViewById<View>(R.id.btnSegUp).setOnClickListener {
            chosenSegments = (chosenSegments + 1).coerceIn(1, 16)
            tvSegCount.text = chosenSegments.toString()
        }

        cbSchedule.setOnClickListener {
            if (cbSchedule.isChecked) {
                val cal = Calendar.getInstance()
                TimePickerDialog(this, { _, hour, minute ->
                    val targetCal = Calendar.getInstance().apply {
                        set(Calendar.HOUR_OF_DAY, hour)
                        set(Calendar.MINUTE, minute)
                        set(Calendar.SECOND, 0)
                        set(Calendar.MILLISECOND, 0)
                        if (timeInMillis <= System.currentTimeMillis()) {
                            add(Calendar.DAY_OF_YEAR, 1)
                        }
                    }
                    scheduledStartMs = targetCal.timeInMillis
                    cbSchedule.text = "Mulai terjadwal pukul %02d:%02d".format(hour, minute)
                }, cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), true).apply {
                    setOnCancelListener {
                        cbSchedule.isChecked = false
                        scheduledStartMs = null
                    }
                }.show()
            } else {
                scheduledStartMs = null
                cbSchedule.text = "Jadwalkan mulai nanti (pilih jam)"
            }
        }

        val runProbeAction = {
            val rawUrl = etUrl.text?.toString()?.trim().orEmpty()
            if (!DownloadUtils.isHttpUrl(rawUrl)) {
                tvProbe.text = "Masukkan URL HTTP atau HTTPS yang valid terlebih dahulu."
                tvProbe.setTextColor(ContextCompat.getColor(this, R.color.status_err))
            } else {
                btnProbe.isEnabled = false
                btnBrowserSniff.visibility = View.GONE
                val platformHint = SocialMediaExtractor.detectSocialPlatformName(rawUrl)
                tvProbe.text = when {
                    YtDlpEngine.shouldRouteDirectToYtDlp(rawUrl) ->
                        "Mengekstrak format ${platformHint ?: "video"} via yt-dlp + QuickJS..."
                    platformHint != null ->
                        "Mendeteksi aliran video $platformHint..."
                    else ->
                        "Memeriksa tipe berkas, ekstensi, ukuran & dukungan jeda..."
                }
                tvProbe.setTextColor(ContextCompat.getColor(this, R.color.accent_ink))
                probeExecutor.execute {
                    val outcome = runCatching {
                        HttpConnectionHelper.probeUrl(rawUrl, referer, cookieHeader, userAgent)
                    }
                    uiHandler.post {
                        btnProbe.isEnabled = true
                        outcome.onSuccess { res ->
                            lastProbeResult = res
                            if (!userEditedName && res.fileName.isNotBlank()) {
                                etFileName.setText(res.fileName)
                            }
                            if (res.isHtmlPage && res.extractedStreams.isNotEmpty()) {
                                val plat = res.socialPlatform ?: "Media Halaman"
                                tvProbe.text = "$plat: ditemukan ${res.extractedStreams.size} aliran siap unduh (${DownloadUtils.formatBytes(res.totalBytes)})"
                                tvProbe.setTextColor(ContextCompat.getColor(this, R.color.status_live))
                                tvQualityNote.visibility = View.VISIBLE
                                spinnerVariants.visibility = View.VISIBLE
                                val labels = res.extractedStreams.map { it.label }
                                spinnerVariants.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
                                spinnerVariants.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                                    override fun onItemSelected(parent: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                                        val picked = res.extractedStreams.getOrNull(pos) ?: return
                                        if (!userEditedName) etFileName.setText(picked.fileName)
                                    }
                                    override fun onNothingSelected(parent: AdapterView<*>?) {}
                                }
                                btnBrowserSniff.visibility = View.VISIBLE
                                btnBrowserSniff.text = "Atau Buka $plat di Browser Internal"
                            } else if (res.isHtmlPage && res.extractedStreams.isEmpty()) {
                                val plat = res.socialPlatform ?: "Halaman Web"
                                tvProbe.text = res.extractionNote
                                    ?: "$plat memerlukan pemutaran di Browser Internal agar stream videonya tertangkap otomatis."
                                tvProbe.setTextColor(ContextCompat.getColor(this, R.color.status_warn))
                                tvQualityNote.visibility = View.GONE
                                spinnerVariants.visibility = View.GONE
                                btnBrowserSniff.visibility = View.VISIBLE
                                btnBrowserSniff.text = "Tangkap di Browser Internal ($plat)"
                            } else {
                                val sizeStr = DownloadUtils.formatBytes(res.totalBytes)
                                val resumeStr = if (res.supportsResume) "Mendukung Jeda & Lanjut" else "1 koneksi"
                                val extTag = res.fileName.substringAfterLast('.', "").uppercase(Locale.ROOT).ifBlank { "FILE" }
                                tvProbe.text = "[$extTag] $sizeStr · $resumeStr · ${res.category.label}"
                                tvProbe.setTextColor(ContextCompat.getColor(this, R.color.status_live))

                                if (res.isHlsStream && res.hlsVariants.isNotEmpty()) {
                                    tvQualityNote.visibility = View.VISIBLE
                                    spinnerVariants.visibility = View.VISIBLE
                                    val labels = res.hlsVariants.map { it.label }
                                    spinnerVariants.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
                                } else {
                                    tvQualityNote.visibility = View.GONE
                                    spinnerVariants.visibility = View.GONE
                                }
                            }
                        }.onFailure { err ->
                            val friendlyErr = DownloadUtils.describeErrorChain(err)
                            val isYtSupported = YtDlpEngine.resolveEffectiveYtDlpTarget(rawUrl, referer) != null
                            if (isYtSupported) {
                                tvProbe.text = "Info awal tertahan ($friendlyErr). Ketuk 'Unduh Sekarang' untuk mode PO Token & Client Fallback otomatis."
                                tvProbe.setTextColor(ContextCompat.getColor(this, R.color.status_warn))
                                btnBrowserSniff.visibility = View.VISIBLE
                                btnBrowserSniff.text = "Atau Buka di Browser Internal (Login)"
                            } else {
                                tvProbe.text = "Gagal memeriksa tautan: $friendlyErr"
                                tvProbe.setTextColor(ContextCompat.getColor(this, R.color.status_err))
                                val plat = SocialMediaExtractor.detectSocialPlatformName(rawUrl)
                                if (plat != null) {
                                    btnBrowserSniff.visibility = View.VISIBLE
                                    btnBrowserSniff.text = "Buka $plat di Browser Internal"
                                }
                            }
                        }
                    }
                }
            }
        }

        btnProbe.setOnClickListener { runProbeAction() }
        if (DownloadUtils.isHttpUrl(initialUrl)) {
            runProbeAction()
        }

        val dialog = AlertDialog.Builder(this)
            .setView(view)
            .setPositiveButton("Unduh Sekarang", null)
            .setNeutralButton("Masuk Antrean", null)
            .setNegativeButton("Batal", null)
            .create()
        dialogRef = dialog

        dialog.setOnShowListener {
            val dispatchAdd: (startImmediately: Boolean) -> Unit = dispatchAdd@{ startNow ->
                var finalUrl = etUrl.text?.toString()?.trim().orEmpty()
                if (!DownloadUtils.isHttpUrl(finalUrl)) {
                    Toast.makeText(this, "URL harus diawali http:// atau https://", Toast.LENGTH_SHORT).show()
                } else {
                    val probe = lastProbeResult
                    if (probe != null && probe.isHtmlPage && probe.extractedStreams.isEmpty()) {
                        val plat = probe.socialPlatform ?: "Halaman Web"
                        Toast.makeText(
                            this,
                            "Gunakan tombol 'Tangkap di Browser Internal ($plat)' agar video/berkas aslinya tertangkap!",
                            Toast.LENGTH_LONG
                        ).show()
                        return@dispatchAdd
                    }

                    var chosenMime = probe?.mimeType ?: "application/octet-stream"
                    var chosenSize = probe?.totalBytes ?: -1L
                    var chosenResume = probe?.supportsResume ?: false
                    var chosenHls = probe?.isHlsStream ?: DownloadUtils.isHlsUrlOrMime(finalUrl, null)
                    var defaultName = probe?.fileName ?: DownloadUtils.resolveFileName(finalUrl, null, null)
                    var chosenUa = userAgent
                    var chosenReferer = referer ?: if (probe?.isHtmlPage == true) finalUrl else null
                    var chosenUseYtDlp = YtDlpEngine.resolveEffectiveYtDlpTarget(finalUrl, chosenReferer) != null
                    var chosenYtDlpFormat: String? = null
                    val ytUpgradedUrl = YtDlpEngine.resolveEffectiveYtDlpTarget(finalUrl, chosenReferer)
                    if (ytUpgradedUrl != null && ytUpgradedUrl != finalUrl) {
                        finalUrl = ytUpgradedUrl
                    }

                    if (probe != null && probe.extractedStreams.isNotEmpty() && spinnerVariants.visibility == View.VISIBLE) {
                        val selIdx = spinnerVariants.selectedItemPosition
                        val picked = probe.extractedStreams.getOrNull(selIdx) ?: probe.extractedStreams.first()
                        finalUrl = picked.url
                        chosenMime = picked.mimeType
                        chosenSize = picked.totalBytes
                        chosenHls = picked.isHls
                        chosenResume = !picked.isHls
                        defaultName = picked.fileName
                        chosenUa = picked.userAgent ?: chosenUa
                        chosenReferer = picked.referer ?: chosenReferer
                        chosenUseYtDlp = picked.useYtDlp || YtDlpEngine.shouldRouteDirectToYtDlp(picked.url)
                        chosenYtDlpFormat = picked.ytDlpFormatSelector
                    } else if (probe != null && probe.hlsVariants.isNotEmpty() && spinnerVariants.visibility == View.VISIBLE) {
                        val selIdx = spinnerVariants.selectedItemPosition
                        if (selIdx in probe.hlsVariants.indices) {
                            finalUrl = probe.hlsVariants[selIdx].url
                        }
                    }

                    val chosenName = etFileName.text?.toString()?.trim().orEmpty().ifBlank { defaultName }

                    val duplicate = DownloadStore.findExistingTaskByUrl(finalUrl)
                    if (duplicate != null && !chosenUseYtDlp) {
                        AlertDialog.Builder(this)
                            .setTitle("Tautan Sudah Ada di Daftar")
                            .setMessage("Berkas '${duplicate.fileName}' (${duplicate.status.label}) dengan URL yang sama sudah tercatat.")
                            .setPositiveButton("Lanjutkan Tugas Lama") { _, _ ->
                                if (duplicate.status != DownloadStatus.COMPLETED && duplicate.status != DownloadStatus.DOWNLOADING) {
                                    DownloadStore.mutateTask(duplicate.id, saveToDisk = true, forceUi = true) {
                                        copy(status = DownloadStatus.QUEUED, errorMessage = null, retryCount = 0, nextRetryAtMs = null)
                                    }
                                    DownloadService.wakeup(this)
                                }
                                selectTab(Tab.DOWNLOADS)
                                dialog.dismiss()
                            }
                            .setNeutralButton("Unduh Salinan Baru") { _, _ ->
                                DownloadStore.createNewTask(
                                    context = this,
                                    url = finalUrl,
                                    fileName = chosenName,
                                    totalBytes = chosenSize,
                                    mimeType = chosenMime,
                                    supportsResume = chosenResume,
                                    isHlsStream = chosenHls,
                                    connections = chosenSegments,
                                    referer = chosenReferer,
                                    cookieHeader = cookieHeader,
                                    userAgent = chosenUa,
                                    scheduledAtMs = if (startNow) scheduledStartMs else null,
                                    startImmediately = startNow,
                                    useYtDlp = chosenUseYtDlp,
                                    ytDlpFormatSelector = chosenYtDlpFormat
                                )
                                DownloadService.wakeupIfNeeded(this)
                                selectTab(Tab.DOWNLOADS)
                                dialog.dismiss()
                            }
                            .setNegativeButton("Batal", null)
                            .show()
                    } else {
                        DownloadStore.createNewTask(
                            context = this,
                            url = finalUrl,
                            fileName = chosenName,
                            totalBytes = chosenSize,
                            mimeType = chosenMime,
                            supportsResume = chosenResume,
                            isHlsStream = chosenHls,
                            connections = chosenSegments,
                            referer = chosenReferer,
                            cookieHeader = cookieHeader,
                            userAgent = chosenUa,
                            scheduledAtMs = if (startNow) scheduledStartMs else null,
                            startImmediately = startNow,
                            useYtDlp = chosenUseYtDlp,
                            ytDlpFormatSelector = chosenYtDlpFormat
                        )
                        DownloadService.wakeupIfNeeded(this)
                        selectTab(Tab.DOWNLOADS)
                        dialog.dismiss()
                    }
                }
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { dispatchAdd(true) }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { dispatchAdd(false) }
        }
        dialog.show()
    }

    private fun showBatchDownloadDialog() {
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = dp(18)
            setPadding(p, dp(12), p, dp(8))
        }
        val input = EditText(this).apply {
            hint = "Tempel beberapa URL (1 per baris) atau pola [01..10]\nContoh: https://host/arsip-[01..05].zip"
            minLines = 5
            maxLines = 8
            textSize = 13f
            minHeight = dp(48)
            setBackgroundResource(R.drawable.bg_input_well)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.ink_primary))
            setHintTextColor(ContextCompat.getColor(this@MainActivity, R.color.ink_secondary))
            val pad = dp(12)
            setPadding(pad, pad, pad, pad)
        }
        wrapper.addView(input)

        var batchDialog: AlertDialog? = null
        batchDialog = AlertDialog.Builder(this)
            .setTitle("Tambah Unduhan Batch (Banyak URL)")
            .setView(wrapper)
            .setPositiveButton("Tambahkan Semua") { _, _ ->
                val urls = DownloadUtils.expandBatchUrls(input.text?.toString().orEmpty(), maxUrls = 100)
                if (urls.isEmpty()) {
                    Toast.makeText(this, "Tidak ditemukan URL HTTP/HTTPS yang valid.", Toast.LENGTH_SHORT).show()
                } else {
                    val count = DownloadStore.createBatchTasks(
                        context = this,
                        urls = urls,
                        connections = DownloadStore.getSettings().defaultSegments
                    )
                    DownloadService.wakeup(this)
                    Toast.makeText(this, "$count tautan ditambahkan dengan dukungan multi-segmen.", Toast.LENGTH_SHORT).show()
                    selectTab(Tab.DOWNLOADS)
                }
            }
            .setNeutralButton("Impor File .txt") { _, _ ->
                batchDialog?.dismiss()
                importTxtLauncher.launch(arrayOf("text/*", "application/octet-stream"))
            }
            .setNegativeButton("Batal", null)
            .create()
        batchDialog.show()
    }

    private fun showRefreshExpiredAddressDialog(task: DownloadTask) {
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = dp(18)
            setPadding(p, dp(8), p, dp(8))
        }
        val input = EditText(this).apply {
            setText(task.url)
            hint = "Tempel URL unduhan baru yang masih aktif..."
            minLines = 3
            maxLines = 5
            textSize = 13f
            minHeight = dp(48)
            setBackgroundResource(R.drawable.bg_input_well)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.ink_primary))
            setHintTextColor(ContextCompat.getColor(this@MainActivity, R.color.ink_secondary))
            val pad = dp(12)
            setPadding(pad, pad, pad, pad)
        }
        wrapper.addView(input)

        val sourcePageUrl = task.referer?.takeIf { DownloadUtils.isHttpUrl(it) } ?: task.url
        AlertDialog.Builder(this)
            .setTitle("Perbarui Alamat Unduhan (${task.fileName})")
            .setMessage(
                "Progres ${task.overallPercent()}% (${DownloadUtils.formatBytes(task.downloadedBytes)}) akan dilanjutkan tanpa mengulang dari 0%. " +
                    "Anda dapat menempel URL baru atau membuka ulang halaman sumber agar link baru tertangkap otomatis."
            )
            .setView(wrapper)
            .setPositiveButton("Simpan & Lanjutkan") { _, _ ->
                val newUrl = input.text?.toString()?.trim().orEmpty()
                if (!DownloadUtils.isHttpUrl(newUrl)) {
                    Toast.makeText(this, "URL baru tidak valid.", Toast.LENGTH_SHORT).show()
                } else {
                    refreshTaskAddressSafely(task.id, newUrl, task.referer, task.cookieHeader, task.userAgent)
                }
            }
            .setNeutralButton("Segarkan dari Halaman Sumber") { _, _ ->
                enterRefreshLinkMode(task, sourcePageUrl)
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun enterRefreshLinkMode(task: DownloadTask, sourceUrl: String) {
        pendingRefreshTaskId = task.id
        bannerRefreshLinkMode.visibility = View.VISIBLE
        tvRefreshLinkInfo.text =
            "Mode Segarkan Link (${task.fileName} · ${task.overallPercent()}%): klik tombol unduh di halaman ini untuk menyambung otomatis."
        selectTab(Tab.BROWSER)
        etBrowserUrl.setText(sourceUrl)
        webViewGrabber.loadUrl(sourceUrl)
    }

    private fun exitRefreshLinkMode() {
        pendingRefreshTaskId = null
        bannerRefreshLinkMode.visibility = View.GONE
    }

    private fun refreshTaskAddressSafely(
        taskId: String,
        newUrl: String,
        referer: String?,
        cookieHeader: String?,
        userAgent: String?
    ) {
        val svc = downloadService
        if (svc != null) {
            svc.refreshDownloadAddress(taskId, newUrl, referer, cookieHeader, userAgent)
        } else {
            DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = true) {
                copy(
                    url = newUrl.trim(),
                    referer = referer?.ifBlank { null } ?: this.referer,
                    cookieHeader = cookieHeader?.ifBlank { null } ?: this.cookieHeader,
                    userAgent = userAgent?.ifBlank { null } ?: this.userAgent,
                    errorMessage = null,
                    retryCount = 0,
                    nextRetryAtMs = null,
                    status = DownloadStatus.QUEUED
                )
            }
            DownloadService.wakeup(this)
        }
    }

    private fun applyBrowserUserAgent(desktop: Boolean, reloadCurrent: Boolean) {
        val nextUa = if (desktop) HttpConnectionHelper.DESKTOP_USER_AGENT else HttpConnectionHelper.DEFAULT_USER_AGENT
        browserUserAgent = nextUa
        btnToggleDesktopMode.text = if (desktop) "PC" else "HP"
        btnToggleDesktopMode.setBackgroundResource(if (desktop) R.drawable.bg_accent_btn else R.drawable.bg_keycap_btn)
        btnToggleDesktopMode.setTextColor(
            ContextCompat.getColor(this, if (desktop) R.color.ink_on_accent else R.color.ink_primary)
        )
        if (browserInitialized) {
            webViewGrabber.settings.userAgentString = nextUa
            if (reloadCurrent && !webViewGrabber.url.isNullOrBlank()) {
                webViewGrabber.reload()
            }
        }
    }

    private fun copyTextToClipboard(label: String, text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, "$label disalin ke papan klip.", Toast.LENGTH_SHORT).show()
    }

    private fun showTaskDetailDialog(task: DownloadTask) {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_task_detail, null)
        view.findViewById<TextView>(R.id.tvDetailTitle).text = task.fileName
        view.findViewById<TextView>(R.id.tvDetailSummary).text = buildString {
            appendLine("Status: ${task.status.label} (${task.overallPercent()}%)")
            appendLine("Ukuran: ${DownloadUtils.formatBytes(task.downloadedBytes)} / ${DownloadUtils.formatBytes(task.totalBytes)}")
            appendLine("Resume Server: ${if (task.supportsResume) "Ya (HTTP 206 Range)" else "Tidak / Stream"}")
            appendLine("URL: ${task.url}")
            task.referer?.let { appendLine("Sumber: $it") }
            task.outputUriOrPath?.let { appendLine("Lokasi: $it") }
            task.sha256Hex?.let { appendLine("SHA-256: $it") }
            task.md5Hex?.let { append("MD5: $it") }
        }
        val btnCopyUrl = view.findViewById<Button>(R.id.btnDetailCopyUrl)
        val btnCopyHash = view.findViewById<Button>(R.id.btnDetailCopyHash)
        val btnPrioritize = view.findViewById<Button>(R.id.btnDetailPrioritize)
        btnCopyUrl.setOnClickListener { copyTextToClipboard("URL Unduhan", task.url) }

        if (!task.sha256Hex.isNullOrBlank()) {
            btnCopyHash.visibility = View.VISIBLE
            btnCopyHash.setOnClickListener { copyTextToClipboard("SHA-256", task.sha256Hex) }
        }
        val canPrioritize = task.status == DownloadStatus.QUEUED ||
            task.status == DownloadStatus.PAUSED ||
            task.status == DownloadStatus.SCHEDULED
        var detailDialogRef: AlertDialog? = null
        if (canPrioritize) {
            btnPrioritize.visibility = View.VISIBLE
            btnPrioritize.setOnClickListener {
                val svc = downloadService
                if (svc != null) {
                    svc.prioritizeTask(task.id)
                } else {
                    DownloadStore.mutateTask(task.id, saveToDisk = true, forceUi = true) {
                        copy(
                            priorityBoost = System.currentTimeMillis(),
                            status = DownloadStatus.QUEUED,
                            scheduledAtMs = null,
                            nextRetryAtMs = null,
                            errorMessage = null
                        )
                    }
                    DownloadService.wakeupIfNeeded(this)
                }
                detailDialogRef?.dismiss()
                Toast.makeText(this, "${task.fileName} diprioritaskan ke urutan teratas.", Toast.LENGTH_SHORT).show()
            }
        }

        val tvSegs = view.findViewById<TextView>(R.id.tvDetailSegments)
        tvSegs.text = if (task.segments.isEmpty()) {
            "Menunggu pembagian segmen..."
        } else if (task.isHlsStream) {
            "Aliran video HLS (.m3u8) (${task.hlsCompletedChunks} potongan selesai)."
        } else {
            task.segments.joinToString("\n") { seg ->
                val len = seg.lengthBytes()
                val pct = (seg.progressFraction() * 100f).toInt()
                val act = if (seg.active) " [AKTIF]" else if (pct >= 100) " [SELESAI]" else ""
                "Segmen #${seg.index + 1}: ${DownloadUtils.formatBytes(seg.downloadedBytes)} / ${DownloadUtils.formatBytes(len)} ($pct%)$act"
            }
        }

        val etSha = view.findViewById<EditText>(R.id.etVerifySha256)
        val tvShaResult = view.findViewById<TextView>(R.id.tvVerifyShaResult)
        if (!task.sha256Hex.isNullOrBlank() || !task.md5Hex.isNullOrBlank()) {
            etSha.visibility = View.VISIBLE
            tvShaResult.visibility = View.VISIBLE
            etSha.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val pasted = s?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
                    val shaMatch = !task.sha256Hex.isNullOrBlank() && pasted == task.sha256Hex.lowercase(Locale.ROOT)
                    val md5Match = !task.md5Hex.isNullOrBlank() && pasted == task.md5Hex.lowercase(Locale.ROOT)
                    if (pasted.isEmpty()) {
                        tvShaResult.text = ""
                    } else if (shaMatch) {
                        tvShaResult.text = "Cocok 100% dengan SHA-256 berkas hasil unduhan."
                        tvShaResult.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_live))
                    } else if (md5Match) {
                        tvShaResult.text = "Cocok 100% dengan MD5 berkas hasil unduhan."
                        tvShaResult.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_live))
                    } else if (pasted.length == 32 && !task.md5Hex.isNullOrBlank()) {
                        tvShaResult.text = "MD5 TIDAK COCOK! Berkas berbeda atau rusak."
                        tvShaResult.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_err))
                    } else if (pasted.length >= 64) {
                        tvShaResult.text = "SHA-256 TIDAK COCOK! Berkas berbeda atau rusak."
                        tvShaResult.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_err))
                    } else {
                        tvShaResult.text = "Masukkan 32 karakter MD5 atau 64 karakter SHA-256..."
                        tvShaResult.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.ink_secondary))
                    }
                }
            })
        }

        val isZipCompleted = task.status == DownloadStatus.COMPLETED &&
            task.fileName.lowercase(Locale.ROOT).endsWith(".zip")

        val performDelete: (Boolean) -> Unit = { deleteFileAlso ->
            val svc = downloadService
            if (svc != null) {
                svc.deleteTask(task.id, deleteOutputFile = deleteFileAlso)
            } else {
                DownloadStore.removeTask(task.id, deletePartAndFile = deleteFileAlso)
            }
        }

        val builder = AlertDialog.Builder(this)
            .setView(view)
            .setNegativeButton("Tutup", null)
            .setNeutralButton("Hapus Tugas") { _, _ ->
                if (!task.outputUriOrPath.isNullOrBlank()) {
                    AlertDialog.Builder(this)
                        .setTitle("Hapus ${task.fileName}?")
                        .setMessage("Pilih apakah hanya menghapus catatan riwayat atau sekalian menghapus berkas fisik dari folder Download/SanepoDM.")
                        .setPositiveButton("Hapus Tugas & Berkas") { _, _ -> performDelete(true) }
                        .setNeutralButton("Hapus Riwayat Saja") { _, _ -> performDelete(false) }
                        .setNegativeButton("Batal", null)
                        .show()
                } else {
                    performDelete(false)
                }
            }
        if (task.status == DownloadStatus.PAUSED ||
            task.status == DownloadStatus.FAILED ||
            task.status == DownloadStatus.PAUSED_WAITING_NETWORK
        ) {
            builder.setPositiveButton("Perbarui Link") { _, _ ->
                showRefreshExpiredAddressDialog(task)
            }
        } else if (isZipCompleted) {
            builder.setPositiveButton("Isi / Ekstrak ZIP") { _, _ ->
                showZipPreviewAndExtractDialog(task)
            }
        } else if (task.status == DownloadStatus.COMPLETED) {
            builder.setPositiveButton("Buka Berkas") { _, _ ->
                handlePrimaryCompletedAction(task)
            }
        }
        detailDialogRef = builder.create()
        detailDialogRef?.show()
    }

    private fun handlePrimaryCompletedAction(task: DownloadTask) {
        val ext = task.fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (ext == "zip") {
            showZipPreviewAndExtractDialog(task)
            return
        }
        if (ext == "apk" && !AppUpdateManager.canRequestPackageInstalls(this)) {
            Toast.makeText(
                this,
                "Aktifkan izin pasang aplikasi tidak dikenal terlebih dahulu, lalu ketuk Pasang APK kembali.",
                Toast.LENGTH_LONG
            ).show()
            AppUpdateManager.buildInstallUnknownSourcesIntent(this)?.let { startActivity(it) }
            return
        }
        openCompletedTaskExternally(task)
    }

    private fun openCompletedTaskExternally(task: DownloadTask) {
        val target = task.outputUriOrPath ?: return
        val intent = StorageExportHelper.buildOpenFileIntent(this, target, task.mimeType, task.fileName)
        if (intent != null) {
            try {
                startActivity(intent)
            } catch (_: Throwable) {
                Toast.makeText(this, "Tidak ditemukan aplikasi pembuka untuk tipe berkas ini.", Toast.LENGTH_SHORT).show()
            }
        } else {
            Toast.makeText(this, "Berkas tersimpan di Download/SanepoDM/${task.category.subFolder}", Toast.LENGTH_LONG).show()
        }
    }

    private fun showZipPreviewAndExtractDialog(task: DownloadTask) {
        val target = task.outputUriOrPath ?: return
        Toast.makeText(this, "Membaca daftar isi arsip ZIP...", Toast.LENGTH_SHORT).show()
        probeExecutor.execute {
            val outcome = runCatching { ZipArchiveHelper.inspectZip(this, target, maxSample = 100) }
            uiHandler.post {
                outcome.onSuccess { info ->
                    val scroll = ScrollView(this).apply {
                        val p = dp(18)
                        setPadding(p, dp(10), p, dp(10))
                    }
                    val tvContent = TextView(this).apply {
                        typeface = android.graphics.Typeface.MONOSPACE
                        textSize = 11.5f
                        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.ink_primary))
                        text = buildString {
                            appendLine("Total berkas: ${info.totalEntries}")
                            if (info.totalUncompressedBytes > 0L) {
                                appendLine("Ukuran terbuka: ${DownloadUtils.formatBytes(info.totalUncompressedBytes)}")
                            }
                            appendLine("")
                            for (line in info.sampleEntries) {
                                appendLine("• $line")
                            }
                            if (info.totalEntries > info.sampleEntries.size) {
                                appendLine("... dan ${info.totalEntries - info.sampleEntries.size} berkas lainnya")
                            }
                        }
                    }
                    scroll.addView(tvContent)

                    AlertDialog.Builder(this)
                        .setTitle("Isi Arsip: ${task.fileName}")
                        .setView(scroll)
                        .setPositiveButton("Ekstrak ke SanepoDM") { _, _ ->
                            Toast.makeText(this, "Mengekstrak ${task.fileName}...", Toast.LENGTH_SHORT).show()
                            probeExecutor.execute {
                                val extRes = runCatching {
                                    ZipArchiveHelper.extractZipToDownloads(this, target, task.fileName)
                                }
                                uiHandler.post {
                                    extRes.onSuccess { (count, destFolder) ->
                                        Toast.makeText(
                                            this,
                                            "Berhasil mengekstrak $count berkas ke $destFolder",
                                            Toast.LENGTH_LONG
                                        ).show()
                                    }.onFailure { err ->
                                        Toast.makeText(
                                            this,
                                            "Gagal mengekstrak ZIP: ${err.message ?: err.javaClass.simpleName}",
                                            Toast.LENGTH_LONG
                                        ).show()
                                    }
                                }
                            }
                        }
                        .setNeutralButton("Buka Aplikasi Lain") { _, _ ->
                            openCompletedTaskExternally(task)
                        }
                        .setNegativeButton("Tutup", null)
                        .show()
                }.onFailure {
                    openCompletedTaskExternally(task)
                }
            }
        }
    }

    private fun showSpeedLimitDialog() {
        val options = arrayOf(
            "Tanpa Batas Kecepatan",
            "250 KB/s (Hemat Bandwidth)",
            "500 KB/s",
            "1 MB/s (1024 KB/s)",
            "2 MB/s (2048 KB/s)",
            "5 MB/s (5120 KB/s)"
        )
        val values = intArrayOf(0, 250, 500, 1024, 2048, 5120)
        AlertDialog.Builder(this)
            .setTitle("Pilih Batas Kecepatan Unduhan")
            .setItems(options) { _, which ->
                DownloadStore.updateSettings { copy(speedLimitKbps = values[which]) }
                downloadService?.applySettingsChanged()
            }
            .show()
    }

    private fun openUrlInBrowserSniffer(targetUrl: String) {
        selectTab(Tab.BROWSER)
        etBrowserUrl.setText(targetUrl)
        bannerWebError.visibility = View.GONE
        webViewGrabber.loadUrl(targetUrl)
        Toast.makeText(
            this,
            "Putar video atau tunggu halaman termuat, lalu ketuk Media (N) atau Pindai Link.",
            Toast.LENGTH_LONG
        ).show()
    }

    inner class SanepoSnifferBridge {
        @JavascriptInterface
        fun onMediaDetected(rawUrl: String?, kindLabel: String?, pageTitle: String?) {
            val clean = SocialMediaExtractor.unescapeExtractedUrl(rawUrl.orEmpty())
            if (!DownloadUtils.isHttpUrl(clean)) return
            val cleanPath = clean.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
            if (cleanPath.endsWith(".ts") || cleanPath.endsWith(".m4s") || cleanPath.endsWith(".jpg") || cleanPath.endsWith(".png") || cleanPath.endsWith(".webp")) {
                return
            }
            val pageRef = pageTitle?.trim()?.takeIf { it.isNotEmpty() }
            val cookies = runCatching { CookieManager.getInstance().getCookie(clean) }.getOrNull()
            val refererPage = currentBrowserPageUrl
            val classified = SocialMediaExtractor.classifyNetworkRequestForGrabber(clean, refererPage, cookies, browserUserAgent)
            if (classified != null) {
                val finalName = if (pageRef != null && !clean.contains(".zip", ignoreCase = true) && !clean.contains(".apk", ignoreCase = true)) {
                    val ext = classified.fileName.substringAfterLast('.', "mp4")
                    "${DownloadUtils.sanitizeFileName(pageRef).take(60)}.$ext"
                } else classified.fileName
                DownloadStore.addGrabbedMedia(
                    classified.copy(
                        fileName = finalName,
                        referer = refererPage,
                        sourceTag = kindLabel?.takeIf { it.isNotBlank() } ?: classified.sourceTag
                    )
                )
            } else {
                val isHls = DownloadUtils.isHlsUrlOrMime(clean, null)
                val guessedName = pageRef?.let {
                    "${DownloadUtils.sanitizeFileName(it).take(60)}.mp4"
                } ?: DownloadUtils.resolveFileName(clean, null, "video/mp4", isHls)
                val effectiveMime = StorageExportHelper.resolveEffectiveMimeType(
                    guessedName,
                    if (isHls) "application/vnd.apple.mpegurl" else "video/mp4"
                )
                DownloadStore.addGrabbedMedia(
                    GrabbedMediaItem(
                        url = clean,
                        fileName = guessedName,
                        mimeType = effectiveMime,
                        contentLength = -1L,
                        category = DownloadUtils.classifyCategory(guessedName, effectiveMime),
                        isHls = isHls,
                        sourceTag = kindLabel?.takeIf { it.isNotBlank() } ?: "Video / Stream Halaman",
                        referer = refererPage,
                        cookieHeader = cookies,
                        userAgent = browserUserAgent
                    )
                )
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    private fun initWebViewGrabber() {
        browserInitialized = true
        val desktopMode = DownloadStore.getSettings().desktopBrowserMode
        browserUserAgent = if (desktopMode) HttpConnectionHelper.DESKTOP_USER_AGENT else HttpConnectionHelper.DEFAULT_USER_AGENT
        applyBrowserUserAgent(desktopMode, reloadCurrent = false)
        webViewGrabber.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportMultipleWindows(false)
            userAgentString = browserUserAgent
        }
        webViewGrabber.addJavascriptInterface(SanepoSnifferBridge(), "SanepoSniffer")
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webViewGrabber, true)

        webViewGrabber.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (newProgress in 1..99) {
                    progressWebLoad.visibility = View.VISIBLE
                    progressWebLoad.progress = newProgress
                } else {
                    progressWebLoad.visibility = View.GONE
                }
            }
        }

        webViewGrabber.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                bannerWebError.visibility = View.GONE
                if (!url.isNullOrBlank()) {
                    currentBrowserPageUrl = url
                    etBrowserUrl.setText(url)
                    refreshGrabberTrayControls()
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                progressWebLoad.visibility = View.GONE
                if (!url.isNullOrBlank()) {
                    currentBrowserPageUrl = url
                    etBrowserUrl.setText(url)
                    refreshGrabberTrayControls()
                    injectLiveMediaSniffer(url)
                    scanDomMediaLinks(url)
                }
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val navUrl = request?.url?.toString() ?: return false
                if (!DownloadUtils.isHttpUrl(navUrl)) return false
                if (DownloadStore.getSettings().popupBlockerEnabled && HttpConnectionHelper.isLikelyPopupAdHost(navUrl)) {
                    uiHandler.post {
                        Toast.makeText(this@MainActivity, "Tautan pop-up/iklan diblokir.", Toast.LENGTH_SHORT).show()
                    }
                    return true
                }
                if (DownloadUtils.isDownloadableDocumentOrMediaUrl(navUrl, allowAnyBinaryExtension = false)) {
                    val cookies = runCatching { CookieManager.getInstance().getCookie(navUrl) }.getOrNull()
                    val guessedName = DownloadUtils.resolveFileName(navUrl, null, null, DownloadUtils.isHlsUrlOrMime(navUrl, null))
                    uiHandler.post {
                        showNewDownloadDialog(
                            initialUrl = navUrl,
                            initialFileName = guessedName,
                            referer = view?.url,
                            cookieHeader = cookies,
                            userAgent = browserUserAgent
                        )
                    }
                    return true
                }
                return false
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                if (request?.isForMainFrame == true) {
                    bannerWebError.visibility = View.VISIBLE
                    val desc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) error?.description?.toString() else null
                    tvWebErrorMsg.text = "Gagal membuka halaman: ${desc ?: "Periksa koneksi internet"}"
                }
            }

            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?) =
                super.shouldInterceptRequest(view, request).also {
                    val reqUrl = request?.url?.toString() ?: return@also
                    maybeCaptureInterceptedUrl(reqUrl, request.requestHeaders?.get("Referer"), browserUserAgent)
                }
        }

        webViewGrabber.setDownloadListener { url, userAgent, contentDisposition, mimetype, contentLength ->
            if (!DownloadUtils.isHttpUrl(url)) return@setDownloadListener
            val cookies = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
            val refererNow = webViewGrabber.url
            val effectiveUa = userAgent.ifBlank { browserUserAgent }

            // Auto-complete link refresh if user is in Refresh Expired Link mode!
            val targetRefreshId = pendingRefreshTaskId
            if (targetRefreshId != null) {
                val targetTask = DownloadStore.getTaskById(targetRefreshId)
                exitRefreshLinkMode()
                refreshTaskAddressSafely(targetRefreshId, url, refererNow, cookies, effectiveUa)
                selectTab(Tab.DOWNLOADS)
                Toast.makeText(
                    this,
                    "Link baru untuk ${targetTask?.fileName ?: "berkas"} berhasil disambungkan!",
                    Toast.LENGTH_LONG
                ).show()
                return@setDownloadListener
            }

            val guessedName = DownloadUtils.resolveFileName(url, contentDisposition, mimetype, DownloadUtils.isHlsUrlOrMime(url, mimetype))
            val item = GrabbedMediaItem(
                url = url,
                fileName = guessedName,
                mimeType = mimetype.orEmpty().ifBlank { "application/octet-stream" },
                contentLength = contentLength,
                category = DownloadUtils.classifyCategory(guessedName, mimetype),
                isHls = DownloadUtils.isHlsUrlOrMime(url, mimetype),
                referer = refererNow,
                cookieHeader = cookies,
                userAgent = effectiveUa
            )
            DownloadStore.addGrabbedMedia(item)
            uiHandler.post {
                showNewDownloadDialog(
                    initialUrl = url,
                    initialFileName = guessedName,
                    referer = item.referer,
                    cookieHeader = cookies,
                    userAgent = effectiveUa
                )
            }
        }

        etBrowserUrl.setText("https://duckduckgo.com")
        webViewGrabber.loadUrl("https://duckduckgo.com")
    }

    private fun navigateBrowserFromInput() {
        if (!browserInitialized) initWebViewGrabber()
        val raw = etBrowserUrl.text?.toString()?.trim().orEmpty()
        if (raw.isEmpty()) return
        val target = when {
            raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true) -> raw
            raw.contains('.') && !raw.contains(' ') -> "https://$raw"
            else -> "https://duckduckgo.com/?q=${URLEncoder.encode(raw, "UTF-8")}"
        }
        bannerWebError.visibility = View.GONE
        webViewGrabber.loadUrl(target)
    }

    private fun maybeCaptureInterceptedUrl(rawUrl: String, referer: String?, userAgent: String?) {
        val cookies = runCatching { CookieManager.getInstance().getCookie(rawUrl) }.getOrNull()
        val item = SocialMediaExtractor.classifyNetworkRequestForGrabber(rawUrl, referer, cookies, userAgent) ?: return
        DownloadStore.addGrabbedMedia(item)
    }

    /** Injects a lightweight passive media & SPA social feed sniffer (YouTube, Shorts, FB/IG Reels, TikTok, direct files). */
    private fun injectLiveMediaSniffer(pageUrl: String) {
        val js = """
            (function(){
              if(window.__sanepoSniffInstalled) return;
              window.__sanepoSniffInstalled = true;
              var seen = {};
              function currentTitle(){
                return (document.querySelector('meta[property="og:title"]')?.content || document.title || '').slice(0, 70);
              }
              function report(u, lbl){
                try{
                  if(!u || typeof u !== 'string') return;
                  if(u.indexOf('http://')!==0 && u.indexOf('https://')!==0) return;
                  if(seen[u]) return;
                  seen[u]=true;
                  if(window.SanepoSniffer && window.SanepoSniffer.onMediaDetected){
                    window.SanepoSniffer.onMediaDetected(u, lbl||'', currentTitle());
                  }
                }catch(e){}
              }
              function scanPayloadText(txt){
                if(!txt || txt.length > 350000) return;
                var rxKeys = /"(?:playable_url_quality_hd|browser_native_hd_url|playable_url|browser_native_sd_url|hd_src|sd_src|downloadAddr|playAddr|video_url|contentUrl)"\s*:\s*"(https?:[^"]+)"/g;
                var m;
                while((m = rxKeys.exec(txt)) !== null){
                  report(m[1], 'Social HD/SD Video');
                }
                var rxExt = /"(https?(?::|:\/\/)[^"\\]+\.(?:mp4|m3u8|zip|rar|7z|apk)(?:\?[^"\\]*)?)"/gi;
                var c = 0;
                while((m = rxExt.exec(txt)) !== null && c < 8){
                  report(m[1], 'Stream / Berkas Terdeteksi');
                  c++;
                }
              }
              function scanDomNow(){
                var metas = document.querySelectorAll('meta[property="og:video"],meta[property="og:video:url"],meta[property="og:video:secure_url"],meta[name="twitter:player:stream"]');
                for(var i=0;i<metas.length;i++){ report(metas[i].content, 'Meta Video'); }
                var vids = document.querySelectorAll('video,audio,source');
                for(var j=0;j<vids.length;j++){
                  var s = vids[j].currentSrc || vids[j].src || '';
                  if(s && s.indexOf('http')===0) report(s, 'Media Player');
                }
              }
              document.addEventListener('loadedmetadata', function(e){
                var el = e.target;
                if(el && (el.currentSrc || el.src)) report(el.currentSrc || el.src, 'Video Aktif');
              }, true);
              document.addEventListener('play', function(e){
                var el = e.target;
                if(el && (el.currentSrc || el.src)) report(el.currentSrc || el.src, 'Sedang Diputar');
              }, true);
              if(window.fetch){
                var origFetch = window.fetch;
                window.fetch = function(){
                  return origFetch.apply(this, arguments).then(function(res){
                    try{
                      var ct = (res.headers && res.headers.get('content-type')) || '';
                      if(ct.indexOf('video/')===0 || ct.indexOf('audio/')===0 || ct.indexOf('mpegurl')>=0 || ct.indexOf('zip')>=0){
                        report(res.url, 'Jaringan ('+ct.split(';')[0]+')');
                      } else if(ct.indexOf('json')>=0 && res.clone){
                        res.clone().text().then(scanPayloadText).catch(function(){});
                      }
                    }catch(e){}
                    return res;
                  });
                };
              }
              if(window.XMLHttpRequest){
                var origOpen = XMLHttpRequest.prototype.open;
                var origSend = XMLHttpRequest.prototype.send;
                XMLHttpRequest.prototype.open = function(m, u){ this.__sanepoUrl = u; return origOpen.apply(this, arguments); };
                XMLHttpRequest.prototype.send = function(){
                  this.addEventListener('load', function(){
                    try{
                      var u = this.responseURL || this.__sanepoUrl || '';
                      if(u.indexOf('.m3u8')>=0 || u.indexOf('videoplayback')>=0){ report(u, 'XHR Stream'); }
                      if((!this.responseType || this.responseType==='text') && typeof this.responseText==='string'){
                        scanPayloadText(this.responseText);
                      }
                    }catch(e){}
                  });
                  return origSend.apply(this, arguments);
                };
              }
              scanDomNow();
              setTimeout(scanDomNow, 1500);
            })();
        """.trimIndent()
        webViewGrabber.evaluateJavascript(js, null)
    }

    private fun scanDomMediaLinks(pageUrl: String) {
        val js = """
            (function(){
              var out=[];
              var els=document.querySelectorAll('video[src],source[src],audio[src],a[download][href]');
              for(var i=0;i<els.length;i++){
                var u=els[i].src||els[i].href;
                if(u && u.indexOf('http')===0) out.push(u);
              }
              return JSON.stringify(out.slice(0,30));
            })();
        """.trimIndent()
        webViewGrabber.evaluateJavascript(js) { rawJson ->
            val urls = decodeJsStringArray(rawJson)
            for (u in urls) {
                if (DownloadUtils.isHttpUrl(u)) {
                    val isHls = DownloadUtils.isHlsUrlOrMime(u, null)
                    val fileName = DownloadUtils.resolveFileName(u, null, null, isHls)
                    DownloadStore.addGrabbedMedia(
                        GrabbedMediaItem(
                            url = u,
                            fileName = fileName,
                            mimeType = StorageExportHelper.resolveEffectiveMimeType(
                                fileName,
                                if (isHls) "application/vnd.apple.mpegurl" else "application/octet-stream"
                            ),
                            category = DownloadUtils.classifyCategory(fileName, null),
                            isHls = isHls,
                            referer = pageUrl,
                            cookieHeader = runCatching { CookieManager.getInstance().getCookie(u) }.getOrNull(),
                            userAgent = browserUserAgent
                        )
                    )
                }
            }
        }
    }

    /** IDM "Grab All Links on Page" scanner with extension/category filtering and multi-select batch enqueue. */
    private fun scanAllLinksAndShowModal() {
        if (!browserInitialized) {
            Toast.makeText(this, "Buka halaman web terlebih dahulu.", Toast.LENGTH_SHORT).show()
            return
        }
        val currentPageUrl = webViewGrabber.url ?: etBrowserUrl.text?.toString().orEmpty()
        val js = """
            (function(){
              var seen={};
              var out=[];
              var nodes=document.querySelectorAll('a[href],video[src],source[src],audio[src],embed[src]');
              for(var i=0;i<nodes.length;i++){
                var u=nodes[i].href||nodes[i].src||'';
                if(u.indexOf('http://')===0 || u.indexOf('https://')===0){
                  var clean=u.split('#')[0];
                  if(!seen[clean]){
                    seen[clean]=true;
                    out.push(clean);
                  }
                }
                if(out.length>=150) break;
              }
              return JSON.stringify(out);
            })();
        """.trimIndent()

        webViewGrabber.evaluateJavascript(js) { rawJson ->
            val extractedUrls = decodeJsStringArray(rawJson)
            val combined = linkedSetOf<String>()
            for (g in DownloadStore.getGrabbedMedia()) combined.add(g.url)
            combined.addAll(extractedUrls)

            val allItems = combined.map { u ->
                val isHls = DownloadUtils.isHlsUrlOrMime(u, null)
                val name = DownloadUtils.resolveFileName(u, null, null, isHls)
                val ext = DownloadUtils.extractUrlPathExtension(u).ifBlank {
                    name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                }.take(8)
                val cat = DownloadUtils.classifyCategory(name, null)
                val autoCheck = DownloadUtils.isDownloadableDocumentOrMediaUrl(u, allowAnyBinaryExtension = true)
                PageLinkItem(
                    url = u,
                    fileName = name,
                    extension = ext,
                    category = cat,
                    selected = autoCheck
                )
            }

            if (allItems.isEmpty()) {
                Toast.makeText(this, "Belum ditemukan tautan HTTP/HTTPS pada halaman ini.", Toast.LENGTH_SHORT).show()
                return@evaluateJavascript
            }

            showScannedLinksDialog(allItems, currentPageUrl)
        }
    }

    private fun showScannedLinksDialog(allItems: List<PageLinkItem>, refererUrl: String) {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = dp(12)
            setPadding(p, dp(8), p, dp(4))
        }

        val etExtFilter = EditText(this).apply {
            hint = "Filter ekstensi atau nama (misal: .zip, .rar, .iso, video)"
            maxLines = 1
            setSingleLine(true)
            textSize = 12.5f
            minHeight = dp(48)
            setBackgroundResource(R.drawable.bg_input_well)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.ink_primary))
            setHintTextColor(ContextCompat.getColor(this@MainActivity, R.color.ink_secondary))
            setPadding(dp(12), 0, dp(12), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        root.addView(etExtFilter)

        // Filter chips strip
        val chipScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val chipRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        chipScroll.addView(chipRow)
        root.addView(chipScroll)

        val toggleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, dp(6))
        }
        val btnSelectAll = Button(this).apply {
            text = "Pilih Semua"
            textSize = 11.5f
            isAllCaps = false
            minHeight = dp(48)
            setBackgroundResource(R.drawable.bg_keycap_btn)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.ink_primary))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) }
        }
        val btnClearAll = Button(this).apply {
            text = "Kosongkan Pilihan"
            textSize = 11.5f
            isAllCaps = false
            minHeight = dp(48)
            setBackgroundResource(R.drawable.bg_keycap_btn)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.ink_primary))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        toggleRow.addView(btnSelectAll)
        toggleRow.addView(btnClearAll)
        root.addView(toggleRow)

        val rv = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.42f).toInt()
            )
        }
        root.addView(rv)

        var filterMode = if (allItems.any { DownloadUtils.isDownloadableDocumentOrMediaUrl(it.url, allowAnyBinaryExtension = true) }) "FILES" else "ALL"
        var visibleList: List<PageLinkItem> = emptyList()
        var dialogRef: AlertDialog? = null

        val updatePositiveButtonText = {
            val selectedCount = allItems.count { it.selected }
            dialogRef?.getButton(AlertDialog.BUTTON_POSITIVE)?.text = "Unduh Terpilih ($selectedCount)"
        }

        val linkAdapter = PageLinkAdapter { updatePositiveButtonText() }
        rv.adapter = linkAdapter

        val applyFilter = {
            val q = etExtFilter.text?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val baseFiltered = when (filterMode) {
                "FILES" -> allItems.filter { DownloadUtils.isDownloadableDocumentOrMediaUrl(it.url, allowAnyBinaryExtension = true) }
                "ALL" -> allItems
                else -> allItems.filter { it.category.name == filterMode }
            }
            visibleList = if (q.isEmpty()) {
                baseFiltered
            } else {
                baseFiltered.filter {
                    it.fileName.lowercase(Locale.ROOT).contains(q) ||
                        it.url.lowercase(Locale.ROOT).contains(q) ||
                        ".${it.extension}".contains(q)
                }
            }
            linkAdapter.submitVisible(visibleList)
        }

        etExtFilter.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                applyFilter()
            }
        })

        lateinit var rebuildChipsAndFilter: () -> Unit
        rebuildChipsAndFilter = {
            applyFilter()
            chipRow.removeAllViews()
            val filterDefs = listOf(
                "Berkas & Media" to "FILES",
                "Semua Ekstensi (${allItems.size})" to "ALL",
                "Arsip (.zip/rar)" to DownloadCategory.ARCHIVE.name,
                "Video" to DownloadCategory.VIDEO.name,
                "Musik" to DownloadCategory.MUSIC.name,
                "Dokumen" to DownloadCategory.DOCUMENT.name,
                "APK / Program" to DownloadCategory.PROGRAM.name
            )
            for ((lbl, code) in filterDefs) {
                val active = (filterMode == code)
                val b = Button(this).apply {
                    text = lbl
                    textSize = 11f
                    isAllCaps = false
                    minHeight = dp(48)
                    setPadding(dp(12), 0, dp(12), 0)
                    setBackgroundResource(if (active) R.drawable.bg_accent_btn else R.drawable.bg_keycap_btn)
                    setTextColor(ContextCompat.getColor(this@MainActivity, if (active) R.color.ink_on_accent else R.color.ink_primary))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = dp(6) }
                    setOnClickListener {
                        filterMode = code
                        rebuildChipsAndFilter()
                    }
                }
                chipRow.addView(b)
            }
            updatePositiveButtonText()
        }

        btnSelectAll.setOnClickListener {
            for (item in visibleList) item.selected = true
            linkAdapter.submitVisible(visibleList)
            updatePositiveButtonText()
        }
        btnClearAll.setOnClickListener {
            for (item in visibleList) item.selected = false
            linkAdapter.submitVisible(visibleList)
            updatePositiveButtonText()
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("Pindai Semua Link Halaman")
            .setView(root)
            .setPositiveButton("Unduh Terpilih", null)
            .setNegativeButton("Tutup", null)
            .create()
        dialogRef = dialog

        dialog.setOnShowListener {
            rebuildChipsAndFilter()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val chosenUrls = allItems.filter { it.selected }.map { it.url }
                if (chosenUrls.isEmpty()) {
                    Toast.makeText(this, "Centang minimal 1 tautan terlebih dahulu.", Toast.LENGTH_SHORT).show()
                } else {
                    val cookies = runCatching { CookieManager.getInstance().getCookie(refererUrl) }.getOrNull()
                    val added = DownloadStore.createBatchTasks(
                        context = this,
                        urls = chosenUrls,
                        connections = DownloadStore.getSettings().defaultSegments,
                        referer = refererUrl,
                        cookieHeader = cookies,
                        userAgent = browserUserAgent
                    )
                    DownloadService.wakeup(this)
                    dialog.dismiss()
                    selectTab(Tab.DOWNLOADS)
                    Toast.makeText(this, "$added tautan halaman masuk antrean unduhan.", Toast.LENGTH_SHORT).show()
                }
            }
        }
        dialog.show()
    }

    private fun decodeJsStringArray(rawEvaluateOutput: String?): List<String> {
        if (rawEvaluateOutput.isNullOrBlank() || rawEvaluateOutput == "null") return emptyList()
        return try {
            // evaluateJavascript returns a JSON-encoded string literal when script returns JSON.stringify(...)
            val unwrapped = if (rawEvaluateOutput.startsWith("\"") && rawEvaluateOutput.endsWith("\"")) {
                org.json.JSONTokener(rawEvaluateOutput).nextValue().toString()
            } else {
                rawEvaluateOutput
            }
            val arr = JSONArray(unwrapped)
            val out = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val s = arr.optString(i).trim()
                if (s.isNotEmpty()) out.add(s)
            }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun showGrabbedMediaModal() {
        val items = DownloadStore.getGrabbedMedia()
        val activePageUrl = currentBrowserPageUrl.orEmpty()
        val pageSupportedByYtDlp = YtDlpEngine.shouldRouteDirectToYtDlp(activePageUrl)
        if (items.isEmpty()) {
            if (pageSupportedByYtDlp) {
                val ck = runCatching { CookieManager.getInstance().getCookie(activePageUrl) }.getOrNull()
                showNewDownloadDialog(
                    initialUrl = activePageUrl,
                    referer = activePageUrl,
                    cookieHeader = ck,
                    userAgent = browserUserAgent
                )
            }
            return
        }
        val rv = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            val pad = dp(12)
            setPadding(pad, dp(8), pad, dp(8))
        }
        lateinit var dialog: AlertDialog
        val adapter = GrabbedMediaAdapter { picked ->
            dialog.dismiss()
            val upgradedUrl = YtDlpEngine.resolveEffectiveYtDlpTarget(picked.url, picked.referer ?: activePageUrl)
            val effectiveTargetUrl = upgradedUrl ?: picked.url
            val effectiveRef = picked.referer ?: activePageUrl
            val refreshId = pendingRefreshTaskId
            if (refreshId != null) {
                exitRefreshLinkMode()
                refreshTaskAddressSafely(refreshId, effectiveTargetUrl, effectiveRef, picked.cookieHeader, picked.userAgent)
                selectTab(Tab.DOWNLOADS)
                Toast.makeText(this, "Link baru berhasil disambungkan ke progres lama!", Toast.LENGTH_LONG).show()
            } else {
                showNewDownloadDialog(
                    initialUrl = effectiveTargetUrl,
                    initialFileName = if (upgradedUrl != null) null else picked.fileName,
                    referer = effectiveRef,
                    cookieHeader = picked.cookieHeader,
                    userAgent = picked.userAgent
                )
            }
        }
        rv.adapter = adapter
        adapter.submitList(items)

        val builder = AlertDialog.Builder(this)
            .setTitle("Media & Berkas Terdeteksi (${items.size})")
            .setView(rv)
            .setNeutralButton("Bersihkan") { _, _ -> DownloadStore.clearGrabbedMedia() }
            .setNegativeButton("Tutup", null)
        if (pageSupportedByYtDlp) {
            builder.setPositiveButton("Unduh Halaman (yt-dlp)") { _, _ ->
                val ck = runCatching { CookieManager.getInstance().getCookie(activePageUrl) }.getOrNull()
                showNewDownloadDialog(
                    initialUrl = activePageUrl,
                    referer = activePageUrl,
                    cookieHeader = ck,
                    userAgent = browserUserAgent
                )
            }
        }
        dialog = builder.create()
        dialog.show()
    }

    private fun handleIncomingIntent(intent: Intent?) {
        intent ?: return
        var incomingUrl: String? = null
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT)
                incomingUrl = extractFirstHttpUrl(text)
                intent.removeExtra(Intent.EXTRA_TEXT)
                intent.action = null
            }
            Intent.ACTION_VIEW -> {
                val dataStr = intent.dataString
                if (DownloadUtils.isHttpUrl(dataStr)) {
                    incomingUrl = dataStr
                }
                intent.data = null
                intent.action = null
            }
        }
        val cleanUrl = incomingUrl ?: return
        uiHandler.post {
            showNewDownloadDialog(initialUrl = cleanUrl)
        }
    }

    private fun checkClipboardForNewUrl() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        if (!cm.hasPrimaryClip()) return
        val itemText = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString() ?: return
        val url = extractFirstHttpUrl(itemText) ?: return
        if (url == lastClipboardPrompted) return
        if (DownloadStore.getTasksSorted().any { it.url == url }) return
        lastClipboardPrompted = url

        AlertDialog.Builder(this)
            .setTitle("Tautan Terdeteksi di Papan Klip")
            .setMessage("Ingin mengunduh URL berikut dengan akselerasi multi-segmen?\n\n$url")
            .setPositiveButton("Unduh Berkas Ini") { _, _ ->
                showNewDownloadDialog(initialUrl = url)
            }
            .setNegativeButton("Abaikan", null)
            .show()
    }

    private fun extractFirstHttpUrl(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val match = Regex("""https?://\S+""", RegexOption.IGNORE_CASE).find(raw) ?: return null
        return match.value.trimEnd('.', ',', ')', '"', '\'')
    }

    private fun requestNecessaryPermissions() {
        val req = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            req.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            req.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        if (req.isNotEmpty()) {
            permissionLauncher.launch(req.toTypedArray())
        }
    }

    private fun checkSilentOtaBadge() {
        if (!AppUpdateManager.shouldRunSilentLaunchCheck(this)) return
        probeExecutor.execute {
            val outcome = AppUpdateManager.checkForUpdate(this, AppUpdateManager.isIncludePreRelease(this))
            if (outcome is AppUpdateManager.CheckOutcome.Success && outcome.release.updateAvailable) {
                uiHandler.post { viewUpdateBadge.visibility = View.VISIBLE }
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
