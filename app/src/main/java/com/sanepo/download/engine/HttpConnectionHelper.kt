package com.sanepo.download.engine

import android.os.Build
import com.sanepo.download.model.DownloadCategory
import com.sanepo.download.model.UrlProbeResult
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.zip.GZIPInputStream

object HttpConnectionHelper {

    // Standard browser UAs without custom app tokens that often trigger Cloudflare/WAF HTTP 403 blocks
    const val DEFAULT_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    const val DESKTOP_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    /** Optional hook populated by SanepoDmApp to include WebView session/WAF cookies transparently. */
    @Volatile
    var cookieLookup: ((String) -> String?)? = null

    /** Optional hook populated by SanepoDmApp for native yt-dlp extraction across 1000+ sites. */
    @Volatile
    var ytDlpProbeHook: ((String, String?, String?, String?) -> UrlProbeResult?)? = null

    private val AD_OR_POPUP_HOSTS = setOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com", "adservice.google.com",
        "popads.net", "popcash.net", "propellerads.com", "adsterra.com", "exoclick.com",
        "trafficjunky.com", "mgid.com", "taboola.com", "outbrain.com", "adf.ly", "ouo.press"
    )

    fun isLikelyPopupAdHost(rawUrl: String): Boolean {
        val host = runCatching { URL(rawUrl).host.lowercase(Locale.ROOT) }.getOrDefault("")
        if (host.isEmpty()) return false
        return AD_OR_POPUP_HOSTS.any { host == it || host.endsWith(".$it") }
    }

    /** Encodes raw spaces and unescaped URL characters common in CDN Location redirects. */
    fun normalizeRequestUrl(rawUrl: String): String {
        return rawUrl.trim()
            .replace(" ", "%20")
            .replace("\t", "")
            .replace("[", "%5B")
            .replace("]", "%5D")
    }

    fun deriveOriginHeader(refererOrUrl: String?): String? {
        if (refererOrUrl.isNullOrBlank()) return null
        return try {
            val u = URL(refererOrUrl.trim())
            val portPart = if (u.port > 0 && u.port != u.defaultPort) ":${u.port}" else ""
            "${u.protocol}://${u.host}$portPart"
        } catch (_: Throwable) {
            null
        }
    }

    fun openDecodedInputStream(conn: HttpURLConnection): InputStream {
        val rawStream = conn.inputStream
        val enc = conn.contentEncoding?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return if (enc == "gzip") GZIPInputStream(rawStream) else rawStream
    }

    fun openWithRedirects(
        initialUrl: String,
        method: String = "GET",
        rangeHeader: String? = null,
        referer: String? = null,
        cookieHeader: String? = null,
        userAgent: String? = null,
        acceptHeader: String? = null,
        acceptEncoding: String = "identity",
        extraHeaders: Map<String, String> = emptyMap(),
        postBodyUtf8: String? = null,
        connectTimeoutMs: Int = 20_000,
        readTimeoutMs: Int = 35_000,
        maxRedirects: Int = 10
    ): Pair<HttpURLConnection, String> {
        val originClean = normalizeRequestUrl(initialUrl)
        var currentUrl = originClean
        var redirects = 0
        val redirectCookiesByRoot = HashMap<String, MutableList<String>>()
        var currentMethod = method
        var currentBody = postBodyUtf8

        while (true) {
            val parsedCurrent = URL(currentUrl)
            val hostKey = parsedCurrent.host.lowercase(Locale.ROOT)
            val collectedCookies = redirectCookiesByRoot[hostKey]?.joinToString("; ")
            val liveWebCookies = runCatching { cookieLookup?.invoke(currentUrl) }.getOrNull()
            val refererWebCookies = if (!referer.isNullOrBlank() && DownloadUtils.isSameOrSubdomain(referer, currentUrl)) {
                runCatching { cookieLookup?.invoke(referer) }.getOrNull()
            } else null

            val mergedCookie = mergeCookies(
                if (!cookieHeader.isNullOrBlank() && DownloadUtils.isSameOrSubdomain(originClean, currentUrl)) cookieHeader else null,
                liveWebCookies,
                refererWebCookies,
                collectedCookies
            )

            val effectiveReferer = when {
                !referer.isNullOrBlank() -> referer
                hostKey.contains("googlevideo.com") -> "https://www.youtube.com/"
                hostKey.contains("fbcdn.net") || hostKey.contains("fbsbx.com") -> "https://www.facebook.com/"
                hostKey.contains("cdninstagram.com") -> "https://www.instagram.com/"
                hostKey.contains("tiktokcdn") || hostKey.contains("tiktokv.com") -> "https://www.tiktok.com/"
                else -> deriveOriginHeader(currentUrl)?.let { "$it/" }
            }

            val conn = (parsedCurrent.openConnection() as HttpURLConnection).apply {
                requestMethod = currentMethod
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                instanceFollowRedirects = false
                useCaches = false
                val activeUa = userAgent?.ifBlank { null } ?: DEFAULT_USER_AGENT
                setRequestProperty("User-Agent", activeUa)
                setRequestProperty(
                    "Accept",
                    acceptHeader ?: "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8"
                )
                setRequestProperty("Accept-Language", "id-ID,id;q=0.9,en-US;q=0.8,en;q=0.7")
                if (acceptEncoding.isNotBlank()) {
                    setRequestProperty("Accept-Encoding", acceptEncoding)
                }
                if (currentMethod == "GET" && extraHeaders.isEmpty() && !hostKey.contains("googlevideo.com")) {
                    val isDesktopUa = activeUa.contains("Windows NT", ignoreCase = true)
                    val isDirectAsset = rangeHeader != null ||
                        DownloadUtils.hasDirectBinaryOrArchiveExtension(currentUrl) ||
                        DownloadUtils.hasDirectAudioOrVideoExtension(currentUrl)
                    setRequestProperty("Sec-CH-UA", "\"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\"")
                    setRequestProperty("Sec-CH-UA-Mobile", if (isDesktopUa) "?0" else "?1")
                    setRequestProperty("Sec-CH-UA-Platform", if (isDesktopUa) "\"Windows\"" else "\"Android\"")
                    if (!isDirectAsset) {
                        setRequestProperty("Sec-Fetch-Dest", "document")
                        setRequestProperty("Sec-Fetch-Mode", "navigate")
                        setRequestProperty("Sec-Fetch-Site", if (!effectiveReferer.isNullOrBlank()) "cross-site" else "none")
                        setRequestProperty("Upgrade-Insecure-Requests", "1")
                    }
                }
                if (!effectiveReferer.isNullOrBlank()) {
                    setRequestProperty("Referer", effectiveReferer)
                    deriveOriginHeader(effectiveReferer)?.let { orig ->
                        if (extraHeaders["Origin"] == null && currentMethod == "POST") {
                            setRequestProperty("Origin", orig)
                        }
                    }
                }
                if (!mergedCookie.isNullOrBlank()) setRequestProperty("Cookie", mergedCookie)
                if (!rangeHeader.isNullOrBlank() && currentMethod == "GET") setRequestProperty("Range", rangeHeader)
                for ((k, v) in extraHeaders) {
                    setRequestProperty(k, v)
                }
                if (currentBody != null && currentMethod == "POST") {
                    doOutput = true
                    val bytes = currentBody.toByteArray(Charsets.UTF_8)
                    setFixedLengthStreamingMode(bytes.size)
                    outputStream.use { it.write(bytes) }
                }
            }
            conn.connect()

            val setCookies = conn.headerFields["Set-Cookie"] ?: conn.headerFields["set-cookie"]
            if (!setCookies.isNullOrEmpty() && hostKey.isNotEmpty()) {
                val list = redirectCookiesByRoot.getOrPut(hostKey) { mutableListOf() }
                for (rawCookie in setCookies) {
                    val pair = rawCookie.substringBefore(';').trim()
                    if (pair.isNotEmpty() && !list.contains(pair)) {
                        list.add(pair)
                    }
                }
            }

            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                code == HttpURLConnection.HTTP_MOVED_TEMP ||
                code == HttpURLConnection.HTTP_SEE_OTHER ||
                code == 307 ||
                code == 308
            ) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank() || redirects >= maxRedirects) {
                    throw IllegalStateException("Terlalu banyak pengalihan URL (HTTP $code)")
                }
                val resolvedLoc = URL(parsedCurrent, normalizeRequestUrl(loc)).toString()
                if (code == HttpURLConnection.HTTP_SEE_OTHER || code == HttpURLConnection.HTTP_MOVED_TEMP) {
                    if (currentMethod == "POST") {
                        currentMethod = "GET"
                        currentBody = null
                    }
                }
                currentUrl = resolvedLoc
                redirects++
                continue
            }
            return conn to currentUrl
        }
    }

    /**
     * Opens a GET transfer with automatic 403/401/416 header-parity recovery (Origin/Referer, WebView cookies,
     * Desktop UA / Mobile UA switching) before returning failure.
     */
    fun openResilientGet(
        initialUrl: String,
        rangeHeader: String?,
        referer: String?,
        cookieHeader: String?,
        preferredUserAgent: String?
    ): Triple<HttpURLConnection, String, String?> {
        val urlHost = runCatching { URL(initialUrl).host.lowercase(Locale.ROOT) }.getOrDefault("")
        val isYoutubeCdn = urlHost.contains("googlevideo.com")
        val attemptList = mutableListOf<Triple<String?, String?, String?>>()

        // 1. Primary attempt with caller-supplied headers/UA
        attemptList.add(Triple(preferredUserAgent, referer, rangeHeader))

        // If NOT a GoogleVideo stream whose UA is tied to its signed URL, try alternate WAF/CDN header profiles on 403
        if (!isYoutubeCdn) {
            val hostRef = deriveOriginHeader(initialUrl)?.let { "$it/" }
            if (preferredUserAgent != DESKTOP_USER_AGENT) {
                attemptList.add(Triple(DESKTOP_USER_AGENT, referer ?: hostRef, rangeHeader))
            }
            if (preferredUserAgent != DEFAULT_USER_AGENT) {
                attemptList.add(Triple(DEFAULT_USER_AGENT, referer ?: hostRef, rangeHeader))
            }
            // Retry without Referer on strict anti-hotlink CDNs that reject foreign Referer headers
            if (!referer.isNullOrBlank()) {
                attemptList.add(Triple(preferredUserAgent ?: DESKTOP_USER_AGENT, null, rangeHeader))
            }
        } else {
            // Try clean YouTube Referer + Origin if 403 occurred on googlevideo
            attemptList.add(Triple(preferredUserAgent ?: DEFAULT_USER_AGENT, "https://www.youtube.com/", rangeHeader))
        }

        var lastConn: HttpURLConnection? = null
        var lastUrl = initialUrl
        var lastUa = preferredUserAgent

        for ((idx, attempt) in attemptList.withIndex()) {
            val (ua, ref, rng) = attempt
            if (idx > 0) {
                lastConn?.disconnect()
            }
            val (opened, finalUrl) = openWithRedirects(
                initialUrl = initialUrl,
                method = "GET",
                rangeHeader = rng,
                referer = ref,
                cookieHeader = cookieHeader,
                userAgent = ua
            )
            lastConn = opened
            lastUrl = finalUrl
            lastUa = ua
            val code = opened.responseCode
            if (code in 200..299 || code == 416) {
                return Triple(opened, finalUrl, ua)
            }
            if (code != HttpURLConnection.HTTP_FORBIDDEN && code != HttpURLConnection.HTTP_UNAUTHORIZED) {
                return Triple(opened, finalUrl, ua)
            }
        }

        return Triple(lastConn!!, lastUrl, lastUa)
    }

    fun probeUrl(
        rawUrl: String,
        referer: String? = null,
        cookieHeader: String? = null,
        userAgent: String? = null
    ): UrlProbeResult {
        val cleanUrl = normalizeRequestUrl(DownloadUtils.normalizeDirectFileHostingUrl(rawUrl))

        // Primary yt-dlp extraction for YouTube, Shorts, TikTok, IG, FB, X, Reddit, etc.
        val ytHook = ytDlpProbeHook
        val effectiveYtUrl = YtDlpEngine.resolveEffectiveYtDlpTarget(cleanUrl, referer)
        if (effectiveYtUrl != null && ytHook != null) {
            return ytHook.invoke(effectiveYtUrl, referer, cookieHeader, userAgent)
                ?: throw IllegalStateException("Ekstraksi yt-dlp tidak mengembalikan aliran")
        }

        // Direct YouTube / YouTube Shorts fallback ONLY when no yt-dlp runtime is attached (e.g. JVM unit tests)
        val ytVideoId = SocialMediaExtractor.extractYoutubeVideoId(cleanUrl)
        if (ytVideoId != null) {
            val ytProbe = probeYoutubeVideo(cleanUrl, ytVideoId, referer, cookieHeader)
            if (ytProbe != null) return ytProbe
        }

        var resolvedUrl = cleanUrl
        var contentDisposition: String? = null
        var contentType: String? = null
        var totalBytes = -1L
        var supportsResume = false
        var htmlSnippet: String? = null
        var effectiveUa = userAgent

        var conn: HttpURLConnection? = null
        try {
            val (opened, finalUrl, usedUa) = openResilientGet(
                initialUrl = cleanUrl,
                rangeHeader = "bytes=0-0",
                referer = referer,
                cookieHeader = cookieHeader,
                preferredUserAgent = userAgent
            )
            conn = opened
            resolvedUrl = finalUrl
            effectiveUa = usedUa
            var code = conn.responseCode

            // If server rejected Range header (400/405/416/501) or S3 GET-with-Range failed, retry plain GET without Range
            if (code == HttpURLConnection.HTTP_BAD_REQUEST ||
                code == 405 ||
                code == 416 ||
                code == 501 ||
                code == HttpURLConnection.HTTP_FORBIDDEN
            ) {
                conn.disconnect()
                conn = null
                val (plainConn, plainUrl, plainUa) = openResilientGet(
                    initialUrl = cleanUrl,
                    rangeHeader = null,
                    referer = referer,
                    cookieHeader = cookieHeader,
                    preferredUserAgent = effectiveUa
                )
                conn = plainConn
                resolvedUrl = plainUrl
                effectiveUa = plainUa
                code = conn.responseCode

                if (code !in 200..299) {
                    conn.disconnect()
                    conn = null
                    val (headConn, headUrl) = openWithRedirects(
                        initialUrl = cleanUrl,
                        method = "HEAD",
                        referer = referer,
                        cookieHeader = cookieHeader,
                        userAgent = effectiveUa
                    )
                    conn = headConn
                    resolvedUrl = headUrl
                    code = conn.responseCode
                }
            }

            contentDisposition = conn.getHeaderField("Content-Disposition")
            contentType = conn.contentType
            val rawMimeLower = contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val isHtmlResponse = rawMimeLower.contains("text/html") || rawMimeLower.contains("application/xhtml+xml")

            if (isHtmlResponse && code in 200..299) {
                if (conn.requestMethod == "HEAD" || !conn.getHeaderField("Content-Range").isNullOrBlank()) {
                    conn.disconnect()
                    conn = null
                    val (htmlConn, htmlUrl) = openWithRedirects(
                        initialUrl = resolvedUrl,
                        method = "GET",
                        referer = referer,
                        cookieHeader = cookieHeader,
                        userAgent = effectiveUa,
                        acceptEncoding = "gzip, deflate",
                        readTimeoutMs = 20_000
                    )
                    conn = htmlConn
                    resolvedUrl = htmlUrl
                    if (htmlConn.responseCode in 200..299) {
                        htmlSnippet = readBoundedUtf8(openDecodedInputStream(htmlConn), maxBytes = 600 * 1024)
                    }
                } else {
                    htmlSnippet = readBoundedUtf8(openDecodedInputStream(conn), maxBytes = 600 * 1024)
                }
            } else if (code == HttpURLConnection.HTTP_PARTIAL) {
                supportsResume = true
                val cr = conn.getHeaderField("Content-Range")
                totalBytes = parseTotalFromContentRange(cr) ?: contentLengthLongCompat(conn)
                runCatching { conn.inputStream?.close() }
            } else if (code in 200..299) {
                totalBytes = contentLengthLongCompat(conn)
                val ar = conn.getHeaderField("Accept-Ranges")
                supportsResume = ar?.contains("bytes", ignoreCase = true) == true
                conn.disconnect()
                conn = null
            } else if (code >= 400) {
                if (!DownloadUtils.hasDirectBinaryOrArchiveExtension(cleanUrl)) {
                    val hookResult = runCatching {
                        ytDlpProbeHook?.invoke(cleanUrl, referer, cookieHeader, userAgent)
                    }.getOrNull()
                    if (hookResult != null) return hookResult
                }
                throw IllegalStateException("Server merespons HTTP $code")
            }
        } finally {
            conn?.disconnect()
        }

        val rawMime = contentType?.substringBefore(';')?.trim().orEmpty()
        val isHtmlPage = rawMime.contains("text/html", ignoreCase = true) ||
            rawMime.contains("application/xhtml+xml", ignoreCase = true)

        if (isHtmlPage && !htmlSnippet.isNullOrBlank()) {
            val extracted = SocialMediaExtractor.extractFromHtml(resolvedUrl, htmlSnippet)
            val best = extracted.streams.firstOrNull()
            if (best != null && !best.isHls && best.totalBytes <= 0L) {
                var streamConn: HttpURLConnection? = null
                try {
                    val (openedStream, finalStreamUrl, streamUa) = openResilientGet(
                        initialUrl = best.url,
                        rangeHeader = "bytes=0-0",
                        referer = best.referer ?: resolvedUrl,
                        cookieHeader = cookieHeader,
                        preferredUserAgent = best.userAgent ?: effectiveUa
                    )
                    streamConn = openedStream
                    val sCode = openedStream.responseCode
                    val streamMime = openedStream.contentType?.substringBefore(';')?.trim().orEmpty()
                    if (sCode == HttpURLConnection.HTTP_PARTIAL || sCode in 200..299) {
                        val size = if (sCode == HttpURLConnection.HTTP_PARTIAL) {
                            parseTotalFromContentRange(openedStream.getHeaderField("Content-Range"))
                                ?: contentLengthLongCompat(openedStream)
                        } else {
                            contentLengthLongCompat(openedStream)
                        }
                        val resumeOk = (sCode == HttpURLConnection.HTTP_PARTIAL) ||
                            (openedStream.getHeaderField("Accept-Ranges")?.contains("bytes", ignoreCase = true) == true)
                        val updatedBest = best.copy(
                            url = finalStreamUrl,
                            totalBytes = size,
                            mimeType = streamMime.ifBlank { best.mimeType },
                            userAgent = streamUa ?: best.userAgent
                        )
                        val updatedList = listOf(updatedBest) + extracted.streams.drop(1)
                        return UrlProbeResult(
                            resolvedUrl = updatedBest.url,
                            fileName = updatedBest.fileName,
                            mimeType = updatedBest.mimeType,
                            category = DownloadUtils.classifyCategory(updatedBest.fileName, updatedBest.mimeType),
                            totalBytes = updatedBest.totalBytes,
                            supportsResume = resumeOk,
                            isHlsStream = false,
                            isHtmlPage = true,
                            socialPlatform = extracted.platformName ?: SocialMediaExtractor.detectSocialPlatformName(resolvedUrl),
                            extractedStreams = updatedList,
                            requiresBrowserFallback = false,
                            extractionNote = null
                        )
                    }
                } catch (_: Throwable) {
                } finally {
                    streamConn?.disconnect()
                }
            }
            if (!DownloadUtils.hasDirectBinaryOrArchiveExtension(resolvedUrl)) {
                val ytRescue = runCatching {
                    ytDlpProbeHook?.invoke(resolvedUrl, referer, cookieHeader, effectiveUa)
                }.getOrNull()
                if (ytRescue != null && ytRescue.extractedStreams.isNotEmpty()) {
                    return ytRescue
                }
            }
            return UrlProbeResult(
                resolvedUrl = best?.url ?: resolvedUrl,
                fileName = best?.fileName ?: DownloadUtils.resolveFileName(resolvedUrl, contentDisposition, rawMime),
                mimeType = best?.mimeType ?: rawMime.ifBlank { "text/html" },
                category = best?.let { DownloadUtils.classifyCategory(it.fileName, it.mimeType) }
                    ?: DownloadCategory.VIDEO,
                totalBytes = best?.totalBytes ?: -1L,
                supportsResume = best != null,
                isHlsStream = best?.isHls ?: false,
                isHtmlPage = true,
                socialPlatform = extracted.platformName ?: SocialMediaExtractor.detectSocialPlatformName(resolvedUrl),
                extractedStreams = extracted.streams,
                requiresBrowserFallback = extracted.requiresBrowserFallback,
                extractionNote = extracted.note
            )
        }

        val isHls = DownloadUtils.isHlsUrlOrMime(resolvedUrl, contentType)
        val fileName = DownloadUtils.resolveFileName(resolvedUrl, contentDisposition, contentType, isHls)
        val effectiveMime = StorageExportHelper.resolveEffectiveMimeType(fileName, rawMime)
        val category = DownloadUtils.classifyCategory(fileName, effectiveMime)

        var variants = emptyList<com.sanepo.download.model.HlsVariant>()
        if (isHls) {
            var hlsConn: HttpURLConnection? = null
            try {
                val (opened, finalHlsUrl) = openWithRedirects(
                    initialUrl = resolvedUrl,
                    method = "GET",
                    referer = referer,
                    cookieHeader = cookieHeader,
                    userAgent = effectiveUa,
                    acceptEncoding = "gzip, deflate"
                )
                hlsConn = opened
                resolvedUrl = finalHlsUrl
                if (opened.responseCode in 200..299) {
                    val playlistText = openDecodedInputStream(opened).bufferedReader(Charsets.UTF_8).use { it.readText() }
                    val parsed = HlsPlaylistParser.parse(resolvedUrl, playlistText)
                    if (parsed.isMasterPlaylist) {
                        variants = parsed.variants
                    }
                }
            } catch (_: Throwable) {
            } finally {
                hlsConn?.disconnect()
            }
        }

        return UrlProbeResult(
            resolvedUrl = resolvedUrl,
            fileName = fileName,
            mimeType = effectiveMime,
            category = category,
            totalBytes = totalBytes,
            supportsResume = if (isHls) true else supportsResume,
            isHlsStream = isHls,
            hlsVariants = variants,
            isHtmlPage = isHtmlPage,
            socialPlatform = SocialMediaExtractor.detectSocialPlatformName(resolvedUrl)
        )
    }

    private fun probeYoutubeVideo(
        rawUrl: String,
        videoId: String,
        referer: String?,
        cookieHeader: String?
    ): UrlProbeResult? {
        val ytCookies = mergeCookies(
            cookieHeader,
            runCatching { cookieLookup?.invoke("https://www.youtube.com/watch?v=$videoId") }.getOrNull()
        )
        val platform = if (rawUrl.lowercase(Locale.ROOT).contains("/shorts/")) "YouTube Shorts" else "YouTube"
        val canonicalWatchUrl = "https://www.youtube.com/watch?v=$videoId"

        for (profile in SocialMediaExtractor.YOUTUBE_INNERTUBE_CLIENTS) {
            var conn: HttpURLConnection? = null
            try {
                val payload = SocialMediaExtractor.buildInnertubePlayerRequestBody(videoId, profile)
                val headers = buildMap {
                    put("Content-Type", "application/json")
                    put("X-YouTube-Client-Name", profile.clientHeaderId)
                    put("X-YouTube-Client-Version", profile.clientVersion)
                    put("Origin", "https://www.youtube.com")
                }
                val (opened, _) = openWithRedirects(
                    initialUrl = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false",
                    method = "POST",
                    referer = canonicalWatchUrl,
                    cookieHeader = ytCookies,
                    userAgent = profile.userAgent,
                    acceptHeader = "application/json",
                    acceptEncoding = "gzip, deflate",
                    extraHeaders = headers,
                    postBodyUtf8 = payload,
                    connectTimeoutMs = 15_000,
                    readTimeoutMs = 20_000
                )
                conn = opened
                if (opened.responseCode !in 200..299) continue
                val jsonText = readBoundedUtf8(openDecodedInputStream(opened), maxBytes = 650 * 1024)
                val candidateStreams = SocialMediaExtractor.extractYoutubeStreamsFromPlayerJson(
                    playerJsonText = jsonText,
                    fallbackTitle = platform,
                    clientUserAgent = profile.userAgent,
                    pageReferer = canonicalWatchUrl
                )
                if (candidateStreams.isEmpty()) continue

                // Pre-flight verify candidate streams to confirm 200/206 (eliminates returning a 403 stream!)
                val verifiedStreams = candidateStreams.filter { st ->
                    verifyStreamAccessible(st.url, st.referer ?: canonicalWatchUrl, ytCookies, st.userAgent ?: profile.userAgent)
                }
                if (verifiedStreams.isNotEmpty()) {
                    val best = verifiedStreams.first()
                    return UrlProbeResult(
                        resolvedUrl = best.url,
                        fileName = best.fileName,
                        mimeType = best.mimeType,
                        category = DownloadUtils.classifyCategory(best.fileName, best.mimeType),
                        totalBytes = best.totalBytes,
                        supportsResume = !best.isHls,
                        isHlsStream = best.isHls,
                        isHtmlPage = true,
                        socialPlatform = platform,
                        extractedStreams = verifiedStreams,
                        requiresBrowserFallback = false,
                        extractionNote = null
                    )
                }
            } catch (_: Throwable) {
            } finally {
                conn?.disconnect()
            }
        }
        return null
    }

    /** Verifies a candidate media URL responds 200 or 206 with the given UA/Referer instead of HTTP 403. */
    private fun verifyStreamAccessible(
        streamUrl: String,
        referer: String?,
        cookieHeader: String?,
        userAgent: String?
    ): Boolean {
        var c: HttpURLConnection? = null
        return try {
            val rangeHdr = if (streamUrl.contains(".m3u8", ignoreCase = true)) null else "bytes=0-127"
            val (opened, _) = openWithRedirects(
                initialUrl = streamUrl,
                method = "GET",
                rangeHeader = rangeHdr,
                referer = referer,
                cookieHeader = cookieHeader,
                userAgent = userAgent,
                connectTimeoutMs = 10_000,
                readTimeoutMs = 10_000
            )
            c = opened
            opened.responseCode in 200..299
        } catch (_: Throwable) {
            false
        } finally {
            c?.disconnect()
        }
    }

    private fun mergeCookies(vararg parts: String?): String? {
        val seen = LinkedHashMap<String, String>()
        for (part in parts) {
            if (part.isNullOrBlank()) continue
            for (token in part.split(';')) {
                val trimmed = token.trim()
                if (trimmed.isEmpty() || !trimmed.contains('=')) continue
                val key = trimmed.substringBefore('=').trim()
                if (key.isNotEmpty() && !seen.containsKey(key)) {
                    seen[key] = trimmed
                }
            }
        }
        return if (seen.isEmpty()) null else seen.values.joinToString("; ")
    }

    fun readBoundedUtf8(input: InputStream, maxBytes: Int = 512 * 1024): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        input.use { stream ->
            while (total < maxBytes) {
                val toRead = minOf(buf.size, maxBytes - total)
                val n = stream.read(buf, 0, toRead)
                if (n < 0) break
                if (n > 0) {
                    out.write(buf, 0, n)
                    total += n
                }
            }
        }
        return out.toString("UTF-8")
    }

    fun parseTotalFromContentRange(header: String?): Long? {
        if (header.isNullOrBlank()) return null
        val slash = header.substringAfter('/', "").trim()
        return slash.toLongOrNull()?.takeIf { it > 0L }
    }

    @Suppress("DEPRECATION")
    fun contentLengthLongCompat(conn: HttpURLConnection): Long {
        val len = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            conn.contentLengthLong
        } else {
            conn.contentLength.toLong()
        }
        return if (len > 0L) len else -1L
    }
}
