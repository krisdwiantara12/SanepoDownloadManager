package com.sanepo.download.model

enum class DownloadCategory(val label: String, val subFolder: String) {
    VIDEO("Video", "Video"),
    MUSIC("Musik", "Musik"),
    DOCUMENT("Dokumen", "Dokumen"),
    PROGRAM("APK & Program", "Program"),
    ARCHIVE("Arsip", "Arsip"),
    OTHER("Lainnya", "Lainnya")
}

enum class DownloadStatus(val label: String) {
    PROBING("Memeriksa tautan..."),
    QUEUED("Dalam Antrean"),
    DOWNLOADING("Mengunduh"),
    ASSEMBLING("Menyelesaikan..."),
    PAUSED("Dijeda"),
    PAUSED_WAITING_WIFI("Menunggu Wi-Fi"),
    PAUSED_WAITING_NETWORK("Menunggu Sinyal Pulih"),
    PAUSED_LOW_BATTERY("Menunggu Daya / Baterai"),
    SCHEDULED("Terjadwal"),
    COMPLETED("Selesai"),
    FAILED("Gagal / Link Kedaluwarsa")
}

enum class DownloadSortMode(val label: String) {
    NEWEST("Terbaru"),
    NAME_ASC("Nama A-Z"),
    SIZE_DESC("Terbesar"),
    PROGRESS_DESC("Progres")
}

data class SegmentState(
    val index: Int,
    val startByte: Long,
    val endByte: Long,
    val downloadedBytes: Long = 0L,
    val active: Boolean = false
) {
    fun lengthBytes(): Long = if (endByte >= startByte) (endByte - startByte + 1L) else 0L

    fun remainingBytes(): Long = (lengthBytes() - downloadedBytes).coerceAtLeast(0L)

    fun progressFraction(): Float {
        val len = lengthBytes()
        if (len <= 0L) return 0f
        return (downloadedBytes.toFloat() / len.toFloat()).coerceIn(0f, 1f)
    }
}

data class DownloadTask(
    val id: String,
    val url: String,
    val referer: String? = null,
    val cookieHeader: String? = null,
    val userAgent: String? = null,
    val fileName: String,
    val mimeType: String = "application/octet-stream",
    val category: DownloadCategory = DownloadCategory.OTHER,
    val totalBytes: Long = -1L,
    val downloadedBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val etaSeconds: Long = -1L,
    val supportsResume: Boolean = false,
    val isHlsStream: Boolean = false,
    val useYtDlp: Boolean = false,
    val ytDlpFormatSelector: String? = null,
    val hlsCompletedChunks: Int = 0,
    val requestedConnections: Int = 8,
    val activeConnections: Int = 0,
    val priorityBoost: Long = 0L,
    val segments: List<SegmentState> = emptyList(),
    val status: DownloadStatus = DownloadStatus.QUEUED,
    val errorMessage: String? = null,
    val retryCount: Int = 0,
    val nextRetryAtMs: Long? = null,
    val scheduledAtMs: Long? = null,
    val partFilePath: String = "",
    val outputUriOrPath: String? = null,
    val sha256Hex: String? = null,
    val md5Hex: String? = null,
    val createdAtMs: Long = System.currentTimeMillis(),
    val completedAtMs: Long? = null
) {
    fun overallPercent(): Int {
        if (status == DownloadStatus.COMPLETED) return 100
        if (totalBytes <= 0L) return 0
        return ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
    }
}

data class GrabbedMediaItem(
    val url: String,
    val fileName: String,
    val mimeType: String,
    val contentLength: Long = -1L,
    val category: DownloadCategory,
    val isHls: Boolean = false,
    val sourceTag: String? = null,
    val referer: String? = null,
    val cookieHeader: String? = null,
    val userAgent: String? = null,
    val detectedAtMs: Long = System.currentTimeMillis()
)

data class PageLinkItem(
    val url: String,
    val fileName: String,
    val extension: String,
    val category: DownloadCategory,
    var selected: Boolean = true
)

data class ZipPreviewInfo(
    val totalEntries: Int,
    val totalUncompressedBytes: Long,
    val sampleEntries: List<String>
)

data class GlobalDmSettings(
    val defaultSegments: Int = 8,
    val maxConcurrentDownloads: Int = 2,
    val speedLimitKbps: Int = 0,
    val wifiOnly: Boolean = false,
    val clipboardMonitorEnabled: Boolean = false,
    val stopWhenQueueDone: Boolean = true,
    val scheduledStopMinutesOfDay: Int = -1,
    val dynamicSegmentSplit: Boolean = true,
    val batteryGuardEnabled: Boolean = true,
    val chargingOnly: Boolean = false,
    val desktopBrowserMode: Boolean = false,
    val popupBlockerEnabled: Boolean = true
)

data class ExtractedMediaStream(
    val label: String,
    val url: String,
    val fileName: String,
    val mimeType: String,
    val totalBytes: Long = -1L,
    val isHls: Boolean = false,
    val hasAudioTrack: Boolean = true,
    val userAgent: String? = null,
    val referer: String? = null,
    val useYtDlp: Boolean = false,
    val ytDlpFormatSelector: String? = null
)

data class UrlProbeResult(
    val resolvedUrl: String,
    val fileName: String,
    val mimeType: String,
    val category: DownloadCategory,
    val totalBytes: Long,
    val supportsResume: Boolean,
    val isHlsStream: Boolean,
    val hlsVariants: List<HlsVariant> = emptyList(),
    val isHtmlPage: Boolean = false,
    val socialPlatform: String? = null,
    val extractedStreams: List<ExtractedMediaStream> = emptyList(),
    val requiresBrowserFallback: Boolean = false,
    val extractionNote: String? = null
)

data class HlsVariant(
    val label: String,
    val bandwidthBps: Long,
    val resolution: String,
    val url: String
)
