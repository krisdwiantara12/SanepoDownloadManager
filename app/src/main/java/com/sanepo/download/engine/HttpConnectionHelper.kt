package com.sanepo.download.engine

import android.os.Build
import com.sanepo.download.model.UrlProbeResult
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

object HttpConnectionHelper {

    const val DEFAULT_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0 Mobile Safari/537.36 SanepoDM/1.3"
    const val DESKTOP_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36"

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

    fun openWithRedirects(
        initialUrl: String,
        method: String = "GET",
        rangeHeader: String? = null,
        referer: String? = null,
        cookieHeader: String? = null,
        userAgent: String? = null,
        acceptHeader: String? = "*/*",
        connectTimeoutMs: Int = 15_000,
        readTimeoutMs: Int = 25_000,
        maxRedirects: Int = 8
    ): Pair<HttpURLConnection, String> {
        val originClean = initialUrl.trim()
        var currentUrl = originClean
        var redirects = 0
        val redirectCookiesByRoot = HashMap<String, MutableList<String>>()

        while (true) {
            val hostKey = runCatching { URL(currentUrl).host.lowercase() }.getOrDefault("")
            val collectedCookies = redirectCookiesByRoot[hostKey]?.joinToString("; ")
            val effectiveCookie = buildString {
                if (!cookieHeader.isNullOrBlank() && DownloadUtils.isSameOrSubdomain(originClean, currentUrl)) {
                    append(cookieHeader.trim())
                }
                if (!collectedCookies.isNullOrBlank()) {
                    if (isNotEmpty()) append("; ")
                    append(collectedCookies)
                }
            }.ifBlank { null }

            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                instanceFollowRedirects = false
                useCaches = false
                setRequestProperty("User-Agent", userAgent?.ifBlank { null } ?: DEFAULT_USER_AGENT)
                setRequestProperty("Accept", acceptHeader ?: "*/*")
                setRequestProperty("Accept-Encoding", "identity")
                if (!referer.isNullOrBlank()) setRequestProperty("Referer", referer)
                if (!effectiveCookie.isNullOrBlank()) setRequestProperty("Cookie", effectiveCookie)
                if (!rangeHeader.isNullOrBlank()) setRequestProperty("Range", rangeHeader)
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
                currentUrl = URL(URL(currentUrl), loc).toString()
                redirects++
                continue
            }
            return conn to currentUrl
        }
    }

    fun probeUrl(
        rawUrl: String,
        referer: String? = null,
        cookieHeader: String? = null,
        userAgent: String? = null
    ): UrlProbeResult {
        var resolvedUrl = rawUrl.trim()
        var contentDisposition: String? = null
        var contentType: String? = null
        var totalBytes = -1L
        var supportsResume = false
        var htmlSnippet: String? = null

        var conn: HttpURLConnection? = null
        try {
            val (opened, finalUrl) = openWithRedirects(
                initialUrl = rawUrl,
                method = "GET",
                rangeHeader = "bytes=0-0",
                referer = referer,
                cookieHeader = cookieHeader,
                userAgent = userAgent,
                readTimeoutMs = 15_000
            )
            conn = opened
            resolvedUrl = finalUrl
            val code = conn.responseCode
            contentDisposition = conn.getHeaderField("Content-Disposition")
            contentType = conn.contentType
            val rawMimeLower = contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val isHtmlResponse = rawMimeLower.contains("text/html") || rawMimeLower.contains("application/xhtml+xml")

            if (isHtmlResponse && code in 200..299) {
                // Server returned an HTML page (social video / share link / web page): fetch up to 512 KB via full GET to extract video streams
                conn.disconnect()
                conn = null
                val (htmlConn, htmlUrl) = openWithRedirects(
                    initialUrl = resolvedUrl,
                    method = "GET",
                    referer = referer,
                    cookieHeader = cookieHeader,
                    userAgent = userAgent,
                    readTimeoutMs = 15_000
                )
                conn = htmlConn
                resolvedUrl = htmlUrl
                if (htmlConn.responseCode in 200..299) {
                    htmlSnippet = readBoundedUtf8(htmlConn.inputStream, maxBytes = 512 * 1024)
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
            } else if (code == HttpURLConnection.HTTP_BAD_REQUEST ||
                code == HttpURLConnection.HTTP_FORBIDDEN ||
                code == HttpURLConnection.HTTP_UNAUTHORIZED ||
                code == 405 ||
                code == 416 ||
                code == 501
            ) {
                conn.disconnect()
                conn = null
                val (headConn, headUrl) = openWithRedirects(
                    initialUrl = rawUrl,
                    method = "HEAD",
                    referer = referer,
                    cookieHeader = cookieHeader,
                    userAgent = userAgent
                )
                conn = headConn
                resolvedUrl = headUrl
                if (headConn.responseCode in 200..299) {
                    contentDisposition = headConn.getHeaderField("Content-Disposition")
                    contentType = headConn.contentType
                    totalBytes = contentLengthLongCompat(headConn)
                    supportsResume = headConn.getHeaderField("Accept-Ranges")
                        ?.contains("bytes", ignoreCase = true) == true
                }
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
                // Probe direct video/file URL for exact size & HTTP 206 multi-segment support
                var streamConn: HttpURLConnection? = null
                try {
                    val (openedStream, finalStreamUrl) = openWithRedirects(
                        initialUrl = best.url,
                        method = "GET",
                        rangeHeader = "bytes=0-0",
                        referer = resolvedUrl,
                        cookieHeader = cookieHeader,
                        userAgent = userAgent,
                        readTimeoutMs = 12_000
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
                            mimeType = streamMime.ifBlank { best.mimeType }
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
            return UrlProbeResult(
                resolvedUrl = best?.url ?: resolvedUrl,
                fileName = best?.fileName ?: DownloadUtils.resolveFileName(resolvedUrl, contentDisposition, rawMime),
                mimeType = best?.mimeType ?: rawMime.ifBlank { "text/html" },
                category = best?.let { DownloadUtils.classifyCategory(it.fileName, it.mimeType) }
                    ?: com.sanepo.download.model.DownloadCategory.VIDEO,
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
                    userAgent = userAgent
                )
                hlsConn = opened
                resolvedUrl = finalHlsUrl
                if (opened.responseCode in 200..299) {
                    val playlistText = opened.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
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
