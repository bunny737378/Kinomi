package wot.kinomi.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import wot.kinomi.app.data.ProfileStore
import wot.kinomi.app.data.RecentPlaybackItem
import wot.kinomi.app.data.WatchlistStore
import wot.kinomi.app.download.DownloadItem
import wot.kinomi.app.download.DownloadProgressTracker
import wot.kinomi.app.download.DownloadStatus
import wot.kinomi.app.download.DownloadStore
import wot.kinomi.app.download.LocalDownloadProxyServer
import wot.kinomi.player.engine.DisguisedMediaSniffer
import java.net.HttpURLConnection
import java.net.URL
import wot.kinomi.provider.data.MediaCardItem
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AppUnitTests {

    @Test
    fun `watchlistStore recordPlaybackRecent deduplicates orders caps at 40 and clears`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        WatchlistStore.init(context)
        WatchlistStore.clearRecentPlaybacks()

        val card1 = MediaCardItem(
            title = "Show One",
            url = "https://example.com/shows/1",
            apiName = "Test",
            apiKey = "test",
            posterUrl = null
        )
        val card2 = MediaCardItem(
            title = "Show Two",
            url = "https://example.com/shows/2",
            apiName = "Test",
            apiKey = "test",
            posterUrl = null
        )

        WatchlistStore.recordPlaybackRecent(
            RecentPlaybackItem(
                mediaKey = "show1::ep1",
                cardItem = card1,
                episodeData = "ep1",
                episodeNumber = 1,
                episodeTitle = "Pilot"
            )
        )
        WatchlistStore.recordPlaybackRecent(
            RecentPlaybackItem(
                mediaKey = "show2::ep1",
                cardItem = card2,
                episodeData = "ep1",
                episodeNumber = 1,
                episodeTitle = "Opening"
            )
        )
        // Re-record same show & episode with trailing slash and alternate mediaKey -> should deduplicate & move to front
        WatchlistStore.recordPlaybackRecent(
            RecentPlaybackItem(
                mediaKey = "alt_key_show1",
                cardItem = card1.copy(url = "https://example.com/shows/1/"),
                episodeData = "ep1",
                episodeNumber = 1,
                episodeTitle = "Pilot Updated"
            )
        )

        val deduped = WatchlistStore.recentPlaybacks.value
        assertEquals(2, deduped.size)
        assertEquals("Pilot Updated", deduped[0].episodeTitle)
        assertEquals("Show Two", deduped[1].cardItem.title)

        for (i in 1..45) {
            WatchlistStore.recordPlaybackRecent(
                RecentPlaybackItem(
                    mediaKey = "bulk::$i",
                    cardItem = card1.copy(title = "Bulk $i", url = "https://example.com/bulk/$i"),
                    episodeData = "ep_$i",
                    episodeNumber = i
                )
            )
        }
        assertEquals(40, WatchlistStore.recentPlaybacks.value.size)

        WatchlistStore.clearRecentPlaybacks()
        assertTrue(WatchlistStore.recentPlaybacks.value.isEmpty())
    }

    @Test
    fun `downloadStore delete preserves downloads root dir and removes nested item dir`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        DownloadStore.init(context)

        val rootDir = DownloadStore.getDownloadsRootDir(context)
        val sentinelFile = File(rootDir, "sentinel_keep.txt").apply {
            writeText("must-survive")
        }

        val unsafeRootItem = DownloadItem(
            id = "bad_root_item",
            mediaKey = "m1",
            title = "Unsafe Item",
            serverName = "S1",
            sourceUrl = "https://example.com/v1.mp4",
            mediaPlaylistUrl = "https://example.com/v1.mp4",
            directoryPath = rootDir.canonicalPath
        )
        DownloadStore.upsert(unsafeRootItem)
        DownloadStore.delete(context, "bad_root_item")

        assertTrue(rootDir.exists())
        assertTrue(sentinelFile.exists())
        assertNull(DownloadStore.getById("bad_root_item"))

        val nestedDir = DownloadStore.createItemDirectory(context, "nested_dl_item")
        val videoFile = File(nestedDir, "video.mp4").apply { writeText("video-bytes") }
        val nestedItem = DownloadItem(
            id = "nested_dl_item",
            mediaKey = "m2",
            title = "Nested Item",
            serverName = "S1",
            sourceUrl = "https://example.com/v2.mp4",
            mediaPlaylistUrl = "https://example.com/v2.mp4",
            localMediaPath = videoFile.absolutePath,
            directoryPath = nestedDir.absolutePath
        )
        DownloadStore.upsert(nestedItem)
        DownloadStore.delete(context, "nested_dl_item")

        assertFalse(nestedDir.exists())
        assertNull(DownloadStore.getById("nested_dl_item"))
    }

    @Test
    fun `profileStore exposes 26 unique presets and validates name and avatar bounds`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        ProfileStore.init(context)

        assertEquals(26, ProfileStore.AVATAR_PRESETS.size)
        assertEquals((0..25).toSet(), ProfileStore.AVATAR_PRESETS.map { it.id }.toSet())

        ProfileStore.setDisplayName("   Anime Watcher   ")
        assertEquals("Anime Watcher", ProfileStore.displayName.value)

        ProfileStore.setDisplayName("   ")
        assertEquals(ProfileStore.DEFAULT_DISPLAY_NAME, ProfileStore.displayName.value)

        ProfileStore.setAvatarId(99)
        assertEquals(25, ProfileStore.avatarId.value)

        ProfileStore.setAvatarId(-10)
        assertEquals(0, ProfileStore.avatarId.value)
    }

    @Test
    fun `downloadProgressTracker merges contiguous and seeked segment spans`() {
        val spans = DownloadProgressTracker.mergeContiguousSpans(listOf(0, 1, 2, 5, 6, 9), 10)
        assertEquals(3, spans.size)
        assertEquals(0.0f, spans[0].first, 0.001f)
        assertEquals(0.3f, spans[0].second, 0.001f)
        assertEquals(0.5f, spans[1].first, 0.001f)
        assertEquals(0.7f, spans[1].second, 0.001f)
        assertEquals(0.9f, spans[2].first, 0.001f)
        assertEquals(1.0f, spans[2].second, 0.001f)
    }

    @Test
    fun `localDownloadProxyServer parses ranges and streams growing progressive file`() {
        assertEquals(100L to 199L, LocalDownloadProxyServer.parseByteRangeHeader("bytes=100-199", 500L))
        assertEquals(400L to 499L, LocalDownloadProxyServer.parseByteRangeHeader("bytes=-100", 500L))
        assertEquals(50L to 499L, LocalDownloadProxyServer.parseByteRangeHeader("bytes=50-", 500L))
        assertNull(LocalDownloadProxyServer.parseByteRangeHeader("bytes=600-700", 500L))

        val context = ApplicationProvider.getApplicationContext<Context>()
        DownloadStore.init(context)
        val dlId = "proxy_test_${System.currentTimeMillis()}"
        val itemDir = DownloadStore.createItemDirectory(context, dlId)
        val mediaFile = File(itemDir, "media.mp4")
        val part1 = "HELLO_WORLD_PART1_".toByteArray()
        val part2 = "AND_PART2_COMPLETE".toByteArray()
        val fullExpected = part1 + part2
        mediaFile.writeBytes(part1)

        val item = DownloadItem(
            id = dlId,
            mediaKey = "movie::$dlId",
            title = "Proxy Test",
            serverName = "Test",
            sourceUrl = "https://example.com/v.mp4",
            mediaPlaylistUrl = "https://example.com/v.mp4",
            status = DownloadStatus.DOWNLOADING,
            downloadedBytes = part1.size.toLong(),
            totalBytes = fullExpected.size.toLong(),
            localMediaPath = mediaFile.absolutePath,
            directoryPath = itemDir.absolutePath
        )
        DownloadStore.upsert(item)

        val proxyUrl = LocalDownloadProxyServer.urlFor(dlId, itemDir, mediaFile)
        val writerThread = Thread {
            Thread.sleep(250)
            mediaFile.appendBytes(part2)
            DownloadStore.updateItem(dlId) {
                it.copy(
                    status = DownloadStatus.COMPLETED,
                    downloadedBytes = fullExpected.size.toLong(),
                    progress = 1f
                )
            }
        }
        writerThread.start()

        val conn = (URL(proxyUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 5000
            readTimeout = 5000
        }
        assertEquals(200, conn.responseCode)
        val received = conn.inputStream.readBytes()
        writerThread.join(3000)
        assertEquals(fullExpected.toList(), received.toList())
        DownloadStore.delete(context, dlId)
    }


    @Test
    fun `disguisedMediaSniffer detects disguised HLS DASH VTT MPEGTS and MP4 safely`() {
        // Content types that must be inspected
        assertTrue(DisguisedMediaSniffer.shouldInspectContentType(null))
        assertTrue(DisguisedMediaSniffer.shouldInspectContentType(""))
        assertTrue(DisguisedMediaSniffer.shouldInspectContentType("image/jpeg"))
        assertTrue(DisguisedMediaSniffer.shouldInspectContentType("image/png; charset=binary"))
        assertTrue(DisguisedMediaSniffer.shouldInspectContentType("text/css"))
        assertTrue(DisguisedMediaSniffer.shouldInspectContentType("text/html; charset=utf-8"))
        assertTrue(DisguisedMediaSniffer.shouldInspectContentType("application/javascript"))
        assertTrue(DisguisedMediaSniffer.shouldInspectContentType("application/octet-stream"))
        assertFalse(DisguisedMediaSniffer.shouldInspectContentType("application/vnd.apple.mpegurl"))
        assertFalse(DisguisedMediaSniffer.shouldInspectContentType("video/mp2t"))
        assertFalse(DisguisedMediaSniffer.shouldInspectContentType("video/mp4"))
        assertFalse(DisguisedMediaSniffer.shouldInspectContentType("text/vtt"))

        // HLS playlist with UTF-8 BOM + whitespace
        val bomHls = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            "  \n#EXTM3U\n#EXT-X-VERSION:3\n".toByteArray(Charsets.UTF_8)
        assertEquals(DisguisedMediaSniffer.MIME_HLS, DisguisedMediaSniffer.sniffMimeType(bomHls))

        // WebVTT subtitle
        val vtt = "WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nHello".toByteArray(Charsets.UTF_8)
        assertEquals(DisguisedMediaSniffer.MIME_VTT, DisguisedMediaSniffer.sniffMimeType(vtt))

        // DASH manifest
        val mpd = "<?xml version=\"1.0\"?><MPD type=\"static\"></MPD>".toByteArray(Charsets.UTF_8)
        assertEquals(DisguisedMediaSniffer.MIME_DASH, DisguisedMediaSniffer.sniffMimeType(mpd))

        // MPEG-TS (three consecutive 188-byte aligned 0x47 sync bytes)
        val ts = ByteArray(188 * 3)
        ts[0] = 0x47
        ts[188] = 0x47
        ts[376] = 0x47
        assertEquals(DisguisedMediaSniffer.MIME_MPEG_TS, DisguisedMediaSniffer.sniffMimeType(ts))

        // ISO BMFF / fMP4
        val mp4 = byteArrayOf(0, 0, 0, 24, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte())
        assertEquals(DisguisedMediaSniffer.MIME_MP4, DisguisedMediaSniffer.sniffMimeType(mp4))

        // Negative cases: real HTML error page and real JPEG header must not be rewritten
        val html = "<!DOCTYPE html><html><body>Forbidden</body></html>".toByteArray(Charsets.UTF_8)
        assertNull(DisguisedMediaSniffer.sniffMimeType(html))
        val jpg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0, 16, 'J'.code.toByte(), 'F'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 0, 1)
        assertNull(DisguisedMediaSniffer.sniffMimeType(jpg))
    }
}
