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

    private val VIDEO_EXTS = setOf(
        "mp4", "mkv", "webm", "avi", "mov", "flv", "ts", "3gp", "m4v",
        "wmv", "mpg", "mpeg", "ogv", "rmvb", "vob", "m2ts", "mts"
    )
    private val MUSIC_EXTS = setOf(
        "mp3", "m4a", "aac", "ogg", "flac", "wav", "opus",
        "wma", "mid", "midi", "amr", "alac", "aiff"
    )
    private val DOC_EXTS = setOf(
        "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "rtf",
        "csv", "tsv", "epub", "mobi", "azw3", "djvu", "cbz", "cbr",
        "md", "odt", "ods", "odp"
    )
    private val PROG_EXTS = setOf(
        "apk", "apks", "xapk", "apkm", "exe", "msi", "deb", "rpm",
        "dmg", "pkg", "appimage", "iso", "img", "bin", "obb", "jar", "sh", "bat"
    )
    private val ARCHIVE_EXTS = setOf(
        "zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "tbz2",
        "xz", "txz", "zst", "lz4", "lzma", "cab", "ace", "arj", "lzh"
    )
    private val EXTRA_DOWNLOADABLE_EXTS = setOf(
        "torrent", "ovpn", "srt", "ass", "vtt", "sub",
        "psd", "ai", "eps", "dwg", "dxf", "stl", "obj", "fbx", "blend",
        "rom", "gba", "nds", "nes", "sfc", "cso", "nsp", "xci",
        "pak", "dat", "db", "sqlite", "sql", "bak", "conf", "ini",
        "yaml", "yml", "json", "xml", "unitypackage", "mcworld", "mcpack", "m3u8", "mpd"
    )

    private val NON_DOWNLOAD_ASSET_EXTS = setOf(
        "html", "htm", "xhtml", "shtml", "php", "asp", "aspx", "jsp", "jspx", "cgi",
        "do", "action", "css", "scss", "js", "mjs", "cjs", "jsx", "tsx", "map",
        "png", "jpg", "jpeg", "gif", "webp", "bmp", "ico", "svg", "avif", "heic",
        "woff", "woff2", "ttf", "otf", "eot", "wasm", "m4s", "cmfv", "cmfa"
    )

    private val COMMON_HOST_TLDS = setOf(
        "com", "net", "org", "id", "co", "io", "ai", "app", "dev", "tv",
        "ly", "me", "gg", "cc", "xyz", "top", "info", "biz", "edu", "gov"
    )

    private val MIME_EXT_MAP = mapOf(
        "video/mp4" to "mp4",
        "video/webm" to "webm",
        "video/x-matroska" to "mkv",
        "video/quicktime" to "mov",
        "video/x-flv" to "flv",
        "video/3gpp" to "3gp",
        "application/vnd.apple.mpegurl" to "mp4",
        "application/x-mpegurl" to "mp4",
        "audio/mpeg" to "mp3",
        "audio/mp4" to "m4a",
        "audio/aac" to "aac",
        "audio/ogg" to "ogg",
        "audio/flac" to "flac",
        "audio/wav" to "wav",
        "audio/webm" to "webm",
        "application/pdf" to "pdf",
        "application/vnd.android.package-archive" to "apk",
        "application/zip" to "zip",
        "application/x-zip-compressed" to "zip",
        "application/x-rar-compressed" to "rar",
        "application/vnd.rar" to "rar",
        "application/x-7z-compressed" to "7z",
        "application/x-tar" to "tar",
        "application/gzip" to "gz",
        "application/x-bzip2" to "bz2",
        "application/x-xz" to "xz",
        "application/x-iso9660-image" to "iso",
        "application/x-bittorrent" to "torrent",
        "application/msword" to "doc",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document" to "docx",
        "application/vnd.ms-excel" to "xls",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" to "xlsx",
        "application/vnd.ms-powerpoint" to "ppt",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation" to "pptx"
    )

    fun isHttpUrl(raw: String?): Boolean {
        if (raw.isNullOrBlank()) return false
        val trimmed = raw.trim().lowercase(Locale.ROOT)
        return trimmed.startsWith("http://") || trimmed.startsWith("https://")
    }

    fun hasDirectBinaryOrArchiveExtension(rawUrl: String): Boolean {
        val ext = extractUrlPathExtension(rawUrl)
        return ext in DOC_EXTS || ext in PROG_EXTS || ext in ARCHIVE_EXTS || ext == "torrent"
    }

    fun hasDirectAudioOrVideoExtension(rawUrl: String): Boolean {
        val ext = extractUrlPathExtension(rawUrl)
        return ext in MUSIC_EXTS || ext in VIDEO_EXTS
    }

    /** Converts common cloud/repo viewer URLs (Google Drive, Dropbox, GitHub blob) into direct download endpoints. */
    fun normalizeDirectFileHostingUrl(rawUrl: String): String {
        val clean = rawUrl.trim()
        if (!isHttpUrl(clean)) return clean
        return try {
            val u = URL(clean)
            val host = u.host.lowercase(Locale.ROOT)
            when {
                host == "drive.google.com" -> {
                    val fileMatch = Regex("""/file/d/([A-Za-z0-9_-]+)""").find(u.path.orEmpty())
                    val queryId = u.query.orEmpty().split('&')
                        .firstOrNull { it.startsWith("id=") }
                        ?.substring(3)
                        ?.takeIf { it.isNotBlank() }
                    val fileId = fileMatch?.groupValues?.get(1) ?: queryId
                    if (!fileId.isNullOrBlank()) {
                        "https://drive.usercontent.google.com/download?id=$fileId&export=download&confirm=t"
                    } else clean
                }
                host == "dropbox.com" || host.endsWith(".dropbox.com") -> {
                    when {
                        clean.contains("dl=0") -> clean.replace("dl=0", "dl=1")
                        clean.contains("dl=1") -> clean
                        clean.contains('?') -> "$clean&dl=1"
                        else -> "$clean?dl=1"
                    }
                }
                host == "github.com" && u.path.orEmpty().contains("/blob/") -> {
                    val rawPath = u.path.replaceFirst("/blob/", "/")
                    "https://raw.githubusercontent.com$rawPath"
                }
                else -> clean
            }
        } catch (_: Throwable) {
            clean
        }
    }

    /** Extracts a human-readable root cause from nested exceptions instead of opaque class names. */
    fun describeErrorChain(t: Throwable, maxLen: Int = 180): String {
        var cur: Throwable? = t
        val messages = mutableListOf<String>()
        var depth = 0
        while (cur != null && depth < 6) {
            val m = cur.message?.trim().orEmpty()
            if (m.isNotEmpty() && !messages.contains(m)) {
                messages.add(m)
            }
            cur = cur.cause
            depth++
        }
        val combined = if (messages.isNotEmpty()) messages.last() else t.javaClass.simpleName
        return if (combined.length > maxLen) combined.take(maxLen - 3) + "..." else combined
    }

    fun isHlsUrlOrMime(url: String, mimeType: String?): Boolean {
        val cleanPath = url.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        val mime = mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return cleanPath.endsWith(".m3u8") ||
            url.lowercase(Locale.ROOT).contains(".m3u8?") ||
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

    fun extractUrlPathExtension(rawUrl: String): String {
        return try {
            val path = URL(rawUrl).path.orEmpty().trimEnd('/')
            val last = decodeUrlSafely(path.substringAfterLast('/', "")).lowercase(Locale.ROOT)
            val dotIdx = last.lastIndexOf('.')
            if (dotIdx <= 0 || dotIdx >= last.length - 1) return ""
            val ext = last.substring(dotIdx + 1)
            if (ext.length in 1..12 && ext.all { it.isLetterOrDigit() }) ext else ""
        } catch (_: Throwable) {
            ""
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
            mime.contains("android.package") || mime.contains("x-msdownload") || mime.contains("iso9660") -> DownloadCategory.PROGRAM
            mime.contains("zip") || mime.contains("rar") || mime.contains("7z") || mime.contains("tar") || mime.contains("gzip") -> DownloadCategory.ARCHIVE
            mime.contains("pdf") || mime.startsWith("text/") || mime.contains("document") || mime.contains("sheet") -> DownloadCategory.DOCUMENT
            else -> DownloadCategory.OTHER
        }
    }

    fun isDownloadableDocumentOrMediaUrl(rawUrl: String, allowAnyBinaryExtension: Boolean = false): Boolean {
        val ext = extractUrlPathExtension(rawUrl)
        if (ext.isNotEmpty()) {
            if (NON_DOWNLOAD_ASSET_EXTS.contains(ext)) return false
            if (VIDEO_EXTS.contains(ext) ||
                MUSIC_EXTS.contains(ext) ||
                DOC_EXTS.contains(ext) ||
                PROG_EXTS.contains(ext) ||
                ARCHIVE_EXTS.contains(ext) ||
                EXTRA_DOWNLOADABLE_EXTS.contains(ext)
            ) {
                return true
            }
            if (allowAnyBinaryExtension && ext.length in 1..12 && !COMMON_HOST_TLDS.contains(ext)) {
                return true
            }
        }

        // Also match dynamic query strings with explicit media/download parameters (TikTok/YouTube/CDNs without path extension)
        val query = rawUrl.substringAfter('?', "").substringBefore('#').lowercase(Locale.ROOT)
        if (query.isNotEmpty()) {
            val mimeMatch = Regex("""(?:^|&)(?:mime|mime_type|content_type)=([^&]+)""").find(query)?.groupValues?.get(1)
            if (mimeMatch != null) {
                val decodedMime = decodeUrlSafely(mimeMatch).lowercase(Locale.ROOT)
                if (decodedMime.startsWith("video/") ||
                    decodedMime.startsWith("video_") ||
                    decodedMime.startsWith("audio/") ||
                    decodedMime.startsWith("audio_") ||
                    decodedMime.contains("zip") ||
                    decodedMime.contains("pdf") ||
                    decodedMime.contains("android.package") ||
                    decodedMime.contains("mpegurl")
                ) {
                    return true
                }
            }
            if (query.contains("response-content-disposition=attachment") ||
                Regex("""(?:^|&)(?:file|filename|dl)=[^&]+\.(?:zip|rar|7z|apk|xapk|pdf|mp4|mkv|mp3|iso|exe|tar|gz|bin)\b""").containsMatchIn(query)
            ) {
                return true
            }
        }
        return false
    }

    fun inferExtensionFromUrlOrQuery(rawUrl: String, mimeType: String?): String? {
        val pathExt = extractUrlPathExtension(rawUrl)
        if (pathExt.isNotEmpty() && !NON_DOWNLOAD_ASSET_EXTS.contains(pathExt) && pathExt != "m3u8") {
            return pathExt
        }
        val query = rawUrl.substringAfter('?', "").substringBefore('#').lowercase(Locale.ROOT)
        if (query.isNotEmpty()) {
            val mimeParam = Regex("""(?:^|&)(?:mime|mime_type|content_type)=([^&]+)""").find(query)?.groupValues?.get(1)
            if (mimeParam != null) {
                val m = decodeUrlSafely(mimeParam).lowercase(Locale.ROOT).replace('_', '/')
                MIME_EXT_MAP[m]?.let { return it }
                if (m.startsWith("video/")) return "mp4"
                if (m.startsWith("audio/")) return "m4a"
            }
        }
        val cleanMime = mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
        if (!cleanMime.isNullOrEmpty()) {
            MIME_EXT_MAP[cleanMime]?.let { return it }
            if (cleanMime.startsWith("video/")) return "mp4"
            if (cleanMime.startsWith("audio/")) return "m4a"
        }
        return null
    }

    fun resolveFileName(
        url: String,
        contentDisposition: String?,
        mimeType: String?,
        isHls: Boolean = false
    ): String {
        val fromHeader = extractFilenameFromContentDisposition(contentDisposition)
        val fromQuery = extractFilenameFromQueryParams(url)
        val fromUrl = extractFilenameFromUrl(url)
        var candidate = (fromHeader ?: fromQuery ?: fromUrl).ifBlank { "unduhan_${System.currentTimeMillis() % 100000}" }
        candidate = sanitizeFileName(candidate)

        if (isHls) {
            val base = candidate.substringBeforeLast('.', candidate).ifBlank { "video_stream" }
            val ext = candidate.substringAfterLast('.', "").lowercase(Locale.ROOT)
            candidate = if (ext == "m3u8" || ext.isEmpty() || ext.length > 5) "$base.mp4" else candidate
        } else if (!candidate.contains('.') || candidate.substringAfterLast('.').length > 8) {
            val inferred = inferExtensionFromUrlOrQuery(url, mimeType)
            if (inferred != null) {
                candidate = "$candidate.$inferred"
            }
        }
        return candidate
    }

    fun extractFilenameFromQueryParams(rawUrl: String): String? {
        val query = rawUrl.substringAfter('?', "").substringBefore('#')
        if (query.isBlank()) return null
        val keys = listOf("title=", "filename=", "file=", "response-content-disposition=")
        for (part in query.split('&')) {
            val lower = part.lowercase(Locale.ROOT)
            for (k in keys) {
                if (lower.startsWith(k)) {
                    val v = decodeUrlSafely(part.substring(k.length)).trim()
                    if (k == "response-content-disposition=") {
                        val parsedCd = extractFilenameFromContentDisposition(v)
                        if (!parsedCd.isNullOrBlank()) return parsedCd
                    } else if (v.isNotBlank() && v.length <= 120 && !v.contains('/')) {
                        return v
                    }
                }
            }
        }
        return null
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
            if (last.isNotBlank() && last != "videoplayback") {
                decodeUrlSafely(last)
            } else {
                val hostClean = parsed.host.orEmpty().replace('.', '_')
                "video_$hostClean"
            }
        } catch (_: Throwable) {
            "unduhan_${System.currentTimeMillis() % 100000}"
        }
    }

    fun decodeUrlSafely(raw: String): String {
        return try {
            URLDecoder.decode(raw, "UTF-8")
        } catch (_: Throwable) {
            raw
        }
    }

    fun sanitizeFileName(raw: String): String {
        val cleaned = raw.trim()
            .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl};#%]+"), "_")
            .replace(Regex("\\s+"), " ")
            .trim('.', ' ')
        if (cleaned.isBlank()) return "unduhan.bin"
        if (cleaned.length <= 110) return cleaned
        val ext = cleaned.substringAfterLast('.', "")
        return if (ext.isNotEmpty() && ext.length <= 12 && ext != cleaned) {
            val maxBase = (110 - ext.length - 1).coerceAtLeast(16)
            cleaned.substringBeforeLast('.').take(maxBase).trimEnd('.', ' ') + "." + ext
        } else {
            cleaned.take(110)
        }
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
