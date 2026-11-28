package com.sanepo.download

import com.sanepo.download.engine.AppUpdateManager
import com.sanepo.download.engine.DownloadStore
import com.sanepo.download.engine.DownloadUtils
import com.sanepo.download.engine.HlsPlaylistParser
import com.sanepo.download.engine.HttpConnectionHelper
import com.sanepo.download.engine.SocialMediaExtractor
import com.sanepo.download.engine.SpeedLimiter
import com.sanepo.download.engine.StorageExportHelper
import com.sanepo.download.engine.YouTubePoTokenProvider
import com.sanepo.download.engine.YouTubePoTokens
import com.sanepo.download.engine.YtDlpEngine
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
    fun detectsSocialPlatformsAndExtractsStreamsFromYoutubeShortsFbIgTikTokHtml() {
        assertEquals("YouTube Shorts", SocialMediaExtractor.detectSocialPlatformName("https://youtube.com/shorts/abc12345?si=1"))
        assertEquals("YouTube", SocialMediaExtractor.detectSocialPlatformName("https://youtu.be/abc12345"))
        assertEquals("Facebook Reels", SocialMediaExtractor.detectSocialPlatformName("https://www.facebook.com/reel/987654321"))
        assertEquals("Instagram Reels", SocialMediaExtractor.detectSocialPlatformName("https://www.instagram.com/reel/CxyZ123/"))
        assertEquals("TikTok", SocialMediaExtractor.detectSocialPlatformName("https://vt.tiktok.com/ZSxxxx/"))
        assertEquals("X / Twitter", SocialMediaExtractor.detectSocialPlatformName("https://x.com/user/status/123"))

        // 1. YouTube ytInitialPlayerResponse extraction
        val ytHtml = """
            <html><head><title>Video Shorts Lucu</title></head><body>
            <script>
            var ytInitialPlayerResponse = {"videoDetails":{"title":"Video Shorts Lucu"},"streamingData":{"hlsManifestUrl":"https://manifest.googlevideo.com/api/manifest/hls_variant/master.m3u8","formats":[{"itag":18,"url":"https://rr1---sn.googlevideo.com/videoplayback?mime=video%2Fmp4&itag=18","mimeType":"video/mp4; codecs=\"avc1\"","qualityLabel":"360p","contentLength":"4500000"}]}};
            </script></body></html>
        """.trimIndent()
        val ytRes = SocialMediaExtractor.extractFromHtml("https://www.youtube.com/shorts/abc12345", ytHtml)
        assertEquals("YouTube Shorts", ytRes.platformName)
        assertTrue(ytRes.streams.size >= 2)
        assertTrue(ytRes.streams.any { it.isHls && it.url.endsWith("master.m3u8") })
        assertTrue(ytRes.streams.any { !it.isHls && it.url.contains("googlevideo.com/videoplayback") && it.totalBytes == 4500000L })

        // 2. Facebook & Instagram Reels embedded HD/SD JSON keys
        val fbHtml = """
            <meta property="og:title" content="Reels Tutorial Memasak"/>
            <script>{"browser_native_hd_url":"https:\/\/video-cgk.xx.fbcdn.net\/v\/t66.36240-2\/hd_reel.mp4?_nc_cat=1","browser_native_sd_url":"https:\/\/video-cgk.xx.fbcdn.net\/sd_reel.mp4"}</script>
        """.trimIndent()
        val fbRes = SocialMediaExtractor.extractFromHtml("https://www.facebook.com/reel/12345", fbHtml)
        assertEquals("Facebook Reels", fbRes.platformName)
        assertEquals(2, fbRes.streams.size)
        assertEquals("https://video-cgk.xx.fbcdn.net/v/t66.36240-2/hd_reel.mp4?_nc_cat=1", fbRes.streams[0].url)

        // 3. TikTok SSR playAddr/downloadAddr extraction
        val ttHtml = """
            <meta property="og:title" content="TikTok Trend"/>
            <script id="__UNIVERSAL_DATA_FOR_REHYDRATION__">{"downloadAddr":"https:\u002F\u002Fv16-webapp.tiktokcdn.com\u002Fvideo\u002Ftos\u002Fdl.mp4?mime_type=video_mp4"}</script>
        """.trimIndent()
        val ttRes = SocialMediaExtractor.extractFromHtml("https://www.tiktok.com/@user/video/777", ttHtml)
        assertEquals("TikTok", ttRes.platformName)
        assertEquals(1, ttRes.streams.size)
        assertTrue(ttRes.streams[0].url.startsWith("https://v16-webapp.tiktokcdn.com/video/tos/"))
    }

    @Test
    fun snifferCapturesSocialCdnStreamsZipAndAllBinaryExtensionsWithoutHtmlFalsePositives() {
        // YouTube googlevideo request with mutable range parameter strips chunk bounds safely
        val ytChunk = SocialMediaExtractor.classifyNetworkRequestForGrabber(
            rawUrl = "https://rr2---sn.googlevideo.com/videoplayback?itag=18&mime=video%2Fmp4&clen=8200000&sparams=clen,dur&range=0-65535&rn=1",
            referer = "https://m.youtube.com/watch?v=123",
            cookieHeader = null,
            userAgent = null
        )
        assertNotNull(ytChunk)
        assertEquals(8200000L, ytChunk?.contentLength)
        assertFalse(ytChunk!!.url.contains("&range="))

        // TikTok CDN stream without .mp4 extension (detected via mime_type=video_mp4)
        val ttStream = SocialMediaExtractor.classifyNetworkRequestForGrabber(
            rawUrl = "https://v16m-default.tiktokcdn.com/abc/video/tos/obj123?mime_type=video_mp4&qs=0",
            referer = "https://www.tiktok.com/",
            cookieHeader = null,
            userAgent = null
        )
        assertNotNull(ttStream)
        assertEquals(DownloadCategory.VIDEO, ttStream?.category)

        // Facebook thumbnail JPG ignored, real MP4 captured
        assertNull(
            SocialMediaExtractor.classifyNetworkRequestForGrabber(
                "https://scontent.xx.fbcdn.net/v/t51.2885-15/thumb.jpg", null, null, null
            )
        )
        assertNotNull(
            SocialMediaExtractor.classifyNetworkRequestForGrabber(
                "https://video.xx.fbcdn.net/v/t42.1790-2/clip.mp4?_nc_cat=1", null, null, null
            )
        )

        // ZIP and arbitrary extensions detected; CSS/JS/PNG ignored
        assertTrue(DownloadUtils.isDownloadableDocumentOrMediaUrl("https://cdn.site.com/files/arsip_penting.zip?dl=1"))
        assertTrue(DownloadUtils.isDownloadableDocumentOrMediaUrl("https://cdn.site.com/builds/backup.tar.gz"))
        assertTrue(DownloadUtils.isDownloadableDocumentOrMediaUrl("https://cdn.site.com/rom/game.nds"))
        assertTrue(DownloadUtils.isDownloadableDocumentOrMediaUrl("https://cdn.site.com/cad/part.custombin", allowAnyBinaryExtension = true))
        assertFalse(DownloadUtils.isDownloadableDocumentOrMediaUrl("https://cdn.site.com/styles/app.css", allowAnyBinaryExtension = true))
        assertFalse(DownloadUtils.isDownloadableDocumentOrMediaUrl("https://www.tiktok.com/@kris.dwi", allowAnyBinaryExtension = false))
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
        assertEquals(10_999_999L, shrunkVictim.endByte)
        assertEquals(11_000_000L, stolenTail.startByte)
        assertEquals(14_999_999L, stolenTail.endByte)
        assertEquals(0L, stolenTail.downloadedBytes)
        assertEquals(10_000_000L, shrunkVictim.lengthBytes() + stolenTail.lengthBytes())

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
            isHlsStream = false,
            hlsCompletedChunks = 42,
            requestedConnections = 2,
            priorityBoost = 999999L,
            segments = listOf(
                SegmentState(0, 0L, 999L, 500L),
                SegmentState(1, 1000L, 1999L, 250L)
            ),
            status = DownloadStatus.PAUSED_WAITING_NETWORK,
            retryCount = 2,
            nextRetryAtMs = 123456789L,
            partFilePath = "/tmp/task123.sdm.part",
            sha256Hex = "a".repeat(64),
            md5Hex = "b".repeat(32)
        )
        val encoded = DownloadStore.encodeTaskJson(orig)
        val decoded = requireNotNull(DownloadStore.decodeTaskJson(encoded))
        assertEquals(orig.id, decoded.id)
        assertEquals(orig.referer, decoded.referer)
        assertEquals(DownloadStatus.PAUSED_WAITING_NETWORK, decoded.status)
        assertEquals(42, decoded.hlsCompletedChunks)
        assertEquals(999999L, decoded.priorityBoost)
        assertEquals(2, decoded.retryCount)
        assertEquals(123456789L, decoded.nextRetryAtMs)
        assertEquals(750L, decoded.downloadedBytes)
        assertEquals(2, decoded.segments.size)
        assertEquals(250L, decoded.segments[1].downloadedBytes)
        assertEquals(orig.sha256Hex, decoded.sha256Hex)
        assertEquals(orig.md5Hex, decoded.md5Hex)
    }

    @Test
    fun muxedAudioVideoStreamsOutrankVideoOnlyAdaptiveAndAdHostsBlocked() {
        val mixedYtHtml = """
            <html><body><script>
            var ytInitialPlayerResponse = {"videoDetails":{"title":"Sample Clip"},"streamingData":{"adaptiveFormats":[{"itag":137,"url":"https://rr1.googlevideo.com/videoplayback?itag=137&mime=video%2Fmp4","mimeType":"video/mp4","qualityLabel":"1080p","contentLength":"25000000"}],"formats":[{"itag":18,"url":"https://rr1.googlevideo.com/videoplayback?itag=18&mime=video%2Fmp4","mimeType":"video/mp4","qualityLabel":"360p","contentLength":"5000000"}]}};
            </script></body></html>
        """.trimIndent()
        val parsed = SocialMediaExtractor.extractFromHtml("https://www.youtube.com/watch?v=test123", mixedYtHtml)
        assertTrue(parsed.streams.isNotEmpty())
        assertTrue("Default selected stream should include audio", parsed.streams.first().hasAudioTrack)

        assertEquals(
            "https://video.fbcdn.net/v/reel.mp4?a=1&b=2",
            SocialMediaExtractor.unescapeExtractedUrl("""https:\x2F\x2Fvideo.fbcdn.net&#x2F;v&#x2F;reel.mp4?a=1\x26b=2""")
        )
        assertTrue(HttpConnectionHelper.isLikelyPopupAdHost("https://cdn.popads.net/pop.js"))
        assertFalse(HttpConnectionHelper.isLikelyPopupAdHost("https://www.youtube.com/watch?v=123"))
    }

    @Test
    fun httpContentRangeParserAndOtaManifestVerifyAccurately() {
        assertEquals(52428800L, HttpConnectionHelper.parseTotalFromContentRange("bytes 0-0/52428800"))
        assertTrue(AppUpdateManager.isRemoteNewer("1.1.0", "v1.2.0"))
        assertFalse(AppUpdateManager.isRemoteNewer("1.2.0", "v1.2.0"))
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

        limiter.setLimitKbps(50)
        val t1 = System.nanoTime()
        limiter.consume(12 * 1024)
        limiter.consume(12 * 1024)
        val throttledMs = (System.nanoTime() - t1) / 1_000_000L
        assertTrue("Throttled limiter should sleep >= 350ms, took ${throttledMs}ms", throttledMs >= 350L)
    }

    @Test
    fun youtubeVideoIdInnertubePayloadAndStreamsWorkAccurately() {
        assertEquals("dQw4w9WgXcQ", SocialMediaExtractor.extractYoutubeVideoId("https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=12s"))
        assertEquals("abcDEF_12-3", SocialMediaExtractor.extractYoutubeVideoId("https://youtube.com/shorts/abcDEF_12-3?feature=share"))
        assertEquals("9bZkp7q19f0", SocialMediaExtractor.extractYoutubeVideoId("https://youtu.be/9bZkp7q19f0?si=xyz"))
        assertNull(SocialMediaExtractor.extractYoutubeVideoId("https://example.com/watch?v=dQw4w9WgXcQ"))

        val profile = SocialMediaExtractor.YOUTUBE_INNERTUBE_CLIENTS.first()
        val bodyJson = SocialMediaExtractor.buildInnertubePlayerRequestBody("dQw4w9WgXcQ", profile)
        assertTrue(bodyJson.contains("\"videoId\":\"dQw4w9WgXcQ\""))
        assertTrue(bodyJson.contains(profile.clientName))

        val playerJson = """
            {
              "playabilityStatus": {"status": "OK"},
              "videoDetails": {"title": "Sample Video / Test #1"},
              "streamingData": {
                "formats": [
                  {
                    "itag": 18,
                    "url": "https://rr1---sn-42u.googlevideo.com/videoplayback?itag=18&clen=123456",
                    "mimeType": "video/mp4; codecs=\"avc1.42001E\"",
                    "qualityLabel": "360p",
                    "contentLength": "123456"
                  }
                ],
                "adaptiveFormats": [
                  {
                    "itag": 137,
                    "url": "https://rr1---sn-42u.googlevideo.com/videoplayback?itag=137&clen=999999",
                    "mimeType": "video/mp4; codecs=\"avc1.640028\"",
                    "qualityLabel": "1080p",
                    "contentLength": "999999"
                  }
                ]
              }
            }
        """.trimIndent()

        val streams = SocialMediaExtractor.extractYoutubeStreamsFromPlayerJson(
            playerJsonText = playerJson,
            fallbackTitle = "YouTube",
            clientUserAgent = profile.userAgent,
            pageReferer = "https://www.youtube.com/watch?v=dQw4w9WgXcQ"
        )
        assertEquals(2, streams.size)
        assertTrue("Muxed stream should be ranked first", streams.first().hasAudioTrack)
        assertEquals(profile.userAgent, streams.first().userAgent)
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", streams.first().referer)
        assertFalse(streams.first().fileName.contains("#"))
    }

    @Test
    fun httpUrlNormalizationOriginHeaderCdnThrottleAndFilenameSanitize() {
        assertEquals(
            "https://cdn.example.com/files/my%20archive%20%5B1%5D.zip",
            HttpConnectionHelper.normalizeRequestUrl(" https://cdn.example.com/files/my archive [1].zip ")
        )
        assertEquals(
            "https://sub.example.com:8443",
            HttpConnectionHelper.deriveOriginHeader("https://sub.example.com:8443/path/file.mp4?x=1")
        )
        assertTrue(SocialMediaExtractor.isRateLimitedMediaCdnHost("https://rr3---sn-ogueln7e.googlevideo.com/videoplayback"))
        assertTrue(SocialMediaExtractor.isRateLimitedMediaCdnHost("https://v16m-webapp.tiktokcdn-us.com/video.mp4"))
        assertFalse(SocialMediaExtractor.isRateLimitedMediaCdnHost("https://releases.ubuntu.com/24.04/ubuntu.iso"))

        val longName = "Very_Long_Release_Archive_Filename_".repeat(4) + ";#%.tar.gz"
        val cleanLong = DownloadUtils.sanitizeFileName(longName)
        assertTrue(cleanLong.length <= 110)
        assertTrue(cleanLong.endsWith(".gz"))
        assertFalse(cleanLong.contains(';'))
        assertFalse(cleanLong.contains('#'))
        assertFalse(cleanLong.contains('%'))
    }

    @Test
    fun ytDlpRoutingCookieFileProgressParserAndStoreRoundTrip() {
        assertTrue(YtDlpEngine.shouldRouteDirectToYtDlp("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertTrue(YtDlpEngine.shouldRouteDirectToYtDlp("https://youtube.com/shorts/abcDEF_12-3"))
        assertTrue(YtDlpEngine.shouldRouteDirectToYtDlp("https://youtu.be/9bZkp7q19f0"))
        assertTrue(YtDlpEngine.shouldRouteDirectToYtDlp("https://www.tiktok.com/@user/video/123456"))
        assertTrue(YtDlpEngine.shouldRouteDirectToYtDlp("https://www.instagram.com/reel/CxYZ123/"))
        assertTrue(YtDlpEngine.shouldRouteDirectToYtDlp("https://www.facebook.com/reel/987654321"))
        assertFalse(YtDlpEngine.shouldRouteDirectToYtDlp("https://example.com/archive/build-1.5.zip"))
        assertFalse(YtDlpEngine.shouldRouteDirectToYtDlp("https://example.com/app/release.apk"))
        assertFalse(YtDlpEngine.shouldRouteDirectToYtDlp("https://rr1---sn-42u.googlevideo.com/videoplayback?itag=18"))

        assertTrue(DownloadUtils.hasDirectBinaryOrArchiveExtension("https://cdn.site/files/bundle.zip?token=1"))
        assertFalse(DownloadUtils.hasDirectBinaryOrArchiveExtension("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))

        val netscape = YtDlpEngine.buildNetscapeCookiesText(
            listOf(
                "https://www.youtube.com/watch?v=123" to "PREF=tz=Asia.Jakarta; SID=abc123def",
                "https://www.youtube.com/watch?v=123" to "SID=updated999"
            )
        )
        assertTrue(netscape.startsWith("# Netscape HTTP Cookie File"))
        assertTrue(netscape.contains("youtube.com\tTRUE\t/\tTRUE\t0\tPREF\ttz=Asia.Jakarta"))
        assertTrue(netscape.contains("youtube.com\tTRUE\t/\tTRUE\t0\tSID\tupdated999"))
        assertFalse(netscape.contains("abc123def"))

        val dlMetrics = YtDlpEngine.parseYtDlpProgressLine(
            "[download]  50.0% of ~ 100.00MiB at   4.00MiB/s ETA 00:12",
            fallbackPercent = 0f,
            fallbackEtaSec = -1L
        )
        assertEquals(50.0f, dlMetrics.percent, 0.01f)
        assertEquals(100L * 1024L * 1024L, dlMetrics.totalBytes)
        assertEquals(50L * 1024L * 1024L, dlMetrics.downloadedBytes)
        assertEquals(4L * 1024L * 1024L, dlMetrics.speedBytesPerSec)
        assertEquals(12L, dlMetrics.etaSeconds)
        assertFalse(dlMetrics.isMergingPhase)

        val mergeMetrics = YtDlpEngine.parseYtDlpProgressLine(
            "[Merger] Merging formats into \"/tmp/output.mp4\"",
            fallbackPercent = 100f,
            fallbackEtaSec = 0L
        )
        assertTrue(mergeMetrics.isMergingPhase)

        val origTask = DownloadTask(
            id = "yt998877",
            url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            fileName = "Sample.mp4",
            mimeType = "video/mp4",
            category = DownloadCategory.VIDEO,
            useYtDlp = true,
            ytDlpFormatSelector = YtDlpEngine.buildFormatSelectorForMaxHeight(1080)
        )
        val decoded = DownloadStore.decodeTaskJson(DownloadStore.encodeTaskJson(origTask))
        assertNotNull(decoded)
        assertTrue(decoded!!.useYtDlp)
        assertEquals(origTask.ytDlpFormatSelector, decoded.ytDlpFormatSelector)
    }

    @Test
    fun poTokenParserAuthCookieFilterAndGooglevideoEscalationWorkAccurately() {
        assertFalse(YtDlpEngine.hasYouTubeAuthCookies("VISITOR_INFO1_LIVE=xyz; YSC=abc; PREF=f1=50000000"))
        assertTrue(YtDlpEngine.hasYouTubeAuthCookies("VISITOR_INFO1_LIVE=xyz; SID=real_session_token; SAPISID=hash123"))

        assertEquals(
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            YtDlpEngine.resolveEffectiveYtDlpTarget(
                "https://rr1---sn-42u.googlevideo.com/videoplayback?itag=18",
                "https://www.youtube.com/watch?v=dQw4w9WgXcQ"
            )
        )
        assertNull(
            YtDlpEngine.resolveEffectiveYtDlpTarget(
                "https://cdn.example.com/archive.zip",
                "https://www.youtube.com/watch?v=dQw4w9WgXcQ"
            )
        )

        val poArgs = YtDlpEngine.buildYouTubePoTokenExtractorArgs(
            YouTubePoTokens(
                visitorData = "CgtTestVisitor==",
                streamingPoToken = "gvsPot123",
                playerPoToken = "playerPot456"
            ),
            videoId = "dQw4w9WgXcQ"
        )
        assertTrue(poArgs.contains("web.gvs+gvsPot123"))
        assertTrue(poArgs.contains("mweb.gvs+gvsPot123"))
        assertTrue(poArgs.contains("web.player+playerPot456"))
        assertTrue(poArgs.contains("visitor_data=CgtTestVisitor=="))

        val sampleBytes = byteArrayOf(1, 2, 65, 90, -1, 0)
        val encoded = YouTubePoTokenProvider.encodeBase64Url(sampleBytes)
        assertArrayEquals(sampleBytes, YouTubePoTokenProvider.decodeBase64Url(encoded))
        assertEquals(
            "AQID",
            YouTubePoTokenProvider.u8CsvToBase64Url("1,2,3")
        )

        val rawChallenge = """["msg",["mid",["var x=1;"],null,"hash1","prog1","bgGlobal",null,"expBlob"]]"""
        val parsedChallenge = YouTubePoTokenProvider.parseChallengeDataJson(rawChallenge)
        assertTrue(parsedChallenge.contains("\"globalName\":\"bgGlobal\""))
        assertTrue(parsedChallenge.contains("\"program\":\"prog1\""))
        assertTrue(parsedChallenge.contains("var x=1;"))

        val (tokenJs, ttl) = YouTubePoTokenProvider.parseIntegrityTokenDataJson("""["AQID",43200]""")
        assertEquals("new Uint8Array([1,2,3])", tokenJs)
        assertEquals(43200L, ttl)
    }

    @Test
    fun fileHostingNormalizationMediaFireAudioOnlyAndCommonsCompressWork() {
        assertEquals(
            "https://drive.usercontent.google.com/download?id=1AbC_dEf234&export=download&confirm=t",
            DownloadUtils.normalizeDirectFileHostingUrl("https://drive.google.com/file/d/1AbC_dEf234/view?usp=sharing")
        )
        assertEquals(
            "https://www.dropbox.com/s/xyz123/lagu.mp3?dl=1",
            DownloadUtils.normalizeDirectFileHostingUrl("https://www.dropbox.com/s/xyz123/lagu.mp3?dl=0")
        )
        assertEquals(
            "https://raw.githubusercontent.com/user/repo/main/dist/app.zip",
            DownloadUtils.normalizeDirectFileHostingUrl("https://github.com/user/repo/blob/main/dist/app.zip")
        )

        val mfHtml = """
            <html><head><title>AlbumMP3</title></head><body>
            <a id="downloadButton" href="https://download2265.mediafire.com/abc/album.zip">Download</a>
            </body></html>
        """.trimIndent()
        val mfExtracted = SocialMediaExtractor.extractFromHtml("https://www.mediafire.com/file/abc/album.zip/file", mfHtml)
        assertTrue(mfExtracted.streams.any { it.url == "https://download2265.mediafire.com/abc/album.zip" })

        val audioOnlyJson = """
            {
              "id": "sc123",
              "title": "Chill Track",
              "ext": "mp3",
              "formats": [
                {"format_id": "mp3_128", "ext": "mp3", "vcodec": "none", "acodec": "mp3", "filesize": 4500000}
              ]
            }
        """.trimIndent()
        val mapperCls = Class.forName("com.fasterxml.jackson.databind.ObjectMapper")
        val mapper = mapperCls.getDeclaredConstructor().newInstance()
        val readValue = mapperCls.getMethod("readValue", String::class.java, Class::class.java)
        val audioInfo = readValue.invoke(
            mapper,
            audioOnlyJson,
            com.yausername.youtubedl_android.mapper.VideoInfo::class.java
        ) as com.yausername.youtubedl_android.mapper.VideoInfo
        val audioOpts = YtDlpEngine.buildExtractedOptionsFromVideoInfo(audioInfo, "Chill Track", "https://soundcloud.com/artist/chill")
        assertTrue(audioOpts.isNotEmpty())
        assertEquals("audio/mpeg", audioOpts.first().mimeType)
        assertTrue(audioOpts.first().fileName.endsWith(".mp3"))
        assertFalse("Audio-only track should not show fake MP4 video option", audioOpts.any { it.mimeType == "video/mp4" })

        // Verify Apache Commons Compress Zip ExtraFieldUtils static reflection path (fixed R8 v1.f crash)
        val zipShortCls = Class.forName("org.apache.commons.compress.archivers.zip.ZipShort")
        val extraUtilsCls = Class.forName("org.apache.commons.compress.archivers.zip.ExtraFieldUtils")
        val zipShort = zipShortCls.getDeclaredConstructor(Int::class.javaPrimitiveType).newInstance(0x5455)
        val extra = extraUtilsCls.getMethod("createExtraField", zipShortCls).invoke(null, zipShort)
        assertNotNull(extra)

        val nestedErr = ExceptionInInitializerError(NoSuchMethodException("missing ctor"))
        assertEquals("missing ctor", DownloadUtils.describeErrorChain(nestedErr))
    }
}
