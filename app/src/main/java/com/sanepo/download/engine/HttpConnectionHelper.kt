package com.sanepo.download.engine

import android.os.Build
import com.sanepo.download.model.UrlProbeResult
import java.net.HttpURLConnection
import java.net.URL

object HttpConnectionHelper {

    const val DEFAULT_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0 Mobile Safari/537.36 SanepoDM/1.1"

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

            if (code == HttpURLConnection.HTTP_PARTIAL) {
                supportsResume = true
                val cr = conn.getHeaderField("Content-Range")
                totalBytes = parseTotalFromContentRange(cr) ?: contentLengthLongCompat(conn)
                runCatching { conn.inputStream?.close() }
            } else if (code in 200..299) {
                totalBytes = contentLengthLongCompat(conn)
                val ar = conn.getHeaderField("Accept-Ranges")
                supportsResume = ar?.contains("bytes", ignoreCase = true) == true
                // Abort immediately without reading body if server ignored Range and sent 200 OK
                conn.disconnect()
                conn = null
            } else if (code == HttpURLConnection.HTTP_FORBIDDEN || code == HttpURLConnection.HTTP_UNAUTHORIZED || code == 416) {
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

        val isHls = DownloadUtils.isHlsUrlOrMime(resolvedUrl, contentType)
        val fileName = DownloadUtils.resolveFileName(resolvedUrl, contentDisposition, contentType, isHls)
        val rawMime = contentType?.substringBefore(';')?.trim().orEmpty()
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
            hlsVariants = variants
        )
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
