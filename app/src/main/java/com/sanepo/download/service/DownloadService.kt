package com.sanepo.download.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.sanepo.download.R
import com.sanepo.download.engine.DownloadStore
import com.sanepo.download.engine.DownloadUtils
import com.sanepo.download.engine.DownloadWorkerRunner
import com.sanepo.download.engine.SpeedLimiter
import com.sanepo.download.engine.StorageExportHelper
import com.sanepo.download.model.DownloadStatus
import com.sanepo.download.model.DownloadTask
import com.sanepo.download.ui.MainActivity
import java.util.Calendar
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class DownloadService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): DownloadService = this@DownloadService
    }

    companion object {
        const val ACTION_START = "com.sanepo.download.action.START"
        const val ACTION_PAUSE_ALL = "com.sanepo.download.action.PAUSE_ALL"
        const val ACTION_STOP_IDLE = "com.sanepo.download.action.STOP"

        private const val CHANNEL_PROGRESS = "sanepo_dm_progress"
        private const val CHANNEL_DONE = "sanepo_dm_done"
        private const val NOTIF_ID = 5201

        fun start(context: Context) {
            val intent = Intent(context, DownloadService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }
    }

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val speedLimiter = SpeedLimiter()
    private val activeRunners = ConcurrentHashMap<String, DownloadWorkerRunner>()
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var foregroundRunning = false
    private var lastStopScheduleMinuteKey = -1

    private val schedulerTicker = object : Runnable {
        override fun run() {
            checkSchedulesAndPumpQueue()
            mainHandler.postDelayed(this, 1000L)
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        DownloadStore.init(this)
        createNotificationChannels()
        speedLimiter.setLimitKbps(DownloadStore.getSettings().speedLimitKbps)
        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        registerNetworkMonitor()
        mainHandler.post(schedulerTicker)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE_ALL -> pauseAllDownloads()
            ACTION_STOP_IDLE -> {
                pauseAllDownloads()
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                ensureForeground()
                checkSchedulesAndPumpQueue()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        unregisterNetworkMonitor()
        for (runner in activeRunners.values) {
            runner.pause(DownloadStatus.PAUSED)
        }
        activeRunners.clear()
        DownloadStore.flushToDiskNow()
        releaseWakeLock()
        super.onDestroy()
    }

    fun enqueueNewTask(
        url: String,
        fileName: String,
        totalBytes: Long,
        mimeType: String,
        supportsResume: Boolean,
        isHlsStream: Boolean,
        connections: Int,
        referer: String? = null,
        cookieHeader: String? = null,
        userAgent: String? = null,
        scheduledAtMs: Long? = null,
        startImmediately: Boolean = true
    ): DownloadTask {
        val cleanName = DownloadUtils.sanitizeFileName(fileName)
        val cat = DownloadUtils.classifyCategory(cleanName, mimeType)
        val taskId = UUID.randomUUID().toString().replace("-", "").take(12)
        val partFile = StorageExportHelper.allocatePartFile(this, taskId)
        val conns = connections.coerceIn(1, 16)
        val plannedSegments = when {
            isHlsStream -> emptyList()
            totalBytes > 0L && supportsResume -> DownloadUtils.planSegments(totalBytes, conns)
            else -> DownloadUtils.planSegments(totalBytes, 1)
        }
        val initialStatus = when {
            scheduledAtMs != null && scheduledAtMs > System.currentTimeMillis() -> DownloadStatus.SCHEDULED
            startImmediately -> DownloadStatus.QUEUED
            else -> DownloadStatus.PAUSED
        }
        val task = DownloadTask(
            id = taskId,
            url = url.trim(),
            referer = referer,
            cookieHeader = cookieHeader,
            userAgent = userAgent,
            fileName = cleanName,
            mimeType = mimeType,
            category = cat,
            totalBytes = totalBytes,
            supportsResume = supportsResume,
            isHlsStream = isHlsStream,
            requestedConnections = conns,
            segments = plannedSegments,
            status = initialStatus,
            scheduledAtMs = scheduledAtMs,
            partFilePath = partFile.absolutePath
        )
        DownloadStore.addOrUpdateTask(task, saveToDisk = true, forceUi = true)
        ensureForeground()
        checkSchedulesAndPumpQueue()
        return task
    }

    fun enqueueBatchUrls(urls: List<String>, connections: Int) {
        for (url in urls) {
            val guessName = DownloadUtils.resolveFileName(url, null, null, DownloadUtils.isHlsUrlOrMime(url, null))
            enqueueNewTask(
                url = url,
                fileName = guessName,
                totalBytes = -1L,
                mimeType = "application/octet-stream",
                supportsResume = false,
                isHlsStream = DownloadUtils.isHlsUrlOrMime(url, null),
                connections = connections,
                startImmediately = true
            )
        }
    }

    fun pauseTask(taskId: String) {
        val runner = activeRunners[taskId]
        if (runner != null) {
            runner.pause(DownloadStatus.PAUSED)
        } else {
            DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = true) {
                if (status == DownloadStatus.QUEUED || status == DownloadStatus.SCHEDULED || status == DownloadStatus.PAUSED_WAITING_WIFI) {
                    copy(status = DownloadStatus.PAUSED, speedBytesPerSec = 0L, activeConnections = 0)
                } else this
            }
        }
        updateNotificationState()
    }

    fun resumeTask(taskId: String) {
        val task = DownloadStore.getTaskById(taskId) ?: return
        if (task.status == DownloadStatus.COMPLETED) return
        val settings = DownloadStore.getSettings()
        if (settings.wifiOnly && !isWifiConnected()) {
            DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = true) {
                copy(status = DownloadStatus.PAUSED_WAITING_WIFI, errorMessage = null)
            }
            return
        }
        DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = true) {
            copy(status = DownloadStatus.QUEUED, errorMessage = null, scheduledAtMs = null)
        }
        ensureForeground()
        checkSchedulesAndPumpQueue()
    }

    /** Replaces an expired CDN download address while keeping all downloaded segment checkpoints intact. */
    fun refreshDownloadAddress(
        taskId: String,
        newUrl: String,
        referer: String? = null,
        cookieHeader: String? = null,
        userAgent: String? = null
    ) {
        activeRunners[taskId]?.pause(DownloadStatus.PAUSED)
        DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = true) {
            copy(
                url = newUrl.trim(),
                referer = referer?.ifBlank { null } ?: this.referer,
                cookieHeader = cookieHeader?.ifBlank { null } ?: this.cookieHeader,
                userAgent = userAgent?.ifBlank { null } ?: this.userAgent,
                errorMessage = null,
                status = DownloadStatus.QUEUED
            )
        }
        ensureForeground()
        checkSchedulesAndPumpQueue()
    }

    fun pauseAllDownloads() {
        for (runner in activeRunners.values) {
            runner.pause(DownloadStatus.PAUSED)
        }
        for (task in DownloadStore.getTasksSorted()) {
            if (task.status == DownloadStatus.QUEUED || task.status == DownloadStatus.PAUSED_WAITING_WIFI) {
                DownloadStore.mutateTask(task.id, saveToDisk = false, forceUi = false) {
                    copy(status = DownloadStatus.PAUSED, speedBytesPerSec = 0L, activeConnections = 0)
                }
            }
        }
        DownloadStore.flushToDiskNow()
        updateNotificationState()
    }

    fun resumeAllDownloads() {
        val settings = DownloadStore.getSettings()
        val target = if (settings.wifiOnly && !isWifiConnected()) {
            DownloadStatus.PAUSED_WAITING_WIFI
        } else {
            DownloadStatus.QUEUED
        }
        for (task in DownloadStore.getTasksSorted()) {
            if (task.status == DownloadStatus.PAUSED || task.status == DownloadStatus.PAUSED_WAITING_WIFI) {
                DownloadStore.mutateTask(task.id, saveToDisk = false, forceUi = false) {
                    copy(status = target, errorMessage = null)
                }
            }
        }
        DownloadStore.flushToDiskNow()
        ensureForeground()
        checkSchedulesAndPumpQueue()
    }

    fun deleteTask(taskId: String, deleteOutputFile: Boolean) {
        activeRunners[taskId]?.cancelAndDelete()
        activeRunners.remove(taskId)
        DownloadStore.removeTask(taskId, deletePartAndFile = deleteOutputFile)
        updateNotificationState()
    }

    fun applySettingsChanged() {
        val settings = DownloadStore.getSettings()
        speedLimiter.setLimitKbps(settings.speedLimitKbps)
        if (settings.wifiOnly && !isWifiConnected()) {
            pauseActiveForWifiWait()
        }
        checkSchedulesAndPumpQueue()
    }

    private fun checkSchedulesAndPumpQueue() {
        val settings = DownloadStore.getSettings()
        val nowMs = System.currentTimeMillis()
        val tasks = DownloadStore.getTasksSorted()

        // 1. Trigger any scheduled start times that arrived
        for (task in tasks) {
            val sched = task.scheduledAtMs ?: continue
            if (task.status == DownloadStatus.SCHEDULED && sched <= nowMs) {
                DownloadStore.mutateTask(task.id, saveToDisk = true, forceUi = true) {
                    copy(status = DownloadStatus.QUEUED, scheduledAtMs = null)
                }
            }
        }

        // 2. Check daily scheduled stop time (HH:mm)
        if (settings.scheduledStopMinutesOfDay >= 0) {
            val cal = Calendar.getInstance()
            val curMinute = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
            if (curMinute == settings.scheduledStopMinutesOfDay && lastStopScheduleMinuteKey != curMinute) {
                lastStopScheduleMinuteKey = curMinute
                pauseAllDownloads()
                return
            } else if (curMinute != settings.scheduledStopMinutesOfDay) {
                lastStopScheduleMinuteKey = -1
            }
        }

        // 3. Enforce Wi-Fi Only guard
        val wifiReady = isWifiConnected()
        if (settings.wifiOnly && !wifiReady) {
            pauseActiveForWifiWait()
            updateNotificationState()
            return
        } else if (wifiReady) {
            // Auto-resume tasks waiting for Wi-Fi
            for (task in DownloadStore.getTasksSorted()) {
                if (task.status == DownloadStatus.PAUSED_WAITING_WIFI) {
                    DownloadStore.mutateTask(task.id, saveToDisk = false, forceUi = false) {
                        copy(status = DownloadStatus.QUEUED)
                    }
                }
            }
        }

        // 4. Launch queued workers up to maxConcurrentDownloads
        val maxSlots = settings.maxConcurrentDownloads.coerceIn(1, 5)
        if (activeRunners.size < maxSlots) {
            val queued = DownloadStore.getTasksSorted()
                .filter { it.status == DownloadStatus.QUEUED && !activeRunners.containsKey(it.id) }
                .sortedBy { it.createdAtMs }
            for (next in queued) {
                if (activeRunners.size >= maxSlots) break
                startRunnerForTask(next.id)
            }
        }

        updateNotificationState()
    }

    private fun startRunnerForTask(taskId: String) {
        acquireWakeLock()
        ensureForeground()
        val runner = DownloadWorkerRunner(
            context = this,
            taskId = taskId,
            speedLimiter = speedLimiter,
            onFinished = { completedTask ->
                activeRunners.remove(completedTask.id)
                if (completedTask.status == DownloadStatus.COMPLETED) {
                    postCompletedNotification(completedTask)
                }
                mainHandler.post {
                    checkSchedulesAndPumpQueue()
                    if (activeRunners.isEmpty() && DownloadStore.getTasksSorted().none { it.status == DownloadStatus.QUEUED }) {
                        releaseWakeLock()
                        if (DownloadStore.getSettings().stopWhenQueueDone) {
                            DownloadStore.updateSettings { copy(stopWhenQueueDone = false) }
                        }
                    }
                }
            }
        )
        activeRunners[taskId] = runner
        runner.start()
    }

    private fun pauseActiveForWifiWait() {
        for (runner in activeRunners.values) {
            runner.pause(DownloadStatus.PAUSED_WAITING_WIFI)
        }
        for (task in DownloadStore.getTasksSorted()) {
            if (task.status == DownloadStatus.QUEUED) {
                DownloadStore.mutateTask(task.id, saveToDisk = false, forceUi = false) {
                    copy(status = DownloadStatus.PAUSED_WAITING_WIFI, speedBytesPerSec = 0L, activeConnections = 0)
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun isWifiConnected(): Boolean {
        val cm = connectivityManager ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val active = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(active) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        } else {
            val info = cm.activeNetworkInfo
            info?.isConnected == true && info.type == ConnectivityManager.TYPE_WIFI
        }
    }

    private fun registerNetworkMonitor() {
        val cm = connectivityManager ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                mainHandler.post { checkSchedulesAndPumpQueue() }
            }

            override fun onLost(network: Network) {
                mainHandler.post { checkSchedulesAndPumpQueue() }
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                mainHandler.post { checkSchedulesAndPumpQueue() }
            }
        }
        networkCallback = cb
        try {
            cm.registerNetworkCallback(NetworkRequest.Builder().build(), cb)
        } catch (_: Throwable) {
        }
    }

    private fun unregisterNetworkMonitor() {
        val cm = connectivityManager ?: return
        val cb = networkCallback ?: return
        try {
            cm.unregisterNetworkCallback(cb)
        } catch (_: Throwable) {
        }
        networkCallback = null
    }

    private fun ensureForeground() {
        val notif = buildProgressNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                foregroundRunning = true
            } catch (_: Throwable) {
                try {
                    startForeground(NOTIF_ID, notif)
                    foregroundRunning = true
                } catch (_: Throwable) {
                }
            }
        } else {
            startForeground(NOTIF_ID, notif)
            foregroundRunning = true
        }
    }

    private fun stopForegroundCompat() {
        foregroundRunning = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun updateNotificationState() {
        if (!foregroundRunning) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        nm.notify(NOTIF_ID, buildProgressNotification())
    }

    private fun buildProgressNotification(): Notification {
        val tasks = DownloadStore.getTasksSorted()
        val running = tasks.filter { it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.ASSEMBLING }
        val totalSpeed = running.sumOf { it.speedBytesPerSec }
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val pauseIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, DownloadService::class.java).setAction(ACTION_PAUSE_ALL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val title = if (running.isNotEmpty()) {
            "Mengunduh ${running.size} file (${DownloadUtils.formatSpeed(totalSpeed)})"
        } else {
            val waiting = tasks.count { it.status == DownloadStatus.QUEUED || it.status == DownloadStatus.SCHEDULED }
            if (waiting > 0) "$waiting file dalam antrean" else "Sanepo Download Manager Siaga"
        }
        val body = running.firstOrNull()?.let {
            "${it.fileName} · ${it.overallPercent()}% (${it.activeConnections} koneksi)"
        } ?: "Siap menangkap tautan & mempercepat unduhan"

        val builder = NotificationCompat.Builder(this, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_dm_arrow)
            .setContentTitle(title)
            .setContentText(body)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)

        if (running.isNotEmpty()) {
            val avgPct = running.map { it.overallPercent() }.average().toInt()
            builder.setProgress(100, avgPct, avgPct == 0)
            builder.addAction(0, "Jeda Semua", pauseIntent)
        }
        return builder.build()
    }

    private fun postCompletedNotification(task: DownloadTask) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val openFileIntent = task.outputUriOrPath?.let {
            StorageExportHelper.buildOpenFileIntent(this, it, task.mimeType)
        } ?: Intent(this, MainActivity::class.java)
        val pending = PendingIntent.getActivity(
            this,
            task.id.hashCode(),
            openFileIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(this, CHANNEL_DONE)
            .setSmallIcon(R.drawable.ic_dm_check)
            .setContentTitle("Unduhan Selesai: ${task.fileName}")
            .setContentText("${DownloadUtils.formatBytes(task.totalBytes)} · Tersimpan di Download/SanepoDM")
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()
        nm.notify(task.id.hashCode() + 6000, notif)
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_PROGRESS, "Progres Unduhan Aktif", NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_DONE, "Unduhan Selesai", NotificationManager.IMPORTANCE_DEFAULT)
        )
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock?.isHeld == true) return
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SanepoDM::TransferLock").apply {
                setReferenceCounted(false)
                acquire(4 * 60 * 60 * 1000L)
            }
        } catch (_: Throwable) {
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.takeIf { it.isHeld }?.release()
        } catch (_: Throwable) {
        }
        wakeLock = null
    }
}
