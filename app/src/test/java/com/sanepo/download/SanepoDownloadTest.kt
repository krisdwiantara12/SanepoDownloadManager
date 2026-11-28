package com.sanepo.download

import com.sanepo.download.engine.AppUpdateManager
import com.sanepo.download.engine.DownloadStore
import com.sanepo.download.engine.DownloadUtils
import com.sanepo.download.engine.HlsPlaylistParser
import com.sanepo.download.engine.HttpConnectionHelper
import com.sanepo.download.engine.SpeedLimiter
import com.sanepo.download.model.DownloadCategory
import com.sanepo.download.model.DownloadStatus
import com.sanepo.download.model.DownloadTask
import com.sanepo.download.model.SegmentState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SanepoDownloadTest {

    @Test
    fun segmentPlannerCoversFullByteRangeContiguouslyWithoutGaps() {
        val total = 10_485_763L // uneven odd size > 10 MB
        val segments = DownloadUtils.planSegments(total, requestedConnections = 8)
        assertEquals(8, segments.size)
        assertEquals(0L, segments.first().startByte)
        assertEquals(total - 1L, segments.last().endByte)
        var sumLen = 0L
        for (i in segments.indices) {
            sumLen += segments[i].lengthBytes()
            if (i > 0) {
                assertEquals(segments[i - 1].endByte + 1L, segments[i].startByte)
            }
        }
        assertEquals(total, sumLen)

        // Tiny file smaller than chunk threshold falls back cleanly to 1 connection
        val smallSegs = DownloadUtils.planSegments(120_000L, requestedConnections = 12)
        assertEquals(1, smallSegs.size)
        assertEquals(120_000L, smallSegs.first().lengthBytes())
    }

    @Test
    fun filenameExtractorResolvesRfc5987AndClassifiesCategories() {
        val nameUtf8 = DownloadUtils.resolveFileName(
            url = "https://cdn.example.com/download?id=42",
            contentDisposition = "attachment; filename*=UTF-8''Rilis%20Aplikasi%20Sanepo.apk",
            mimeType = "application/vnd.android.package-archive"
        )
        assertEquals("Rilis Aplikasi Sanepo.apk", nameUtf8)
        assertEquals(DownloadCategory.PROGRAM, DownloadUtils.classifyCategory(nameUtf8))

        val hlsName = DownloadUtils.resolveFileName(
            url = "https://stream.example.com/live/master.m3u8?token=abc",
            contentDisposition = null,
            mimeType = "application/vnd.apple.mpegurl",
            isHls = true
        )
        assertEquals("master.mp4", hlsName)
        assertEquals(DownloadCategory.VIDEO, DownloadUtils.classifyCategory(hlsName))

        assertEquals(DownloadCategory.MUSIC, DownloadUtils.classifyCategory("lagu.flac"))
        assertEquals(DownloadCategory.ARCHIVE, DownloadUtils.classifyCategory("backup.7z"))
        assertEquals(DownloadCategory.DOCUMENT, DownloadUtils.classifyCategory("panduan.pdf"))
    }

    @Test
    fun batchWildcardExpandsPaddedSequenceAndFiltersInvalidLines() {
        val raw = """
            not-a-url
            https://cdn.example.com/part-[01..03].zip
            ftp://ignored.example.com/test.bin
            https://cdn.example.com/extra.apk
        """.trimIndent()
        val urls = DownloadUtils.expandBatchUrls(raw)
        assertEquals(
            listOf(
                "https://cdn.example.com/part-01.zip",
                "https://cdn.example.com/part-02.zip",
                "https://cdn.example.com/part-03.zip",
                "https://cdn.example.com/extra.apk"
            ),
            urls
        )
    }

    @Test
    fun hlsPlaylistParserHandlesMasterVariantsAndAesEncryptedMediaSegments() {
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360
            low/prog.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3200000,RESOLUTION=1920x1080
            hd/prog.m3u8
        """.trimIndent()
        val masterParsed = HlsPlaylistParser.parse("https://video.example.com/root/master.m3u8", master)
        assertTrue(masterParsed.isMasterPlaylist)
        assertEquals(2, masterParsed.variants.size)
        assertEquals("1080p (3200 kbps)", masterParsed.variants.first().label)
        assertEquals("https://video.example.com/root/hd/prog.m3u8", masterParsed.variants.first().url)

        val media = """
            #EXTM3U
            #EXT-X-MEDIA-SEQUENCE:0
            #EXT-X-KEY:METHOD=AES-128,URI="keys/k.bin",IV=0x00000000000000000000000000000001
            #EXTINF:6.0,
            seg_0.ts
            #EXTINF:6.0,
            seg_1.ts
        """.trimIndent()
        val mediaParsed = HlsPlaylistParser.parse("https://video.example.com/root/hd/prog.m3u8", media)
        assertFalse(mediaParsed.isMasterPlaylist)
        assertEquals(2, mediaParsed.segments.size)
        assertEquals("https://video.example.com/root/hd/seg_0.ts", mediaParsed.segments[0].url)
        assertEquals("AES-128", mediaParsed.segments[0].keyInfo?.method)
        assertEquals("https://video.example.com/root/hd/keys/k.bin", mediaParsed.segments[0].keyInfo?.keyUri)
        assertNotNull(mediaParsed.segments[0].keyInfo?.ivBytes)
    }

    @Test
    fun taskJsonSerializationPreservesSegmentCheckpointsAndSha() {
        val orig = DownloadTask(
            id = "task123",
            url = "https://cdn.example.com/big.iso",
            fileName = "big.iso",
            mimeType = "application/octet-stream",
            category = DownloadCategory.PROGRAM,
            totalBytes = 2000L,
            downloadedBytes = 750L,
            supportsResume = true,
            requestedConnections = 2,
            segments = listOf(
                SegmentState(0, 0L, 999L, 500L),
                SegmentState(1, 1000L, 1999L, 250L)
            ),
            status = DownloadStatus.PAUSED,
            partFilePath = "/tmp/task123.sdm.part",
            sha256Hex = "a".repeat(64)
        )
        val encoded = DownloadStore.encodeTaskJson(orig)
        val decoded = requireNotNull(DownloadStore.decodeTaskJson(encoded))
        assertEquals(orig.id, decoded.id)
        assertEquals(orig.fileName, decoded.fileName)
        assertEquals(750L, decoded.downloadedBytes)
        assertEquals(2, decoded.segments.size)
        assertEquals(250L, decoded.segments[1].downloadedBytes)
        assertEquals(orig.sha256Hex, decoded.sha256Hex)
    }

    @Test
    fun httpContentRangeParserAndOtaManifestVerifyAccurately() {
        assertEquals(52428800L, HttpConnectionHelper.parseTotalFromContentRange("bytes 0-0/52428800"))
        assertTrue(AppUpdateManager.isRemoteNewer("1.0.0", "v1.0.1"))
        assertFalse(AppUpdateManager.isRemoteNewer("1.0.0", "v1.0.0"))
        assertTrue(AppUpdateManager.isValidApkHeaderAndSize(byteArrayOf(0x50, 0x4B, 0x03, 0x04), 4, 850_000L))
        assertFalse(AppUpdateManager.isValidApkHeaderAndSize("<!DO".toByteArray(), 4, 850_000L))
    }

    @Test
    fun speedLimiterThrottlesWhenCappedAndPassesImmediatelyWhenUnlimited() {
        val limiter = SpeedLimiter()
        val t0 = System.nanoTime()
        limiter.consume(64 * 1024)
        val unlimitedMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue("Unlimited limiter should return fast, took ${unlimitedMs}ms", unlimitedMs < 80L)

        // Cap to 50 KB/s (slice budget ~10 KB per 200ms); consuming 3 slices should take >= 180ms
        limiter.setLimitKbps(50)
        val t1 = System.nanoTime()
        limiter.consume(12 * 1024)
        limiter.consume(12 * 1024)
        val throttledMs = (System.nanoTime() - t1) / 1_000_000L
        assertTrue("Throttled limiter should sleep >= 140ms, took ${throttledMs}ms", throttledMs >= 140L)
    }
}
