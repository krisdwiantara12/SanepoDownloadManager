package com.sanepo.download.engine

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.sanepo.download.model.DownloadCategory
import com.sanepo.download.model.DownloadStatus
import com.sanepo.download.model.DownloadTask
import com.sanepo.download.model.GlobalDmSettings
import com.sanepo.download.model.GrabbedMediaItem
import com.sanepo.download.model.SegmentState
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

object DownloadStore {

    interface Observer {
        fun onDownloadsUpdated(
            tasks: List<DownloadTask>,
            settings: GlobalDmSettings,
            grabbedMedia: List<GrabbedMediaItem>
        )
    }

    private const val STORE_FILE = "sanepo_dm_tasks.json"
    private const val PREFS_SETTINGS = "sanepo_dm_settings"
    private const val KEY_SEGMENTS = "default_segments"
    private const val KEY_CONCURRENT = "max_concurrent"
    private const val KEY_SPEED_LIMIT = "speed_limit_kbps"
    private const val KEY_WIFI_ONLY = "wifi_only"
    private const val KEY_CLIPBOARD_MON = "clipboard_monitor"
    private const val KEY_STOP_DONE = "stop_queue_done"
    private const val KEY_STOP_TIME = "scheduled_stop_min"
    private const val KEY_DYNAMIC_SPLIT = "dynamic_seg_split"
    private const val KEY_BATTERY_GUARD = "battery_guard"
    private const val KEY_CHARGING_ONLY = "charging_only"
    private const val KEY_DESKTOP_UA = "desktop_browser_ua"
    private const val KEY_POPUP_BLOCKER = "popup_blocker"

    private val mainHandler: Handler? by lazy {
        runCatching { Looper.getMainLooper()?.let { Handler(it) } }.getOrNull()
    }
    private val diskIoExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "SanepoDmDiskWriter").apply { isDaemon = true }
    }
    private val diskDirty = AtomicBoolean(false)
    private var scheduledFlush: ScheduledFuture<*>? = null

    private val observers = CopyOnWriteArraySet<Observer>()
    private val writeLock = Any()
    private val tasks = CopyOnWriteArrayList<DownloadTask>()
    private val grabbedMedia = CopyOnWriteArrayList<GrabbedMediaItem>()

    @Volatile
    private var initialized = false

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var settings = GlobalDmSettings()

    @Volatile
    private var lastNotifyMs = 0L

    fun init(context: Context) {
        if (initialized) return
        synchronized(writeLock) {
            if (initialized) return
            val ctx = context.applicationContext
            appContext = ctx
            settings = loadSettings(ctx)
            loadTasksFromDisk(ctx)
            initialized = true
            val validIds = tasks.map { it.id }.toSet()
            diskIoExecutor.execute {
                StorageExportHelper.cleanupOrphanPartFiles(ctx, validIds)
            }
        }
    }

    fun addObserver(observer: Observer) {
        observers.add(observer)
        val taskCopy = getTasksSorted()
        val settingsSnap = settings
        val mediaCopy = grabbedMedia.toList()
        mainHandler?.post {
            observer.onDownloadsUpdated(taskCopy, settingsSnap, mediaCopy)
        }
    }

    fun removeObserver(observer: Observer) {
        observers.remove(observer)
    }

    fun getTasksSorted(): List<DownloadTask> {
        return tasks.toList().sortedWith(
            compareBy<DownloadTask> {
                when (it.status) {
                    DownloadStatus.DOWNLOADING, DownloadStatus.ASSEMBLING, DownloadStatus.PROBING -> 0
                    DownloadStatus.QUEUED, DownloadStatus.SCHEDULED -> 1
                    DownloadStatus.PAUSED,
                    DownloadStatus.PAUSED_WAITING_WIFI,
                    DownloadStatus.PAUSED_WAITING_NETWORK,
                    DownloadStatus.PAUSED_LOW_BATTERY -> 2
                    DownloadStatus.FAILED -> 3
                    DownloadStatus.COMPLETED -> 4
                }
            }.thenByDescending { it.priorityBoost }
                .thenByDescending { it.createdAtMs }
        )
    }

    fun getTaskById(id: String): DownloadTask? = tasks.firstOrNull { it.id == id }

    fun findExistingTaskByUrl(rawUrl: String): DownloadTask? {
        val clean = rawUrl.trim()
        if (clean.isEmpty()) return null
        return tasks.firstOrNull { it.url == clean }
    }

    fun hasActiveOrRunnableWork(): Boolean {
        return tasks.any {
            it.status == DownloadStatus.DOWNLOADING ||
                it.status == DownloadStatus.QUEUED ||
                it.status == DownloadStatus.PROBING ||
                it.status == DownloadStatus.ASSEMBLING
        }
    }

    fun getSettings(): GlobalDmSettings = settings

    fun updateSettings(transform: GlobalDmSettings.() -> GlobalDmSettings) {
        val ctx = appContext ?: return
        val next: GlobalDmSettings
        synchronized(writeLock) {
            next = settings.transform()
            settings = next
            saveSettings(ctx, next)
        }
        notifyObservers(forceImmediate = true)
    }

    fun createNewTask(
        context: Context,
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
        startImmediately: Boolean = true,
        useYtDlp: Boolean = false,
        ytDlpFormatSelector: String? = null
    ): DownloadTask {
        init(context)
        val cleanName = DownloadUtils.sanitizeFileName(fileName)
        val effectiveMime = StorageExportHelper.resolveEffectiveMimeType(cleanName, mimeType)
        val cat = DownloadUtils.classifyCategory(cleanName, effectiveMime)
        val taskId = UUID.randomUUID().toString().replace("-", "").take(12)
        val partFile = StorageExportHelper.allocatePartFile(context, taskId)
        val conns = connections.coerceIn(1, 16)
        val plannedSegments = when {
            isHlsStream || useYtDlp -> emptyList()
            totalBytes > 0L && supportsResume -> DownloadUtils.planSegments(totalBytes, conns)
            totalBytes > 0L -> DownloadUtils.planSegments(totalBytes, 1)
            else -> emptyList()
        }
        val initialStatus = when {
            scheduledAtMs != null && scheduledAtMs > System.currentTimeMillis() -> DownloadStatus.SCHEDULED
            startImmediately -> DownloadStatus.QUEUED
            else -> DownloadStatus.PAUSED
        }
        val task = DownloadTask(
            id = taskId,
            url = DownloadUtils.normalizeDirectFileHostingUrl(url.trim()),
            referer = referer?.ifBlank { null },
            cookieHeader = cookieHeader?.ifBlank { null },
            userAgent = userAgent?.ifBlank { null },
            fileName = cleanName,
            mimeType = effectiveMime,
            category = cat,
            totalBytes = totalBytes,
            supportsResume = supportsResume,
            isHlsStream = isHlsStream,
            useYtDlp = useYtDlp,
            ytDlpFormatSelector = ytDlpFormatSelector?.ifBlank { null },
            requestedConnections = conns,
            segments = plannedSegments,
            status = initialStatus,
            scheduledAtMs = scheduledAtMs,
            partFilePath = partFile.absolutePath
        )
        addOrUpdateTask(task, saveToDisk = true, forceUi = true)
        return task
    }

    fun createBatchTasks(
        context: Context,
        urls: List<String>,
        connections: Int,
        referer: String? = null,
        cookieHeader: String? = null,
        userAgent: String? = null
    ): Int {
        init(context)
        var added = 0
        val cleanConns = connections.coerceIn(1, 16)
        synchronized(writeLock) {
            for (rawUrl in urls) {
                val url = DownloadUtils.normalizeDirectFileHostingUrl(rawUrl.trim())
                if (!DownloadUtils.isHttpUrl(url)) continue
                val isHls = DownloadUtils.isHlsUrlOrMime(url, null)
                val guessName = DownloadUtils.resolveFileName(url, null, null, isHls)
                val effectiveMime = StorageExportHelper.resolveEffectiveMimeType(
                    guessName,
                    if (isHls) "application/vnd.apple.mpegurl" else "application/octet-stream"
                )
                val taskId = UUID.randomUUID().toString().replace("-", "").take(12)
                val partFile = StorageExportHelper.allocatePartFile(context, taskId)
                val task = DownloadTask(
                    id = taskId,
                    url = url,
                    referer = referer?.ifBlank { null },
                    cookieHeader = cookieHeader?.ifBlank { null },
                    userAgent = userAgent?.ifBlank { null },
                    fileName = guessName,
                    mimeType = effectiveMime,
                    category = DownloadUtils.classifyCategory(guessName, effectiveMime),
                    totalBytes = -1L,
                    supportsResume = false,
                    isHlsStream = isHls,
                    useYtDlp = YtDlpEngine.shouldRouteDirectToYtDlp(url),
                    requestedConnections = cleanConns,
                    segments = emptyList(),
                    status = DownloadStatus.QUEUED,
                    partFilePath = partFile.absolutePath
                )
                tasks.add(0, task)
                added++
            }
            if (added > 0) {
                scheduleDiskFlushLocked(immediate = true)
            }
        }
        if (added > 0) {
            notifyObservers(forceImmediate = true)
        }
        return added
    }

    fun addOrUpdateTask(task: DownloadTask, saveToDisk: Boolean = true, forceUi: Boolean = true) {
        synchronized(writeLock) {
            val idx = tasks.indexOfFirst { it.id == task.id }
            if (idx >= 0) {
                tasks[idx] = task
            } else {
                tasks.add(0, task)
            }
            if (saveToDisk) scheduleDiskFlushLocked(immediate = forceUi)
        }
        notifyObservers(forceImmediate = forceUi)
    }

    fun mutateTask(id: String, saveToDisk: Boolean = true, forceUi: Boolean = false, transform: DownloadTask.() -> DownloadTask): DownloadTask? {
        val updated: DownloadTask?
        synchronized(writeLock) {
            val idx = tasks.indexOfFirst { it.id == id }
            if (idx < 0) return null
            updated = tasks[idx].transform()
            tasks[idx] = updated
            if (saveToDisk) scheduleDiskFlushLocked(immediate = forceUi)
        }
        notifyObservers(forceImmediate = forceUi)
        return updated
    }

    fun removeTask(id: String, deletePartAndFile: Boolean = false) {
        val removed: DownloadTask?
        synchronized(writeLock) {
            val idx = tasks.indexOfFirst { it.id == id }
            removed = if (idx >= 0) tasks.removeAt(idx) else null
            scheduleDiskFlushLocked(immediate = true)
        }
        val ctx = appContext
        if (removed != null) {
            diskIoExecutor.execute {
                if (ctx != null) {
                    StorageExportHelper.deleteTaskTempArtifacts(ctx, removed.id, removed.partFilePath)
                } else if (removed.partFilePath.isNotBlank()) {
                    runCatching { File(removed.partFilePath).delete() }
                }
                if (deletePartAndFile && ctx != null && !removed.outputUriOrPath.isNullOrBlank()) {
                    StorageExportHelper.deletePublishedOutput(ctx, removed.outputUriOrPath)
                }
            }
        }
        notifyObservers(forceImmediate = true)
    }

    fun clearCompleted() {
        synchronized(writeLock) {
            val keep = tasks.filter { it.status != DownloadStatus.COMPLETED }
            tasks.clear()
            tasks.addAll(keep)
            scheduleDiskFlushLocked(immediate = true)
        }
        notifyObservers(forceImmediate = true)
    }

    fun clearFailed() {
        val removedTasks = mutableListOf<Pair<String, String>>()
        synchronized(writeLock) {
            val keep = mutableListOf<DownloadTask>()
            for (t in tasks) {
                if (t.status == DownloadStatus.FAILED) {
                    removedTasks.add(t.id to t.partFilePath)
                } else {
                    keep.add(t)
                }
            }
            tasks.clear()
            tasks.addAll(keep)
            scheduleDiskFlushLocked(immediate = true)
        }
        val ctx = appContext
        if (removedTasks.isNotEmpty()) {
            diskIoExecutor.execute {
                for ((tid, p) in removedTasks) {
                    if (ctx != null) {
                        StorageExportHelper.deleteTaskTempArtifacts(ctx, tid, p)
                    } else if (p.isNotBlank()) {
                        runCatching { File(p).delete() }
                    }
                }
            }
        }
        notifyObservers(forceImmediate = true)
    }

    fun addGrabbedMedia(item: GrabbedMediaItem) {
        val existingIdx = grabbedMedia.indexOfFirst { it.url == item.url }
        if (existingIdx >= 0) {
            grabbedMedia[existingIdx] = item
        } else {
            grabbedMedia.add(0, item)
            while (grabbedMedia.size > 60) {
                grabbedMedia.removeAt(grabbedMedia.size - 1)
            }
        }
        notifyObservers(forceImmediate = true)
    }

    fun clearGrabbedMedia() {
        grabbedMedia.clear()
        notifyObservers(forceImmediate = true)
    }

    fun getGrabbedMedia(): List<GrabbedMediaItem> = grabbedMedia.toList()

    fun flushToDiskNow() {
        val ctx = appContext ?: return
        val snapshot: List<DownloadTask>
        synchronized(writeLock) {
            scheduledFlush?.cancel(false)
            scheduledFlush = null
            diskDirty.set(false)
            snapshot = tasks.toList()
        }
        writeTasksFile(ctx, snapshot)
    }

    private fun scheduleDiskFlushLocked(immediate: Boolean) {
        val ctx = appContext ?: return
        diskDirty.set(true)
        if (immediate) {
            scheduledFlush?.cancel(false)
            scheduledFlush = null
            val snapshot = tasks.toList()
            diskDirty.set(false)
            diskIoExecutor.execute {
                writeTasksFile(ctx, snapshot)
            }
        } else if (scheduledFlush == null || scheduledFlush?.isDone == true) {
            scheduledFlush = diskIoExecutor.schedule({
                if (diskDirty.compareAndSet(true, false)) {
                    val snapshot = synchronized(writeLock) { tasks.toList() }
                    writeTasksFile(ctx, snapshot)
                }
            }, 1500L, TimeUnit.MILLISECONDS)
        }
    }

    private fun notifyObservers(forceImmediate: Boolean) {
        val now = System.currentTimeMillis()
        if (!forceImmediate && now - lastNotifyMs < 240L) return
        lastNotifyMs = now
        val taskCopy = getTasksSorted()
        val settingsSnap = settings
        val mediaCopy = grabbedMedia.toList()
        mainHandler?.post {
            for (obs in observers) {
                obs.onDownloadsUpdated(taskCopy, settingsSnap, mediaCopy)
            }
        }
    }

    private fun loadSettings(ctx: Context): GlobalDmSettings {
        val p = ctx.getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
        return GlobalDmSettings(
            defaultSegments = p.getInt(KEY_SEGMENTS, 8).coerceIn(1, 16),
            maxConcurrentDownloads = p.getInt(KEY_CONCURRENT, 2).coerceIn(1, 5),
            speedLimitKbps = p.getInt(KEY_SPEED_LIMIT, 0).coerceAtLeast(0),
            wifiOnly = p.getBoolean(KEY_WIFI_ONLY, false),
            clipboardMonitorEnabled = p.getBoolean(KEY_CLIPBOARD_MON, false),
            stopWhenQueueDone = p.getBoolean(KEY_STOP_DONE, true),
            scheduledStopMinutesOfDay = p.getInt(KEY_STOP_TIME, -1),
            dynamicSegmentSplit = p.getBoolean(KEY_DYNAMIC_SPLIT, true),
            batteryGuardEnabled = p.getBoolean(KEY_BATTERY_GUARD, true),
            chargingOnly = p.getBoolean(KEY_CHARGING_ONLY, false),
            desktopBrowserMode = p.getBoolean(KEY_DESKTOP_UA, false),
            popupBlockerEnabled = p.getBoolean(KEY_POPUP_BLOCKER, true)
        )
    }

    private fun saveSettings(ctx: Context, s: GlobalDmSettings) {
        ctx.getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_SEGMENTS, s.defaultSegments)
            .putInt(KEY_CONCURRENT, s.maxConcurrentDownloads)
            .putInt(KEY_SPEED_LIMIT, s.speedLimitKbps)
            .putBoolean(KEY_WIFI_ONLY, s.wifiOnly)
            .putBoolean(KEY_CLIPBOARD_MON, s.clipboardMonitorEnabled)
            .putBoolean(KEY_STOP_DONE, s.stopWhenQueueDone)
            .putInt(KEY_STOP_TIME, s.scheduledStopMinutesOfDay)
            .putBoolean(KEY_DYNAMIC_SPLIT, s.dynamicSegmentSplit)
            .putBoolean(KEY_BATTERY_GUARD, s.batteryGuardEnabled)
            .putBoolean(KEY_CHARGING_ONLY, s.chargingOnly)
            .putBoolean(KEY_DESKTOP_UA, s.desktopBrowserMode)
            .putBoolean(KEY_POPUP_BLOCKER, s.popupBlockerEnabled)
            .apply()
    }

    private fun loadTasksFromDisk(ctx: Context) {
        val file = File(ctx.filesDir, STORE_FILE)
        if (!file.exists()) return
        try {
            val raw = file.readText(Charsets.UTF_8)
            val arr = JSONArray(raw)
            val loaded = ArrayList<DownloadTask>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val task = decodeTaskJson(obj) ?: continue
                val recoveredStatus = when (task.status) {
                    DownloadStatus.DOWNLOADING, DownloadStatus.ASSEMBLING, DownloadStatus.PROBING ->
                        if (task.supportsResume || task.totalBytes <= 0L) DownloadStatus.PAUSED else DownloadStatus.FAILED
                    else -> task.status
                }
                loaded.add(
                    task.copy(
                        status = recoveredStatus,
                        speedBytesPerSec = 0L,
                        etaSeconds = -1L,
                        activeConnections = 0,
                        segments = task.segments.map { it.copy(active = false) }
                    )
                )
            }
            tasks.clear()
            tasks.addAll(loaded)
        } catch (_: Throwable) {
        }
    }

    private fun writeTasksFile(ctx: Context, list: List<DownloadTask>) {
        try {
            val arr = JSONArray()
            for (task in list) {
                arr.put(encodeTaskJson(task))
            }
            val tmp = File(ctx.filesDir, "$STORE_FILE.tmp")
            tmp.writeText(arr.toString(), Charsets.UTF_8)
            val dest = File(ctx.filesDir, STORE_FILE)
            if (dest.exists()) dest.delete()
            tmp.renameTo(dest)
        } catch (_: Throwable) {
        }
    }

    fun encodeTaskJson(task: DownloadTask): JSONObject {
        val obj = JSONObject()
        obj.put("id", task.id)
        obj.put("url", task.url)
        task.referer?.let { obj.put("ref", it) }
        task.cookieHeader?.let { obj.put("ck", it) }
        task.userAgent?.let { obj.put("ua", it) }
        obj.put("name", task.fileName)
        obj.put("mime", task.mimeType)
        obj.put("cat", task.category.name)
        obj.put("total", task.totalBytes)
        obj.put("done", task.downloadedBytes)
        obj.put("res", task.supportsResume)
        obj.put("hls", task.isHlsStream)
        obj.put("ytdlp", task.useYtDlp)
        task.ytDlpFormatSelector?.let { obj.put("ytfmt", it) }
        obj.put("hlsc", task.hlsCompletedChunks)
        obj.put("conn", task.requestedConnections)
        obj.put("prio", task.priorityBoost)
        obj.put("st", task.status.name)
        task.errorMessage?.let { obj.put("err", it) }
        obj.put("rc", task.retryCount)
        task.nextRetryAtMs?.let { obj.put("nrt", it) }
        task.scheduledAtMs?.let { obj.put("sched", it) }
        obj.put("part", task.partFilePath)
        task.outputUriOrPath?.let { obj.put("out", it) }
        task.sha256Hex?.let { obj.put("sha", it) }
        task.md5Hex?.let { obj.put("md5", it) }
        obj.put("cts", task.createdAtMs)
        task.completedAtMs?.let { obj.put("dts", it) }

        val segArr = JSONArray()
        for (seg in task.segments) {
            val sObj = JSONObject()
            sObj.put("i", seg.index)
            sObj.put("s", seg.startByte)
            sObj.put("e", seg.endByte)
            sObj.put("d", seg.downloadedBytes)
            segArr.put(sObj)
        }
        obj.put("segs", segArr)
        return obj
    }

    fun decodeTaskJson(obj: JSONObject): DownloadTask? {
        return try {
            val id = obj.optString("id").trim()
            val url = obj.optString("url").trim()
            val name = obj.optString("name").trim()
            if (id.isEmpty() || url.isEmpty() || name.isEmpty()) return null
            val cat = runCatching { DownloadCategory.valueOf(obj.optString("cat")) }.getOrDefault(DownloadCategory.OTHER)
            val st = runCatching { DownloadStatus.valueOf(obj.optString("st")) }.getOrDefault(DownloadStatus.PAUSED)
            val segArr = obj.optJSONArray("segs")
            val segs = mutableListOf<SegmentState>()
            if (segArr != null) {
                for (j in 0 until segArr.length()) {
                    val s = segArr.optJSONObject(j) ?: continue
                    segs.add(
                        SegmentState(
                            index = s.optInt("i", j),
                            startByte = s.optLong("s", 0L),
                            endByte = s.optLong("e", -1L),
                            downloadedBytes = s.optLong("d", 0L),
                            active = false
                        )
                    )
                }
            }
            DownloadTask(
                id = id,
                url = url,
                referer = obj.optString("ref").takeIf { it.isNotEmpty() },
                cookieHeader = obj.optString("ck").takeIf { it.isNotEmpty() },
                userAgent = obj.optString("ua").takeIf { it.isNotEmpty() },
                fileName = name,
                mimeType = obj.optString("mime", "application/octet-stream"),
                category = cat,
                totalBytes = obj.optLong("total", -1L),
                downloadedBytes = obj.optLong("done", 0L),
                supportsResume = obj.optBoolean("res", false),
                isHlsStream = obj.optBoolean("hls", false),
                useYtDlp = obj.optBoolean("ytdlp", false),
                ytDlpFormatSelector = obj.optString("ytfmt").takeIf { it.isNotEmpty() },
                hlsCompletedChunks = obj.optInt("hlsc", 0),
                requestedConnections = obj.optInt("conn", 8).coerceIn(1, 16),
                priorityBoost = obj.optLong("prio", 0L),
                segments = segs,
                status = st,
                errorMessage = obj.optString("err").takeIf { it.isNotEmpty() },
                retryCount = obj.optInt("rc", 0),
                nextRetryAtMs = if (obj.has("nrt")) obj.optLong("nrt") else null,
                scheduledAtMs = if (obj.has("sched")) obj.optLong("sched") else null,
                partFilePath = obj.optString("part", ""),
                outputUriOrPath = obj.optString("out").takeIf { it.isNotEmpty() },
                sha256Hex = obj.optString("sha").takeIf { it.isNotEmpty() },
                md5Hex = obj.optString("md5").takeIf { it.isNotEmpty() },
                createdAtMs = obj.optLong("cts", System.currentTimeMillis()),
                completedAtMs = if (obj.has("dts")) obj.optLong("dts") else null
            )
        } catch (_: Throwable) {
            null
        }
    }
}
