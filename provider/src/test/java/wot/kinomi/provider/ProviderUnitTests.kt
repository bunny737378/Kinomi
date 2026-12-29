package wot.kinomi.provider

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import wot.kinomi.provider.controller.ProviderController
import wot.kinomi.provider.data.AniSkipClient
import com.lagradost.cloudstream3.plugins.PluginData
import com.lagradost.cloudstream3.plugins.RepositoryManager
import com.lagradost.cloudstream3.ui.settings.extensions.RepositoryData
import kotlinx.coroutines.runBlocking
import wot.kinomi.provider.engine.ExtensionController
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ProviderUnitTests {

    @Test
    fun `stripProviderPrefix removes redundant provider names from server labels`() {
        assertEquals("Mirror 1", ProviderController.stripProviderPrefix("HDPlay4u - Mirror 1", "HDPlay4u"))
        assertEquals("1080p", ProviderController.stripProviderPrefix("ToonStream | 1080p", "ToonStream"))
        assertEquals("Server A", ProviderController.stripProviderPrefix("Server A [AniDap]", "AniDap"))
        assertEquals("", ProviderController.stripProviderPrefix("HDPlay4u", "HDPlay4u"))
        assertEquals("Fast CDN", ProviderController.stripProviderPrefix("Fast CDN", "EE3"))
    }

    @Test
    fun `sortKeysByOfficialRank preserves best-to-worst repo rank order`() {
        val officialOrder = listOf("HDPlay4u", "TMDB", "EE3", "AniDap", "Aniyan", "ToonStream", "AnimeUnity")
        val input = listOf("AnimeUnity", "ToonStream", "CustomSite", "HDPlay4u", "EE3", "TMDB", "Aniyan", "AniDap")
        val sorted = ExtensionController.sortKeysByOfficialRank(input, officialOrder)
        assertEquals(
            listOf("HDPlay4u", "TMDB", "EE3", "AniDap", "Aniyan", "ToonStream", "AnimeUnity", "CustomSite"),
            sorted
        )
    }

    @Test
    fun `shouldUpdatePlugin triggers on newer version or mismatched sha256`() {
        assertTrue(ExtensionController.shouldUpdatePlugin(1, 2, true, "sha256-aaa", "sha256-aaa"))
        assertTrue(ExtensionController.shouldUpdatePlugin(2, 2, true, "sha256-old", "sha256-new"))
        assertFalse(ExtensionController.shouldUpdatePlugin(2, 2, true, "sha256-same", "sha256-same"))
        assertTrue(ExtensionController.shouldUpdatePlugin(2, 2, false, null, "sha256-new"))
    }

    @Test
    fun `aniskip parser parses valid segments in order and ignores invalid intervals`() {
        val json = """
            {
              "found": true,
              "results": [
                {
                  "skipType": "op",
                  "interval": { "startTime": 85.5, "endTime": 175.5 }
                },
                {
                  "skipType": "ed",
                  "interval": { "startTime": 1200.0, "endTime": 1290.0 }
                },
                {
                  "skipType": "recap",
                  "interval": { "startTime": 0.0, "endTime": 42.25 }
                },
                {
                  "skipType": "mixed-op",
                  "interval": { "startTime": 50.0, "endTime": 40.0 }
                }
              ]
            }
        """.trimIndent()

        val segments = AniSkipClient.parseSkipTimesJson(json)
        assertEquals(3, segments.size)
        assertEquals("recap", segments[0].type)
        assertEquals("Skip Recap", segments[0].label)
        assertEquals(0L, segments[0].startMs)
        assertEquals(42_250L, segments[0].endMs)

        assertEquals("op", segments[1].type)
        assertEquals("Skip Intro", segments[1].label)
        assertEquals(85_500L, segments[1].startMs)
        assertEquals(175_500L, segments[1].endMs)

        assertEquals("ed", segments[2].type)
        assertEquals("Skip Outro", segments[2].label)
        assertEquals(1_200_000L, segments[2].startMs)
        assertEquals(1_290_000L, segments[2].endMs)

        assertTrue(AniSkipClient.parseSkipTimesJson("{\"found\":false,\"results\":[]}").isEmpty())
        assertTrue(AniSkipClient.parseSkipTimesJson("not-json").isEmpty())
    }

    @Test
    fun `autoClearTempCaches removes stale temp files while keeping persistent assets`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val now = System.currentTimeMillis()
        val staleTime = now - (12L * 60L * 60L * 1000L)

        val httpCacheDir = File(context.cacheDir, "http_cache").apply { mkdirs() }
        val oldEntry = File(httpCacheDir, "old_entry.bin").apply {
            writeText("stale-cache-payload")
            setLastModified(staleTime)
        }
        val freshEntry = File(httpCacheDir, "fresh_entry.bin").apply {
            writeText("fresh-cache-payload")
            setLastModified(now)
        }
        val journalFile = File(httpCacheDir, "journal").apply {
            writeText("libcore.io.DiskLruCache")
            setLastModified(staleTime)
        }
        val strayTemp = File(context.cacheDir, "stray_buffer.tmp").apply {
            writeText("temp-bytes")
            setLastModified(staleTime)
        }
        val pluginIcon = File(File(context.cacheDir, "plugin_icons").apply { mkdirs() }, "icon.png").apply {
            writeText("icon-data")
            setLastModified(staleTime)
        }
        val downloadedPoster = File(File(context.cacheDir, "downloaded_posters").apply { mkdirs() }, "poster.jpg").apply {
            writeText("poster-data")
            setLastModified(staleTime)
        }

        val freed = ExtensionController.autoClearTempCaches(
            context = context,
            maxAgeMs = 6L * 60L * 60L * 1000L
        )
        assertTrue(freed > 0L)
        assertFalse(oldEntry.exists())
        assertFalse(strayTemp.exists())
        assertTrue(freshEntry.exists())
        assertTrue(journalFile.exists())
        assertTrue(pluginIcon.exists())
        assertTrue(downloadedPoster.exists())
    }

    @Test
    fun `parseReposDbUrls extracts both object entries and plain string repo urls`() {
        val mixedJson = """
            [
              {"url": "https://raw.githubusercontent.com/recloudstream/extensions/master/repo.json", "verified": true},
              "https://raw.githubusercontent.com/self-similarity/MegaRepo/builds/repo.json",
              "https://raw.githubusercontent.com/phisher98/cloudstream-extensions-phisher/refs/heads/builds/repo.json",
              {"url": ""},
              ""
            ]
        """.trimIndent()
        val urls = ExtensionController.parseReposDbUrls(mixedJson)
        assertEquals(
            listOf(
                "https://raw.githubusercontent.com/recloudstream/extensions/master/repo.json",
                "https://raw.githubusercontent.com/self-similarity/MegaRepo/builds/repo.json",
                "https://raw.githubusercontent.com/phisher98/cloudstream-extensions-phisher/refs/heads/builds/repo.json"
            ),
            urls
        )
    }

    @Test
    fun `cloudstream compatibility constructors and repo url parsing match upstream contracts`() = runBlocking {
        val r2 = RepositoryData("RepoTwo", "https://example.com/r2.json")
        val r3 = RepositoryData("https://example.com/icon.png", "RepoThree", "https://example.com/r3.json")
        val r4 = RepositoryData(null, "RepoFour", "https://example.com/r4.json", "Desc")
        assertEquals("RepoTwo", r2.name)
        assertEquals("https://example.com/icon.png", r3.iconUrl)
        assertEquals("Desc", r4.description)

        val pData = PluginData("MegaProvider", "https://example.com/MegaProvider.cs3", true, "/tmp/mega.cs3", 2)
        assertEquals("MegaProvider", pData.toSitePlugin().internalName)

        assertEquals(
            "https://example.com/repo.json",
            RepositoryManager.parseRepoUrl("https://cs.repo/?https://example.com/repo.json")
        )
        assertEquals(
            "https://example.com/repo.json",
            RepositoryManager.parseRepoUrl("cloudstreamrepo://example.com/repo.json")
        )
    }
}
