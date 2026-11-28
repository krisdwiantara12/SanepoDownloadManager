package com.sanepo.download.engine

import android.content.Context
import android.webkit.CookieManager
import com.sanepo.download.model.DownloadCategory
import com.sanepo.download.model.ExtractedMediaStream
import com.sanepo.download.model.UrlProbeResult
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import com.yausername.youtubedl_android.mapper.VideoFormat
import com.yausername.youtubedl_android.mapper.VideoInfo
import java.io.File
import java.net.URL
import java.util.Locale
import kotlin.math.roundToLong

data class YtDlpUpdateResult(
    val updated: Boolean,
    val alreadyLatest: Boolean,
    val versionLabel: String
)

data class YtDlpLineMetrics(
    val percent: Float,
    val totalBytes: Long,
    val downloadedBytes: Long,
    val speedBytesPerSec: Long,
    val etaSeconds: Long,
    val isMergingPhase: Boolean
)

/**
 * Native yt-dlp + QuickJS (libqjs.so) + FFmpeg runtime bridge backed by io.github.junkfood02.youtubedl-android.
 * Thread-safe, lazy-initialized without background polling to preserve Zero-Idle-Drain battery behavior.
 */
object YtDlpEngine {

    const val SELECTOR_BEST_MP4 = "bv*+ba/b"
    const val SELECTOR_AUDIO_MP3 = "AUDIO_MP3"
    const val SELECTOR_AUDIO_M4A = "ba[ext=m4a]/ba/b"

    private val initLock = Any()

    @Volatile
    private var initialized = false

    private val YTDLP_PRIORITY_DOMAINS = setOf(
        "youtube.com", "youtu.be", "youtube-nocookie.com",
        "tiktok.com", "instagram.com", "facebook.com", "fb.watch", "fb.com",
        "threads.net", "threads.com", "twitter.com", "x.com",
        "reddit.com", "redd.it", "vimeo.com", "dailymotion.com", "dai.ly",
        "bilibili.com", "b23.tv", "soundcloud.com", "twitch.tv",
        "snackvideo.com", "kwai.com", "pinterest.com", "pin.it"
    )

    private val SIZE_LINE_REGEX = Regex(
        """\[download\]\s+(\d+(?:\.\d+)?)%\s+of\s+~?\s*([\d.]+)(B|KiB|MiB|GiB|KB|MB|GB)(?:\s+at\s+([\d.]+)(B|KiB|MiB|GiB|KB|MB|GB)/s)?(?:\s+ETA\s+(\d{1,2}:)?(\d{1,2}):(\d{2}))?""",
        RegexOption.IGNORE_CASE
    )

    fun ensureInitialized(context: Context) {
        if (initialized) return
        synchronized(initLock) {
            if (initialized) return
            val appCtx = context.applicationContext
            YoutubeDL.getInstance().init(appCtx)
            FFmpeg.getInstance().init(appCtx)
            initialized = true
        }
    }

    fun getInstalledVersion(context: Context): String {
        return try {
            ensureInitialized(context)
            YoutubeDL.getInstance().version(context.applicationContext).orEmpty().ifBlank { "Siap" }
        } catch (_: Throwable) {
            "Belum siap"
        }
    }

    fun updateCore(context: Context, useNightly: Boolean = true): YtDlpUpdateResult {
        ensureInitialized(context)
        val appCtx = context.applicationContext
        val channel = if (useNightly) {
            YoutubeDL.UpdateChannel._NIGHTLY
        } else {
            YoutubeDL.UpdateChannel._STABLE
        }
        val status = YoutubeDL.getInstance().updateYoutubeDL(appCtx, channel)
        val ver = YoutubeDL.getInstance().version(appCtx).orEmpty().ifBlank { "Terbaru" }
        return YtDlpUpdateResult(
            updated = (status == YoutubeDL.UpdateStatus.DONE),
            alreadyLatest = (status == YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE),
            versionLabel = ver
        )
    }

    fun shouldRouteDirectToYtDlp(rawUrl: String): Boolean {
        val clean = rawUrl.trim()
        if (!DownloadUtils.isHttpUrl(clean)) return false
        return try {
            val u = URL(clean)
            val host = u.host.lowercase(Locale.ROOT)
            if (DownloadUtils.hasDirectBinaryOrArchiveExtension(clean)) return false
            // Raw googlevideo chunk URLs captured in WebView stay on direct HTTP unless page URL is used
            if (host.contains("googlevideo.com")) return false
            YTDLP_PRIORITY_DOMAINS.any { domain -> host == domain || host.endsWith(".$domain") }
        } catch (_: Throwable) {
            false
        }
    }

    fun buildFormatSelectorForMaxHeight(maxHeight: Int): String {
        return "bv*[height<=$maxHeight]+ba/b[height<=$maxHeight]/bv*+ba/b"
    }

    fun probeUrlWithYtDlp(
        context: Context,
        rawUrl: String,
        referer: String? = null,
        cookieHeader: String? = null,
        userAgent: String? = null
    ): UrlProbeResult {
        ensureInitialized(context)
        val cleanUrl = HttpConnectionHelper.normalizeRequestUrl(rawUrl)
        val cookieFile = prepareTempCookieFile(context, "probe_${System.nanoTime()}", cleanUrl, referer, cookieHeader)
        try {
            val req = YoutubeDLRequest(cleanUrl).apply {
                addOption("--no-playlist")
                addOption("--no-mtime")
                if (cookieFile != null) {
                    addOption("--cookies", cookieFile.absolutePath)
                }
                if (!referer.isNullOrBlank() && referer != cleanUrl) {
                    addOption("--referer", referer)
                }
                if (!userAgent.isNullOrBlank() && !shouldLetYtDlpChooseUserAgent(cleanUrl)) {
                    addOption("--user-agent", userAgent)
                }
            }
            val info = YoutubeDL.getInstance().getInfo(req)
            val rawTitle = info.title.orEmpty().ifBlank { info.fulltitle.orEmpty() }
            val safeTitle = DownloadUtils.sanitizeFileName(
                rawTitle.ifBlank { SocialMediaExtractor.detectSocialPlatformName(cleanUrl) ?: "video_media" }
            ).take(85)
            val platform = SocialMediaExtractor.detectSocialPlatformName(cleanUrl)
                ?: info.extractorKey?.takeIf { it.isNotBlank() }
                ?: "yt-dlp"

            val streams = buildExtractedOptionsFromVideoInfo(
                info = info,
                safeTitle = safeTitle,
                pageUrl = cleanUrl
            )
            val best = streams.firstOrNull()
                ?: ExtractedMediaStream(
                    label = "$platform · Kualitas Terbaik (FFmpeg)",
                    url = cleanUrl,
                    fileName = "$safeTitle.mp4",
                    mimeType = "video/mp4",
                    totalBytes = estimateInfoSizeBytes(info),
                    isHls = false,
                    hasAudioTrack = true,
                    referer = cleanUrl,
                    useYtDlp = true,
                    ytDlpFormatSelector = SELECTOR_BEST_MP4
                )

            return UrlProbeResult(
                resolvedUrl = cleanUrl,
                fileName = best.fileName,
                mimeType = best.mimeType,
                category = DownloadUtils.classifyCategory(best.fileName, best.mimeType),
                totalBytes = best.totalBytes,
                supportsResume = true,
                isHlsStream = false,
                isHtmlPage = true,
                socialPlatform = platform,
                extractedStreams = if (streams.isNotEmpty()) streams else listOf(best),
                requiresBrowserFallback = false,
                extractionNote = null
            )
        } finally {
            cookieFile?.delete()
        }
    }

    fun executeDownload(
        context: Context,
        taskId: String,
        url: String,
        referer: String?,
        cookieHeader: String?,
        userAgent: String?,
        formatSelector: String?,
        workDir: File,
        onProgress: (YtDlpLineMetrics) -> Unit
    ): File {
        ensureInitialized(context)
        if (!workDir.exists()) workDir.mkdirs()

        val cleanUrl = HttpConnectionHelper.normalizeRequestUrl(url)
        val cookieFile = prepareTempCookieFile(context, taskId, cleanUrl, referer, cookieHeader)
        try {
            val req = YoutubeDLRequest(cleanUrl).apply {
                addOption("-o", "${workDir.absolutePath}/output.%(ext)s")
                addOption("--no-playlist")
                addOption("--no-mtime")
                addOption("--continue")
                addOption("--newline")
                addOption("--retries", 5)
                addOption("--fragment-retries", 8)
                addOption("--concurrent-fragments", 4)
                if (cookieFile != null) {
                    addOption("--cookies", cookieFile.absolutePath)
                }
                if (!referer.isNullOrBlank() && referer != cleanUrl) {
                    addOption("--referer", referer)
                }
                if (!userAgent.isNullOrBlank() && !shouldLetYtDlpChooseUserAgent(cleanUrl)) {
                    addOption("--user-agent", userAgent)
                }

                when {
                    formatSelector == SELECTOR_AUDIO_MP3 -> {
                        addOption("-x")
                        addOption("--audio-format", "mp3")
                        addOption("--audio-quality", "0")
                        addOption("-f", "ba/b")
                    }
                    !formatSelector.isNullOrBlank() -> {
                        addOption("-f", formatSelector)
                        if (!formatSelector.startsWith("ba")) {
                            addOption("--merge-output-format", "mp4")
                        }
                    }
                    else -> {
                        addOption("-f", SELECTOR_BEST_MP4)
                        addOption("--merge-output-format", "mp4")
                    }
                }
            }

            YoutubeDL.getInstance().execute(req, processIdForTask(taskId)) { progress, etaSec, line ->
                val parsed = parseYtDlpProgressLine(line, progress, etaSec)
                onProgress(parsed)
            }

            return findCompletedOutputFile(workDir)
                ?: throw IllegalStateException("yt-dlp selesai tetapi berkas keluaran tidak ditemukan")
        } finally {
            cookieFile?.delete()
        }
    }

    fun destroyProcess(taskId: String) {
        if (!initialized) return
        runCatching {
            YoutubeDL.getInstance().destroyProcessById(processIdForTask(taskId))
        }
    }

    fun processIdForTask(taskId: String): String = "sanepo_ytdlp_$taskId"

    fun buildExtractedOptionsFromVideoInfo(
        info: VideoInfo,
        safeTitle: String,
        pageUrl: String
    ): List<ExtractedMediaStream> {
        val formats: List<VideoFormat> = info.formats.orEmpty()
        val bestAudioBytes = formats
            .filter { f -> !hasVideoCodec(f) && hasAudioCodec(f) }
            .maxOfOrNull { formatBytes(it) }
            ?: 0L

        val out = mutableListOf<ExtractedMediaStream>()
        val bestEstimated = estimateInfoSizeBytes(info).takeIf { it > 0L }
            ?: ((formats.filter { hasVideoCodec(it) }.maxOfOrNull { formatBytes(it) } ?: 0L) + bestAudioBytes).let {
                if (it > 0L) it else -1L
            }

        out.add(
            ExtractedMediaStream(
                label = "Kualitas Terbaik + Suara (Otomatis · MP4${sizeLabelSuffix(bestEstimated)})",
                url = pageUrl,
                fileName = "$safeTitle.mp4",
                mimeType = "video/mp4",
                totalBytes = bestEstimated,
                isHls = false,
                hasAudioTrack = true,
                referer = pageUrl,
                useYtDlp = true,
                ytDlpFormatSelector = SELECTOR_BEST_MP4
            )
        )

        val standardCaps = listOf(2160 to "4K 2160p", 1440 to "2K 1440p", 1080 to "1080p HD", 720 to "720p HD", 480 to "480p SD", 360 to "360p")
        val availableHeights = formats.filter { hasVideoCodec(it) && it.height > 0 }.map { it.height }.toSet()
        for ((cap, capLabel) in standardCaps) {
            val matching = formats.filter { hasVideoCodec(it) && it.height in (cap - 120)..cap }
            if (matching.isEmpty() && availableHeights.none { it <= cap }) continue
            if (matching.isEmpty()) continue
            val bestVideoAtCap = matching.maxOfOrNull { formatBytes(it) } ?: 0L
            val estSize = when {
                bestVideoAtCap > 0L && matching.all { !hasAudioCodec(it) } && bestAudioBytes > 0L -> bestVideoAtCap + bestAudioBytes
                bestVideoAtCap > 0L -> bestVideoAtCap
                else -> -1L
            }
            out.add(
                ExtractedMediaStream(
                    label = "$capLabel (Video+Suara · MP4${sizeLabelSuffix(estSize)})",
                    url = pageUrl,
                    fileName = "$safeTitle.mp4",
                    mimeType = "video/mp4",
                    totalBytes = estSize,
                    isHls = false,
                    hasAudioTrack = true,
                    referer = pageUrl,
                    useYtDlp = true,
                    ytDlpFormatSelector = buildFormatSelectorForMaxHeight(cap)
                )
            )
        }

        out.add(
            ExtractedMediaStream(
                label = "Audio Saja · MP3 (Konversi FFmpeg)",
                url = pageUrl,
                fileName = "$safeTitle.mp3",
                mimeType = "audio/mpeg",
                totalBytes = bestAudioBytes.takeIf { it > 0L } ?: -1L,
                isHls = false,
                hasAudioTrack = true,
                referer = pageUrl,
                useYtDlp = true,
                ytDlpFormatSelector = SELECTOR_AUDIO_MP3
            )
        )
        out.add(
            ExtractedMediaStream(
                label = "Audio Asli · M4A${sizeLabelSuffix(bestAudioBytes.takeIf { it > 0L } ?: -1L)}",
                url = pageUrl,
                fileName = "$safeTitle.m4a",
                mimeType = "audio/mp4",
                totalBytes = bestAudioBytes.takeIf { it > 0L } ?: -1L,
                isHls = false,
                hasAudioTrack = true,
                referer = pageUrl,
                useYtDlp = true,
                ytDlpFormatSelector = SELECTOR_AUDIO_M4A
            )
        )
        return out
    }

    fun parseYtDlpProgressLine(line: String, fallbackPercent: Float, fallbackEtaSec: Long): YtDlpLineMetrics {
        val clean = line.trim()
        val isMerging = clean.contains("[Merger]", ignoreCase = true) ||
            clean.contains("[ExtractAudio]", ignoreCase = true) ||
            clean.contains("Merging formats", ignoreCase = true) ||
            clean.contains("[ffmpeg]", ignoreCase = true)

        val m = SIZE_LINE_REGEX.find(clean)
        if (m != null) {
            val pct = m.groupValues[1].toFloatOrNull()?.coerceIn(0f, 100f) ?: fallbackPercent.coerceIn(0f, 100f)
            val totalVal = m.groupValues[2].toDoubleOrNull() ?: 0.0
            val totalUnit = m.groupValues[3]
            val totalBytes = parseSizeUnitToBytes(totalVal, totalUnit)
            val doneBytes = if (totalBytes > 0L) ((totalBytes * (pct / 100.0)).roundToLong()).coerceAtMost(totalBytes) else 0L

            val speedVal = m.groupValues[4].toDoubleOrNull() ?: 0.0
            val speedUnit = m.groupValues[5]
            val speedBps = if (speedVal > 0.0 && speedUnit.isNotEmpty()) parseSizeUnitToBytes(speedVal, speedUnit) else 0L

            val etaSec = if (m.groupValues[7].isNotEmpty() && m.groupValues[8].isNotEmpty()) {
                val hrs = m.groupValues[6].trimEnd(':').toLongOrNull() ?: 0L
                val mins = m.groupValues[7].toLongOrNull() ?: 0L
                val secs = m.groupValues[8].toLongOrNull() ?: 0L
                (hrs * 3600L) + (mins * 60L) + secs
            } else {
                fallbackEtaSec
            }

            return YtDlpLineMetrics(
                percent = pct,
                totalBytes = totalBytes,
                downloadedBytes = doneBytes,
                speedBytesPerSec = speedBps,
                etaSeconds = etaSec,
                isMergingPhase = isMerging
            )
        }

        return YtDlpLineMetrics(
            percent = if (fallbackPercent >= 0f) fallbackPercent.coerceIn(0f, 100f) else 0f,
            totalBytes = -1L,
            downloadedBytes = 0L,
            speedBytesPerSec = 0L,
            etaSeconds = fallbackEtaSec,
            isMergingPhase = isMerging
        )
    }

    /** Formats WebView `Cookie: a=b; c=d` headers into a Netscape HTTP Cookie File for yt-dlp `--cookies`. */
    fun buildNetscapeCookiesText(sources: List<Pair<String, String>>): String {
        val sb = StringBuilder("# Netscape HTTP Cookie File\n")
        val seen = LinkedHashMap<String, String>()
        for ((rawUrl, rawCookieHeader) in sources) {
            if (rawCookieHeader.isBlank()) continue
            val parsed = runCatching { URL(rawUrl) }.getOrNull() ?: continue
            val host = parsed.host.lowercase(Locale.ROOT).takeIf { it.isNotBlank() } ?: continue
            val domain = if (host.startsWith("www.")) host.substring(3) else ".$host"
            val secureFlag = if (parsed.protocol.equals("https", ignoreCase = true)) "TRUE" else "FALSE"

            for (part in rawCookieHeader.split(';')) {
                val trimmed = part.trim()
                val eqIdx = trimmed.indexOf('=')
                if (eqIdx <= 0) continue
                val name = trimmed.substring(0, eqIdx).trim().replace("\t", "").replace("\r", "").replace("\n", "")
                val value = trimmed.substring(eqIdx + 1).trim().replace("\t", "").replace("\r", "").replace("\n", "")
                if (name.isEmpty()) continue
                val line = "$domain\tTRUE\t/\t$secureFlag\t0\t$name\t$value"
                seen["$domain|$name"] = line
            }
        }
        if (seen.isEmpty()) return ""
        for (line in seen.values) {
            sb.append(line).append('\n')
        }
        return sb.toString()
    }

    private fun prepareTempCookieFile(
        context: Context,
        key: String,
        targetUrl: String,
        referer: String?,
        explicitCookieHeader: String?
    ): File? {
        val sources = mutableListOf<Pair<String, String>>()
        if (!explicitCookieHeader.isNullOrBlank()) {
            sources.add(targetUrl to explicitCookieHeader)
        }
        val cm = runCatching { CookieManager.getInstance() }.getOrNull()
        if (cm != null) {
            val lookupUrls = linkedSetOf(targetUrl)
            if (!referer.isNullOrBlank() && DownloadUtils.isHttpUrl(referer)) {
                lookupUrls.add(referer)
            }
            val host = runCatching { URL(targetUrl).host.lowercase(Locale.ROOT) }.getOrDefault("")
            if (host.contains("youtube.com") || host.contains("youtu.be")) {
                lookupUrls.add("https://www.youtube.com/")
                lookupUrls.add("https://accounts.google.com/")
            } else if (host.contains("instagram.com")) {
                lookupUrls.add("https://www.instagram.com/")
            } else if (host.contains("facebook.com") || host.contains("fb.watch")) {
                lookupUrls.add("https://www.facebook.com/")
            } else if (host.contains("tiktok.com")) {
                lookupUrls.add("https://www.tiktok.com/")
            }
            for (u in lookupUrls) {
                val ck = runCatching { cm.getCookie(u) }.getOrNull()
                if (!ck.isNullOrBlank()) {
                    sources.add(u to ck)
                }
            }
        }
        val content = buildNetscapeCookiesText(sources)
        if (content.isBlank()) return null

        return runCatching {
            val dir = File(context.cacheDir, "ytdlp_cookies").apply { mkdirs() }
            val file = File(dir, "ck_${key.replace(Regex("[^A-Za-z0-9_-]"), "_")}.txt")
            file.writeText(content, Charsets.UTF_8)
            file
        }.getOrNull()
    }

    private fun shouldLetYtDlpChooseUserAgent(cleanUrl: String): Boolean {
        val host = runCatching { URL(cleanUrl).host.lowercase(Locale.ROOT) }.getOrDefault("")
        return host.contains("youtube.com") || host.contains("youtu.be") || host.contains("tiktok.com")
    }

    private fun findCompletedOutputFile(workDir: File): File? {
        val files = workDir.listFiles() ?: return null
        return files
            .filter { f ->
                f.isFile &&
                    !f.name.endsWith(".part", ignoreCase = true) &&
                    !f.name.endsWith(".ytdl", ignoreCase = true) &&
                    !f.name.endsWith(".tmp", ignoreCase = true) &&
                    f.length() > 0L
            }
            .maxByOrNull { it.length() }
    }

    private fun parseSizeUnitToBytes(value: Double, unit: String): Long {
        val mult = when (unit.lowercase(Locale.ROOT)) {
            "b" -> 1.0
            "kb" -> 1000.0
            "kib" -> 1024.0
            "mb" -> 1000.0 * 1000.0
            "mib" -> 1024.0 * 1024.0
            "gb" -> 1000.0 * 1000.0 * 1000.0
            "gib" -> 1024.0 * 1024.0 * 1024.0
            else -> 1.0
        }
        return (value * mult).roundToLong().coerceAtLeast(0L)
    }

    private fun hasVideoCodec(fmt: VideoFormat): Boolean {
        val vc = fmt.vcodec.orEmpty().lowercase(Locale.ROOT)
        return vc.isNotBlank() && vc != "none"
    }

    private fun hasAudioCodec(fmt: VideoFormat): Boolean {
        val ac = fmt.acodec.orEmpty().lowercase(Locale.ROOT)
        return ac.isNotBlank() && ac != "none"
    }

    private fun formatBytes(fmt: VideoFormat): Long {
        if (fmt.fileSize > 0L) return fmt.fileSize
        if (fmt.fileSizeApproximate > 0L) return fmt.fileSizeApproximate
        return 0L
    }

    private fun estimateInfoSizeBytes(info: VideoInfo): Long {
        if (info.fileSize > 0L) return info.fileSize
        if (info.fileSizeApproximate > 0L) return info.fileSizeApproximate
        return -1L
    }

    private fun sizeLabelSuffix(bytes: Long): String {
        return if (bytes > 0L) " · ~${DownloadUtils.formatBytes(bytes)}" else ""
    }
}
