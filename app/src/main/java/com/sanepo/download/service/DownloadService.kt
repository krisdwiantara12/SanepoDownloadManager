package com.sanepo.download.service

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
import com.sanepo.download.engine.NetworkPowerHelper
import com.sanepo.download.engine.SpeedLimiter
import com.sanepo.download.engine.StorageExportHelper
import com.sanepo.download.engine.YouTubePoTokenProvider
import com.sanepo.download.model.DownloadStatus
import com.sanepo.download.model.DownloadTask
import com.sanepo.download.ui.MainActivity
import java.util.Calendar
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class DownloadService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): DownloadService = this@DownloadService
    }

    companion object {
        const val ACTION_START = "com.sanepo.download.action.START"
        const val ACTION_PAUSE_ALL = "com.sanepo.download.action.PAUSE_ALL"
        const val ACTION_STOP_IDLE = "com.sanepo.download.action.STOP"
        const val ACTION_DAILY_STOP_ALARM = "com.sanepo.download.action.DAILY_STOP_ALARM"
        const val ACTION_CONDITION_MET = "com.sanepo.download.action.CONDITION_MET"

        private const val CHANNEL_PROGRESS = "sanepo_dm_progress"
        private const val CHANNEL_DONE = "sanepo_dm_done"
        private const val NOTIF_ID = 5201

        private const val REQ_ALARM_START_TASK = 5301
        private const val REQ_ALARM_DAILY_STOP = 5302

        private const val JOB_ID_WAIT_WIFI = 5401
        private const val JOB_ID_WAIT_NET = 5402
        private const val JOB_ID_WAIT_POWER = 5403

        private val completedNotifSeq = AtomicInteger(6000)

        fun start(context: Context) {
            wakeup(context, ACTION_START)
        }

        fun wakeup(context: Context, action: String = ACTION_START) {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, DownloadService::class.java).setAction(action)
            try {
                if (action == ACTION_START || action == ACTION_CONDITION_MET) {
                    ContextCompat.startForegroundService(appCtx, intent)
                } else {
                    appCtx.startService(intent)
                }
            } catch (_: Throwable) {
                runCatching { ContextCompat.startForegroundService(appCtx, intent) }
            }
        }

        /** Starts service ONLY if there is active/queued work; otherwise syncs passive OS alarms/jobs at 0% idle battery. */
        fun wakeupIfNeeded(context: Context) {
            val appCtx = context.applicationContext
            DownloadStore.init(appCtx)
            syncSystemAlarmsAndWakeJobs(appCtx)
            if (DownloadStore.hasActiveOrRunnableWork()) {
                wakeup(appCtx, ACTION_START)
            }
        }

        fun syncSystemAlarmsAndWakeJobs(context: Context) {
            val appCtx = context.applicationContext
            val tasks = DownloadStore.getTasksSorted()
            val settings = DownloadStore.getSettings()
            val alarmManager = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager

            // 1. Earliest scheduled task start alarm
            if (alarmManager != null) {
                val nextSchedMs = tasks
                    .filter { it.status == DownloadStatus.SCHEDULED && (it.scheduledAtMs ?: 0L) > 0L }
                    .mapNotNull { it.scheduledAtMs }
                    .minOrNull()
                val startPending = PendingIntent.getBroadcast(
                    appCtx,
                    REQ_ALARM_START_TASK,
                    Intent(appCtx, ScheduleAlarmReceiver::class.java).setAction(ACTION_START),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                if (nextSchedMs != null) {
                    val triggerAt = maxOf(System.currentTimeMillis() + 1000L, nextSchedMs)
                    alarmManager.setWindow(AlarmManager.RTC_WAKEUP, triggerAt, 30_000L, startPending)
                } else {
                    alarmManager.cancel(startPending)
                }

                // 2. Daily scheduled stop alarm
                val stopPending = PendingIntent.getBroadcast(
                    appCtx,
                    REQ_ALARM_DAILY_STOP,
                    Intent(appCtx, ScheduleAlarmReceiver::class.java).setAction(ACTION_DAILY_STOP_ALARM),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                if (settings.scheduledStopMinutesOfDay >= 0 && tasks.any {
                        it.status == DownloadStatus.DOWNLOADING ||
                            it.status == DownloadStatus.QUEUED ||
                            it.status == DownloadStatus.SCHEDULED
                    }
                ) {
                    val cal = Calendar.getInstance().apply {
                        set(Calendar.HOUR_OF_DAY, settings.scheduledStopMinutesOfDay / 60)
                        set(Calendar.MINUTE, settings.scheduledStopMinutesOfDay % 60)
                        set(Calendar.SECOND, 0)
                        set(Calendar.MILLISECOND, 0)
                        if (timeInMillis <= System.currentTimeMillis()) {
                            add(Calendar.DAY_OF_YEAR, 1)
                        }
                    }
                    alarmManager.setWindow(AlarmManager.RTC_WAKEUP, cal.timeInMillis, 30_000L, stopPending)
                } else {
                    alarmManager.cancel(stopPending)
                }
            }

            // 3. OS JobScheduler wake triggers for Wi-Fi, Internet recovery, and Charging guard
            val scheduler = appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            val comp = ComponentName(appCtx, DownloadWakeJobService::class.java)

            if (tasks.any { it.status == DownloadStatus.PAUSED_WAITING_WIFI }) {
                val job = JobInfo.Builder(JOB_ID_WAIT_WIFI, comp)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                    .build()
                runCatching { scheduler.schedule(job) }
            } else {
                scheduler.cancel(JOB_ID_WAIT_WIFI)
            }

            if (tasks.any { it.status == DownloadStatus.PAUSED_WAITING_NETWORK }) {
                val job = JobInfo.Builder(JOB_ID_WAIT_NET, comp)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .build()
                runCatching { scheduler.schedule(job) }
            } else {
                scheduler.cancel(JOB_ID_WAIT_NET)
            }

            if (tasks.any { it.status == DownloadStatus.PAUSED_LOW_BATTERY }) {
                val jobBuilder = JobInfo.Builder(JOB_ID_WAIT_POWER, comp)
                    .setRequiresCharging(true)
                runCatching { scheduler.schedule(jobBuilder.build()) }
            } else {
                scheduler.cancel(JOB_ID_WAIT_POWER)
            }
        }
    }

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val controlExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SanepoDmControl").apply { isDaemon = true }
    }
    private val speedLimiter = SpeedLimiter()
    private val activeRunners = ConcurrentHashMap<String, DownloadWorkerRunner>()
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var powerReceiverRegistered = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var foregroundRunning = false
    private var activeClientBindings = 0
    private var lastNotifSignature: String? = null
    private var tickerScheduled = false

    private val progressTicker = object : Runnable {
        override fun run() {
            tickerScheduled = false
            if (activeRunners.isNotEmpty()) {
                updateNotificationState(force = false)
                tickerScheduled = true
                mainHandler.postDelayed(this, 1000L)
            }
        }
    }

    private val retryPumpRunnable = Runnable {
        checkSchedulesAndPumpQueue()
    }

    private val idleShutdownRunnable = Runnable {
        if (activeRunners.isEmpty() && !hasImmediateRunnableTasks()) {
            releaseWakeLock()
            stopForegroundCompat()
            syncSystemAlarmsAndWakeJobs(this)
            if (activeClientBindings <= 0) {
                stopSelf()
            }
        }
    }

    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            mainHandler.post { checkSchedulesAndPumpQueue() }
        }
    }

    override fun onBind(intent: Intent?): IBinder {
        activeClientBindings++
        mainHandler.removeCallbacks(idleShutdownRunnable)
        return binder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        activeClientBindings = (activeClientBindings - 1).coerceAtLeast(0)
        scheduleIdleShutdownIfQuiet()
        return true
    }

    override fun onRebind(intent: Intent?) {
        activeClientBindings++
        mainHandler.removeCallbacks(idleShutdownRunnable)
    }

    override fun onCreate() {
        super.onCreate()
        DownloadStore.init(this)
        createNotificationChannels()
        speedLimiter.setLimitKbps(DownloadStore.getSettings().speedLimitKbps)
        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        registerNetworkMonitor()
        registerPowerMonitor()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE_ALL -> {
                pauseAllDownloads()
                scheduleIdleShutdownIfQuiet()
                return START_NOT_STICKY
            }
            ACTION_DAILY_STOP_ALARM -> {
                pauseAllDownloads()
                scheduleIdleShutdownIfQuiet()
                return START_NOT_STICKY
            }
            ACTION_STOP_IDLE -> {
                pauseAllDownloads()
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                // Satisfy Android ForegroundService 5-second contract when started via startForegroundService,
                // then immediately drop foreground & stopSelf if no active work remains.
                ensureForeground()
                checkSchedulesAndPumpQueue()
            }
        }
        return if (activeRunners.isNotEmpty()) START_STICKY else START_NOT_STICKY
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        controlExecutor.shutdownNow()
        unregisterNetworkMonitor()
        unregisterPowerMonitor()
        for (runner in activeRunners.values) {
            runner.pause(DownloadStatus.PAUSED)
        }
        activeRunners.clear()
        YouTubePoTokenProvider.release()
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
        val task = DownloadStore.createNewTask(
            context = this,
            url = url,
            fileName = fileName,
            totalBytes = totalBytes,
            mimeType = mimeType,
            supportsResume = supportsResume,
            isHlsStream = isHlsStream,
            connections = connections,
            referer = referer,
            cookieHeader = cookieHeader,
            userAgent = userAgent,
            scheduledAtMs = scheduledAtMs,
            startImmediately = startImmediately
        )
        checkSchedulesAndPumpQueue()
        return task
    }

    fun enqueueBatchUrls(urls: List<String>, connections: Int) {
        DownloadStore.createBatchTasks(this, urls, connections)
        checkSchedulesAndPumpQueue()
    }

    fun pauseTask(taskId: String) {
        val runner = activeRunners[taskId]
        if (runner != null) {
            runner.pause(DownloadStatus.PAUSED)
        } else {
            DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = true) {
                if (status != DownloadStatus.COMPLETED && status != DownloadStatus.FAILED) {
                    copy(
                        status = DownloadStatus.PAUSED,
                        nextRetryAtMs = null,
                        speedBytesPerSec = 0L,
                        activeConnections = 0
                    )
                } else this
            }
        }
        syncSystemAlarmsAndWakeJobs(this)
        updateNotificationState(force = true)
        scheduleIdleShutdownIfQuiet()
    }

    fun resumeTask(taskId: String) {
        val task = DownloadStore.getTaskById(taskId) ?: return
        if (task.status == DownloadStatus.COMPLETED) return
        DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = true) {
            copy(
                status = DownloadStatus.QUEUED,
                errorMessage = null,
                retryCount = 0,
                nextRetryAtMs = null,
                scheduledAtMs = null
            )
        }
        checkSchedulesAndPumpQueue()
    }

    /** Safely waits for any prior runner on taskId to exit RandomAccessFile before resuming on the refreshed URL. */
    fun refreshDownloadAddress(
        taskId: String,
        newUrl: String,
        referer: String? = null,
        cookieHeader: String? = null,
        userAgent: String? = null
    ) {
        val existingRunner = activeRunners[taskId]
        existingRunner?.pause(DownloadStatus.PAUSED)
        controlExecutor.execute {
            existingRunner?.awaitStopped(3500L)
            if (existingRunner != null && activeRunners[taskId] === existingRunner) {
                activeRunners.remove(taskId)
            }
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
            mainHandler.post {
                wakeup(this@DownloadService, ACTION_START)
                checkSchedulesAndPumpQueue()
            }
        }
    }

    fun pauseAllDownloads() {
        for (runner in activeRunners.values) {
            runner.pause(DownloadStatus.PAUSED)
        }
        for (task in DownloadStore.getTasksSorted()) {
            if (task.status == DownloadStatus.QUEUED ||
                task.status == DownloadStatus.PAUSED_WAITING_WIFI ||
                task.status == DownloadStatus.PAUSED_WAITING_NETWORK ||
                task.status == DownloadStatus.PAUSED_LOW_BATTERY
            ) {
                DownloadStore.mutateTask(task.id, saveToDisk = false, forceUi = false) {
                    copy(
                        status = DownloadStatus.PAUSED,
                        nextRetryAtMs = null,
                        speedBytesPerSec = 0L,
                        activeConnections = 0
                    )
                }
            }
        }
        DownloadStore.flushToDiskNow()
        syncSystemAlarmsAndWakeJobs(this)
        updateNotificationState(force = true)
        scheduleIdleShutdownIfQuiet()
    }

    fun resumeAllDownloads() {
        for (task in DownloadStore.getTasksSorted()) {
            if (task.status == DownloadStatus.PAUSED ||
                task.status == DownloadStatus.PAUSED_WAITING_WIFI ||
                task.status == DownloadStatus.PAUSED_WAITING_NETWORK ||
                task.status == DownloadStatus.PAUSED_LOW_BATTERY
            ) {
                DownloadStore.mutateTask(task.id, saveToDisk = false, forceUi = false) {
                    copy(status = DownloadStatus.QUEUED, errorMessage = null, retryCount = 0, nextRetryAtMs = null)
                }
            }
        }
        DownloadStore.flushToDiskNow()
        wakeup(this, ACTION_START)
        checkSchedulesAndPumpQueue()
    }

    fun prioritizeTask(taskId: String) {
        val boostValue = System.currentTimeMillis()
        DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = true) {
            copy(
                priorityBoost = boostValue,
                status = if (status == DownloadStatus.PAUSED || status == DownloadStatus.SCHEDULED) DownloadStatus.QUEUED else status,
                scheduledAtMs = null,
                nextRetryAtMs = null,
                errorMessage = null
            )
        }
        wakeupIfNeeded(this)
        checkSchedulesAndPumpQueue()
    }

    fun deleteTask(taskId: String, deleteOutputFile: Boolean) {
        val oldRunner = activeRunners.remove(taskId)
        oldRunner?.cancelAndDelete()
        controlExecutor.execute {
            oldRunner?.awaitStopped(2000L)
            DownloadStore.removeTask(taskId, deletePartAndFile = deleteOutputFile)
            mainHandler.post {
                syncSystemAlarmsAndWakeJobs(this@DownloadService)
                updateNotificationState(force = true)
                scheduleIdleShutdownIfQuiet()
            }
        }
    }

    fun applySettingsChanged() {
        val settings = DownloadStore.getSettings()
        speedLimiter.setLimitKbps(settings.speedLimitKbps)
        syncSystemAlarmsAndWakeJobs(this)
        checkSchedulesAndPumpQueue()
    }

    private fun checkSchedulesAndPumpQueue() {
        mainHandler.removeCallbacks(retryPumpRunnable)
        val settings = DownloadStore.getSettings()
        val nowMs = System.currentTimeMillis()

        // 1. Activate any scheduled tasks whose timestamp arrived
        for (task in DownloadStore.getTasksSorted()) {
            val sched = task.scheduledAtMs ?: continue
            if (task.status == DownloadStatus.SCHEDULED && sched <= nowMs) {
                DownloadStore.mutateTask(task.id, saveToDisk = true, forceUi = true) {
                    copy(status = DownloadStatus.QUEUED, scheduledAtMs = null)
                }
            }
        }

        // 2. Enforce Smart Battery & Charging Guard
        val (powerBlocked, powerReason) = NetworkPowerHelper.checkPowerRestriction(this, settings)
        if (powerBlocked) {
            pauseActiveWithCondition(DownloadStatus.PAUSED_LOW_BATTERY, powerReason)
            syncSystemAlarmsAndWakeJobs(this)
            updateNotificationState(force = true)
            scheduleIdleShutdownIfQuiet()
            return
        } else {
            for (task in DownloadStore.getTasksSorted()) {
                if (task.status == DownloadStatus.PAUSED_LOW_BATTERY) {
                    DownloadStore.mutateTask(task.id, saveToDisk = false, forceUi = true) {
                        copy(status = DownloadStatus.QUEUED, errorMessage = null)
                    }
                }
            }
        }

        // 3. Enforce Internet & Wi-Fi Only Guard
        val hasInternet = NetworkPowerHelper.hasActiveInternet(this)
        val wifiReady = NetworkPowerHelper.isWifiOrEthernetConnected(this)

        if (settings.wifiOnly && !wifiReady) {
            pauseActiveWithCondition(DownloadStatus.PAUSED_WAITING_WIFI, "Menunggu koneksi Wi-Fi tersambung")
            syncSystemAlarmsAndWakeJobs(this)
            updateNotificationState(force = true)
            scheduleIdleShutdownIfQuiet()
            return
        }

        if (hasInternet) {
            for (task in DownloadStore.getTasksSorted()) {
                val shouldWakeNet = task.status == DownloadStatus.PAUSED_WAITING_NETWORK ||
                    (task.status == DownloadStatus.PAUSED_WAITING_WIFI && (!settings.wifiOnly || wifiReady))
                if (shouldWakeNet) {
                    DownloadStore.mutateTask(task.id, saveToDisk = false, forceUi = true) {
                        copy(status = DownloadStatus.QUEUED, errorMessage = null, retryCount = 0, nextRetryAtMs = null)
                    }
                }
            }
        }

        // 4. Launch ready QUEUED tasks up to maxConcurrentDownloads, scheduling single timer for any backoff retry
        val maxSlots = settings.maxConcurrentDownloads.coerceIn(1, 5)
        var earliestFutureRetryMs: Long? = null
        val queuedCandidates = DownloadStore.getTasksSorted()
            .filter { it.status == DownloadStatus.QUEUED && !activeRunners.containsKey(it.id) }
            .sortedWith(
                compareByDescending<DownloadTask> { it.priorityBoost }
                    .thenBy { it.createdAtMs }
            )

        for (candidate in queuedCandidates) {
            val retryAt = candidate.nextRetryAtMs
            if (retryAt != null && retryAt > nowMs) {
                if (earliestFutureRetryMs == null || retryAt < earliestFutureRetryMs) {
                    earliestFutureRetryMs = retryAt
                }
                continue
            }
            if (activeRunners.size < maxSlots) {
                startRunnerForTask(candidate.id)
            }
        }

        if (earliestFutureRetryMs != null) {
            val delayMs = (earliestFutureRetryMs - nowMs).coerceAtLeast(250L)
            mainHandler.postDelayed(retryPumpRunnable, delayMs)
        }

        syncSystemAlarmsAndWakeJobs(this)
        ensureTickerState()
        updateNotificationState(force = false)
        scheduleIdleShutdownIfQuiet()
    }

    private fun startRunnerForTask(taskId: String) {
        mainHandler.removeCallbacks(idleShutdownRunnable)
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
                }
            }
        )
        activeRunners[taskId] = runner
        runner.start()
        ensureTickerState()
    }

    private fun ensureTickerState() {
        if (activeRunners.isNotEmpty() && !tickerScheduled) {
            tickerScheduled = true
            mainHandler.postDelayed(progressTicker, 1000L)
        } else if (activeRunners.isEmpty() && tickerScheduled) {
            tickerScheduled = false
            mainHandler.removeCallbacks(progressTicker)
        }
    }

    private fun hasImmediateRunnableTasks(): Boolean {
        val now = System.currentTimeMillis()
        return DownloadStore.getTasksSorted().any { task ->
            task.status == DownloadStatus.DOWNLOADING ||
                task.status == DownloadStatus.PROBING ||
                task.status == DownloadStatus.ASSEMBLING ||
                (task.status == DownloadStatus.QUEUED && ((task.nextRetryAtMs ?: 0L) - now) <= 25_000L)
        }
    }

    private fun scheduleIdleShutdownIfQuiet() {
        mainHandler.removeCallbacks(idleShutdownRunnable)
        val settings = DownloadStore.getSettings()
        val delayMs = if (settings.stopWhenQueueDone) 900L else 4000L
        if (activeRunners.isEmpty() && !hasImmediateRunnableTasks()) {
            mainHandler.postDelayed(idleShutdownRunnable, delayMs)
        }
    }

    private fun pauseActiveWithCondition(targetStatus: DownloadStatus, reason: String?) {
        for (runner in activeRunners.values) {
            runner.pause(targetStatus, reason)
        }
        for (task in DownloadStore.getTasksSorted()) {
            if (task.status == DownloadStatus.QUEUED) {
                DownloadStore.mutateTask(task.id, saveToDisk = false, forceUi = true) {
                    copy(
                        status = targetStatus,
                        errorMessage = reason,
                        nextRetryAtMs = null,
                        speedBytesPerSec = 0L,
                        activeConnections = 0
                    )
                }
            }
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
        runCatching { cm.registerNetworkCallback(NetworkRequest.Builder().build(), cb) }
    }

    private fun unregisterNetworkMonitor() {
        val cm = connectivityManager ?: return
        val cb = networkCallback ?: return
        runCatching { cm.unregisterNetworkCallback(cb) }
        networkCallback = null
    }

    private fun registerPowerMonitor() {
        if (powerReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_LOW)
            addAction(Intent.ACTION_BATTERY_OKAY)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        runCatching {
            registerReceiver(powerReceiver, filter)
            powerReceiverRegistered = true
        }
    }

    private fun unregisterPowerMonitor() {
        if (!powerReceiverRegistered) return
        runCatching { unregisterReceiver(powerReceiver) }
        powerReceiverRegistered = false
    }

    private fun ensureForeground() {
        val (notif, sig) = buildProgressNotificationWithSig()
        lastNotifSignature = sig
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                foregroundRunning = true
            } catch (_: Throwable) {
                runCatching {
                    startForeground(NOTIF_ID, notif)
                    foregroundRunning = true
                }
            }
        } else {
            startForeground(NOTIF_ID, notif)
            foregroundRunning = true
        }
    }

    private fun stopForegroundCompat() {
        if (!foregroundRunning) return
        foregroundRunning = false
        lastNotifSignature = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun updateNotificationState(force: Boolean) {
        if (!foregroundRunning) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val (notif, sig) = buildProgressNotificationWithSig()
        if (!force && sig == lastNotifSignature) return
        lastNotifSignature = sig
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        nm.notify(NOTIF_ID, notif)
    }

    private fun buildProgressNotificationWithSig(): Pair<Notification, String> {
        val tasks = DownloadStore.getTasksSorted()
        val running = tasks.filter {
            it.status == DownloadStatus.DOWNLOADING ||
                it.status == DownloadStatus.ASSEMBLING ||
                it.status == DownloadStatus.PROBING
        }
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
            val waiting = tasks.count { it.status == DownloadStatus.QUEUED }
            if (waiting > 0) "$waiting file dalam antrean" else "Menyelesaikan antrean..."
        }
        val body = running.firstOrNull()?.let {
            "${it.fileName} · ${it.overallPercent()}% (${it.activeConnections.coerceAtLeast(1)} koneksi)"
        } ?: "Sanepo Download Manager"

        val avgPct = if (running.isNotEmpty()) running.map { it.overallPercent() }.average().toInt() else -1
        val sig = "$title|$body|$avgPct"

        val builder = NotificationCompat.Builder(this, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_dm_arrow)
            .setContentTitle(title)
            .setContentText(body)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)

        if (running.isNotEmpty()) {
            builder.setProgress(100, avgPct.coerceAtLeast(0), avgPct <= 0)
            builder.addAction(0, "Jeda Semua", pauseIntent)
        }
        return builder.build() to sig
    }

    private fun postCompletedNotification(task: DownloadTask) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val notifId = completedNotifSeq.incrementAndGet()
        val openFileIntent = task.outputUriOrPath?.let {
            StorageExportHelper.buildOpenFileIntent(this, it, task.mimeType, task.fileName)
        } ?: Intent(this, MainActivity::class.java)
        val pending = PendingIntent.getActivity(
            this,
            notifId,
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
        nm.notify(notifId, notif)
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
