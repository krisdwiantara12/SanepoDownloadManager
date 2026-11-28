package com.sanepo.download.engine

import android.content.Context
import com.sanepo.download.model.DownloadStatus
import com.sanepo.download.model.DownloadTask
import com.sanepo.download.model.SegmentState
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLException

class DownloadWorkerRunner(
    private val context: Context,
    private val taskId: String,
    private val speedLimiter: SpeedLimiter,
    private val onFinished: (DownloadTask) -> Unit
) {
    private class InsufficientStorageException(msg: String) : IllegalStateException(msg)
    private class TransientHttpException(val httpCode: Int, msg: String) : RuntimeException(msg)
    private class HttpStatusRejectionException(val httpCode: Int, msg: String) : IllegalStateException(msg)

    private class LiveSegmentSlot(
        val index: Int,
        val startByte: Long,
        endByteInit: Long,
        downloadedInit: Long
    ) {
        val endByte = AtomicLong(endByteInit)
        val downloaded = AtomicLong(downloadedInit)
        val active = AtomicBoolean(false)
        val writeGuard = Any()

        fun toSegmentState(): SegmentState = SegmentState(
            index = index,
            startByte = startByte,
            endByte = endByte.get(),
            downloadedBytes = downloaded.get(),
            active = active.get()
        )
    }

    private val cancelled = AtomicBoolean(false)
    private val pausedByUser = AtomicBoolean(false)

    @Volatile
    private var pauseTargetStatus = DownloadStatus.PAUSED

    @Volatile
    private var pauseReasonNote: String? = null

    private var workerThread: Thread? = null

    fun start() {
        val t = Thread({
            executeTransfer()
        }, "SanepoDmWorker-$taskId")
        workerThread = t
        t.start()
    }

    fun pause(targetStatus: DownloadStatus = DownloadStatus.PAUSED, note: String? = null) {
        pauseTargetStatus = targetStatus
        pauseReasonNote = note
        pausedByUser.set(true)
        cancelled.set(true)
        YtDlpEngine.destroyProcess(taskId)
        workerThread?.interrupt()
    }

    fun cancelAndDelete() {
        pauseTargetStatus = DownloadStatus.FAILED
        pausedByUser.set(true)
        cancelled.set(true)
        YtDlpEngine.destroyProcess(taskId)
        workerThread?.interrupt()
    }

    fun awaitStopped(timeoutMs: Long = 3500L) {
        try {
            workerThread?.join(timeoutMs)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun executeTransfer() {
        var current = DownloadStore.getTaskById(taskId) ?: return
        val initialBytesSnap = current.downloadedBytes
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
                nextRetryAtMs = null,
                speedBytesPerSec = 0L
            )
        }

        try {
            current = DownloadStore.getTaskById(taskId) ?: return
            val effectiveYtUrl = YtDlpEngine.resolveEffectiveYtDlpTarget(current.url, current.referer)
            if (current.useYtDlp || effectiveYtUrl != null) {
                val upgradedTask = if (effectiveYtUrl != null && effectiveYtUrl != current.url) {
                    DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = true) {
                        copy(url = effectiveYtUrl, useYtDlp = true)
                    } ?: current.copy(url = effectiveYtUrl, useYtDlp = true)
                } else current
                runYtDlpDownload(upgradedTask)
            } else if (current.isHlsStream) {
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
                        errorMessage = pauseReasonNote,
                        speedBytesPerSec = 0L,
                        etaSeconds = -1L,
                        activeConnections = 0,
                        segments = segments.map { it.copy(active = false) }
                    )
                }
            } else if (latest != null) {
                handleTransferFailure(latest, initialBytesSnap, t)
            }
        } finally {
            DownloadStore.getTaskById(taskId)?.let { onFinished(it) }
        }
    }

    private fun handleTransferFailure(latest: DownloadTask, startDownloadedBytes: Long, t: Throwable) {
        val progressed = latest.downloadedBytes > (startDownloadedBytes + 64 * 1024L)
        val baseRetryCount = if (progressed) 0 else latest.retryCount
        val resumableOrUnprobed = latest.supportsResume || latest.totalBytes <= 0L || latest.isHlsStream

        if (isTransientNetworkError(t) && resumableOrUnprobed) {
            if (!NetworkPowerHelper.hasActiveInternet(context)) {
                DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = true) {
                    copy(
                        status = DownloadStatus.PAUSED_WAITING_NETWORK,
                        errorMessage = "Sinyal terputus. Unduhan otomatis lanjut saat internet kembali aktif.",
                        retryCount = 0,
                        nextRetryAtMs = null,
                        speedBytesPerSec = 0L,
                        etaSeconds = -1L,
                        activeConnections = 0,
                        segments = segments.map { it.copy(active = false) }
                    )
                }
                return
            }

            val backoffScheduleMs = longArrayOf(3_000L, 8_000L, 20_000L)
            if (baseRetryCount < backoffScheduleMs.size) {
                val waitMs = backoffScheduleMs[baseRetryCount]
                val nextAttempt = baseRetryCount + 1
                DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = true) {
                    copy(
                        status = DownloadStatus.QUEUED,
                        errorMessage = "Koneksi sempat terputus, mencoba ulang otomatis ($nextAttempt/${backoffScheduleMs.size})...",
                        retryCount = nextAttempt,
                        nextRetryAtMs = System.currentTimeMillis() + waitMs,
                        speedBytesPerSec = 0L,
                        etaSeconds = -1L,
                        activeConnections = 0,
                        segments = segments.map { it.copy(active = false) }
                    )
                }
                return
            }
        }

        val msg = buildFriendlyError(t)
        DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = true) {
            copy(
                status = DownloadStatus.FAILED,
                errorMessage = msg,
                nextRetryAtMs = null,
                speedBytesPerSec = 0L,
                etaSeconds = -1L,
                activeConnections = 0,
                segments = segments.map { it.copy(active = false) }
            )
        }
    }

    private fun isTransientNetworkError(t: Throwable): Boolean {
        if (t is InsufficientStorageException || t is HttpStatusRejectionException) return false
        if (t is TransientHttpException) return true
        var cur: Throwable? = t
        while (cur != null) {
            if (cur is UnknownHostException ||
                cur is SocketTimeoutException ||
                cur is ConnectException ||
                cur is SocketException ||
                cur is EOFException ||
                cur is SSLException
            ) {
                return true
            }
            cur = cur.cause
        }
        return false
    }

    private fun runHttpSegmentedDownload(initialTask: DownloadTask, partFile: File) {
        var task = initialTask
        if (task.totalBytes <= 0L || task.segments.isEmpty()) {
            if (task.totalBytes <= 0L) {
                val probe = HttpConnectionHelper.probeUrl(
                    rawUrl = task.url,
                    referer = task.referer,
                    cookieHeader = task.cookieHeader,
                    userAgent = task.userAgent
                )
                if (cancelled.get()) throw InterruptedException()
                val explicitHtmlWanted = task.fileName.lowercase().let { it.endsWith(".html") || it.endsWith(".htm") }
                if (probe.isHtmlPage && probe.extractedStreams.isEmpty() && !explicitHtmlWanted) {
                    if (HttpConnectionHelper.ytDlpProbeHook != null && !DownloadUtils.hasDirectBinaryOrArchiveExtension(task.url)) {
                        runYtDlpDownload(task)
                        return
                    }
                    throw IllegalStateException(
                        probe.extractionNote
                            ?: "Tautan mengarah ke halaman web (${probe.socialPlatform ?: "HTML"}), bukan file langsung. Buka di Browser internal untuk menangkap video/file."
                    )
                }
                val matchedStream = probe.extractedStreams.firstOrNull { it.url == probe.resolvedUrl }
                    ?: probe.extractedStreams.firstOrNull()
                if (matchedStream?.useYtDlp == true) {
                    val ytTask = DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = true) {
                        copy(
                            url = probe.resolvedUrl,
                            fileName = probe.fileName.ifBlank { fileName },
                            useYtDlp = true,
                            ytDlpFormatSelector = matchedStream.ytDlpFormatSelector,
                            referer = matchedStream.referer ?: referer
                        )
                    } ?: return
                    runYtDlpDownload(ytTask)
                    return
                }
                var conns = if (probe.supportsResume && probe.totalBytes > 0L) task.requestedConnections else 1
                if (conns > 3 && SocialMediaExtractor.isRateLimitedMediaCdnHost(probe.resolvedUrl)) {
                    conns = 3
                }
                val plannedSegments = DownloadUtils.planSegments(probe.totalBytes, conns)
                val shouldAdoptProbedName = task.fileName.startsWith("unduhan_") ||
                    task.fileName.startsWith("file_") ||
                    !task.fileName.contains('.')
                val resolvedName = if (shouldAdoptProbedName && probe.fileName.isNotBlank()) probe.fileName else task.fileName
                val effectiveMime = StorageExportHelper.resolveEffectiveMimeType(resolvedName, probe.mimeType)
                task = DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = true) {
                    copy(
                        url = probe.resolvedUrl,
                        fileName = resolvedName,
                        mimeType = effectiveMime,
                        category = DownloadUtils.classifyCategory(resolvedName, effectiveMime),
                        totalBytes = probe.totalBytes,
                        supportsResume = probe.supportsResume,
                        isHlsStream = probe.isHlsStream,
                        userAgent = matchedStream?.userAgent ?: userAgent,
                        referer = matchedStream?.referer ?: referer,
                        segments = plannedSegments,
                        status = DownloadStatus.DOWNLOADING,
                        errorMessage = null
                    )
                } ?: return
                if (probe.isHlsStream) {
                    runHlsDownload(task, partFile)
                    return
                }
            } else {
                var conns = if (task.supportsResume && task.totalBytes > 0L) task.requestedConnections else 1
                if (conns > 3 && SocialMediaExtractor.isRateLimitedMediaCdnHost(task.url)) {
                    conns = 3
                }
                val segs = DownloadUtils.planSegments(task.totalBytes, conns)
                task = DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = true) {
                    copy(segments = segs, status = DownloadStatus.DOWNLOADING, errorMessage = null)
                } ?: return
            }
        } else {
            task = DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = true) {
                copy(status = DownloadStatus.DOWNLOADING, errorMessage = null)
            } ?: return
        }

        if (task.totalBytes > 0L) {
            val neededBytes = (task.totalBytes - task.downloadedBytes).coerceAtLeast(0L)
            if (!StorageExportHelper.hasEnoughDiskSpace(context, neededBytes)) {
                throw InsufficientStorageException(
                    "Penyimpanan penuh. Butuh minimal ${DownloadUtils.formatBytes(neededBytes)} ruang kosong."
                )
            }
        }

        val segList = task.segments
        try {
            if (!task.supportsResume || task.totalBytes <= 0L || segList.size <= 1) {
                runSingleStreamTransfer(task, partFile)
            } else {
                try {
                    runMultiSegmentTransfer(task, segList, partFile)
                } catch (t: Throwable) {
                    val httpCode = when (t) {
                        is HttpStatusRejectionException -> t.httpCode
                        is TransientHttpException -> t.httpCode
                        else -> -1
                    }
                    val canDowngrade = !pausedByUser.get() &&
                        (httpCode == HttpURLConnection.HTTP_FORBIDDEN ||
                            httpCode == HttpURLConnection.HTTP_UNAUTHORIZED ||
                            httpCode == 416 ||
                            httpCode == 429)
                    if (!canDowngrade) throw t

                    // Clear sibling abort flag triggered by runMultiSegmentTransfer before clean 1-stream fallback
                    cancelled.set(false)
                    try {
                        Thread.sleep(350L)
                    } catch (_: InterruptedException) {
                        return
                    }
                    val refreshed = tryRefreshTaskFromReferer(task) ?: task
                    if (partFile.exists()) {
                        partFile.delete()
                    }
                    val keepResumeOnSingle = (httpCode != 416 && refreshed.supportsResume && refreshed.totalBytes > 0L)
                    val fallbackSegs = DownloadUtils.planSegments(refreshed.totalBytes, 1)
                    val downgraded = DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = true) {
                        copy(
                            url = refreshed.url,
                            totalBytes = refreshed.totalBytes,
                            downloadedBytes = 0L,
                            requestedConnections = 1,
                            supportsResume = keepResumeOnSingle,
                            userAgent = refreshed.userAgent,
                            referer = refreshed.referer,
                            segments = fallbackSegs,
                            errorMessage = null
                        )
                    } ?: return
                    if (downgraded.isHlsStream) {
                        runHlsDownload(downgraded, partFile)
                        return
                    }
                    runSingleStreamTransfer(downgraded, partFile)
                }
            }
        } catch (rej: HttpStatusRejectionException) {
            val escalationTarget = YtDlpEngine.resolveEffectiveYtDlpTarget(task.url, task.referer)
                ?: task.referer?.takeIf { DownloadUtils.isHttpUrl(it) }
                ?: task.url
            val canTryYtDlpRescue = !pausedByUser.get() &&
                (rej.httpCode == HttpURLConnection.HTTP_FORBIDDEN || rej.httpCode == HttpURLConnection.HTTP_UNAUTHORIZED) &&
                !DownloadUtils.hasDirectBinaryOrArchiveExtension(escalationTarget) &&
                HttpConnectionHelper.ytDlpProbeHook != null
            if (!canTryYtDlpRescue) throw rej

            cancelled.set(false)
            if (partFile.exists()) partFile.delete()
            val rescuedTask = task.copy(url = escalationTarget, useYtDlp = true)
            val rescueOutcome = runCatching { runYtDlpDownload(rescuedTask) }
            if (rescueOutcome.isSuccess) return
            if (pausedByUser.get()) throw rej
            val ytErr = rescueOutcome.exceptionOrNull()
            if (ytErr != null && ytErr !is InterruptedException && !ytErr.message.orEmpty().contains("Unsupported URL", ignoreCase = true)) {
                throw ytErr
            }
            throw rej
        }

        if (cancelled.get()) {
            DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = true) {
                copy(
                    status = pauseTargetStatus,
                    errorMessage = pauseReasonNote,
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

    private fun tryRefreshTaskFromReferer(task: DownloadTask): DownloadTask? {
        val refUrl = task.referer?.takeIf { it.startsWith("http://") || it.startsWith("https://") } ?: return null
        return runCatching {
            val probe = HttpConnectionHelper.probeUrl(
                rawUrl = refUrl,
                referer = refUrl,
                cookieHeader = task.cookieHeader,
                userAgent = null
            )
            if (probe.isHtmlPage && probe.extractedStreams.isEmpty()) return null
            val candidate = probe.extractedStreams.firstOrNull {
                !it.isHls && it.mimeType.equals(task.mimeType, ignoreCase = true)
            } ?: probe.extractedStreams.firstOrNull { !it.isHls }
                ?: probe.extractedStreams.firstOrNull()
            val newUrl = candidate?.url ?: probe.resolvedUrl
            val newTotal = candidate?.totalBytes?.takeIf { it > 0L } ?: probe.totalBytes
            val newUa = candidate?.userAgent ?: task.userAgent
            val newRef = candidate?.referer ?: task.referer
            val isHls = candidate?.isHls ?: probe.isHlsStream
            DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = false) {
                copy(
                    url = newUrl,
                    totalBytes = if (newTotal > 0L) newTotal else totalBytes,
                    userAgent = newUa,
                    referer = newRef,
                    isHlsStream = isHls
                )
            }
        }.getOrNull()
    }

    private fun runSingleStreamTransfer(initialTask: DownloadTask, partFile: File) {
        var task = initialTask
        var allow416Reset = true
        var allowRefererRefresh = true

        while (!cancelled.get()) {
            val existingLen = if (task.supportsResume && partFile.exists()) partFile.length() else 0L
            val rangeReq = if (task.supportsResume && existingLen > 0L) "bytes=$existingLen-" else null
            var conn: HttpURLConnection? = null
            try {
                val (opened, finalUrl, usedUa) = HttpConnectionHelper.openResilientGet(
                    initialUrl = task.url,
                    rangeHeader = rangeReq,
                    referer = task.referer,
                    cookieHeader = task.cookieHeader,
                    preferredUserAgent = task.userAgent
                )
                conn = opened
                if (!usedUa.isNullOrBlank() && usedUa != task.userAgent) {
                    task = DownloadStore.mutateTask(taskId, saveToDisk = false, forceUi = false) {
                        copy(userAgent = usedUa, url = finalUrl.ifBlank { url })
                    } ?: task.copy(userAgent = usedUa)
                }
                val code = conn.responseCode
                if (code == 416 && existingLen > 0L) {
                    val remoteTotal = HttpConnectionHelper.parseTotalFromContentRange(conn.getHeaderField("Content-Range"))
                    if (remoteTotal != null && remoteTotal > 0L && existingLen >= remoteTotal) {
                        DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = true) {
                            copy(
                                totalBytes = existingLen,
                                downloadedBytes = existingLen,
                                retryCount = 0,
                                segments = listOf(SegmentState(0, 0L, maxOf(0L, existingLen - 1L), existingLen, active = false))
                            )
                        }
                        return
                    }
                    if (allow416Reset) {
                        allow416Reset = false
                        partFile.delete()
                        task = task.copy(supportsResume = false, downloadedBytes = 0L)
                        continue
                    }
                }
                if ((code == HttpURLConnection.HTTP_FORBIDDEN || code == HttpURLConnection.HTTP_UNAUTHORIZED) && allowRefererRefresh) {
                    allowRefererRefresh = false
                    val refreshed = tryRefreshTaskFromReferer(task)
                    if (refreshed != null && refreshed.url != task.url) {
                        val sizeMatches = refreshed.totalBytes > 0L && task.totalBytes > 0L && refreshed.totalBytes == task.totalBytes
                        if (!sizeMatches && partFile.exists()) {
                            partFile.delete()
                        }
                        task = refreshed
                        continue
                    }
                }
                if (code == 408 || code == 429 || code in 500..504) {
                    throw TransientHttpException(code, "Server sedang sibuk (HTTP $code)")
                }
                if (code == HttpURLConnection.HTTP_FORBIDDEN || code == HttpURLConnection.HTTP_UNAUTHORIZED) {
                    throw HttpStatusRejectionException(code, "Server menolak unduhan (HTTP $code)")
                }
                if (code !in 200..299) {
                    throw IllegalStateException("Server menolak unduhan (HTTP $code)")
                }
                val respMime = conn.contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
                val explicitHtmlWanted = task.fileName.lowercase().let { it.endsWith(".html") || it.endsWith(".htm") }
                if ((respMime.contains("text/html") || respMime.contains("application/xhtml")) && !explicitHtmlWanted) {
                    throw IllegalStateException(
                        "Server mengirim halaman HTML alih-alih berkas. Gunakan 'Perbarui Link' atau tangkap ulang dari Browser."
                    )
                }
                val append = (code == HttpURLConnection.HTTP_PARTIAL && existingLen > 0L)
                val totalLen = if (append) {
                    val remoteTotal = HttpConnectionHelper.parseTotalFromContentRange(conn.getHeaderField("Content-Range"))
                    if (task.totalBytes > 0L && remoteTotal != null && remoteTotal != task.totalBytes) {
                        throw IllegalStateException(
                            "Ukuran file di tautan baru (${DownloadUtils.formatBytes(remoteTotal)}) tidak cocok dengan file lama (${DownloadUtils.formatBytes(task.totalBytes)})."
                        )
                    }
                    remoteTotal ?: task.totalBytes
                } else {
                    val cl = HttpConnectionHelper.contentLengthLongCompat(conn)
                    if (cl > 0L) cl else task.totalBytes
                }

                if (totalLen > 0L) {
                    val needed = (totalLen - (if (append) existingLen else 0L)).coerceAtLeast(0L)
                    if (!StorageExportHelper.hasEnoughDiskSpace(context, needed)) {
                        throw InsufficientStorageException(
                            "Penyimpanan tidak cukup. Butuh ${DownloadUtils.formatBytes(needed)} ruang kosong."
                        )
                    }
                }

                var written = if (append) existingLen else 0L
                var lastTickMs = System.currentTimeMillis()
                var bytesInTick = 0L

                RandomAccessFile(partFile, "rw").use { raf ->
                    if (!append) raf.setLength(0L)
                    raf.seek(written)
                    val buf = ByteArray(32 * 1024)
                    HttpConnectionHelper.openDecodedInputStream(conn).use { input ->
                        while (!cancelled.get()) {
                            val n = input.read(buf)
                            if (n < 0) break
                            if (n == 0) continue
                            speedLimiter.consume(n)
                            raf.write(buf, 0, n)
                            written += n
                            bytesInTick += n
                            val now = System.currentTimeMillis()
                            if (now - lastTickMs >= 320L) {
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
                                        retryCount = 0,
                                        activeConnections = 1,
                                        segments = singleSeg
                                    )
                                }
                            }
                        }
                    }
                }
                if (!cancelled.get()) {
                    if (totalLen > 0L && written < totalLen) {
                        throw EOFException("Aliran terputus sebelum file selesai ($written / $totalLen byte)")
                    }
                    val finalTotal = if (totalLen > 0L) totalLen else written
                    DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = true) {
                        copy(
                            totalBytes = finalTotal,
                            downloadedBytes = written,
                            retryCount = 0,
                            segments = listOf(
                                SegmentState(0, 0L, maxOf(0L, finalTotal - 1L), written, active = false)
                            )
                        )
                    }
                }
                break
            } finally {
                conn?.disconnect()
            }
        }
    }

    private fun runMultiSegmentTransfer(
        task: DownloadTask,
        initialSegments: List<SegmentState>,
        partFile: File
    ) {
        if (!partFile.exists()) {
            RandomAccessFile(partFile, "rw").use { it.setLength(0L) }
        }
        val liveSlots = CopyOnWriteArrayList<LiveSegmentSlot>(
            initialSegments.mapIndexed { idx, seg ->
                LiveSegmentSlot(
                    index = idx,
                    startByte = seg.startByte,
                    endByteInit = seg.endByte,
                    downloadedInit = seg.downloadedBytes
                )
            }
        )
        val splitLock = Any()
        val firstFailure = AtomicReference<Throwable?>(null)
        val workerCount = minOf(16, liveSlots.size)
        val latch = CountDownLatch(workerCount)
        val pool = Executors.newFixedThreadPool(workerCount)

        for (i in 0 until workerCount) {
            val startSlot = liveSlots[i]
            pool.execute {
                var currentSlot: LiveSegmentSlot? = startSlot
                try {
                    while (currentSlot != null && !cancelled.get() && firstFailure.get() == null) {
                        downloadOneSlot(
                            task = task,
                            slot = currentSlot,
                            slotCountProvider = { liveSlots.size },
                            partFile = partFile
                        )
                        currentSlot.active.set(false)
                        if (cancelled.get() || firstFailure.get() != null) break
                        currentSlot = tryStealLargestRemainingSlot(liveSlots, splitLock)
                    }
                } catch (t: Throwable) {
                    firstFailure.compareAndSet(null, t)
                } finally {
                    currentSlot?.active?.set(false)
                    latch.countDown()
                }
            }
        }

        var prevBytesTotal = liveSlots.sumOf { it.downloaded.get() }
        var prevTickMs = System.currentTimeMillis()
        try {
            while (latch.count > 0 && !cancelled.get()) {
                Thread.sleep(320L)
                val now = System.currentTimeMillis()
                val curTotal = liveSlots.sumOf { it.downloaded.get() }
                val dtSec = maxOf(0.1, (now - prevTickMs) / 1000.0)
                val delta = maxOf(0L, curTotal - prevBytesTotal)
                val speed = (delta / dtSec).toLong()
                prevBytesTotal = curTotal
                prevTickMs = now

                val eta = if (task.totalBytes > curTotal && speed > 0L) {
                    (task.totalBytes - curTotal) / speed
                } else -1L
                val activeCount = liveSlots.count { it.active.get() }
                val segSnapshots = liveSlots.map { it.toSegmentState() }
                DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = false) {
                    copy(
                        downloadedBytes = curTotal,
                        speedBytesPerSec = speed,
                        etaSeconds = eta,
                        retryCount = if (delta > 0L) 0 else retryCount,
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

        val finalSegs = liveSlots.map { it.toSegmentState().copy(active = false) }
        val finalSum = finalSegs.sumOf { it.downloadedBytes }
        DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = true) {
            copy(
                downloadedBytes = finalSum,
                activeConnections = 0,
                segments = finalSegs
            )
        }

        val err = firstFailure.get()
        if (err != null && !pausedByUser.get()) {
            throw err
        }
        if (!cancelled.get() && task.totalBytes > 0L && finalSum < task.totalBytes) {
            throw EOFException("Unduhan segmen belum lengkap ($finalSum / ${task.totalBytes} byte)")
        }
    }

    /** Dynamically splits the slowest/largest remaining segment in half when an idle worker finishes early. */
    private fun tryStealLargestRemainingSlot(
        liveSlots: CopyOnWriteArrayList<LiveSegmentSlot>,
        splitLock: Any
    ): LiveSegmentSlot? {
        if (!DownloadStore.getSettings().dynamicSegmentSplit) return null
        synchronized(splitLock) {
            if (liveSlots.size >= 16) return null
            val snapshots = liveSlots.map { it.toSegmentState() }
            val splitPlan = DownloadUtils.computeDynamicSegmentSplit(
                segments = snapshots,
                minRemainingToSplit = 2L * 1024L * 1024L,
                maxSegments = 16
            ) ?: return null

            val (victimIdx, pair) = splitPlan
            val (shrunkVictim, stolenState) = pair
            val victimSlot = liveSlots.getOrNull(victimIdx) ?: return null

            synchronized(victimSlot.writeGuard) {
                val actualPos = victimSlot.startByte + victimSlot.downloaded.get()
                if (shrunkVictim.endByte < actualPos + 512 * 1024L) {
                    return null
                }
                val oldEnd = victimSlot.endByte.get()
                if (stolenState.endByte != oldEnd || stolenState.startByte <= shrunkVictim.endByte) {
                    return null
                }
                victimSlot.endByte.set(shrunkVictim.endByte)
                val newSlot = LiveSegmentSlot(
                    index = liveSlots.size,
                    startByte = stolenState.startByte,
                    endByteInit = oldEnd,
                    downloadedInit = 0L
                )
                liveSlots.add(newSlot)
                return newSlot
            }
        }
    }

    private fun downloadOneSlot(
        task: DownloadTask,
        slot: LiveSegmentSlot,
        slotCountProvider: () -> Int,
        partFile: File
    ) {
        if (slot.downloaded.get() >= (slot.endByte.get() - slot.startByte + 1L)) return
        slot.active.set(true)

        var attempts = 0
        while (!cancelled.get()) {
            val targetEnd = slot.endByte.get()
            val segLen = (targetEnd - slot.startByte + 1L).coerceAtLeast(0L)
            val doneSoFar = slot.downloaded.get()
            if (doneSoFar >= segLen) break

            val resumeAt = slot.startByte + doneSoFar
            val rangeHeader = "bytes=$resumeAt-$targetEnd"
            var conn: HttpURLConnection? = null
            try {
                val (opened, _, _) = HttpConnectionHelper.openResilientGet(
                    initialUrl = task.url,
                    rangeHeader = rangeHeader,
                    referer = task.referer,
                    cookieHeader = task.cookieHeader,
                    preferredUserAgent = task.userAgent
                )
                conn = opened
                val code = conn.responseCode
                if (code == 408 || code == 429 || code in 500..504) {
                    throw TransientHttpException(code, "Segmen ${slot.index + 1} tertunda (HTTP $code)")
                }
                if (code == HttpURLConnection.HTTP_FORBIDDEN ||
                    code == HttpURLConnection.HTTP_UNAUTHORIZED ||
                    code == 416
                ) {
                    throw HttpStatusRejectionException(
                        code,
                        "Segmen ${slot.index + 1} ditolak server (HTTP $code)"
                    )
                }
                val allowSingleFull200 = (slot.index == 0 && resumeAt == 0L && slotCountProvider() == 1)
                if (code != HttpURLConnection.HTTP_PARTIAL && !(code == HttpURLConnection.HTTP_OK && allowSingleFull200)) {
                    throw IllegalStateException(
                        "Segmen ${slot.index + 1} ditolak server (HTTP $code). Server mengabaikan permintaan HTTP Range."
                    )
                }
                if (code == HttpURLConnection.HTTP_PARTIAL && task.totalBytes > 0L) {
                    val remoteTotal = HttpConnectionHelper.parseTotalFromContentRange(conn.getHeaderField("Content-Range"))
                    if (remoteTotal != null && remoteTotal != task.totalBytes) {
                        throw IllegalStateException(
                            "Ukuran file di tautan baru (${DownloadUtils.formatBytes(remoteTotal)}) berbeda dengan progres lama (${DownloadUtils.formatBytes(task.totalBytes)})."
                        )
                    }
                }

                RandomAccessFile(partFile, "rw").use { raf ->
                    raf.seek(resumeAt)
                    val buf = ByteArray(16 * 1024)
                    conn.inputStream.use { input ->
                        while (!cancelled.get()) {
                            val liveMaxLen = (slot.endByte.get() - slot.startByte + 1L).coerceAtLeast(0L)
                            val rem = liveMaxLen - slot.downloaded.get()
                            if (rem <= 0L) break
                            val toRead = minOf(buf.size.toLong(), rem).toInt()
                            val n = input.read(buf, 0, toRead)
                            if (n < 0) break
                            if (n == 0) continue
                            speedLimiter.consume(n)
                            var reachedDynamicSplitEnd = false
                            synchronized(slot.writeGuard) {
                                val allowedNow = ((slot.endByte.get() - slot.startByte + 1L) - slot.downloaded.get()).coerceAtLeast(0L)
                                val safeWrite = minOf(n.toLong(), allowedNow).toInt()
                                if (safeWrite > 0) {
                                    raf.write(buf, 0, safeWrite)
                                    slot.downloaded.addAndGet(safeWrite.toLong())
                                }
                                if (safeWrite < n || slot.downloaded.get() >= (slot.endByte.get() - slot.startByte + 1L)) {
                                    reachedDynamicSplitEnd = true
                                }
                            }
                            if (reachedDynamicSplitEnd) break
                        }
                    }
                }
                val remainingAfterStream = (slot.endByte.get() - slot.startByte + 1L) - slot.downloaded.get()
                if (!cancelled.get() && remainingAfterStream > 0L) {
                    throw EOFException("Koneksi segmen ${slot.index + 1} terputus dini")
                }
                break
            } catch (t: Throwable) {
                attempts++
                if (cancelled.get() || !isTransientNetworkError(t) || attempts >= 3) throw t
                try {
                    Thread.sleep(800L * attempts)
                } catch (_: InterruptedException) {
                    return
                }
            } finally {
                conn?.disconnect()
            }
        }
    }

    private fun runHlsDownload(task: DownloadTask, partFile: File) {
        var playlistText: String
        var resolvedUrl = task.url
        var conn: HttpURLConnection? = null
        try {
            val (opened, finalUrl, _) = HttpConnectionHelper.openResilientGet(
                initialUrl = task.url,
                rangeHeader = null,
                referer = task.referer,
                cookieHeader = task.cookieHeader,
                preferredUserAgent = task.userAgent
            )
            conn = opened
            resolvedUrl = finalUrl
            val code = opened.responseCode
            if (code == 408 || code == 429 || code in 500..504) {
                throw TransientHttpException(code, "Server HLS sedang sibuk (HTTP $code)")
            }
            if (code !in 200..299) {
                throw IllegalStateException("Gagal membaca playlist HLS (HTTP $code)")
            }
            playlistText = HttpConnectionHelper.openDecodedInputStream(opened)
                .bufferedReader(Charsets.UTF_8)
                .use { it.readText() }
        } finally {
            conn?.disconnect()
        }

        var parsed = HlsPlaylistParser.parse(resolvedUrl, playlistText)
        if (parsed.isMasterPlaylist) {
            val best = parsed.variants.firstOrNull()
                ?: throw IllegalStateException("Playlist HLS tidak berisi aliran video")
            var subConn: HttpURLConnection? = null
            try {
                val (opened, subUrl, _) = HttpConnectionHelper.openResilientGet(
                    initialUrl = best.url,
                    rangeHeader = null,
                    referer = task.referer,
                    cookieHeader = task.cookieHeader,
                    preferredUserAgent = task.userAgent
                )
                subConn = opened
                resolvedUrl = subUrl
                if (opened.responseCode !in 200..299) {
                    throw IllegalStateException("Gagal membuka varian playlist HLS (HTTP ${opened.responseCode})")
                }
                playlistText = HttpConnectionHelper.openDecodedInputStream(opened)
                    .bufferedReader(Charsets.UTF_8)
                    .use { it.readText() }
                parsed = HlsPlaylistParser.parse(resolvedUrl, playlistText)
                // Persist selected variant URL so pause/resume stays locked to the exact stream
                DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = false) {
                    copy(url = subUrl)
                }
            } finally {
                subConn?.disconnect()
            }
        }

        val mediaSegs = parsed.segments
        if (mediaSegs.isEmpty()) {
            throw IllegalStateException("Tidak ditemukan segmen media pada tautan M3U8 ini")
        }

        val visualBins = minOf(16, mediaSegs.size)
        val resumeIndex = task.hlsCompletedChunks.coerceIn(0, mediaSegs.size)
        val alreadyWrittenBytes = if (resumeIndex > 0 && partFile.exists()) partFile.length() else 0L
        if (alreadyWrittenBytes == 0L && partFile.exists()) partFile.delete()

        var totalBytesWritten = alreadyWrittenBytes
        val keyCache = HashMap<String, ByteArray>()
        var lastTickMs = System.currentTimeMillis()
        var bytesInTick = 0L
        var completedChunksSoFar = resumeIndex
        val streamBuf = ByteArray(32 * 1024)

        FileOutputStream(partFile, alreadyWrittenBytes > 0L).use { outStream ->
            // Write fMP4 initialization header (#EXT-X-MAP) if starting from segment 0
            if (resumeIndex == 0 && !parsed.initMapUrl.isNullOrBlank() && !cancelled.get()) {
                val initBytes = fetchBytes(parsed.initMapUrl, task)
                outStream.write(initBytes)
                totalBytesWritten += initBytes.size
            }

            for (idx in resumeIndex until mediaSegs.size) {
                if (cancelled.get()) break
                val seg = mediaSegs[idx]
                var segAttempts = 0
                var segDone = false
                while (!cancelled.get() && !segDone) {
                    var segConn: HttpURLConnection? = null
                    val bytesBeforeSeg = totalBytesWritten
                    try {
                        val (opened, _, _) = HttpConnectionHelper.openResilientGet(
                            initialUrl = seg.url,
                            rangeHeader = null,
                            referer = task.referer,
                            cookieHeader = task.cookieHeader,
                            preferredUserAgent = task.userAgent
                        )
                        segConn = opened
                        val code = opened.responseCode
                        if (code == 408 || code == 429 || code in 500..504) {
                            throw TransientHttpException(code, "Segmen video #${idx + 1} tertunda (HTTP $code)")
                        }
                        if (code !in 200..299) {
                            throw IllegalStateException("Segmen video #${idx + 1} gagal (HTTP $code)")
                        }

                        val keyInfo = seg.keyInfo
                        val sourceStream: InputStream = if (keyInfo != null && keyInfo.method == "AES-128" && keyInfo.keyUri != null) {
                            val keyData = keyCache[keyInfo.keyUri] ?: fetchBytes(keyInfo.keyUri, task).also {
                                keyCache[keyInfo.keyUri] = it
                            }
                            val iv = keyInfo.ivBytes ?: HlsPlaylistParser.sequenceToIvBytes(seg.mediaSequence)
                            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
                                init(Cipher.DECRYPT_MODE, SecretKeySpec(keyData, "AES"), IvParameterSpec(iv))
                            }
                            CipherInputStream(opened.inputStream, cipher)
                        } else {
                            opened.inputStream
                        }

                        sourceStream.use { input ->
                            while (!cancelled.get()) {
                                val n = input.read(streamBuf)
                                if (n < 0) break
                                if (n == 0) continue
                                speedLimiter.consume(n)
                                outStream.write(streamBuf, 0, n)
                                totalBytesWritten += n
                                bytesInTick += n
                            }
                        }
                        if (cancelled.get()) {
                            // Truncate partially written aborted chunk cleanly so resume index remains exact
                            outStream.flush()
                            outStream.channel.truncate(bytesBeforeSeg)
                            totalBytesWritten = bytesBeforeSeg
                            break
                        }
                        segDone = true
                        completedChunksSoFar = idx + 1
                    } catch (t: Throwable) {
                        outStream.flush()
                        outStream.channel.truncate(bytesBeforeSeg)
                        totalBytesWritten = bytesBeforeSeg
                        segAttempts++
                        if (cancelled.get() || !isTransientNetworkError(t) || segAttempts >= 3) throw t
                        try {
                            Thread.sleep(700L * segAttempts)
                        } catch (_: InterruptedException) {
                            break
                        }
                    } finally {
                        segConn?.disconnect()
                    }
                }
                if (cancelled.get()) break

                val now = System.currentTimeMillis()
                if (now - lastTickMs >= 280L || idx == mediaSegs.lastIndex) {
                    val dtSec = maxOf(0.1, (now - lastTickMs) / 1000.0)
                    val speed = (bytesInTick / dtSec).toLong()
                    lastTickMs = now
                    bytesInTick = 0L
                    val completedChunks = completedChunksSoFar
                    val activeBin = ((completedChunks * visualBins) / mediaSegs.size).coerceIn(0, visualBins - 1)
                    val visualSegs = (0 until visualBins).map { binIdx ->
                        val binEndChunk = ((binIdx + 1) * mediaSegs.size) / visualBins
                        val filled = completedChunks >= binEndChunk
                        SegmentState(
                            index = binIdx,
                            startByte = 0L,
                            endByte = 1L,
                            downloadedBytes = if (filled) 2L else if (activeBin == binIdx) 1L else 0L,
                            active = (activeBin == binIdx && completedChunks < mediaSegs.size)
                        )
                    }

                    val estTotal = if (completedChunks > 0) {
                        (totalBytesWritten * mediaSegs.size) / completedChunks
                    } else -1L
                    val eta = if (estTotal > totalBytesWritten && speed > 0L) (estTotal - totalBytesWritten) / speed else -1L
                    DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = false) {
                        copy(
                            totalBytes = estTotal,
                            downloadedBytes = totalBytesWritten,
                            hlsCompletedChunks = completedChunks,
                            speedBytesPerSec = speed,
                            etaSeconds = eta,
                            retryCount = 0,
                            activeConnections = 1,
                            segments = visualSegs
                        )
                    }
                }
            }
            outStream.flush()
        }

        if (cancelled.get()) {
            DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = true) {
                copy(
                    status = pauseTargetStatus,
                    errorMessage = pauseReasonNote,
                    downloadedBytes = totalBytesWritten,
                    hlsCompletedChunks = completedChunksSoFar,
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
            val (opened, _, _) = HttpConnectionHelper.openResilientGet(
                initialUrl = url,
                rangeHeader = null,
                referer = task.referer,
                cookieHeader = task.cookieHeader,
                preferredUserAgent = task.userAgent
            )
            conn = opened
            if (opened.responseCode !in 200..299) {
                throw IllegalStateException("Gagal memuat data pendukung HLS (HTTP ${opened.responseCode})")
            }
            return HttpConnectionHelper.openDecodedInputStream(opened).use { it.readBytes() }
        } finally {
            conn?.disconnect()
        }
    }

    private fun finalizeAndPublish(task: DownloadTask, partFile: File) {
        DownloadStore.mutateTask(taskId, saveToDisk = false, forceUi = true) {
            copy(status = DownloadStatus.ASSEMBLING, speedBytesPerSec = 0L, activeConnections = 0)
        }
        val latest = DownloadStore.getTaskById(taskId) ?: task
        val finalSize = partFile.length()
        val published = StorageExportHelper.publishAndHashSinglePass(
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
                retryCount = 0,
                nextRetryAtMs = null,
                errorMessage = null,
                activeConnections = 0,
                status = DownloadStatus.COMPLETED,
                outputUriOrPath = published.uriOrPath,
                sha256Hex = published.sha256Hex,
                md5Hex = published.md5Hex,
                completedAtMs = System.currentTimeMillis(),
                segments = segments.map { it.copy(active = false) }
            )
        }
    }

    private fun runYtDlpDownload(initialTask: DownloadTask) {
        var task = DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = true) {
            copy(
                useYtDlp = true,
                status = DownloadStatus.PROBING,
                errorMessage = null,
                speedBytesPerSec = 0L,
                activeConnections = 1
            )
        } ?: return

        // Enrich filename and total estimate if metadata hasn't been probed yet
        if (task.totalBytes <= 0L || task.fileName.startsWith("unduhan_") || !task.fileName.contains('.')) {
            val ytProbe = runCatching {
                YtDlpEngine.probeUrlWithYtDlp(
                    context = context,
                    rawUrl = task.url,
                    referer = task.referer,
                    cookieHeader = task.cookieHeader,
                    userAgent = task.userAgent
                )
            }.getOrNull()
            if (cancelled.get()) throw InterruptedException()
            if (ytProbe != null) {
                val desiredExt = if (task.ytDlpFormatSelector == YtDlpEngine.SELECTOR_AUDIO_MP3) "mp3" else null
                val nextName = if (desiredExt != null) {
                    ytProbe.fileName.substringBeforeLast('.', ytProbe.fileName) + ".$desiredExt"
                } else {
                    ytProbe.fileName
                }
                val nextMime = StorageExportHelper.resolveEffectiveMimeType(nextName, ytProbe.mimeType)
                task = DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = true) {
                    copy(
                        fileName = nextName.ifBlank { fileName },
                        mimeType = nextMime,
                        category = DownloadUtils.classifyCategory(nextName.ifBlank { fileName }, nextMime),
                        totalBytes = if (ytProbe.totalBytes > 0L) ytProbe.totalBytes else totalBytes,
                        status = DownloadStatus.DOWNLOADING
                    )
                } ?: return
            } else {
                task = DownloadStore.mutateTask(taskId, saveToDisk = false, forceUi = true) {
                    copy(status = DownloadStatus.DOWNLOADING)
                } ?: return
            }
        } else {
            task = DownloadStore.mutateTask(taskId, saveToDisk = false, forceUi = true) {
                copy(status = DownloadStatus.DOWNLOADING)
            } ?: return
        }

        val workDir = StorageExportHelper.ytDlpWorkDir(context, taskId)
        var lastTickMs = 0L
        try {
            val outputFile = YtDlpEngine.executeDownload(
                context = context,
                taskId = taskId,
                url = task.url,
                referer = task.referer,
                cookieHeader = task.cookieHeader,
                userAgent = task.userAgent,
                formatSelector = task.ytDlpFormatSelector,
                workDir = workDir
            ) { metrics ->
                if (cancelled.get()) return@executeDownload
                val now = System.currentTimeMillis()
                if (!metrics.isMergingPhase && now - lastTickMs < 320L) return@executeDownload
                lastTickMs = now
                DownloadStore.mutateTask(taskId, saveToDisk = false, forceUi = metrics.isMergingPhase) {
                    val effectiveTotal = when {
                        metrics.totalBytes > 0L -> metrics.totalBytes
                        totalBytes > 0L -> totalBytes
                        else -> 100L
                    }
                    val effectiveDone = when {
                        metrics.downloadedBytes > 0L -> metrics.downloadedBytes
                        metrics.percent >= 0f -> ((effectiveTotal * (metrics.percent / 100.0)).toLong()).coerceIn(0L, effectiveTotal)
                        else -> downloadedBytes
                    }
                    val visualSeg = SegmentState(
                        index = 0,
                        startByte = 0L,
                        endByte = maxOf(0L, effectiveTotal - 1L),
                        downloadedBytes = effectiveDone,
                        active = !metrics.isMergingPhase
                    )
                    copy(
                        totalBytes = if (metrics.totalBytes > 0L) metrics.totalBytes else totalBytes,
                        downloadedBytes = effectiveDone,
                        speedBytesPerSec = if (metrics.isMergingPhase) 0L else metrics.speedBytesPerSec,
                        etaSeconds = if (metrics.isMergingPhase) 0L else metrics.etaSeconds,
                        activeConnections = if (metrics.isMergingPhase) 0 else 1,
                        status = if (metrics.isMergingPhase) DownloadStatus.ASSEMBLING else DownloadStatus.DOWNLOADING,
                        segments = listOf(visualSeg)
                    )
                }
            }

            if (cancelled.get()) {
                DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = true) {
                    copy(
                        status = pauseTargetStatus,
                        errorMessage = pauseReasonNote,
                        speedBytesPerSec = 0L,
                        etaSeconds = -1L,
                        activeConnections = 0
                    )
                }
                return
            }

            val actualExt = outputFile.extension.lowercase(java.util.Locale.ROOT).ifBlank { "mp4" }
            val latest = DownloadStore.getTaskById(taskId) ?: task
            val baseTitle = latest.fileName.substringBeforeLast('.', latest.fileName).ifBlank { "video_media" }
            val finalName = DownloadUtils.sanitizeFileName("$baseTitle.$actualExt")
            val finalMime = StorageExportHelper.resolveEffectiveMimeType(finalName, latest.mimeType)
            val finalCat = DownloadUtils.classifyCategory(finalName, finalMime)
            DownloadStore.mutateTask(taskId, saveToDisk = true, forceUi = true) {
                copy(fileName = finalName, mimeType = finalMime, category = finalCat)
            }
            finalizeAndPublish(latest.copy(fileName = finalName, mimeType = finalMime, category = finalCat), outputFile)
            workDir.deleteRecursively()
        } finally {
            if (!pausedByUser.get() && !cancelled.get()) {
                runCatching {
                    val current = DownloadStore.getTaskById(taskId)
                    if (current?.status == DownloadStatus.COMPLETED) {
                        workDir.deleteRecursively()
                    }
                }
            }
        }
    }

    private fun buildFriendlyError(t: Throwable): String {
        val msg = t.message.orEmpty()
        return when {
            t is InsufficientStorageException -> msg
            msg.contains("Sign in to confirm", ignoreCase = true) ||
                msg.contains("not a bot", ignoreCase = true) ||
                msg.contains("cookies", ignoreCase = true) ->
                "Server meminta verifikasi sesi akun. Buka situs di Browser Internal lalu login, atau ketuk Perbarui Inti yt-dlp di tab Pengaturan."
            msg.contains("403") || msg.contains("401") || msg.contains("410") ->
                "$msg. Ketuk 'Perbarui Link' untuk menyegarkan alamat unduhan tanpa mengulang dari 0%, atau aktifkan sesi login di Browser Internal."
            msg.contains("UnknownHost", ignoreCase = true) || msg.contains("ConnectException", ignoreCase = true) ->
                "Koneksi terputus ($msg). Periksa internet lalu ketuk Lanjut."
            else -> msg.ifBlank { t.javaClass.simpleName }
        }
    }
}
