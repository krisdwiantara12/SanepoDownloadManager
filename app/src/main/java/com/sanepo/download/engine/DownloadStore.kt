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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CopyOnWriteArraySet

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

    private val mainHandler: Handler? by lazy {
        runCatching { Looper.getMainLooper()?.let { Handler(it) } }.getOrNull()
    }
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

    @Volatile
    private var lastDiskSaveMs = 0L

    fun init(context: Context) {
        if (initialized) return
        synchronized(writeLock) {
            if (initialized) return
            val ctx = context.applicationContext
            appContext = ctx
            settings = loadSettings(ctx)
            loadTasksFromDisk(ctx)
            initialized = true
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
                    DownloadStatus.PAUSED, DownloadStatus.PAUSED_WAITING_WIFI -> 2
                    DownloadStatus.FAILED -> 3
                    DownloadStatus.COMPLETED -> 4
                }
            }.thenByDescending { it.createdAtMs }
        )
    }

    fun getTaskById(id: String): DownloadTask? = tasks.firstOrNull { it.id == id }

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

    fun addOrUpdateTask(task: DownloadTask, saveToDisk: Boolean = true, forceUi: Boolean = true) {
        synchronized(writeLock) {
            val idx = tasks.indexOfFirst { it.id == task.id }
            if (idx >= 0) {
                tasks[idx] = task
            } else {
                tasks.add(0, task)
            }
            if (saveToDisk) persistTasksThrottled(force = forceUi)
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
            if (saveToDisk) persistTasksThrottled(force = forceUi)
        }
        notifyObservers(forceImmediate = forceUi)
        return updated
    }

    fun removeTask(id: String, deletePartAndFile: Boolean = false) {
        val removed: DownloadTask?
        synchronized(writeLock) {
            val idx = tasks.indexOfFirst { it.id == id }
            removed = if (idx >= 0) tasks.removeAt(idx) else null
            persistTasksThrottled(force = true)
        }
        if (removed != null && removed.partFilePath.isNotBlank()) {
            try {
                File(removed.partFilePath).delete()
            } catch (_: Throwable) {
            }
        }
        if (deletePartAndFile && removed != null && !removed.outputUriOrPath.isNullOrBlank() && !removed.outputUriOrPath.startsWith("content://")) {
            try {
                File(removed.outputUriOrPath).delete()
            } catch (_: Throwable) {
            }
        }
        notifyObservers(forceImmediate = true)
    }

    fun clearCompleted() {
        synchronized(writeLock) {
            val keep = tasks.filter { it.status != DownloadStatus.COMPLETED }
            tasks.clear()
            tasks.addAll(keep)
            persistTasksThrottled(force = true)
        }
        notifyObservers(forceImmediate = true)
    }

    fun addGrabbedMedia(item: GrabbedMediaItem) {
        val existingIdx = grabbedMedia.indexOfFirst { it.url == item.url }
        if (existingIdx >= 0) {
            grabbedMedia[existingIdx] = item
        } else {
            grabbedMedia.add(0, item)
            while (grabbedMedia.size > 40) {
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
        synchronized(writeLock) {
            writeTasksFile(ctx, tasks.toList())
        }
    }

    private fun persistTasksThrottled(force: Boolean) {
        val ctx = appContext ?: return
        val now = System.currentTimeMillis()
        if (!force && now - lastDiskSaveMs < 1500L) return
        lastDiskSaveMs = now
        writeTasksFile(ctx, tasks.toList())
    }

    private fun notifyObservers(forceImmediate: Boolean) {
        val now = System.currentTimeMillis()
        if (!forceImmediate && now - lastNotifyMs < 220L) return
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
            stopWhenQueueDone = p.getBoolean(KEY_STOP_DONE, false),
            scheduledStopMinutesOfDay = p.getInt(KEY_STOP_TIME, -1)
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
                // Recover tasks that were running before app/device restart cleanly as PAUSED or QUEUED
                val recoveredStatus = when (task.status) {
                    DownloadStatus.DOWNLOADING, DownloadStatus.ASSEMBLING, DownloadStatus.PROBING ->
                        if (task.supportsResume) DownloadStatus.PAUSED else DownloadStatus.FAILED
                    else -> task.status
                }
                loaded.add(
                    task.copy(
                        status = recoveredStatus,
                        speedBytesPerSec = 0L,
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
        obj.put("conn", task.requestedConnections)
        obj.put("st", task.status.name)
        task.errorMessage?.let { obj.put("err", it) }
        task.scheduledAtMs?.let { obj.put("sched", it) }
        obj.put("part", task.partFilePath)
        task.outputUriOrPath?.let { obj.put("out", it) }
        task.sha256Hex?.let { obj.put("sha", it) }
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
                referer = obj.optString("ref").takeIf { it.isNotBlank() },
                cookieHeader = obj.optString("ck").takeIf { it.isNotBlank() },
                userAgent = obj.optString("ua").takeIf { it.isNotBlank() },
                fileName = name,
                mimeType = obj.optString("mime", "application/octet-stream"),
                category = cat,
                totalBytes = obj.optLong("total", -1L),
                downloadedBytes = obj.optLong("done", 0L),
                supportsResume = obj.optBoolean("res", false),
                isHlsStream = obj.optBoolean("hls", false),
                requestedConnections = obj.optInt("conn", 8),
                status = st,
                errorMessage = obj.optString("err").takeIf { it.isNotBlank() },
                scheduledAtMs = if (obj.has("sched")) obj.optLong("sched") else null,
                partFilePath = obj.optString("part"),
                outputUriOrPath = obj.optString("out").takeIf { it.isNotBlank() },
                sha256Hex = obj.optString("sha").takeIf { it.isNotBlank() },
                createdAtMs = obj.optLong("cts", System.currentTimeMillis()),
                completedAtMs = if (obj.has("dts")) obj.optLong("dts") else null,
                segments = segs
            )
        } catch (_: Throwable) {
            null
        }
    }
}
