package com.sanepo.download.engine

import com.sanepo.download.model.DownloadCategory
import com.sanepo.download.model.ExtractedMediaStream
import com.sanepo.download.model.GrabbedMediaItem
import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.util.Locale

data class SocialExtractResult(
    val platformName: String?,
    val pageTitle: String?,
    val streams: List<ExtractedMediaStream>,
    val requiresBrowserFallback: Boolean,
    val note: String? = null
)

/**
 * Direct client-side extractor & sniffer helper for YouTube, YT Shorts, Facebook Reels,
 * Instagram Reels, TikTok, X/Twitter, Threads, Reddit, Vimeo, and any HTML5/OpenGraph video or file page.
 */
object SocialMediaExtractor {

    fun detectSocialPlatformName(rawUrl: String): String? {
        val host = runCatching { URL(rawUrl).host.lowercase(Locale.ROOT) }.getOrDefault("")
        val lower = rawUrl.lowercase(Locale.ROOT)
        return when {
            host.contains("youtube.com") || host.contains("youtu.be") ->
                if (lower.contains("/shorts/")) "YouTube Shorts" else "YouTube"
            host.contains("tiktok.com") || host.contains("tiktokv.com") -> "TikTok"
            host.contains("instagram.com") ->
                if (lower.contains("/reel")) "Instagram Reels" else "Instagram"
            host.contains("facebook.com") || host == "fb.watch" || host.endsWith(".fb.com") || host == "fb.com" ->
                if (lower.contains("/reel")) "Facebook Reels" else "Facebook"
            host.contains("threads.net") || host.contains("threads.com") -> "Threads"
            host.contains("twitter.com") || host.contains("x.com") -> "X / Twitter"
            host.contains("reddit.com") || host.contains("redd.it") -> "Reddit"
            host.contains("vimeo.com") -> "Vimeo"
            host.contains("dailymotion.com") || host.contains("dai.ly") -> "Dailymotion"
            host.contains("pinterest.") || host.contains("pin.it") -> "Pinterest"
            host.contains("snackvideo.com") || host.contains("kwai.com") -> "SnackVideo"
            host.contains("bilibili.com") || host.contains("b23.tv") -> "Bilibili"
            host.contains("soundcloud.com") -> "SoundCloud"
            host.contains("twitch.tv") -> "Twitch"
            else -> null
        }
    }

    /**
     * Classifies live network requests inside WebView without making extra HTTP calls.
     * Detects YouTube googlevideo, FB/IG fbcdn, TikTok CDN, Twitter twimg, HLS, and ALL downloadable extensions.
     */
    fun classifyNetworkRequestForGrabber(
        rawUrl: String,
        referer: String?,
        cookieHeader: String?,
        userAgent: String?
    ): GrabbedMediaItem? {
        if (!DownloadUtils.isHttpUrl(rawUrl)) return null
        val cleanPath = rawUrl.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        if (cleanPath.endsWith(".ts") || cleanPath.endsWith(".m4s") || cleanPath.endsWith(".cmfv") || cleanPath.endsWith(".cmfa")) {
            return null
        }

        val host = runCatching { URL(rawUrl).host.lowercase(Locale.ROOT) }.getOrDefault("")

        // 1. YouTube & YouTube Shorts CDN streams (googlevideo.com/videoplayback)
        if (host.contains("googlevideo.com") && cleanPath.contains("/videoplayback")) {
            return buildYoutubeStreamItem(rawUrl, referer, cookieHeader, userAgent)
        }

        // 2. Facebook / Instagram CDN video URLs
        if (host.contains("fbcdn.net") || host.contains("cdninstagram.com") || host.contains("fbsbx.com")) {
            val isImageAsset = Regex("""\.(?:jpg|jpeg|png|webp|gif)(?:$|\?)""", RegexOption.IGNORE_CASE).containsMatchIn(rawUrl)
            val lower = rawUrl.lowercase(Locale.ROOT)
            if (!isImageAsset && (cleanPath.endsWith(".mp4") || cleanPath.endsWith(".m3u8") || lower.contains("mime_type=video") || lower.contains("/t66.") || lower.contains("/t42.") || lower.contains("xpv_progressive"))) {
                val isHls = DownloadUtils.isHlsUrlOrMime(rawUrl, null)
                val baseName = if (host.contains("cdninstagram.com")) "instagram_reels" else "facebook_video"
                val fileName = "${baseName}_${(rawUrl.hashCode() and 0xFFFF)}.mp4"
                return GrabbedMediaItem(
                    url = rawUrl,
                    fileName = fileName,
                    mimeType = if (isHls) "application/vnd.apple.mpegurl" else "video/mp4",
                    contentLength = -1L,
                    category = DownloadCategory.VIDEO,
                    isHls = isHls,
                    sourceTag = if (host.contains("cdninstagram.com")) "Instagram Reels" else "Facebook / Reels",
                    referer = referer,
                    cookieHeader = cookieHeader,
                    userAgent = userAgent
                )
            }
        }

        // 3. TikTok / ByteDance CDN video streams (often have NO .mp4 extension, use mime_type=video_mp4)
        if (host.contains("tiktokcdn") || host.contains("tiktokv.com") || host.contains("byteoversea") || host.contains("muscdn")) {
            val lower = rawUrl.lowercase(Locale.ROOT)
            val isThumb = lower.contains("tplv-tiktokx-cropcenter") || lower.contains("mime_type=image") || cleanPath.endsWith(".webp") || cleanPath.endsWith(".jpg") || cleanPath.endsWith(".png")
            if (!isThumb && (lower.contains("mime_type=video") || lower.contains("/video/tos/") || cleanPath.endsWith(".mp4") || cleanPath.endsWith(".m3u8"))) {
                return GrabbedMediaItem(
                    url = rawUrl,
                    fileName = "tiktok_${(rawUrl.hashCode() and 0xFFFF)}.mp4",
                    mimeType = "video/mp4",
                    contentLength = -1L,
                    category = DownloadCategory.VIDEO,
                    isHls = false,
                    sourceTag = "TikTok",
                    referer = referer,
                    cookieHeader = cookieHeader,
                    userAgent = userAgent
                )
            }
        }

        // 4. Twitter / X, Reddit, Vimeo, Dailymotion, Pinterest, SnackVideo CDN streams
        if (host.contains("video.twimg.com") || host.contains("v.redd.it") || host.contains("vimeocdn.com") || host.contains("dmcdn.net") || host.contains("v.pinimg.com") || host.contains("kwai.net") || host.contains("telesco.pe")) {
            if (!cleanPath.endsWith(".jpg") && !cleanPath.endsWith(".png") && !cleanPath.endsWith(".webp")) {
                val isHls = DownloadUtils.isHlsUrlOrMime(rawUrl, null)
                val platformTag = when {
                    host.contains("twimg.com") -> "X / Twitter"
                    host.contains("redd.it") -> "Reddit"
                    host.contains("vimeocdn.com") -> "Vimeo"
                    host.contains("dmcdn.net") -> "Dailymotion"
                    host.contains("pinimg.com") -> "Pinterest"
                    else -> "Social Video"
                }
                val fileName = DownloadUtils.resolveFileName(rawUrl, null, "video/mp4", isHls)
                return GrabbedMediaItem(
                    url = rawUrl,
                    fileName = fileName,
                    mimeType = if (isHls) "application/vnd.apple.mpegurl" else "video/mp4",
                    contentLength = -1L,
                    category = DownloadCategory.VIDEO,
                    isHls = isHls,
                    sourceTag = platformTag,
                    referer = referer,
                    cookieHeader = cookieHeader,
                    userAgent = userAgent
                )
            }
        }

        // 5. Generic files: .zip, .rar, .7z, .apk, .pdf, .mp4, .m3u8, AND all custom binary extensions
        if (DownloadUtils.isDownloadableDocumentOrMediaUrl(rawUrl, allowAnyBinaryExtension = true)) {
            val isHls = DownloadUtils.isHlsUrlOrMime(rawUrl, null)
            val fileName = DownloadUtils.resolveFileName(rawUrl, null, null, isHls)
            val inferredMime = StorageExportHelper.resolveEffectiveMimeType(
                fileName,
                if (isHls) "application/vnd.apple.mpegurl" else "application/octet-stream"
            )
            val category = DownloadUtils.classifyCategory(fileName, inferredMime)
            return GrabbedMediaItem(
                url = rawUrl,
                fileName = fileName,
                mimeType = inferredMime,
                contentLength = -1L,
                category = category,
                isHls = isHls,
                sourceTag = category.label,
                referer = referer,
                cookieHeader = cookieHeader,
                userAgent = userAgent
            )
        }

        return null
    }

    private fun buildYoutubeStreamItem(
        rawUrl: String,
        referer: String?,
        cookieHeader: String?,
        userAgent: String?
    ): GrabbedMediaItem? {
        val queryMap = parseQueryParams(rawUrl)
        val sourceParam = queryMap["source"].orEmpty()
        if (sourceParam == "yt_otf") return null

        val mime = DownloadUtils.decodeUrlSafely(queryMap["mime"].orEmpty()).lowercase(Locale.ROOT)
        val itag = queryMap["itag"].orEmpty()
        val clen = queryMap["clen"]?.toLongOrNull() ?: -1L
        val sparams = DownloadUtils.decodeUrlSafely(queryMap["sparams"].orEmpty())
            .split(',').map { it.trim() }.toSet()

        // Strip client MSE byte-range chunk suffix ONLY when range is not cryptographically signed into sparams
        val cleanUrl = if (!sparams.contains("range")) {
            stripQueryParams(rawUrl, setOf("range", "rn", "rbuf", "ump", "srfvp"))
        } else {
            rawUrl
        }

        val isAudio = mime.startsWith("audio/") || itag in setOf("139", "140", "141", "249", "250", "251")
        val isMuxed = itag in setOf("18", "22", "37", "38", "17", "36")
        val ext = when {
            mime.contains("webm") -> "webm"
            isAudio -> "m4a"
            else -> "mp4"
        }
        val labelTag = when {
            isAudio -> "YouTube Audio (${ext.uppercase(Locale.ROOT)})"
            isMuxed -> "YouTube Video+Audio (itag $itag)"
            else -> "YouTube Video Track (itag $itag)"
        }
        val mimeOut = if (mime.isNotBlank()) mime else if (isAudio) "audio/mp4" else "video/mp4"
        val fileName = "youtube_${itag.ifBlank { "stream" }}_${(cleanUrl.hashCode() and 0xFFFF)}.$ext"

        return GrabbedMediaItem(
            url = cleanUrl,
            fileName = fileName,
            mimeType = mimeOut,
            contentLength = clen,
            category = if (isAudio) DownloadCategory.MUSIC else DownloadCategory.VIDEO,
            isHls = false,
            sourceTag = labelTag,
            referer = referer,
            cookieHeader = cookieHeader,
            userAgent = userAgent
        )
    }

    fun extractFromHtml(pageUrl: String, html: String): SocialExtractResult {
        val platform = detectSocialPlatformName(pageUrl)
        val title = extractHtmlTitle(html)
        val baseTitle = DownloadUtils.sanitizeFileName(
            title?.ifBlank { null } ?: (platform ?: "media_halaman")
        ).take(60)
        val found = LinkedHashMap<String, ExtractedMediaStream>()

        fun addStream(label: String, rawCandidate: String, mimeHint: String = "video/mp4", totalBytes: Long = -1L) {
            val clean = unescapeExtractedUrl(rawCandidate)
            if (!DownloadUtils.isHttpUrl(clean)) return
            if (found.containsKey(clean)) return
            val lowerPath = clean.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
            if (lowerPath.endsWith(".jpg") || lowerPath.endsWith(".png") || lowerPath.endsWith(".webp") || lowerPath.endsWith(".js") || lowerPath.endsWith(".css")) {
                return
            }
            val isHls = DownloadUtils.isHlsUrlOrMime(clean, mimeHint)
            val ext = DownloadUtils.inferExtensionFromUrlOrQuery(clean, mimeHint) ?: if (isHls) "mp4" else "mp4"
            val nameCandidate = if (clean.contains(".zip", ignoreCase = true) || clean.contains(".apk", ignoreCase = true) || clean.contains(".pdf", ignoreCase = true)) {
                DownloadUtils.resolveFileName(clean, null, mimeHint, isHls)
            } else {
                "$baseTitle.$ext"
            }
            val resolvedMime = StorageExportHelper.resolveEffectiveMimeType(nameCandidate, mimeHint)
            found[clean] = ExtractedMediaStream(
                label = label,
                url = clean,
                fileName = nameCandidate,
                mimeType = resolvedMime,
                totalBytes = totalBytes,
                isHls = isHls
            )
        }

        // 1. YouTube / Shorts JSON (`ytInitialPlayerResponse`)
        if (platform == "YouTube" || platform == "YouTube Shorts" || html.contains("ytInitialPlayerResponse")) {
            extractYoutubePlayerStreams(html, baseTitle, found)
        }

        // 2. Facebook / Instagram embedded video keys
        val fbIgKeys = listOf(
            "browser_native_hd_url" to "Video HD (MP4)",
            "playable_url_quality_hd" to "Video HD (MP4)",
            "hd_src_no_ratelimit" to "Video HD (MP4)",
            "hd_src" to "Video HD (MP4)",
            "browser_native_sd_url" to "Video SD (MP4)",
            "playable_url" to "Video SD (MP4)",
            "sd_src" to "Video SD (MP4)",
            "video_url" to "Video (MP4)"
        )
        for ((key, lbl) in fbIgKeys) {
            val regex = Regex("""["']$key["']\s*:\s*["'](https?:[^"']+)["']""")
            for (m in regex.findAll(html)) {
                addStream("${platform ?: "Media"} · $lbl", m.groupValues[1], "video/mp4")
            }
        }

        // Instagram video_versions array
        val igVerRegex = Regex(""""video_versions"\s*:\s*\[\s*\{[^}]*"url"\s*:\s*"(https?:[^"]+)"""")
        for (m in igVerRegex.findAll(html)) {
            addStream("${platform ?: "Instagram"} · Video (MP4)", m.groupValues[1], "video/mp4")
        }

        // 3. TikTok SSR JSON keys (`downloadAddr`, `playAddr`)
        val ttKeys = listOf(
            "downloadAddr" to "TikTok · Video Download (MP4)",
            "playAddr" to "TikTok · Video Stream (MP4)"
        )
        for ((key, lbl) in ttKeys) {
            val regex = Regex(""""$key"\s*:\s*"(https?:[^"]+)"""")
            for (m in regex.findAll(html)) {
                addStream(lbl, m.groupValues[1], "video/mp4")
            }
        }

        // 4. Universal OpenGraph & Twitter Card video meta tags
        val metaRegex = Regex(
            """<meta[^>]+(?:property|name)\s*=\s*["'](?:og:video:secure_url|og:video:url|og:video|twitter:player:stream)["'][^>]*content\s*=\s*["'](https?://[^"']+)["']""",
            RegexOption.IGNORE_CASE
        )
        for (m in metaRegex.findAll(html)) {
            addStream("${platform ?: "Web"} · OpenGraph Video", m.groupValues[1], "video/mp4")
        }
        val metaReverseRegex = Regex(
            """<meta[^>]+content\s*=\s*["'](https?://[^"']+)["'][^>]*(?:property|name)\s*=\s*["'](?:og:video:secure_url|og:video:url|og:video|twitter:player:stream)["']""",
            RegexOption.IGNORE_CASE
        )
        for (m in metaReverseRegex.findAll(html)) {
            addStream("${platform ?: "Web"} · OpenGraph Video", m.groupValues[1], "video/mp4")
        }

        // 5. JSON-LD contentUrl & HTML <video>/<source>
        val jsonLdVideo = Regex(""""contentUrl"\s*:\s*"(https?:[^"]+)"""")
        for (m in jsonLdVideo.findAll(html)) {
            addStream("${platform ?: "Web"} · Video URL", m.groupValues[1], "video/mp4")
        }
        val domVideo = Regex("""<(?:video|source|audio)[^>]+src\s*=\s*["'](https?://[^"']+)["']""", RegexOption.IGNORE_CASE)
        for (m in domVideo.findAll(html)) {
            val u = m.groupValues[1]
            val mime = if (m.value.startsWith("<audio", ignoreCase = true)) "audio/mp4" else "video/mp4"
            addStream("${platform ?: "HTML5"} · Stream Langsung", u, mime)
        }

        // 6. Embedded .m3u8 / .mp4 / .zip / .apk direct URLs in HTML scripts/links
        val directMediaRegex = Regex("""(https?(?::|:\\u002F\\u002F|:\\/\\/)[^\s"'<>\\]+?\.(?:mp4|m3u8|webm|mov|mp3|m4a|zip|rar|7z|apk)(?:\?[^\s"'<>]*)?)""", RegexOption.IGNORE_CASE)
        var count = 0
        for (m in directMediaRegex.findAll(html)) {
            val u = m.groupValues[1]
            val extLabel = DownloadUtils.extractUrlPathExtension(unescapeExtractedUrl(u)).uppercase(Locale.ROOT)
            addStream("Tautan Langsung ($extLabel)", u)
            count++
            if (count >= 15) break
        }

        val streamsList = found.values.sortedWith(
            compareByDescending<ExtractedMediaStream> { !it.isHls && it.hasAudioTrack }
                .thenByDescending { it.isHls }
                .thenByDescending { it.totalBytes }
        )
        val needsFallback = streamsList.isEmpty() && (platform != null || html.contains("<video", ignoreCase = true))
        val note = when {
            streamsList.isNotEmpty() -> null
            platform != null ->
                "$platform memuat video secara dinamis/butuh sesi peramban. Ketuk 'Tangkap di Browser' untuk memutar & menangkap videonya otomatis."
            else ->
                "Tautan ini adalah halaman web HTML. Gunakan 'Tangkap di Browser' untuk membuka dan memindai semua link/file (.zip, video, dll)."
        }
        return SocialExtractResult(
            platformName = platform,
            pageTitle = title,
            streams = streamsList,
            requiresBrowserFallback = needsFallback,
            note = note
        )
    }

    private fun extractYoutubePlayerStreams(
        html: String,
        baseTitle: String,
        found: LinkedHashMap<String, ExtractedMediaStream>
    ) {
        val marker = Regex("""ytInitialPlayerResponse\s*=\s*\{""").find(html) ?: return
        val jsonStart = marker.range.last
        val rawObj = extractBalancedJsonObject(html, jsonStart) ?: return
        val root = runCatching { JSONObject(rawObj) }.getOrNull() ?: return
        val details = root.optJSONObject("videoDetails")
        val videoTitle = DownloadUtils.sanitizeFileName(
            details?.optString("title").orEmpty().ifBlank { baseTitle }
        ).take(70)

        val streaming = root.optJSONObject("streamingData") ?: return
        val hlsUrl = streaming.optString("hlsManifestUrl").trim()
        if (DownloadUtils.isHttpUrl(hlsUrl)) {
            found[hlsUrl] = ExtractedMediaStream(
                label = "YouTube HLS Live/VOD (.m3u8)",
                url = hlsUrl,
                fileName = "$videoTitle.mp4",
                mimeType = "application/vnd.apple.mpegurl",
                totalBytes = -1L,
                isHls = true
            )
        }

        fun collectFormats(arr: JSONArray?, isAdaptive: Boolean) {
            if (arr == null) return
            for (i in 0 until arr.length()) {
                val fmt = arr.optJSONObject(i) ?: continue
                val directUrl = fmt.optString("url").trim()
                if (!DownloadUtils.isHttpUrl(directUrl)) continue
                val mimeFull = fmt.optString("mimeType", "video/mp4")
                val mimeClean = mimeFull.substringBefore(';').trim()
                val quality = fmt.optString("qualityLabel").ifBlank {
                    fmt.optString("audioQuality").removePrefix("AUDIO_QUALITY_")
                }
                val clen = fmt.optString("contentLength").toLongOrNull() ?: -1L
                val isAudio = mimeClean.startsWith("audio/")
                val ext = when {
                    mimeClean.contains("webm") -> "webm"
                    isAudio -> "m4a"
                    else -> "mp4"
                }
                val sizeSuffix = if (clen > 0L) " · ${DownloadUtils.formatBytes(clen)}" else ""
                val kind = when {
                    isAudio -> "Audio $quality"
                    isAdaptive -> "$quality (Video Track)"
                    else -> "$quality (Video+Audio)"
                }
                found[directUrl] = ExtractedMediaStream(
                    label = "YouTube · $kind$sizeSuffix",
                    url = directUrl,
                    fileName = "$videoTitle.$ext",
                    mimeType = mimeClean,
                    totalBytes = clen,
                    isHls = false,
                    hasAudioTrack = !isAdaptive || isAudio
                )
            }
        }

        // Prioritize progressive Video+Audio muxed streams before video-only adaptive tracks
        collectFormats(streaming.optJSONArray("formats"), isAdaptive = false)
        collectFormats(streaming.optJSONArray("adaptiveFormats"), isAdaptive = true)
    }

    private fun extractBalancedJsonObject(text: String, openBraceIdx: Int): String? {
        if (openBraceIdx < 0 || openBraceIdx >= text.length || text[openBraceIdx] != '{') return null
        var depth = 0
        var inString = false
        var escaped = false
        val limit = minOf(text.length, openBraceIdx + 600_000)
        for (i in openBraceIdx until limit) {
            val c = text[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (c == '\\' && inString) {
                escaped = true
                continue
            }
            if (c == '"') {
                inString = !inString
                continue
            }
            if (!inString) {
                if (c == '{') depth++
                else if (c == '}') {
                    depth--
                    if (depth == 0) {
                        return text.substring(openBraceIdx, i + 1)
                    }
                }
            }
        }
        return null
    }

    private fun extractHtmlTitle(html: String): String? {
        val ogTitle = Regex("""<meta[^>]+property=["']og:title["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1)
        val tagTitle = Regex("""<title[^>]*>([^<]+)</title>""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1)
        val raw = (ogTitle ?: tagTitle)?.trim() ?: return null
        return raw
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
    }

    fun unescapeExtractedUrl(raw: String): String {
        return raw.trim()
            .replace("\\u002F", "/", ignoreCase = true)
            .replace("\\u0026", "&", ignoreCase = true)
            .replace("\\u003D", "=", ignoreCase = true)
            .replace("\\u003F", "?", ignoreCase = true)
            .replace("\\u0025", "%", ignoreCase = true)
            .replace("\\x2F", "/", ignoreCase = true)
            .replace("\\x26", "&", ignoreCase = true)
            .replace("\\x3D", "=", ignoreCase = true)
            .replace("\\x3F", "?", ignoreCase = true)
            .replace("&#x2F;", "/", ignoreCase = true)
            .replace("&#x26;", "&", ignoreCase = true)
            .replace("&#x3D;", "=", ignoreCase = true)
            .replace("&#038;", "&")
            .replace("\\/", "/")
            .replace("&amp;", "&")
    }

    private fun parseQueryParams(rawUrl: String): Map<String, String> {
        val q = rawUrl.substringAfter('?', "").substringBefore('#')
        if (q.isEmpty()) return emptyMap()
        val map = LinkedHashMap<String, String>()
        for (pair in q.split('&')) {
            val eq = pair.indexOf('=')
            if (eq > 0) {
                map[pair.substring(0, eq)] = pair.substring(eq + 1)
            }
        }
        return map
    }

    private fun stripQueryParams(rawUrl: String, keysToRemove: Set<String>): String {
        val base = rawUrl.substringBefore('?')
        val q = rawUrl.substringAfter('?', "").substringBefore('#')
        if (q.isEmpty()) return rawUrl
        val kept = q.split('&').filter { part ->
            val key = part.substringBefore('=')
            !keysToRemove.contains(key)
        }
        return if (kept.isEmpty()) base else "$base?${kept.joinToString("&")}"
    }
}
