package com.sanepo.download.engine

import com.sanepo.download.model.HlsVariant
import java.net.URL
import java.util.Locale

data class HlsKeyInfo(
    val method: String,
    val keyUri: String?,
    val ivBytes: ByteArray?
)

data class HlsMediaSegment(
    val index: Int,
    val mediaSequence: Long,
    val url: String,
    val durationSec: Double,
    val keyInfo: HlsKeyInfo?
)

data class HlsParseOutcome(
    val isMasterPlaylist: Boolean,
    val variants: List<HlsVariant> = emptyList(),
    val initMapUrl: String? = null,
    val segments: List<HlsMediaSegment> = emptyList()
)

object HlsPlaylistParser {

    fun parse(baseUrl: String, playlistText: String): HlsParseOutcome {
        val lines = playlistText.split('\n', '\r')
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        val variants = mutableListOf<HlsVariant>()
        var pendingStreamInf: String? = null
        for (line in lines) {
            if (line.startsWith("#EXT-X-STREAM-INF:", ignoreCase = true)) {
                pendingStreamInf = line
                continue
            }
            if (!line.startsWith("#") && pendingStreamInf != null) {
                val attrs = pendingStreamInf.substringAfter(":")
                val bw = Regex("""BANDWIDTH=(\d+)""", RegexOption.IGNORE_CASE)
                    .find(attrs)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                val res = Regex("""RESOLUTION=(\d+x\d+)""", RegexOption.IGNORE_CASE)
                    .find(attrs)?.groupValues?.get(1) ?: ""
                val resolvedUrl = resolveRelativeUrl(baseUrl, line)
                val heightLabel = res.substringAfter('x', "").takeIf { it.isNotEmpty() }?.let { "${it}p" }
                val label = when {
                    heightLabel != null && bw > 0L -> "$heightLabel (${bw / 1000} kbps)"
                    heightLabel != null -> heightLabel
                    bw > 0L -> "${bw / 1000} kbps"
                    else -> "Kualitas Standar"
                }
                variants.add(HlsVariant(label = label, bandwidthBps = bw, resolution = res, url = resolvedUrl))
                pendingStreamInf = null
            }
        }
        if (variants.isNotEmpty()) {
            return HlsParseOutcome(
                isMasterPlaylist = true,
                variants = variants.sortedByDescending { it.bandwidthBps }
            )
        }

        val segments = mutableListOf<HlsMediaSegment>()
        var currentKey: HlsKeyInfo? = null
        var initMapUrl: String? = null
        var nextDuration = 0.0
        var seqIndex = 0L
        for (line in lines) {
            when {
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:", ignoreCase = true) -> {
                    seqIndex = line.substringAfter(':').trim().toLongOrNull() ?: 0L
                }
                line.startsWith("#EXT-X-MAP:", ignoreCase = true) -> {
                    val uriRaw = Regex("""URI="([^"]+)"""", RegexOption.IGNORE_CASE)
                        .find(line)?.groupValues?.get(1)
                    if (!uriRaw.isNullOrBlank() && initMapUrl == null) {
                        initMapUrl = resolveRelativeUrl(baseUrl, uriRaw)
                    }
                }
                line.startsWith("#EXT-X-KEY:", ignoreCase = true) -> {
                    currentKey = parseKeyLine(baseUrl, line)
                }
                line.startsWith("#EXTINF:", ignoreCase = true) -> {
                    nextDuration = line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 0.0
                }
                !line.startsWith("#") -> {
                    val segUrl = resolveRelativeUrl(baseUrl, line)
                    segments.add(
                        HlsMediaSegment(
                            index = segments.size,
                            mediaSequence = seqIndex,
                            url = segUrl,
                            durationSec = nextDuration,
                            keyInfo = currentKey
                        )
                    )
                    nextDuration = 0.0
                    seqIndex++
                }
            }
        }
        return HlsParseOutcome(
            isMasterPlaylist = false,
            initMapUrl = initMapUrl,
            segments = segments
        )
    }

    /** RFC 8216 Section 5.2: Default AES-128 IV is big-endian binary representation of media sequence number. */
    fun sequenceToIvBytes(seq: Long): ByteArray {
        val iv = ByteArray(16)
        for (i in 0 until 8) {
            iv[15 - i] = ((seq ushr (i * 8)) and 0xFFL).toByte()
        }
        return iv
    }

    private fun parseKeyLine(baseUrl: String, line: String): HlsKeyInfo {
        val method = Regex("""METHOD=([A-Za-z0-9\-]+)""", RegexOption.IGNORE_CASE)
            .find(line)?.groupValues?.get(1)?.uppercase(Locale.ROOT) ?: "NONE"
        val uriRaw = Regex("""URI="([^"]+)"""", RegexOption.IGNORE_CASE)
            .find(line)?.groupValues?.get(1)
        val ivHex = Regex("""IV=0x([0-9A-Fa-f]+)""", RegexOption.IGNORE_CASE)
            .find(line)?.groupValues?.get(1)
        val ivBytes = ivHex?.let { decodeHex16(it) }
        return HlsKeyInfo(
            method = method,
            keyUri = uriRaw?.let { resolveRelativeUrl(baseUrl, it) },
            ivBytes = ivBytes
        )
    }

    fun resolveRelativeUrl(baseUrl: String, ref: String): String {
        return try {
            URL(URL(baseUrl), ref).toString()
        } catch (_: Throwable) {
            ref
        }
    }

    private fun decodeHex16(hex: String): ByteArray? {
        val padded = hex.padStart(32, '0').takeLast(32)
        val out = ByteArray(16)
        for (i in 0 until 16) {
            val hi = Character.digit(padded[i * 2], 16)
            val lo = Character.digit(padded[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }
}
