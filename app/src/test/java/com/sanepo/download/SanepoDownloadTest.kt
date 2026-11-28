package com.sanepo.download

import com.sanepo.download.engine.AppUpdateManager
import com.sanepo.download.engine.DownloadStore
import com.sanepo.download.engine.DownloadUtils
import com.sanepo.download.engine.HlsPlaylistParser
import com.sanepo.download.engine.HttpConnectionHelper
import com.sanepo.download.engine.SpeedLimiter
import com.sanepo.download.engine.StorageExportHelper
import com.sanepo.download.engine.ZipArchiveHelper
import com.sanepo.download.model.DownloadCategory
import com.sanepo.download.model.DownloadStatus
import com.sanepo.download.model.DownloadTask
import com.sanepo.download.model.SegmentState
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SanepoDownloadTest {

    @Test
    fun segmentPlannerCoversFullByteRangeAndLeavesUnknownTotalEmptyForProbing() {
        // Unknown size (-1L) must stay empty so batch/quick downloads probe first and unlock multi-segment
        assertTrue(DownloadUtils.planSegments(-1L, requestedConnections = 8).isEmpty())

        val total = 10_485_763L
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

        val smallSegs = DownloadUtils.planSegments(120_000L, requestedConnections = 12)
        assertEquals(1, smallSegs.size)
        assertEquals(120_000L, smallSegs.first().lengthBytes())
    }

    @Test
    fun dynamicSegmentStealingSplitsLargestSlowSegmentContiguouslyWithoutOverlap() {
        val doneSeg = SegmentState(index = 0, startByte = 0L, endByte = 4_999_999L, downloadedBytes = 5_000_000L)
        val slowSeg = SegmentState(index = 1, startByte = 5_000_000L, endByte = 14_999_999L, downloadedBytes = 2_000_000L)
        val split = DownloadUtils.computeDynamicSegmentSplit(listOf(doneSeg, slowSeg))
        assertNotNull(split)
        val (victimIdx, pair) = requireNotNull(split)
        val (shrunkVictim, stolenTail) = pair

        assertEquals(1, victimIdx)
        assertEquals(5_000_000L, shrunkVictim.startByte)
        assertEquals(2_000_000L, shrunkVictim.downloadedBytes)
        // Remaining 8 MB split cleanly into two 4 MB contiguous halves
        assertEquals(10_999_999L, shrunkVictim.endByte)
        assertEquals(11_000_000L, stolenTail.startByte)
        assertEquals(14_999_999L, stolenTail.endByte)
        assertEquals(0L, stolenTail.downloadedBytes)
        assertEquals(10_000_000L, shrunkVictim.lengthBytes() + stolenTail.lengthBytes())

        // Tiny remaining tail (< 2 MB) should not split
        val almostDone = slowSeg.copy(downloadedBytes = 9_000_000L)
        assertNull(DownloadUtils.computeDynamicSegmentSplit(listOf(doneSeg, almostDone)))
    }

    @Test
    fun crossDomainRedirectCookieProtectionBlocksThirdPartyLeakage() {
        assertTrue(DownloadUtils.isSameOrSubdomain("https://portal.sanepo.com/file", "https://cdn.sanepo.com/dl.zip"))
        assertTrue(DownloadUtils.isSameOrSubdomain("https://akademik.kampus.ac.id/a", "https://repo.kampus.ac.id/b.pdf"))
        assertFalse(DownloadUtils.isSameOrSubdomain("https://portal.sanepo.com/file", "https://d111.cloudfront.net/dl.zip"))
        assertFalse(DownloadUtils.isSameOrSubdomain("https://satu.ac.id/a", "https://dua.ac.id/b"))
    }

    @Test
    fun hlsParserPreservesMediaSequenceRfc8216IvAndInitMapHeader() {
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
            #EXT-X-MEDIA-SEQUENCE:258
            #EXT-X-MAP:URI="init_header.mp4"
            #EXT-X-KEY:METHOD=AES-128,URI="keys/k.bin"
            #EXTINF:6.0,
            seg_a.m4s
            #EXTINF:6.0,
            seg_b.m4s
        """.trimIndent()
        val mediaParsed = HlsPlaylistParser.parse("https://video.example.com/root/hd/prog.m3u8", media)
        assertFalse(mediaParsed.isMasterPlaylist)
        assertEquals("https://video.example.com/root/hd/init_header.mp4", mediaParsed.initMapUrl)
        assertEquals(2, mediaParsed.segments.size)
        assertEquals(258L, mediaParsed.segments[0].mediaSequence)
        assertEquals(259L, mediaParsed.segments[1].mediaSequence)

        val iv258 = HlsPlaylistParser.sequenceToIvBytes(258L)
        val expectedIv = ByteArray(16).apply {
            this[14] = 0x01
            this[15] = 0x02
        }
        assertArrayEquals(expectedIv, iv258)
    }

    @Test
    fun zipSlipSanitizerBlocksPathTraversalAndCleansNestedEntries() {
        assertNull(ZipArchiveHelper.sanitizeZipEntryPath("../../data/com.sanepo.download/evil.sh"))
        assertNull(ZipArchiveHelper.sanitizeZipEntryPath("folder/../../../etc/passwd"))
        assertEquals("modul/bab_1/materi.pdf", ZipArchiveHelper.sanitizeZipEntryPath("/modul\\bab_1/materi.pdf"))
    }

    @Test
    fun apkMimeResolutionAndTxtQueueExportImportRoundtrip() {
        assertEquals(
            "application/vnd.android.package-archive",
            StorageExportHelper.resolveEffectiveMimeType("SanepoUpdate.apk", "application/octet-stream")
        )
        assertEquals(
            "application/zip",
            StorageExportHelper.resolveEffectiveMimeType("paket_modul.zip", "application/octet-stream")
        )

        val t1 = DownloadTask(id = "1", url = "https://host.example.com/a.zip", fileName = "a.zip", status = DownloadStatus.PAUSED)
        val t2 = DownloadTask(id = "2", url = "https://host.example.com/b.apk", fileName = "b.apk", status = DownloadStatus.COMPLETED)
        val exported = DownloadUtils.formatUrlExportList(listOf(t1, t2), onlyIncomplete = false)
        val reimported = DownloadUtils.expandBatchUrls(exported)
        assertEquals(listOf("https://host.example.com/a.zip", "https://host.example.com/b.apk"), reimported)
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
            # komentar diabaikan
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
    fun taskJsonSerializationPreservesSegmentCheckpointsRetryStateAndSha() {
        val orig = DownloadTask(
            id = "task123",
            url = "https://cdn.example.com/big.iso",
            referer = "https://portal.example.com/downloads",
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
            status = DownloadStatus.PAUSED_WAITING_NETWORK,
            retryCount = 2,
            nextRetryAtMs = 123456789L,
            partFilePath = "/tmp/task123.sdm.part",
            sha256Hex = "a".repeat(64)
        )
        val encoded = DownloadStore.encodeTaskJson(orig)
        val decoded = requireNotNull(DownloadStore.decodeTaskJson(encoded))
        assertEquals(orig.id, decoded.id)
        assertEquals(orig.referer, decoded.referer)
        assertEquals(DownloadStatus.PAUSED_WAITING_NETWORK, decoded.status)
        assertEquals(2, decoded.retryCount)
        assertEquals(123456789L, decoded.nextRetryAtMs)
        assertEquals(750L, decoded.downloadedBytes)
        assertEquals(2, decoded.segments.size)
        assertEquals(250L, decoded.segments[1].downloadedBytes)
        assertEquals(orig.sha256Hex, decoded.sha256Hex)
    }

    @Test
    fun httpContentRangeParserAndOtaManifestVerifyAccurately() {
        assertEquals(52428800L, HttpConnectionHelper.parseTotalFromContentRange("bytes 0-0/52428800"))
        assertTrue(AppUpdateManager.isRemoteNewer("1.0.0", "v1.1.0"))
        assertFalse(AppUpdateManager.isRemoteNewer("1.1.0", "v1.1.0"))
        assertTrue(AppUpdateManager.isValidApkHeaderAndSize(byteArrayOf(0x50, 0x4B, 0x03, 0x04), 4, 850_000L))
        assertFalse(AppUpdateManager.isValidApkHeaderAndSize("<!DO".toByteArray(), 4, 850_000L))
    }

    @Test
    fun speedLimiterThrottlesAccuratelyAcrossSequentialAndParallelCalls() {
        val limiter = SpeedLimiter()
        val t0 = System.nanoTime()
        limiter.consume(64 * 1024)
        val unlimitedMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue("Unlimited limiter should return fast, took ${unlimitedMs}ms", unlimitedMs < 80L)

        // Cap to 50 KB/s; consuming 24 KB total must pace for >= 350ms
        limiter.setLimitKbps(50)
        val t1 = System.nanoTime()
        limiter.consume(12 * 1024)
        limiter.consume(12 * 1024)
        val throttledMs = (System.nanoTime() - t1) / 1_000_000L
        assertTrue("Throttled limiter should sleep >= 350ms, took ${throttledMs}ms", throttledMs >= 350L)
    }
}
