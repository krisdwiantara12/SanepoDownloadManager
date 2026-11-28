package com.sanepo.download.engine

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

data class YouTubePoTokens(
    val visitorData: String,
    val streamingPoToken: String,
    val playerPoToken: String?
)

/**
 * Generates YouTube Proof-of-Origin (PO) Tokens natively on-device using BotGuard inside a sandboxed
 * offline WebView (`blockNetworkLoads = true`), avoiding external token servers and keeping 0% idle drain.
 */
object YouTubePoTokenProvider {

    private const val GOOGLE_API_KEY = "AIzaSyDyT5W0Jh49F30Pqqtyfdf7pDLFKLJoAnw"
    private const val REQUEST_KEY = "O43z0dpjhgX20SCx4KAo"
    private const val JS_BRIDGE = "SanepoBotGuard"
    private const val DESKTOP_CHROME_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val sessionLock = Any()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    @Volatile
    private var cachedSession: BotGuardSession? = null

    @Volatile
    private var cachedVisitorData: String? = null

    @Volatile
    private var cachedStreamingPot: String? = null

    fun mintTokens(context: Context, videoId: String?): YouTubePoTokens? {
        return runCatching {
            val appCtx = context.applicationContext
            val (session, visitorData, streamingPot) = ensureSessionLocked(appCtx)
            val playerPot = if (!videoId.isNullOrBlank()) {
                runCatching { session.mintPoToken(videoId) }.getOrNull()
            } else null
            YouTubePoTokens(
                visitorData = visitorData,
                streamingPoToken = streamingPot,
                playerPoToken = playerPot
            )
        }.getOrNull()
    }

    fun release() {
        val toClose: BotGuardSession?
        synchronized(sessionLock) {
            toClose = cachedSession
            cachedSession = null
            cachedVisitorData = null
            cachedStreamingPot = null
        }
        toClose?.close()
    }

    private fun ensureSessionLocked(appCtx: Context): Triple<BotGuardSession, String, String> {
        synchronized(sessionLock) {
            val current = cachedSession
            val curVd = cachedVisitorData
            val curSpot = cachedStreamingPot
            if (current != null && !current.isExpired() && !curVd.isNullOrBlank() && !curSpot.isNullOrBlank()) {
                return Triple(current, curVd, curSpot)
            }
            current?.close()
            cachedSession = null

            val visitorData = fetchVisitorData()
                ?: throw IllegalStateException("Gagal mengambil visitorData Innertube")
            val newSession = createInitializedSession(appCtx)
            val streamingPot = try {
                newSession.mintPoToken(visitorData)
            } catch (t: Throwable) {
                newSession.close()
                throw t
            }
            cachedSession = newSession
            cachedVisitorData = visitorData
            cachedStreamingPot = streamingPot
            return Triple(newSession, visitorData, streamingPot)
        }
    }

    private fun createInitializedSession(appCtx: Context): BotGuardSession {
        val htmlTemplate = appCtx.assets.open("po_token.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
        val createBody = makeBotguardServiceRequest(
            "https://www.youtube.com/api/jnn/v1/Create",
            JSONArray(listOf(REQUEST_KEY)).toString()
        )
        val challengeJson = parseChallengeDataJson(createBody)

        val readyLatch = CountDownLatch(1)
        val initError = AtomicReference<Throwable?>(null)
        val sessionRef = AtomicReference<BotGuardSession?>(null)

        mainHandler.post {
            try {
                val session = BotGuardSession(appCtx, challengeJson, readyLatch, initError)
                sessionRef.set(session)
                session.start(htmlTemplate)
            } catch (t: Throwable) {
                initError.compareAndSet(null, t)
                readyLatch.countDown()
            }
        }

        if (!readyLatch.await(18L, TimeUnit.SECONDS)) {
            sessionRef.get()?.close()
            throw IllegalStateException("Timeout inisialisasi BotGuard WebView")
        }
        val err = initError.get()
        if (err != null) {
            sessionRef.get()?.close()
            throw err
        }
        return sessionRef.get() ?: throw IllegalStateException("WebView BotGuard tidak tersedia")
    }

    private class BotGuardSession(
        appCtx: Context,
        private val challengeJson: String,
        private val readyLatch: CountDownLatch,
        private val initError: AtomicReference<Throwable?>
    ) {
        private val webView = WebView(appCtx)
        private val pendingLatches = ConcurrentHashMap<String, CountDownLatch>()
        private val pendingResults = ConcurrentHashMap<String, String>()
        private val pendingErrors = ConcurrentHashMap<String, String>()

        @Volatile
        private var expiresAtMs: Long = Long.MAX_VALUE

        @Volatile
        private var closed: Boolean = false

        init {
            webView.settings.apply {
                @Suppress("SetJavaScriptEnabled")
                javaScriptEnabled = true
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    safeBrowsingEnabled = false
                }
                userAgentString = DESKTOP_CHROME_UA
                blockNetworkLoads = true
            }
            webView.addJavascriptInterface(this, JS_BRIDGE)
        }

        fun start(htmlTemplate: String) {
            val injected = htmlTemplate.replaceFirst(
                "</script>",
                "\n$JS_BRIDGE.onHtmlReady();</script>"
            )
            webView.loadDataWithBaseURL("https://www.youtube.com", injected, "text/html", "utf-8", null)
        }

        @JavascriptInterface
        fun onHtmlReady() {
            mainHandler.post {
                if (closed) return@post
                webView.evaluateJavascript(
                    """
                    try {
                        var challengeObj = $challengeJson;
                        runBotGuard(challengeObj).then(function (res) {
                            this.webPoSignalOutput = res.webPoSignalOutput;
                            $JS_BRIDGE.onBotguardResponse(res.botguardResponse);
                        }, function (err) {
                            $JS_BRIDGE.onBotguardError(String(err));
                        });
                    } catch (e) {
                        $JS_BRIDGE.onBotguardError(String(e));
                    }
                    """.trimIndent(),
                    null
                )
            }
        }

        @JavascriptInterface
        fun onBotguardError(error: String) {
            initError.compareAndSet(null, IllegalStateException("BotGuard JS error: $error"))
            readyLatch.countDown()
        }

        @JavascriptInterface
        fun onBotguardResponse(botguardResponse: String) {
            Thread({
                try {
                    val payload = JSONArray(listOf(REQUEST_KEY, botguardResponse)).toString()
                    val genResp = makeBotguardServiceRequest(
                        "https://www.youtube.com/api/jnn/v1/GenerateIT",
                        payload
                    )
                    val (integrityTokenJs, ttlSec) = parseIntegrityTokenDataJson(genResp)
                    expiresAtMs = System.currentTimeMillis() + ((ttlSec - 600L).coerceAtLeast(300L) * 1000L)
                    mainHandler.post {
                        if (closed) {
                            readyLatch.countDown()
                            return@post
                        }
                        webView.evaluateJavascript("this.integrityToken = $integrityTokenJs;") {
                            readyLatch.countDown()
                        }
                    }
                } catch (t: Throwable) {
                    initError.compareAndSet(null, t)
                    readyLatch.countDown()
                }
            }, "SanepoBotGuardIT").apply { isDaemon = true }.start()
        }

        fun mintPoToken(identifier: String): String {
            if (closed) throw IllegalStateException("BotGuard session closed")
            val latch = CountDownLatch(1)
            pendingLatches[identifier] = latch
            val quotedId = JSONObject.quote(identifier)
            val u8Id = stringToUint8ArrayJs(identifier)
            mainHandler.post {
                if (closed) {
                    pendingErrors[identifier] = "Session closed"
                    pendingLatches.remove(identifier)?.countDown()
                    return@post
                }
                webView.evaluateJavascript(
                    """
                    try {
                        var idKey = $quotedId;
                        var u8Id = $u8Id;
                        var potU8 = obtainPoToken(webPoSignalOutput, integrityToken, u8Id);
                        var csv = "";
                        for (var i = 0; i < potU8.length; i++) {
                            if (i !== 0) csv += ",";
                            csv += potU8[i];
                        }
                        $JS_BRIDGE.onPoTokenSuccess(idKey, csv);
                    } catch (e) {
                        $JS_BRIDGE.onPoTokenFail($quotedId, String(e));
                    }
                    """.trimIndent(),
                    null
                )
            }
            if (!latch.await(10L, TimeUnit.SECONDS)) {
                pendingLatches.remove(identifier)
                throw IllegalStateException("Timeout membuat PO Token")
            }
            val errMsg = pendingErrors.remove(identifier)
            if (errMsg != null) {
                throw IllegalStateException(errMsg)
            }
            val csv = pendingResults.remove(identifier)
                ?: throw IllegalStateException("Hasil PO Token kosong")
            return u8CsvToBase64Url(csv)
        }

        @JavascriptInterface
        fun onPoTokenSuccess(identifier: String, csvBytes: String) {
            pendingResults[identifier] = csvBytes
            pendingLatches.remove(identifier)?.countDown()
        }

        @JavascriptInterface
        fun onPoTokenFail(identifier: String, error: String) {
            pendingErrors[identifier] = error
            pendingLatches.remove(identifier)?.countDown()
        }

        fun isExpired(): Boolean = closed || System.currentTimeMillis() >= expiresAtMs

        fun close() {
            if (closed) return
            closed = true
            mainHandler.post {
                runCatching {
                    webView.clearHistory()
                    webView.loadUrl("about:blank")
                    webView.onPause()
                    webView.removeAllViews()
                    webView.destroy()
                }
            }
        }
    }

    private fun fetchVisitorData(): String? {
        var conn: HttpURLConnection? = null
        return try {
            val payload = JSONObject().put(
                "context",
                JSONObject().put(
                    "client",
                    JSONObject()
                        .put("clientName", "WEB")
                        .put("clientVersion", "2.20261101.00.00")
                        .put("hl", "en")
                        .put("gl", "US")
                )
            ).toString()
            conn = (URL("https://www.youtube.com/youtubei/v1/visitor_id?prettyPrint=false").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 10_000
                readTimeout = 12_000
                doOutput = true
                setRequestProperty("User-Agent", DESKTOP_CHROME_UA)
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Origin", "https://www.youtube.com")
                setRequestProperty("Referer", "https://www.youtube.com/")
                outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            }
            if (conn.responseCode !in 200..299) return null
            val respStr = HttpConnectionHelper.openDecodedInputStream(conn).bufferedReader(Charsets.UTF_8).use { it.readText() }
            val rawVd = JSONObject(respStr).optJSONObject("responseContext")?.optString("visitorData").orEmpty().trim()
            if (rawVd.isEmpty()) null else rawVd
        } catch (_: Throwable) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun makeBotguardServiceRequest(url: String, jsonBody: String): String {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 12_000
                readTimeout = 15_000
                doOutput = true
                setRequestProperty("User-Agent", DESKTOP_CHROME_UA)
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Content-Type", "application/json+protobuf")
                setRequestProperty("x-goog-api-key", GOOGLE_API_KEY)
                setRequestProperty("x-user-agent", "grpc-web-javascript/0.1")
                outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("BotGuard HTTP $code")
            }
            return HttpConnectionHelper.openDecodedInputStream(conn).bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn?.disconnect()
        }
    }

    fun parseChallengeDataJson(rawChallengeData: String): String {
        val scrambled = JSONArray(rawChallengeData)
        val challengeData = if (scrambled.length() > 1 && scrambled.opt(1) is String) {
            JSONArray(descrambleChallenge(scrambled.getString(1)))
        } else {
            scrambled.getJSONArray(1)
        }

        val messageId = challengeData.getString(0)
        val interpreterHash = challengeData.getString(3)
        val program = challengeData.getString(4)
        val globalName = challengeData.getString(5)
        val clientExperimentsStateBlob = challengeData.optString(7, "")

        val safeScriptArr = challengeData.optJSONArray(1)
        var safeScript: String? = null
        if (safeScriptArr != null) {
            for (i in 0 until safeScriptArr.length()) {
                val item = safeScriptArr.opt(i)
                if (item is String) {
                    safeScript = item
                    break
                }
            }
        }
        val trustedResourceArr = challengeData.optJSONArray(2)
        var trustedResource: String? = null
        if (trustedResourceArr != null) {
            for (i in 0 until trustedResourceArr.length()) {
                val item = trustedResourceArr.opt(i)
                if (item is String) {
                    trustedResource = item
                    break
                }
            }
        }

        val interpJson = JSONObject().apply {
            put("privateDoNotAccessOrElseSafeScriptWrappedValue", safeScript ?: JSONObject.NULL)
            put("privateDoNotAccessOrElseTrustedResourceUrlWrappedValue", trustedResource ?: JSONObject.NULL)
        }
        return JSONObject().apply {
            put("messageId", messageId)
            put("interpreterJavascript", interpJson)
            put("interpreterHash", interpreterHash)
            put("program", program)
            put("globalName", globalName)
            put("clientExperimentsStateBlob", clientExperimentsStateBlob)
        }.toString()
    }

    fun parseIntegrityTokenDataJson(rawIntegrityData: String): Pair<String, Long> {
        val arr = JSONArray(rawIntegrityData)
        val tokenJs = bytesToUint8ArrayJs(decodeBase64Url(arr.getString(0)))
        val ttlSec = arr.getLong(1)
        return tokenJs to ttlSec
    }

    fun descrambleChallenge(scrambledChallenge: String): String {
        val bytes = decodeBase64Url(scrambledChallenge)
        val shifted = ByteArray(bytes.size) { idx ->
            ((bytes[idx].toInt() and 0xFF) + 97).toByte()
        }
        return String(shifted, Charsets.UTF_8)
    }

    fun stringToUint8ArrayJs(identifier: String): String {
        return bytesToUint8ArrayJs(identifier.toByteArray(Charsets.UTF_8))
    }

    fun u8CsvToBase64Url(csv: String): String {
        val parts = csv.split(',').filter { it.isNotEmpty() }
        val bytes = ByteArray(parts.size) { i ->
            parts[i].trim().toInt().coerceIn(0, 255).toByte()
        }
        return encodeBase64Url(bytes)
    }

    private fun bytesToUint8ArrayJs(bytes: ByteArray): String {
        val sb = StringBuilder("new Uint8Array([")
        for (i in bytes.indices) {
            if (i > 0) sb.append(',')
            sb.append(bytes[i].toInt() and 0xFF)
        }
        sb.append("])")
        return sb.toString()
    }

    fun decodeBase64Url(raw: String): ByteArray {
        val clean = raw.trim()
            .replace('-', '+')
            .replace('_', '/')
            .replace('.', '=')
        val padded = when (clean.length % 4) {
            2 -> "$clean=="
            3 -> "$clean="
            else -> clean
        }
        val inv = IntArray(256) { -1 }
        val alpha = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        for (i in alpha.indices) inv[alpha[i].code] = i
        val out = ByteArrayOutputStream(padded.length * 3 / 4)
        var i = 0
        while (i + 3 < padded.length) {
            val c0 = inv[padded[i].code.coerceIn(0, 255)]
            val c1 = inv[padded[i + 1].code.coerceIn(0, 255)]
            val c2 = if (padded[i + 2] == '=') -2 else inv[padded[i + 2].code.coerceIn(0, 255)]
            val c3 = if (padded[i + 3] == '=') -2 else inv[padded[i + 3].code.coerceIn(0, 255)]
            if (c0 < 0 || c1 < 0) break
            out.write((c0 shl 2) or (c1 ushr 4))
            if (c2 >= 0) {
                out.write(((c1 and 0x0F) shl 4) or (c2 ushr 2))
                if (c3 >= 0) {
                    out.write(((c2 and 0x03) shl 6) or c3)
                }
            }
            i += 4
        }
        return out.toByteArray()
    }

    fun encodeBase64Url(bytes: ByteArray): String {
        val alpha = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        val sb = StringBuilder((bytes.size * 4 + 2) / 3)
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            val hasB1 = i + 1 < bytes.size
            val hasB2 = i + 2 < bytes.size
            val b1 = if (hasB1) bytes[i + 1].toInt() and 0xFF else 0
            val b2 = if (hasB2) bytes[i + 2].toInt() and 0xFF else 0
            sb.append(alpha[b0 ushr 2])
            sb.append(alpha[((b0 and 0x03) shl 4) or (b1 ushr 4)])
            sb.append(if (hasB1) alpha[((b1 and 0x0F) shl 2) or (b2 ushr 6)] else '=')
            sb.append(if (hasB2) alpha[b2 and 0x3F] else '=')
            i += 3
        }
        return sb.toString()
    }
}
