package com.sanepo.download.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.TimePickerDialog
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
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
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
import com.sanepo.download.engine.StorageExportHelper
import com.sanepo.download.model.DownloadCategory
import com.sanepo.download.model.DownloadStatus
import com.sanepo.download.model.DownloadTask
import com.sanepo.download.model.GlobalDmSettings
import com.sanepo.download.model.GrabbedMediaItem
import com.sanepo.download.model.UrlProbeResult
import com.sanepo.download.service.DownloadService
import java.net.URLEncoder
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity(), DownloadStore.Observer {

    private enum class Tab { DOWNLOADS, BROWSER, CATEGORIES }

    private val uiHandler = Handler(Looper.getMainLooper())
    private val probeExecutor = Executors.newCachedThreadPool()

    private var currentTab = Tab.DOWNLOADS
    private var selectedCategoryFilter: DownloadCategory? = null
    private var lastClipboardPrompted: String? = null
    private var lastCategoryStatsSig: String? = null
    private var downloadService: DownloadService? = null
    private var serviceBound = false
    private var browserInitialized = false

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
    private lateinit var categoryChipContainer: LinearLayout
    private lateinit var rvDownloads: RecyclerView
    private lateinit var emptyDownloadsState: View
    private lateinit var tvEmptyTitle: TextView
    private lateinit var tvEmptySubtitle: TextView

    private lateinit var etBrowserUrl: EditText
    private lateinit var progressWebLoad: ProgressBar
    private lateinit var bannerWebError: View
    private lateinit var tvWebErrorMsg: TextView
    private lateinit var webViewGrabber: WebView
    private lateinit var tvGrabberCount: TextView
    private lateinit var btnOpenGrabbedList: Button

    private lateinit var categoryStatsContainer: LinearLayout
    private lateinit var tvSetSegVal: TextView
    private lateinit var tvSetConcVal: TextView
    private lateinit var btnSpeedLimitPicker: Button
    private lateinit var cbWifiOnly: CheckBox
    private lateinit var cbClipboardWatch: CheckBox
    private lateinit var cbStopQueueDone: CheckBox
    private lateinit var btnPickStopSchedule: Button
    private lateinit var btnClearStopSchedule: Button

    private lateinit var tabViews: Map<Tab, Triple<View, ImageView, TextView>>

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {}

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

        DownloadService.start(this)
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
        handleIncomingIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        bindService(Intent(this, DownloadService::class.java), serviceConnection, Context.BIND_AUTO_CREATE)
        DownloadStore.addObserver(this)
    }

    override fun onResume() {
        super.onResume()
        if (DownloadStore.getSettings().clipboardMonitorEnabled) {
            uiHandler.postDelayed({ checkClipboardForNewUrl() }, 350L)
        }
    }

    override fun onStop() {
        DownloadStore.removeObserver(this)
        if (serviceBound) {
            unbindService(serviceConnection)
            serviceBound = false
        }
        super.onStop()
    }

    override fun onDestroy() {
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
        val activeTasks = tasks.filter { it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.ASSEMBLING }
        val totalSpeed = activeTasks.sumOf { it.speedBytesPerSec }
        tvHeaderSpeedSummary.text = "${activeTasks.size} aktif · ${DownloadUtils.formatSpeed(totalSpeed)}"

        val wifiText = if (settings.wifiOnly) "Hanya Wi-Fi" else "Semua Jaringan"
        val limitText = if (settings.speedLimitKbps > 0) "${settings.speedLimitKbps} KB/s" else "Tanpa Batas"
        tvRuleStatusLine.text =
            "Segmen: ${settings.defaultSegments} | Maks Antrean: ${settings.maxConcurrentDownloads} | $wifiText | Batas: $limitText"

        val hasRunningOrQueued = tasks.any {
            it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.QUEUED || it.status == DownloadStatus.PROBING
        }
        btnPauseResumeAll.text = if (hasRunningOrQueued) "Jeda Semua" else "Lanjut Semua"

        val filtered = if (selectedCategoryFilter == null) {
            tasks
        } else {
            tasks.filter { it.category == selectedCategoryFilter }
        }
        taskAdapter.submitList(filtered)

        if (filtered.isEmpty()) {
            emptyDownloadsState.visibility = View.VISIBLE
            if (selectedCategoryFilter == null) {
                tvEmptyTitle.text = "Belum ada antrean unduhan"
                tvEmptySubtitle.text =
                    "Ketuk + Tambah URL, Bagikan link dari Chrome/Telegram ke aplikasi ini, atau buka tab Browser untuk menangkap video otomatis."
            } else {
                tvEmptyTitle.text = "Belum ada berkas ${selectedCategoryFilter?.label}"
                tvEmptySubtitle.text = "Unduh file kategori ini melalui + Tambah URL atau Browser tangkap media."
            }
        } else {
            emptyDownloadsState.visibility = View.GONE
        }

        // Browser grabber bar
        val mediaCount = grabbedMedia.size
        tvGrabberCount.text = if (mediaCount > 0) {
            "Terdeteksi $mediaCount media/file siap diunduh"
        } else {
            "Menunggu media atau link unduhan di halaman..."
        }
        btnOpenGrabbedList.isEnabled = mediaCount > 0
        btnOpenGrabbedList.text = "Tangkap Media ($mediaCount)"
        btnOpenGrabbedList.setBackgroundResource(if (mediaCount > 0) R.drawable.bg_accent_btn else R.drawable.bg_keycap_btn)
        btnOpenGrabbedList.setTextColor(
            ContextCompat.getColor(this, if (mediaCount > 0) R.color.ink_on_accent else R.color.ink_primary)
        )

        // Settings & Category stats panel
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
        categoryChipContainer = findViewById(R.id.categoryChipContainer)
        rvDownloads = findViewById(R.id.rvDownloads)
        emptyDownloadsState = findViewById(R.id.emptyDownloadsState)
        tvEmptyTitle = findViewById(R.id.tvEmptyTitle)
        tvEmptySubtitle = findViewById(R.id.tvEmptySubtitle)

        etBrowserUrl = findViewById(R.id.etBrowserUrl)
        progressWebLoad = findViewById(R.id.progressWebLoad)
        bannerWebError = findViewById(R.id.bannerWebError)
        tvWebErrorMsg = findViewById(R.id.tvWebErrorMsg)
        webViewGrabber = findViewById(R.id.webViewGrabber)
        tvGrabberCount = findViewById(R.id.tvGrabberCount)
        btnOpenGrabbedList = findViewById(R.id.btnOpenGrabbedList)

        categoryStatsContainer = findViewById(R.id.categoryStatsContainer)
        tvSetSegVal = findViewById(R.id.tvSetSegVal)
        tvSetConcVal = findViewById(R.id.tvSetConcVal)
        btnSpeedLimitPicker = findViewById(R.id.btnSpeedLimitPicker)
        cbWifiOnly = findViewById(R.id.cbWifiOnly)
        cbClipboardWatch = findViewById(R.id.cbClipboardWatch)
        cbStopQueueDone = findViewById(R.id.cbStopQueueDone)
        btnPickStopSchedule = findViewById(R.id.btnPickStopSchedule)
        btnClearStopSchedule = findViewById(R.id.btnClearStopSchedule)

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
                val svc = downloadService ?: return@DownloadTaskAdapter
                when (task.status) {
                    DownloadStatus.DOWNLOADING, DownloadStatus.QUEUED, DownloadStatus.PROBING, DownloadStatus.SCHEDULED ->
                        svc.pauseTask(task.id)
                    DownloadStatus.PAUSED, DownloadStatus.PAUSED_WAITING_WIFI ->
                        svc.resumeTask(task.id)
                    DownloadStatus.FAILED ->
                        showRefreshExpiredAddressDialog(task)
                    DownloadStatus.COMPLETED ->
                        openCompletedTask(task)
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
        val padH = (14 * resources.displayMetrics.density).toInt()
        val gap = (8 * resources.displayMetrics.density).toInt()
        val minH = (48 * resources.displayMetrics.density).toInt()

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

        btnPauseResumeAll.setOnClickListener {
            val svc = downloadService ?: return@setOnClickListener
            val anyActive = DownloadStore.getTasksSorted().any {
                it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.QUEUED || it.status == DownloadStatus.PROBING
            }
            if (anyActive) {
                svc.pauseAllDownloads()
            } else {
                svc.resumeAllDownloads()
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
        findViewById<View>(R.id.btnWebRetry).setOnClickListener {
            bannerWebError.visibility = View.GONE
            if (browserInitialized) webViewGrabber.reload()
        }
        etBrowserUrl.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_SEARCH) {
                navigateBrowserFromInput()
                true
            } else false
        }
        btnOpenGrabbedList.setOnClickListener { showGrabbedMediaModal() }

        // Settings steppers & checkboxes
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
        btnSpeedLimitPicker.setOnClickListener { showSpeedLimitDialog() }

        cbWifiOnly.setOnClickListener {
            val checked = cbWifiOnly.isChecked
            DownloadStore.updateSettings { copy(wifiOnly = checked) }
            downloadService?.applySettingsChanged()
        }
        cbClipboardWatch.setOnClickListener {
            val checked = cbClipboardWatch.isChecked
            DownloadStore.updateSettings { copy(clipboardMonitorEnabled = checked) }
        }
        cbStopQueueDone.setOnClickListener {
            val checked = cbStopQueueDone.isChecked
            DownloadStore.updateSettings { copy(stopWhenQueueDone = checked) }
        }
        btnPickStopSchedule.setOnClickListener {
            val curMin = DownloadStore.getSettings().scheduledStopMinutesOfDay
            val cal = Calendar.getInstance()
            val initH = if (curMin >= 0) curMin / 60 else cal.get(Calendar.HOUR_OF_DAY)
            val initM = if (curMin >= 0) curMin % 60 else cal.get(Calendar.MINUTE)
            TimePickerDialog(this, { _, hourOfDay, minute ->
                DownloadStore.updateSettings { copy(scheduledStopMinutesOfDay = hourOfDay * 60 + minute) }
                Toast.makeText(this, "Jadwal hentikan otomatis disetel ke %02d:%02d".format(hourOfDay, minute), Toast.LENGTH_SHORT).show()
            }, initH, initM, true).show()
        }
        btnClearStopSchedule.setOnClickListener {
            DownloadStore.updateSettings { copy(scheduledStopMinutesOfDay = -1) }
        }
        findViewById<View>(R.id.btnClearCompletedList).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Bersihkan Riwayat Selesai")
                .setMessage("Hapus semua item berstatus Selesai dari daftar? File yang sudah tersimpan di folder Download/SanepoDM tetap aman.")
                .setPositiveButton("Bersihkan") { _, _ -> DownloadStore.clearCompleted() }
                .setNegativeButton("Batal", null)
                .show()
        }

        for ((tab, triple) in tabViews) {
            triple.first.setOnClickListener { selectTab(tab) }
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

        for ((t, triple) in tabViews) {
            val active = (t == tab)
            triple.first.isSelected = active
            val tint = ContextCompat.getColor(this, if (active) R.color.ink_on_accent else R.color.ink_primary)
            triple.second.setColorFilter(tint)
            triple.third.setTextColor(tint)
        }
    }

    private fun renderSettingsAndCategoryStats(tasks: List<DownloadTask>, settings: GlobalDmSettings) {
        tvSetSegVal.text = settings.defaultSegments.toString()
        tvSetConcVal.text = settings.maxConcurrentDownloads.toString()
        btnSpeedLimitPicker.text = if (settings.speedLimitKbps <= 0) {
            "Batas Kecepatan: Tanpa Batas"
        } else {
            "Batas Kecepatan: ${settings.speedLimitKbps} KB/s"
        }
        cbWifiOnly.isChecked = settings.wifiOnly
        cbClipboardWatch.isChecked = settings.clipboardMonitorEnabled
        cbStopQueueDone.isChecked = settings.stopWhenQueueDone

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
        val gap = (6 * resources.displayMetrics.density).toInt()
        for (cat in DownloadCategory.entries) {
            val catTasks = tasks.filter { it.category == cat }
            val completedBytes = catTasks.filter { it.status == DownloadStatus.COMPLETED }.sumOf { maxOf(0L, it.totalBytes) }
            val rowBtn = Button(this).apply {
                text = "${cat.label}: ${catTasks.size} berkas (${DownloadUtils.formatBytes(completedBytes)})"
                textSize = 12f
                isAllCaps = false
                textAlignment = View.TEXT_ALIGNMENT_VIEW_START
                minHeight = (48 * resources.displayMetrics.density).toInt()
                setBackgroundResource(R.drawable.bg_keycap_btn)
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.ink_primary))
                val pad = (12 * resources.displayMetrics.density).toInt()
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
        val tvQualityNote = view.findViewById<TextView>(R.id.tvNewDlQualityNote)
        val spinnerVariants = view.findViewById<Spinner>(R.id.spinnerHlsVariants)
        val tvSegCount = view.findViewById<TextView>(R.id.tvSegCountVal)
        val cbSchedule = view.findViewById<CheckBox>(R.id.cbScheduleDelay)

        var chosenSegments = DownloadStore.getSettings().defaultSegments
        var lastProbeResult: UrlProbeResult? = null
        var scheduledStartMs: Long? = null

        tvSegCount.text = chosenSegments.toString()
        etUrl.setText(initialUrl)
        if (!initialFileName.isNullOrBlank()) {
            etFileName.setText(initialFileName)
        } else if (DownloadUtils.isHttpUrl(initialUrl)) {
            etFileName.setText(DownloadUtils.resolveFileName(initialUrl, null, null, DownloadUtils.isHlsUrlOrMime(initialUrl, null)))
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
                tvProbe.text = "Memeriksa ukuran file & dukungan jeda dari server..."
                tvProbe.setTextColor(ContextCompat.getColor(this, R.color.accent_ink))
                probeExecutor.execute {
                    val outcome = runCatching {
                        HttpConnectionHelper.probeUrl(rawUrl, referer, cookieHeader, userAgent)
                    }
                    uiHandler.post {
                        btnProbe.isEnabled = true
                        outcome.onSuccess { res ->
                            lastProbeResult = res
                            if (etFileName.text.isNullOrBlank() || res.fileName.isNotBlank()) {
                                etFileName.setText(res.fileName)
                            }
                            val sizeStr = DownloadUtils.formatBytes(res.totalBytes)
                            val resumeStr = if (res.supportsResume) "Mendukung Jeda & Lanjut" else "Tanpa Resume (1 koneksi)"
                            tvProbe.text = "Ukuran: $sizeStr · $resumeStr · Kategori: ${res.category.label}"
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
                        }.onFailure { err ->
                            tvProbe.text = "Gagal memeriksa tautan: ${err.message ?: err.javaClass.simpleName}"
                            tvProbe.setTextColor(ContextCompat.getColor(this, R.color.status_err))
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

        dialog.setOnShowListener {
            val dispatchAdd: (startImmediately: Boolean) -> Unit = { startNow ->
                var finalUrl = etUrl.text?.toString()?.trim().orEmpty()
                if (!DownloadUtils.isHttpUrl(finalUrl)) {
                    Toast.makeText(this, "URL harus diawali http:// atau https://", Toast.LENGTH_SHORT).show()
                } else {
                    val probe = lastProbeResult
                    if (probe != null && probe.hlsVariants.isNotEmpty() && spinnerVariants.visibility == View.VISIBLE) {
                        val selIdx = spinnerVariants.selectedItemPosition
                        if (selIdx in probe.hlsVariants.indices) {
                            finalUrl = probe.hlsVariants[selIdx].url
                        }
                    }
                    val chosenName = etFileName.text?.toString()?.trim().orEmpty()
                        .ifBlank { probe?.fileName ?: DownloadUtils.resolveFileName(finalUrl, null, null) }
                    val isHls = probe?.isHlsStream ?: DownloadUtils.isHlsUrlOrMime(finalUrl, null)
                    downloadService?.enqueueNewTask(
                        url = finalUrl,
                        fileName = chosenName,
                        totalBytes = probe?.totalBytes ?: -1L,
                        mimeType = probe?.mimeType ?: "application/octet-stream",
                        supportsResume = probe?.supportsResume ?: false,
                        isHlsStream = isHls,
                        connections = chosenSegments,
                        referer = referer,
                        cookieHeader = cookieHeader,
                        userAgent = userAgent,
                        scheduledAtMs = if (startNow) scheduledStartMs else null,
                        startImmediately = startNow
                    )
                    selectTab(Tab.DOWNLOADS)
                    dialog.dismiss()
                }
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { dispatchAdd(true) }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { dispatchAdd(false) }
        }
        dialog.show()
    }

    private fun showBatchDownloadDialog() {
        val input = EditText(this).apply {
            hint = "Tempel beberapa URL (1 per baris) atau pola [01..10]\nContoh: https://host/arsip-[01..05].zip"
            minLines = 5
            maxLines = 8
            textSize = 13f
            setPadding(32, 24, 32, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("Tambah Unduhan Batch (Banyak URL)")
            .setView(input)
            .setPositiveButton("Tambahkan Semua") { _, _ ->
                val urls = DownloadUtils.expandBatchUrls(input.text?.toString().orEmpty(), maxUrls = 50)
                if (urls.isEmpty()) {
                    Toast.makeText(this, "Tidak ditemukan URL HTTP/HTTPS yang valid.", Toast.LENGTH_SHORT).show()
                } else {
                    downloadService?.enqueueBatchUrls(urls, DownloadStore.getSettings().defaultSegments)
                    Toast.makeText(this, "${urls.size} tautan ditambahkan ke antrean.", Toast.LENGTH_SHORT).show()
                    selectTab(Tab.DOWNLOADS)
                }
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun showRefreshExpiredAddressDialog(task: DownloadTask) {
        val input = EditText(this).apply {
            setText(task.url)
            hint = "Tempel URL unduhan baru yang masih aktif..."
            minLines = 3
            textSize = 13f
            setPadding(32, 24, 32, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("Perbarui Alamat Unduhan (${task.fileName})")
            .setMessage("Progres ${task.overallPercent()}% (${DownloadUtils.formatBytes(task.downloadedBytes)}) akan dilanjutkan tanpa mengulang dari awal.")
            .setView(input)
            .setPositiveButton("Simpan & Lanjutkan") { _, _ ->
                val newUrl = input.text?.toString()?.trim().orEmpty()
                if (!DownloadUtils.isHttpUrl(newUrl)) {
                    Toast.makeText(this, "URL baru tidak valid.", Toast.LENGTH_SHORT).show()
                } else {
                    downloadService?.refreshDownloadAddress(task.id, newUrl)
                }
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun showTaskDetailDialog(task: DownloadTask) {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_task_detail, null)
        view.findViewById<TextView>(R.id.tvDetailTitle).text = task.fileName
        view.findViewById<TextView>(R.id.tvDetailSummary).text = buildString {
            appendLine("Status: ${task.status.label} (${task.overallPercent()}%)")
            appendLine("Ukuran: ${DownloadUtils.formatBytes(task.downloadedBytes)} / ${DownloadUtils.formatBytes(task.totalBytes)}")
            appendLine("Resume Server: ${if (task.supportsResume) "Ya (HTTP Range)" else "Tidak / Stream"}")
            appendLine("URL: ${task.url}")
            task.outputUriOrPath?.let { appendLine("Lokasi: $it") }
            task.sha256Hex?.let { append("SHA-256: $it") }
        }
        val tvSegs = view.findViewById<TextView>(R.id.tvDetailSegments)
        tvSegs.text = if (task.segments.isEmpty()) {
            "Menunggu pembagian segmen..."
        } else if (task.isHlsStream) {
            "Aliran video HLS (.m3u8) diunduh berurutan per potongan."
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
        if (!task.sha256Hex.isNullOrBlank()) {
            etSha.visibility = View.VISIBLE
            tvShaResult.visibility = View.VISIBLE
            etSha.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val pasted = s?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
                    if (pasted.isEmpty()) {
                        tvShaResult.text = ""
                    } else if (pasted == task.sha256Hex.lowercase(Locale.ROOT)) {
                        tvShaResult.text = "Cocok 100% dengan SHA-256 file hasil unduhan."
                        tvShaResult.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_live))
                    } else if (pasted.length >= 64) {
                        tvShaResult.text = "TIDAK COCOK! File mungkin berbeda atau rusak."
                        tvShaResult.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_err))
                    } else {
                        tvShaResult.text = "Masukkan 64 karakter hex SHA-256..."
                        tvShaResult.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.ink_secondary))
                    }
                }
            })
        }

        val builder = AlertDialog.Builder(this)
            .setView(view)
            .setNegativeButton("Tutup", null)
            .setNeutralButton("Hapus Tugas") { _, _ ->
                downloadService?.deleteTask(task.id, deleteOutputFile = false)
            }
        if (task.status == DownloadStatus.PAUSED || task.status == DownloadStatus.FAILED) {
            builder.setPositiveButton("Perbarui Link") { _, _ ->
                showRefreshExpiredAddressDialog(task)
            }
        } else if (task.status == DownloadStatus.COMPLETED) {
            builder.setPositiveButton("Buka File") { _, _ ->
                openCompletedTask(task)
            }
        }
        builder.show()
    }

    private fun openCompletedTask(task: DownloadTask) {
        val target = task.outputUriOrPath ?: return
        val intent = StorageExportHelper.buildOpenFileIntent(this, target, task.mimeType)
        if (intent != null) {
            try {
                startActivity(intent)
            } catch (_: Throwable) {
                Toast.makeText(this, "Tidak ada aplikasi pembuka untuk tipe file ini.", Toast.LENGTH_SHORT).show()
            }
        } else {
            Toast.makeText(this, "Berkas tersimpan di Download/SanepoDM/${task.category.subFolder}", Toast.LENGTH_LONG).show()
        }
    }

    private fun showSpeedLimitDialog() {
        val options = arrayOf(
            "Tanpa Batas Kecepatan",
            "250 KB/s (Hemat Bandwidth)",
            "500 KB/s",
            "1 MB/s (1024 KB/s)",
            "2 MB/s (2048 KB/s)"
        )
        val values = intArrayOf(0, 250, 500, 1024, 2048)
        AlertDialog.Builder(this)
            .setTitle("Pilih Batas Kecepatan Unduhan")
            .setItems(options) { _, which ->
                DownloadStore.updateSettings { copy(speedLimitKbps = values[which]) }
                downloadService?.applySettingsChanged()
            }
            .show()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun initWebViewGrabber() {
        browserInitialized = true
        webViewGrabber.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            userAgentString = HttpConnectionHelper.DEFAULT_USER_AGENT
        }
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
                if (!url.isNullOrBlank()) etBrowserUrl.setText(url)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                progressWebLoad.visibility = View.GONE
                if (!url.isNullOrBlank()) {
                    etBrowserUrl.setText(url)
                    scanDomMediaLinks(url)
                }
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
                    maybeCaptureInterceptedUrl(reqUrl, request.requestHeaders?.get("Referer"), webViewGrabber.settings.userAgentString)
                }
        }

        webViewGrabber.setDownloadListener { url, userAgent, contentDisposition, mimetype, contentLength ->
            if (!DownloadUtils.isHttpUrl(url)) return@setDownloadListener
            val cookies = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
            val guessedName = DownloadUtils.resolveFileName(url, contentDisposition, mimetype, DownloadUtils.isHlsUrlOrMime(url, mimetype))
            val item = GrabbedMediaItem(
                url = url,
                fileName = guessedName,
                mimeType = mimetype.orEmpty().ifBlank { "application/octet-stream" },
                contentLength = contentLength,
                category = DownloadUtils.classifyCategory(guessedName, mimetype),
                isHls = DownloadUtils.isHlsUrlOrMime(url, mimetype),
                referer = webViewGrabber.url,
                cookieHeader = cookies,
                userAgent = userAgent
            )
            DownloadStore.addGrabbedMedia(item)
            uiHandler.post {
                showNewDownloadDialog(
                    initialUrl = url,
                    initialFileName = guessedName,
                    referer = item.referer,
                    cookieHeader = cookies,
                    userAgent = userAgent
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
        if (!DownloadUtils.isHttpUrl(rawUrl)) return
        val cleanPath = rawUrl.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        val mediaExts = arrayOf(".mp4", ".mkv", ".webm", ".m3u8", ".mp3", ".m4a", ".flac", ".apk", ".zip", ".rar", ".7z", ".pdf")
        if (mediaExts.none { cleanPath.endsWith(it) }) return
        if (cleanPath.endsWith(".ts")) return // Avoid listing individual HLS chunks

        val isHls = DownloadUtils.isHlsUrlOrMime(rawUrl, null)
        val fileName = DownloadUtils.resolveFileName(rawUrl, null, null, isHls)
        val category = DownloadUtils.classifyCategory(fileName, null)
        val cookies = runCatching { CookieManager.getInstance().getCookie(rawUrl) }.getOrNull()
        DownloadStore.addGrabbedMedia(
            GrabbedMediaItem(
                url = rawUrl,
                fileName = fileName,
                mimeType = if (isHls) "application/vnd.apple.mpegurl" else "application/octet-stream",
                contentLength = -1L,
                category = category,
                isHls = isHls,
                referer = referer,
                cookieHeader = cookies,
                userAgent = userAgent
            )
        )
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
              return out.slice(0,20).join('\n');
            })();
        """.trimIndent()
        webViewGrabber.evaluateJavascript(js) { raw ->
            val cleaned = raw?.trim('"')?.replace("\\n", "\n") ?: return@evaluateJavascript
            for (line in cleaned.split('\n')) {
                val u = line.trim()
                if (DownloadUtils.isHttpUrl(u)) {
                    val isHls = DownloadUtils.isHlsUrlOrMime(u, null)
                    val fileName = DownloadUtils.resolveFileName(u, null, null, isHls)
                    DownloadStore.addGrabbedMedia(
                        GrabbedMediaItem(
                            url = u,
                            fileName = fileName,
                            mimeType = if (isHls) "application/vnd.apple.mpegurl" else "application/octet-stream",
                            category = DownloadUtils.classifyCategory(fileName, null),
                            isHls = isHls,
                            referer = pageUrl,
                            cookieHeader = runCatching { CookieManager.getInstance().getCookie(u) }.getOrNull(),
                            userAgent = webViewGrabber.settings.userAgentString
                        )
                    )
                }
            }
        }
    }

    private fun showGrabbedMediaModal() {
        val items = DownloadStore.getGrabbedMedia()
        if (items.isEmpty()) return
        val rv = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            setPadding(24, 16, 24, 16)
        }
        lateinit var dialog: AlertDialog
        val adapter = GrabbedMediaAdapter { picked ->
            dialog.dismiss()
            showNewDownloadDialog(
                initialUrl = picked.url,
                initialFileName = picked.fileName,
                referer = picked.referer,
                cookieHeader = picked.cookieHeader,
                userAgent = picked.userAgent
            )
        }
        rv.adapter = adapter
        adapter.submitList(items)

        dialog = AlertDialog.Builder(this)
            .setTitle("Media & Berkas Terdeteksi (${items.size})")
            .setView(rv)
            .setNeutralButton("Bersihkan") { _, _ -> DownloadStore.clearGrabbedMedia() }
            .setNegativeButton("Tutup", null)
            .create()
        dialog.show()
    }

    private fun handleIncomingIntent(intent: Intent?) {
        intent ?: return
        var incomingUrl: String? = null
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT)
                incomingUrl = extractFirstHttpUrl(text)
            }
            Intent.ACTION_VIEW -> {
                val dataStr = intent.dataString
                if (DownloadUtils.isHttpUrl(dataStr)) {
                    incomingUrl = dataStr
                }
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
            .setPositiveButton("Unduh File Ini") { _, _ ->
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
        Executors.newSingleThreadExecutor().execute {
            val outcome = AppUpdateManager.checkForUpdate(this, AppUpdateManager.isIncludePreRelease(this))
            if (outcome is AppUpdateManager.CheckOutcome.Success && outcome.release.updateAvailable) {
                uiHandler.post { viewUpdateBadge.visibility = View.VISIBLE }
            }
        }
    }
}
