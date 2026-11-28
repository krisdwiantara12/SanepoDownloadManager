package com.sanepo.download.engine

import android.content.Context
import com.sanepo.download.model.DownloadStatus
import com.sanepo.download.model.DownloadTask
import com.sanepo.download.model.SegmentState
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class DownloadWorkerRunner(
    private val context: Context,
    private val taskId: String,
    private val speedLimiter: SpeedLimiter,
    private val onFinished: (DownloadTask) -> Unit
) {
    private val cancelled = AtomicBoolean(false)
    private val pausedByUser = AtomicBoolean(false)
    private var pauseTargetStatus = DownloadStatus.PAUSED
    private var workerThread: Thread? = null

    fun start() {
        val t = Thread({
            executeTransfer()
        }, "SanepoDmWorker-$taskId")
        workerThread = t
        t.start()
    }

    fun pause(targetStatus: DownloadStatus = DownloadStatus.PAUSED) {
        pauseTargetStatus = targetStatus
        pausedByUser.set(true)
        cancelled.set(true)
        workerThread?.interrupt()
    }

    fun cancelAndDelete() {
        pauseTargetStatus = DownloadStatus.FAILED
        pausedByUser.set(true)
        cancelled.set(true)
        workerThread?.interrupt()
    }

    private fun executeTransfer() {
        var current = DownloadStore.getTaskById(taskId) ?: return
        val partFile = File(
            current.partFilePath.ifBlank {
                StorageExportHelper.allocatePartFile(context, current.id).absolutePath
            }
        )
        partFile.parentFile?.mkdirs()

        DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = true) {
            copy(
                partFilePath = partFile.absolutePath,
                status = if (totalBytes <= 0L && !isHlsStream) DownloadStatus.PROBING else DownloadStatus.DOWNLOADING,
                errorMessage = null,
                speedBytesPerSec = 0L
            )
        }

        try {
            current = DownloadStore.getTaskById(taskId) ?: return
            if (current.isHlsStream) {
                runHlsDownload(current, partFile)
            } else {
                runHttpSegmentedDownload(current, partFile)
            }
        } catch (t: Throwable) {
            val latest = DownloadStore.getTaskById(taskId)
            if (pausedByUser.get()) {
                DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = true) {
                    copy(
                        status = pauseTargetStatus,
                        speedBytesPerSec = 0L,
                        etaSeconds = -1L,
                        activeConnections = 0,
                        segments = segments.map { it.copy(active = false) }
                    )
                }
            } else if (latest != null) {
                val msg = buildFriendlyError(t)
                DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = true) {
                    copy(
                        status = DownloadStatus.FAILED,
                        errorMessage = msg,
                        speedBytesPerSec = 0L,
                        etaSeconds = -1L,
                        activeConnections = 0,
                        segments = segments.map { it.copy(active = false) }
                    )
                }
            }
        } finally {
            DownloadStore.getTaskById(taskId)?.let { onFinished(it) }
        }
    }

    private fun runHttpSegmentedDownload(initialTask: DownloadTask, partFile: File) {
        var task = initialTask
        // Probe if server metadata is missing (e.g. direct batch or fresh add)
        if (task.totalBytes <= 0L && task.segments.isEmpty()) {
            val probe = HttpConnectionHelper.probeUrl(
                rawUrl = task.url,
                referer = task.referer,
                cookieHeader = task.cookieHeader,
                userAgent = task.userAgent
            )
            if (cancelled.get()) throw InterruptedException()
            val plannedSegments = if (probe.supportsResume && probe.totalBytes > 0L) {
                DownloadUtils.planSegments(probe.totalBytes, task.requestedConnections)
            } else {
                DownloadUtils.planSegments(probe.totalBytes, requestedConnections = 1)
            }
            task = DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = true) {
                copy(
                    url = probe.resolvedUrl,
                    fileName = if (fileName.startsWith("unduhan_")) probe.fileName else fileName,
                    mimeType = probe.mimeType,
                    category = DownloadUtils.classifyCategory(fileName, probe.mimeType),
                    totalBytes = probe.totalBytes,
                    supportsResume = probe.supportsResume,
                    isHlsStream = probe.isHlsStream,
                    segments = plannedSegments,
                    status = DownloadStatus.DOWNLOADING
                )
            } ?: return
            if (probe.isHlsStream) {
                runHlsDownload(task, partFile)
                return
            }
        } else if (task.segments.isEmpty()) {
            val conns = if (task.supportsResume && task.totalBytes > 0L) task.requestedConnections else 1
            val segs = DownloadUtils.planSegments(task.totalBytes, conns)
            task = DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = true) {
                copy(segments = segs, status = DownloadStatus.DOWNLOADING)
            } ?: return
        } else {
            // Ensure status switches cleanly to DOWNLOADING
            task = DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = true) {
                copy(status = DownloadStatus.DOWNLOADING, errorMessage = null)
            } ?: return
        }

        val segList = task.segments
        if (!task.supportsResume || segList.size <= 1) {
            runSingleStreamTransfer(task, partFile)
        } else {
            runMultiSegmentTransfer(task, segList, partFile)
        }

        if (cancelled.get()) {
            DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = true) {
                copy(
                    status = pauseTargetStatus,
                    speedBytesPerSec = 0L,
                    etaSeconds = -1L,
                    activeConnections = 0,
                    segments = segments.map { it.copy(active = false) }
                )
            }
            return
        }

        finalizeAndPublish(task, partFile)
    }

    private fun runSingleStreamTransfer(task: DownloadTask, partFile: File) {
        val existingLen = if (task.supportsResume && partFile.exists()) partFile.length() else 0L
        val rangeReq = if (task.supportsResume && existingLen > 0L) "bytes=$existingLen-" else null
        var conn: HttpURLConnection? = null
        try {
            val (opened, _) = HttpConnectionHelper.openWithRedirects(
                initialUrl = task.url,
                method = "GET",
                rangeHeader = rangeReq,
                referer = task.referer,
                cookieHeader = task.cookieHeader,
                userAgent = task.userAgent
            )
            conn = opened
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("Server menolak unduhan (HTTP $code)")
            }
            val append = (code == HttpURLConnection.HTTP_PARTIAL && existingLen > 0L)
            val totalLen = if (append) {
                HttpConnectionHelper.parseTotalFromContentRange(conn.getHeaderField("Content-Range")) ?: task.totalBytes
            } else {
                val cl = HttpConnectionHelper.contentLengthLongCompat(conn)
                if (cl > 0L) cl else task.totalBytes
            }

            var written = if (append) existingLen else 0L
            var lastTickMs = System.currentTimeMillis()
            var bytesInTick = 0L

            RandomAccessFile(partFile, "rw").use { raf ->
                if (!append) raf.setLength(0L)
                raf.seek(written)
                val buf = ByteArray(32 * 1024)
                conn.inputStream.use { input ->
                    while (!cancelled.get()) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n == 0) continue
                        speedLimiter.consume(n)
                        raf.write(buf, 0, n)
                        written += n
                        bytesInTick += n
                        val now = System.currentTimeMillis()
                        if (now - lastTickMs >= 300L) {
                            val dtSec = maxOf(0.1, (now - lastTickMs) / 1000.0)
                            val speed = (bytesInTick / dtSec).toLong()
                            val eta = if (totalLen > written && speed > 0L) (totalLen - written) / speed else -1L
                            lastTickMs = now
                            bytesInTick = 0L
                            val snapWritten = written
                            val singleSeg = listOf(
                                SegmentState(
                                    index = 0,
                                    startByte = 0L,
                                    endByte = maxOf(totalLen - 1L, snapWritten - 1L),
                                    downloadedBytes = snapWritten,
                                    active = true
                                )
                            )
                            DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = false) {
                                copy(
                                    totalBytes = totalLen,
                                    downloadedBytes = snapWritten,
                                    speedBytesPerSec = speed,
                                    etaSeconds = eta,
                                    activeConnections = 1,
                                    segments = singleSeg
                                )
                            }
                        }
                    }
                }
            }
            if (!cancelled.get()) {
                val finalTotal = if (totalLen > 0L) totalLen else written
                DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = true) {
                    copy(
                        totalBytes = finalTotal,
                        downloadedBytes = written,
                        segments = listOf(
                            SegmentState(0, 0L, maxOf(0L, finalTotal - 1L), written, active = false)
                        )
                    )
                }
            }
        } finally {
            conn?.disconnect()
        }
    }

    private fun runMultiSegmentTransfer(
        task: DownloadTask,
        segments: List<SegmentState>,
        partFile: File
    ) {
        if (!partFile.exists()) {
            RandomAccessFile(partFile, "rw").use { it.setLength(0L) }
        }
        val counters = Array(segments.size) { idx -> AtomicLong(segments[idx].downloadedBytes) }
        val activeFlags = Array(segments.size) { AtomicBoolean(false) }
        val firstFailure = AtomicReference<Throwable?>(null)
        val latch = CountDownLatch(segments.size)
        val pool = Executors.newFixedThreadPool(minOf(16, segments.size))

        for (seg in segments) {
            pool.execute {
                try {
                    downloadOneSegment(task, seg, counters[seg.index], activeFlags[seg.index], partFile)
                } catch (t: Throwable) {
                    firstFailure.compareAndSet(null, t)
                } finally {
                    activeFlags[seg.index].set(false)
                    latch.countDown()
                }
            }
        }

        // Progress reporter loop on coordinator thread
        var prevBytesTotal = counters.sumOf { it.get() }
        var prevTickMs = System.currentTimeMillis()
        try {
            while (latch.count > 0 && !cancelled.get()) {
                Thread.sleep(300L)
                val now = System.currentTimeMillis()
                val curTotal = counters.sumOf { it.get() }
                val dtSec = maxOf(0.1, (now - prevTickMs) / 1000.0)
                val delta = maxOf(0L, curTotal - prevBytesTotal)
                val speed = (delta / dtSec).toLong()
                prevBytesTotal = curTotal
                prevTickMs = now

                val eta = if (task.totalBytes > curTotal && speed > 0L) {
                    (task.totalBytes - curTotal) / speed
                } else -1L
                val activeCount = activeFlags.count { it.get() }
                val segSnapshots = segments.map { s ->
                    s.copy(
                        downloadedBytes = counters[s.index].get(),
                        active = activeFlags[s.index].get()
                    )
                }
                DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = false) {
                    copy(
                        downloadedBytes = curTotal,
                        speedBytesPerSec = speed,
                        etaSeconds = eta,
                        activeConnections = activeCount,
                        segments = segSnapshots
                    )
                }
                val err = firstFailure.get()
                if (err != null) {
                    cancelled.set(true)
                    break
                }
            }
            latch.await()
        } finally {
            pool.shutdownNow()
        }

        // Persist exact final segment checkpoints before checking errors/pause
        val finalSegs = segments.map { s ->
            s.copy(downloadedBytes = counters[s.index].get(), active = false)
        }
        DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = true) {
            copy(
                downloadedBytes = counters.sumOf { it.get() },
                activeConnections = 0,
                segments = finalSegs
            )
        }

        val err = firstFailure.get()
        if (err != null && !pausedByUser.get()) {
            throw err
        }
    }

    private fun downloadOneSegment(
        task: DownloadTask,
        seg: SegmentState,
        counter: AtomicLong,
        activeFlag: AtomicBoolean,
        partFile: File
    ) {
        val segLen = seg.lengthBytes()
        if (counter.get() >= segLen) return
        activeFlag.set(true)

        var attempts = 0
        while (!cancelled.get()) {
            val doneSoFar = counter.get()
            if (doneSoFar >= segLen) break
            val resumeAt = seg.startByte + doneSoFar
            val rangeHeader = "bytes=$resumeAt-${seg.endByte}"
            var conn: HttpURLConnection? = null
            try {
                val (opened, _) = HttpConnectionHelper.openWithRedirects(
                    initialUrl = task.url,
                    method = "GET",
                    rangeHeader = rangeHeader,
                    referer = task.referer,
                    cookieHeader = task.cookieHeader,
                    userAgent = task.userAgent
                )
                conn = opened
                val code = conn.responseCode
                if (code != HttpURLConnection.HTTP_PARTIAL && !(code == HttpURLConnection.HTTP_OK && seg.index == 0)) {
                    throw IllegalStateException("Segmen ${seg.index + 1} ditolak server (HTTP $code)")
                }
                RandomAccessFile(partFile, "rw").use { raf ->
                    raf.seek(resumeAt)
                    val buf = ByteArray(16 * 1024)
                    conn.inputStream.use { input ->
                        while (!cancelled.get()) {
                            val rem = segLen - counter.get()
                            if (rem <= 0L) break
                            val toRead = minOf(buf.size.toLong(), rem).toInt()
                            val n = input.read(buf, 0, toRead)
                            if (n < 0) break
                            if (n == 0) continue
                            speedLimiter.consume(n)
                            raf.write(buf, 0, n)
                            counter.addAndGet(n.toLong())
                        }
                    }
                }
                break
            } catch (t: Throwable) {
                attempts++
                if (cancelled.get() || attempts >= 3) throw t
                try {
                    Thread.sleep(700L)
                } catch (_: InterruptedException) {
                    return
                }
            } finally {
                conn?.disconnect()
            }
        }
    }

    private fun runHlsDownload(task: DownloadTask, partFile: File) {
        var playlistText = ""
        var resolvedUrl = task.url
        var conn: HttpURLConnection? = null
        try {
            val (opened, finalUrl) = HttpConnectionHelper.openWithRedirects(
                initialUrl = task.url,
                referer = task.referer,
                cookieHeader = task.cookieHeader,
                userAgent = task.userAgent
            )
            conn = opened
            resolvedUrl = finalUrl
            if (opened.responseCode !in 200..299) {
                throw IllegalStateException("Gagal membaca playlist HLS (HTTP ${opened.responseCode})")
            }
            playlistText = opened.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn?.disconnect()
        }

        var parsed = HlsPlaylistParser.parse(resolvedUrl, playlistText)
        if (parsed.isMasterPlaylist) {
            val best = parsed.variants.firstOrNull()
                ?: throw IllegalStateException("Playlist HLS tidak berisi aliran video")
            var subConn: HttpURLConnection? = null
            try {
                val (opened, subUrl) = HttpConnectionHelper.openWithRedirects(
                    initialUrl = best.url,
                    referer = task.referer,
                    cookieHeader = task.cookieHeader,
                    userAgent = task.userAgent
                )
                subConn = opened
                resolvedUrl = subUrl
                playlistText = opened.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                parsed = HlsPlaylistParser.parse(resolvedUrl, playlistText)
            } finally {
                subConn?.disconnect()
            }
        }

        val mediaSegs = parsed.segments
        if (mediaSegs.isEmpty()) {
            throw IllegalStateException("Tidak ditemukan segmen media pada tautan M3U8 ini")
        }

        val visualBins = minOf(16, mediaSegs.size)
        val resumeIndex = task.segments.firstOrNull()?.downloadedBytes?.toInt()?.coerceIn(0, mediaSegs.size) ?: 0
        val alreadyWrittenBytes = if (resumeIndex > 0 && partFile.exists()) partFile.length() else 0L
        if (alreadyWrittenBytes == 0L && partFile.exists()) partFile.delete()

        var totalBytesWritten = alreadyWrittenBytes
        val keyCache = HashMap<String, ByteArray>()
        var lastTickMs = System.currentTimeMillis()
        var bytesInTick = 0L

        FileOutputStream(partFile, alreadyWrittenBytes > 0L).use { outStream ->
            for (idx in resumeIndex until mediaSegs.size) {
                if (cancelled.get()) break
                val seg = mediaSegs[idx]
                var segConn: HttpURLConnection? = null
                try {
                    val (opened, _) = HttpConnectionHelper.openWithRedirects(
                        initialUrl = seg.url,
                        referer = task.referer,
                        cookieHeader = task.cookieHeader,
                        userAgent = task.userAgent
                    )
                    segConn = opened
                    if (opened.responseCode !in 200..299) {
                        throw IllegalStateException("Segmen video #${idx + 1} gagal (HTTP ${opened.responseCode})")
                    }
                    var segBytes = opened.inputStream.use { it.readBytes() }
                    speedLimiter.consume(segBytes.size)
                    val keyInfo = seg.keyInfo
                    if (keyInfo != null && keyInfo.method == "AES-128" && keyInfo.keyUri != null) {
                        val keyData = keyCache[keyInfo.keyUri] ?: fetchBytes(keyInfo.keyUri, task).also {
                            keyCache[keyInfo.keyUri] = it
                        }
                        segBytes = decryptAes128(segBytes, keyData, keyInfo.ivBytes ?: defaultSequenceIv(idx))
                    }
                    outStream.write(segBytes)
                    totalBytesWritten += segBytes.size
                    bytesInTick += segBytes.size

                    val now = System.currentTimeMillis()
                    if (now - lastTickMs >= 250L || idx == mediaSegs.lastIndex) {
                        val dtSec = maxOf(0.1, (now - lastTickMs) / 1000.0)
                        val speed = (bytesInTick / dtSec).toLong()
                        lastTickMs = now
                        bytesInTick = 0L
                        val completedChunks = idx + 1
                        val visualSegs = (0 until visualBins).map { binIdx ->
                            val binEndChunk = ((binIdx + 1) * mediaSegs.size) / visualBins
                            val filled = completedChunks >= binEndChunk
                            SegmentState(
                                index = binIdx,
                                startByte = idx.toLong(),
                                endByte = mediaSegs.size.toLong(),
                                downloadedBytes = if (filled) 1L else if (completedChunks * visualBins / mediaSegs.size == binIdx) 1L else 0L,
                                active = (completedChunks * visualBins / mediaSegs.size) == binIdx
                            )
                        }
                        // Store exact completed TS index in segment 0 checkpoint metadata when paused
                        val checkpointSegs = if (visualSegs.isNotEmpty()) {
                            listOf(
                                visualSegs.first().copy(
                                    startByte = 0L,
                                    endByte = mediaSegs.size.toLong(),
                                    downloadedBytes = completedChunks.toLong()
                                )
                            ) + visualSegs.drop(1)
                        } else emptyList()

                        val estTotal = if (completedChunks > 0) {
                            (totalBytesWritten * mediaSegs.size) / completedChunks
                        } else -1L
                        val eta = if (estTotal > totalBytesWritten && speed > 0L) (estTotal - totalBytesWritten) / speed else -1L
                        DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = false) {
                            copy(
                                totalBytes = estTotal,
                                downloadedBytes = totalBytesWritten,
                                speedBytesPerSec = speed,
                                etaSeconds = eta,
                                activeConnections = 1,
                                segments = checkpointSegs
                            )
                        }
                    }
                } finally {
                    segConn?.disconnect()
                }
            }
            outStream.flush()
        }

        if (cancelled.get()) {
            DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = true) {
                copy(
                    status = pauseTargetStatus,
                    speedBytesPerSec = 0L,
                    etaSeconds = -1L,
                    activeConnections = 0
                )
            }
            return
        }

        finalizeAndPublish(task, partFile)
    }

    private fun fetchBytes(url: String, task: DownloadTask): ByteArray {
        var conn: HttpURLConnection? = null
        try {
            val (opened, _) = HttpConnectionHelper.openWithRedirects(
                initialUrl = url,
                referer = task.referer,
                cookieHeader = task.cookieHeader,
                userAgent = task.userAgent
            )
            conn = opened
            return opened.inputStream.use { it.readBytes() }
        } finally {
            conn?.disconnect()
        }
    }

    private fun decryptAes128(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(data)
    }

    private fun defaultSequenceIv(seq: Int): ByteArray {
        val iv = ByteArray(16)
        iv[12] = ((seq ushr 24) and 0xFF).toByte()
        iv[13] = ((seq ushr 16) and 0xFF).toByte()
        iv[14] = ((seq ushr 8) and 0xFF).toByte()
        iv[15] = (seq and 0xFF).toByte()
        return iv
    }

    private fun finalizeAndPublish(task: DownloadTask, partFile: File) {
        DownloadStore.mutateTask(taskId, saveToDisk = false, forceUi = true) {
            copy(status = DownloadStatus.ASSEMBLING, speedBytesPerSec = 0L, activeConnections = 0)
        }
        val latest = DownloadStore.getTaskById(taskId) ?: task
        val finalSize = partFile.length()
        val sha256 = StorageExportHelper.computeSha256(partFile)
        val publishedTarget = StorageExportHelper.publishToPublicDownloads(
            context = context,
            partFile = partFile,
            desiredName = latest.fileName,
            mimeType = latest.mimeType,
            category = latest.category
        )
        DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = true) {
            copy(
                totalBytes = finalSize,
                downloadedBytes = finalSize,
                speedBytesPerSec = 0L,
                etaSeconds = 0L,
                activeConnections = 0,
                status = DownloadStatus.COMPLETED,
                outputUriOrPath = publishedTarget,
                sha256Hex = sha256,
                completedAtMs = System.currentTimeMillis(),
                segments = segments.map { it.copy(active = false) }
            )
        }
    }

    private fun buildFriendlyError(t: Throwable): String {
        val msg = t.message.orEmpty()
        return when {
            msg.contains("403") || msg.contains("401") || msg.contains("410") ->
                "$msg. Ketuk 'Perbarui Link' untuk menempel alamat baru lalu lanjutkan!"
            msg.contains("UnknownHost", ignoreCase = true) || msg.contains("ConnectException", ignoreCase = true) ->
                "Koneksi terputus ($msg). Periksa internet lalu ketuk Lanjutkan."
            else -> msg.ifBlank { t.javaClass.simpleName }
        }
    }
}
