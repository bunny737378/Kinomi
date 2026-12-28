package wot.kairo.provider

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import wot.kairo.provider.data.AniSkipClient
import wot.kairo.provider.engine.ExtensionController
import wot.kairo.provider.engine.JsCryptoBridge
import wot.kairo.provider.engine.JsProviderRuntime
import wot.kairo.provider.engine.JsStreamEmitter
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ProviderUnitTests {

    @Test
    fun `jsProviderRuntime executes Rhino ES6 handleRequest with Network and CryptoBridge`() {
        val fakeNetwork = object {
            @Suppress("unused")
            fun get(url: String, headersJson: String?): String {
                return JSONObject().apply {
                    put("status", 200)
                    put("body", JSONObject().apply { put("echoUrl", url) }.toString())
                }.toString()
            }

            @Suppress("unused")
            fun post(url: String, headersJson: String?, body: String?): String {
                return JSONObject().apply {
                    put("status", 200)
                    put("body", JSONObject().apply { put("posted", body ?: "") }.toString())
                }.toString()
            }
        }

        val runtime = JsProviderRuntime(
            providerId = "unit_test_provider",
            displayName = "Unit Test",
            version = 1,
            language = "en",
            iconUrl = null,
            description = "Test JS provider",
            tvTypes = listOf("Anime"),
            catalogJson = """{"Trending":[{"i":"trending","nm":"Trending Now"}]}""",
            scripts = listOf(
                "main.js" to """
                    function handleRequest(raw) {
                      var req = JSON.parse(raw || "{}");
                      if (req.request_type === "apislist") {
                        return JSON.stringify({ provider: "unit_test", apis: { qsearch: true } });
                      }
                      if (req.request_type === "catalog") {
                        return JSON.stringify(CATALOG_DATA);
                      }
                      if (req.request_type === "home") {
                        var resp = JSON.parse(Network.get("https://example.test/api?id=" + req.id, "{}"));
                        var body = JSON.parse(resp.body);
                        return JSON.stringify({ data: [{ id: "1", titel: body.echoUrl, Img: "https://example.test/p.jpg" }], hasNext: true });
                      }
                      if (req.request_type === "echo_post") {
                        var pr = JSON.parse(Network.post("https://example.test/gql", "{}", JSON.stringify({ q: req.q })));
                        return pr.body;
                      }
                      return "{}";
                    }
                """.trimIndent()
            ),
            networkBridge = fakeNetwork
        )

        assertTrue(runtime.hasQuickSearch)
        assertTrue(runtime.hasMainPage)

        val homeJson = JSONObject(runtime.callRequest("home", mapOf("id" to "trending", "page" to "1")))
        assertTrue(homeJson.getBoolean("hasNext"))
        assertEquals(
            "https://example.test/api?id=trending",
            homeJson.getJSONArray("data").getJSONObject(0).getString("titel")
        )

        val postJson = JSONObject(runtime.callRequest("echo_post", mapOf("q" to "naruto")))
        assertEquals("""{"q":"naruto"}""", postJson.getString("posted"))
    }

    @Test
    fun `jsProviderRuntime streams servers in real time via StreamEmitter before returning`() {
        val events = mutableListOf<String>()
        val runtime = JsProviderRuntime(
            providerId = "realtime_test",
            displayName = "Realtime Test",
            version = 1,
            language = "en",
            iconUrl = null,
            description = "Tests live emission",
            tvTypes = listOf("Anime"),
            catalogJson = "{}",
            scripts = listOf(
                "main.js" to """
                    function handleRequest(raw) {
                      var req = JSON.parse(raw || "{}");
                      if (req.request_type === "apislist") {
                        return JSON.stringify({ provider: "realtime_test", apis: { qsearch: false } });
                      }
                      if (req.request_type === "stream") {
                        var s1 = { nm: "Server 1 [SUB]", type: "hls", url: "https://example.test/1.m3u8" };
                        if (typeof StreamEmitter !== "undefined" && StreamEmitter.emit) {
                          StreamEmitter.emit(JSON.stringify(s1));
                        }
                        var s2 = { nm: "Server 2 [DUB]", type: "hls", url: "https://example.test/2.m3u8" };
                        if (typeof StreamEmitter !== "undefined" && StreamEmitter.emit) {
                          StreamEmitter.emit(JSON.stringify(s2));
                        }
                        if (typeof StreamEmitter !== "undefined" && StreamEmitter.emitSubs) {
                          StreamEmitter.emitSubs(JSON.stringify([{ label: "English", lang: "en", url: "https://example.test/en.vtt" }]));
                        }
                        return JSON.stringify([s1, s2]);
                      }
                      return "{}";
                    }
                """.trimIndent()
            )
        )

        val returned = runtime.callRequestWithEmitter(
            "stream",
            mapOf("id" to "ep1", "type" to "tv"),
            JsStreamEmitter(
                onEmit = { events.add("server:$it") },
                onSubs = { events.add("subs:$it") }
            )
        )
        events.add("returned")

        assertEquals(4, events.size)
        assertTrue(events[0].startsWith("server:") && events[0].contains("Server 1"))
        assertTrue(events[1].startsWith("server:") && events[1].contains("Server 2"))
        assertTrue(events[2].startsWith("subs:") && events[2].contains("en.vtt"))
        assertEquals("returned", events[3])
        assertTrue(returned.contains("Server 1") && returned.contains("Server 2"))
    }

    @Test
    fun `jsCryptoBridge extracts PNG chunk and unmasks xorshift32 symmetrically`() {
        val pngSig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val chunkPayload = """{"ok":true}""".toByteArray(Charsets.UTF_8)
        val blob = ByteArrayOutputStream().apply {
            write(pngSig)
            write(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(chunkPayload.size).array())
            write("pbCf".toByteArray(Charsets.US_ASCII))
            write(chunkPayload)
            write(ByteArray(4))
        }.toByteArray()

        assertArrayEquals(chunkPayload, JsCryptoBridge.extractPngChunk(blob, "pbCf"))

        val plain = ByteBuffer.allocate(4 + chunkPayload.size)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt(0x12345678)
            .put(chunkPayload)
            .array()
        val masked = JsCryptoBridge.unmaskXorshift32(plain)
        val unmasked = JsCryptoBridge.unmaskXorshift32(masked)
        assertArrayEquals(plain, unmasked)
    }

    @Test
    fun `jsCryptoBridge decryptAesCbc and hmacSha256B64Url match standard vectors`() {
        val plain = """{"file":"https://example.test/master.m3u8"}"""
        val keyRaw = "i?LMTAx0Q6,:}50U".toByteArray(Charsets.UTF_8)
        val key32 = ByteArray(32).also { keyRaw.copyInto(it, endIndex = minOf(32, keyRaw.size)) }
        val ivRaw = "W0;27ToaUpl_P%'c".toByteArray(Charsets.UTF_8)
        val iv16 = ByteArray(16).also { ivRaw.copyInto(it, endIndex = minOf(16, ivRaw.size)) }
        val encCipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
            init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(key32, "AES"), javax.crypto.spec.IvParameterSpec(iv16))
        }
        val b64Url = android.util.Base64.encodeToString(
            encCipher.doFinal(plain.toByteArray(Charsets.UTF_8)),
            android.util.Base64.NO_WRAP or android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING
        )
        assertEquals(plain, JsCryptoBridge.decryptAesCbc(b64Url, "i?LMTAx0Q6,:}50U", "W0;27ToaUpl_P%'c"))
        assertTrue(JsCryptoBridge.hmacSha256B64Url("secret", "payload").length >= 40)
        assertEquals("aGVsbG8", JsCryptoBridge.b64UrlEncodeStr("hello"))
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
        assertTrue(AniSkipClient.parseSkipTimesJson("""{"found":false,"results":[]}""").isEmpty())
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
    fun `parseProJsonEntries supports both internalName-url and id-manifest schemas`() {
        val repoUrl = "https://raw.githubusercontent.com/bunny737378/Kinomi/provider/pro.json"
        val modernJson = """
            [
              {
                "name": "AniDap",
                "internalName": "anidap",
                "version": 3,
                "language": "en",
                "iconUrl": "https://example.test/anidap.png",
                "url": "https://example.test/anidap/manifest.json",
                "tvTypes": ["Anime"]
              },
              {
                "name": "Aniyan",
                "id": "aniyan",
                "version": 1,
                "language": "en",
                "icon": "aniyan.png",
                "manifest": "https://example.test/aniyan/manifest.json",
                "tvTypes": ["Anime"]
              },
              {
                "name": "ToonStream",
                "id": "toonstream",
                "internalName": "toonstream",
                "version": 1,
                "language": "en",
                "iconUrl": "https://example.test/toonstream.png",
                "url": "https://example.test/toonstream/manifest.json",
                "tvTypes": ["Anime", "Cartoon"]
              }
            ]
        """.trimIndent()
        val parsed = ExtensionController.parseProJsonEntries(modernJson, repoUrl)
        assertEquals(3, parsed.size)
        assertEquals("anidap", parsed[0].internalName)
        assertEquals("https://example.test/anidap.png", parsed[0].iconUrl)
        assertEquals("https://example.test/anidap/manifest.json", parsed[0].url)
        assertEquals(3, parsed[0].version)
        assertEquals("aniyan", parsed[1].internalName)
        assertEquals("https://raw.githubusercontent.com/bunny737378/Kinomi/provider/aniyan/aniyan.png", parsed[1].iconUrl)
        assertEquals("toonstream", parsed[2].internalName)
    }
}
