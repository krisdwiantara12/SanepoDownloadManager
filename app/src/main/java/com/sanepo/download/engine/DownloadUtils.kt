package com.sanepo.download.engine

import com.sanepo.download.model.DownloadCategory
import com.sanepo.download.model.DownloadStatus
import com.sanepo.download.model.DownloadTask
import com.sanepo.download.model.SegmentState
import java.net.URL
import java.net.URLDecoder
import java.util.Locale
import java.util.regex.Pattern

object DownloadUtils {

    private val VIDEO_EXTS = setOf("mp4", "mkv", "webm", "avi", "mov", "flv", "ts", "3gp", "m4v")
    private val MUSIC_EXTS = setOf("mp3", "m4a", "aac", "ogg", "flac", "wav", "opus")
    private val DOC_EXTS = setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "csv", "epub")
    private val PROG_EXTS = setOf("apk", "apks", "xapk", "exe", "msi", "deb", "dmg", "appimage", "iso")
    private val ARCHIVE_EXTS = setOf("zip", "rar", "7z", "tar", "gz", "bz2", "xz")

    private val MIME_EXT_MAP = mapOf(
        "video/mp4" to "mp4",
        "video/webm" to "webm",
        "video/x-matroska" to "mkv",
        "application/vnd.apple.mpegurl" to "mp4",
        "application/x-mpegurl" to "mp4",
        "audio/mpeg" to "mp3",
        "audio/mp4" to "m4a",
        "audio/ogg" to "ogg",
        "audio/flac" to "flac",
        "application/pdf" to "pdf",
        "application/vnd.android.package-archive" to "apk",
        "application/zip" to "zip",
        "application/x-rar-compressed" to "rar",
        "application/x-7z-compressed" to "7z"
    )

    fun isHttpUrl(raw: String?): Boolean {
        if (raw.isNullOrBlank()) return false
        val trimmed = raw.trim().lowercase(Locale.ROOT)
        return trimmed.startsWith("http://") || trimmed.startsWith("https://")
    }

    fun isHlsUrlOrMime(url: String, mimeType: String?): Boolean {
        val cleanPath = url.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        val mime = mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return cleanPath.endsWith(".m3u8") ||
            mime == "application/vnd.apple.mpegurl" ||
            mime == "application/x-mpegurl"
    }

    /** Protects origin session cookies from leaking to unrelated third-party CDNs across HTTP redirects. */
    fun isSameOrSubdomain(originUrl: String, targetUrl: String): Boolean {
        return try {
            val h1 = URL(originUrl).host.lowercase(Locale.ROOT).trimEnd('.')
            val h2 = URL(targetUrl).host.lowercase(Locale.ROOT).trimEnd('.')
            if (h1.isEmpty() || h2.isEmpty()) return false
            if (h1 == h2) return true
            if (h2.endsWith(".$h1") || h1.endsWith(".$h2")) return true
            val parts1 = h1.split('.')
            val parts2 = h2.split('.')
            if (parts1.size >= 2 && parts2.size >= 2) {
                val root1 = parts1.takeLast(2).joinToString(".")
                val root2 = parts2.takeLast(2).joinToString(".")
                val multiPartTlds = setOf("co.id", "ac.id", "go.id", "or.id", "co.uk", "com.au", "co.jp")
                if (root1 == root2 && !multiPartTlds.contains(root1)) {
                    return true
                }
                if (parts1.size >= 3 && parts2.size >= 3 && multiPartTlds.contains(root1)) {
                    return parts1.takeLast(3) == parts2.takeLast(3)
                }
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    fun classifyCategory(fileName: String, mimeType: String? = null): DownloadCategory {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        when {
            VIDEO_EXTS.contains(ext) -> return DownloadCategory.VIDEO
            MUSIC_EXTS.contains(ext) -> return DownloadCategory.MUSIC
            DOC_EXTS.contains(ext) -> return DownloadCategory.DOCUMENT
            PROG_EXTS.contains(ext) -> return DownloadCategory.PROGRAM
            ARCHIVE_EXTS.contains(ext) -> return DownloadCategory.ARCHIVE
        }
        val mime = mimeType?.lowercase(Locale.ROOT).orEmpty()
        return when {
            mime.startsWith("video/") || mime.contains("mpegurl") -> DownloadCategory.VIDEO
            mime.startsWith("audio/") -> DownloadCategory.MUSIC
            mime.contains("android.package") -> DownloadCategory.PROGRAM
            mime.contains("zip") || mime.contains("rar") || mime.contains("7z") || mime.contains("tar") -> DownloadCategory.ARCHIVE
            mime.contains("pdf") || mime.startsWith("text/") || mime.contains("document") || mime.contains("sheet") -> DownloadCategory.DOCUMENT
            else -> DownloadCategory.OTHER
        }
    }

    fun isDownloadableDocumentOrMediaUrl(rawUrl: String): Boolean {
        val cleanPath = rawUrl.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        val ext = cleanPath.substringAfterLast('.', "")
        if (ext.isEmpty() || ext.length > 8) return false
        return VIDEO_EXTS.contains(ext) ||
            MUSIC_EXTS.contains(ext) ||
            DOC_EXTS.contains(ext) ||
            PROG_EXTS.contains(ext) ||
            ARCHIVE_EXTS.contains(ext) ||
            ext == "m3u8"
    }

    fun resolveFileName(
        url: String,
        contentDisposition: String?,
        mimeType: String?,
        isHls: Boolean = false
    ): String {
        val fromHeader = extractFilenameFromContentDisposition(contentDisposition)
        val fromUrl = extractFilenameFromUrl(url)
        var candidate = (fromHeader ?: fromUrl).ifBlank { "unduhan_${System.currentTimeMillis() % 100000}" }
        candidate = sanitizeFileName(candidate)

        if (isHls) {
            val base = candidate.substringBeforeLast('.', candidate).ifBlank { "video_stream" }
            val ext = candidate.substringAfterLast('.', "").lowercase(Locale.ROOT)
            candidate = if (ext == "m3u8" || ext.isEmpty() || ext.length > 5) "$base.mp4" else candidate
        } else if (!candidate.contains('.') || candidate.substringAfterLast('.').length > 6) {
            val mimeClean = mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
            val ext = MIME_EXT_MAP[mimeClean]
            if (ext != null) {
                candidate = "$candidate.$ext"
            }
        }
        return candidate
    }

    fun extractFilenameFromContentDisposition(header: String?): String? {
        if (header.isNullOrBlank()) return null
        val extRegex = Pattern.compile("""filename\*\s*=\s*(?:[A-Za-z0-9_\-]+'')?([^;\r\n]+)""", Pattern.CASE_INSENSITIVE)
        val extMatcher = extRegex.matcher(header)
        if (extMatcher.find()) {
            val raw = extMatcher.group(1)?.trim()?.trim('"')
            if (!raw.isNullOrBlank()) {
                return decodeUrlSafely(raw)
            }
        }
        val basicRegex = Pattern.compile("""filename\s*=\s*"([^"]+)"|filename\s*=\s*([^;\r\n]+)""", Pattern.CASE_INSENSITIVE)
        val basicMatcher = basicRegex.matcher(header)
        if (basicMatcher.find()) {
            val raw = (basicMatcher.group(1) ?: basicMatcher.group(2))?.trim()?.trim('"')
            if (!raw.isNullOrBlank()) {
                return decodeUrlSafely(raw)
            }
        }
        return null
    }

    private fun extractFilenameFromUrl(rawUrl: String): String {
        return try {
            val parsed = URL(rawUrl)
            val path = parsed.path.orEmpty().trimEnd('/')
            val last = path.substringAfterLast('/', "")
            if (last.isNotBlank()) decodeUrlSafely(last) else "file_${parsed.host.orEmpty().replace('.', '_')}"
        } catch (_: Throwable) {
            "unduhan_${System.currentTimeMillis() % 100000}"
        }
    }

    private fun decodeUrlSafely(raw: String): String {
        return try {
            URLDecoder.decode(raw, "UTF-8")
        } catch (_: Throwable) {
            raw
        }
    }

    fun sanitizeFileName(raw: String): String {
        val cleaned = raw.trim()
            .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_")
            .replace(Regex("\\s+"), " ")
        return cleaned.take(140).ifBlank { "unduhan.bin" }
    }

    fun planSegments(totalBytes: Long, requestedConnections: Int, minChunkSize: Long = 262_144L): List<SegmentState> {
        if (totalBytes <= 0L) {
            return emptyList()
        }
        val maxUseful = maxOf(1, (totalBytes / minChunkSize).toInt())
        val count = requestedConnections.coerceIn(1, 16).coerceAtMost(maxUseful)
        if (count <= 1) {
            return listOf(SegmentState(index = 0, startByte = 0L, endByte = totalBytes - 1L, downloadedBytes = 0L))
        }
        val chunkLen = totalBytes / count
        val out = ArrayList<SegmentState>(count)
        var cursor = 0L
        for (i in 0 until count) {
            val end = if (i == count - 1) totalBytes - 1L else (cursor + chunkLen - 1L)
            out.add(SegmentState(index = i, startByte = cursor, endByte = end, downloadedBytes = 0L))
            cursor = end + 1L
        }
        return out
    }

    /**
     * Computes PC-IDM style dynamic work-stealing split for the largest remaining segment.
     * Returns (victimIndex, Pair(updatedVictimSegment, stolenTailSegment)) or null if none qualifies.
     */
    fun computeDynamicSegmentSplit(
        segments: List<SegmentState>,
        minRemainingToSplit: Long = 2L * 1024 * 1024,
        maxSegments: Int = 16
    ): Pair<Int, Pair<SegmentState, SegmentState>>? {
        if (segments.size >= maxSegments || segments.isEmpty()) return null
        var bestIdx = -1
        var bestRemaining = 0L
        for (i in segments.indices) {
            val rem = segments[i].remainingBytes()
            if (rem >= minRemainingToSplit && rem > bestRemaining) {
                bestRemaining = rem
                bestIdx = i
            }
        }
        if (bestIdx < 0) return null
        val victim = segments[bestIdx]
        val currentCursor = victim.startByte + victim.downloadedBytes
        val keepHalf = bestRemaining / 2L
        val newVictimEnd = currentCursor + keepHalf - 1L
        val stolenStart = newVictimEnd + 1L
        if (newVictimEnd < currentCursor || stolenStart > victim.endByte) return null

        val shrunkVictim = victim.copy(endByte = newVictimEnd)
        val newTail = SegmentState(
            index = segments.size,
            startByte = stolenStart,
            endByte = victim.endByte,
            downloadedBytes = 0L,
            active = true
        )
        return bestIdx to (shrunkVictim to newTail)
    }

    /** Expands wildcard numeric ranges like `https://host/part-[01..05].zip` or splits pasted lines into valid HTTP URLs. */
    fun expandBatchUrls(input: String, maxUrls: Int = 100): List<String> {
        val out = linkedSetOf<String>()
        val lines = input.split('\n', '\r')
        val rangeRegex = Regex("""\[(\d+)\.\.(\d+)]""")
        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            if (!isHttpUrl(line)) continue
            val m = rangeRegex.find(line)
            if (m != null) {
                val startStr = m.groupValues[1]
                val endStr = m.groupValues[2]
                val startNum = startStr.toIntOrNull()
                val endNum = endStr.toIntOrNull()
                if (startNum != null && endNum != null && endNum >= startNum && (endNum - startNum) <= maxUrls) {
                    val padLen = startStr.length
                    for (n in startNum..endNum) {
                        val numStr = n.toString().padStart(padLen, '0')
                        val expanded = line.replaceRange(m.range, numStr)
                        out.add(expanded)
                        if (out.size >= maxUrls) return out.toList()
                    }
                    continue
                }
            }
            out.add(line)
            if (out.size >= maxUrls) break
        }
        return out.toList()
    }

    fun formatUrlExportList(tasks: List<DownloadTask>, onlyIncomplete: Boolean = false): String {
        val filtered = if (onlyIncomplete) {
            tasks.filter { it.status != DownloadStatus.COMPLETED }
        } else {
            tasks
        }
        return buildString {
            appendLine("# Daftar Tautan Sanepo Download Manager")
            for (t in filtered) {
                appendLine(t.url)
            }
        }.trimEnd()
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 0L) return "Ukuran belum diketahui"
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return "%.1f KB".format(Locale.US, kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return "%.2f MB".format(Locale.US, mb)
        val gb = mb / 1024.0
        return "%.2f GB".format(Locale.US, gb)
    }

    fun formatSpeed(bytesPerSec: Long): String {
        if (bytesPerSec <= 0L) return "0 KB/s"
        val kb = bytesPerSec / 1024.0
        return if (kb < 1024.0) {
            "${kb.toInt()} KB/s"
        } else {
            "%.2f MB/s".format(Locale.US, kb / 1024.0)
        }
    }

    fun formatEta(seconds: Long): String {
        if (seconds < 0L) return "-"
        if (seconds < 60L) return "${seconds} dtk"
        val mins = seconds / 60L
        val secs = seconds % 60L
        if (mins < 60L) return "${mins}m ${secs}d"
        val hrs = mins / 60L
        val remMins = mins % 60L
        return "${hrs}j ${remMins}m"
    }
}
