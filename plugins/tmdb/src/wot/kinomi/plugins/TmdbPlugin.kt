package wot.kinomi.plugins

import android.content.Context
import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.utils.*
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean

class TmdbPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(TmdbProvider())
    }
}

class TmdbProvider : MainAPI() {
    override var mainUrl = "https://www.viduki.net"
    override var name = "TMDB"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override var lang = "en"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private fun buildEpisode(epData: String, init: Episode.() -> Unit): Episode =
        newEpisode(url = epData, initializer = init, fix = false)

    companion object {
        private const val TMDB_PROXY = "https://www.viduki.net/api/tmdb"
        private const val IMG_W500 = "https://image.tmdb.org/t/p/w500"
        private const val IMG_W1280 = "https://image.tmdb.org/t/p/w1280"
        private const val CINEFORK_ORIGIN = "https://cinefork.net"
        private const val UA = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

        private val TMDB_HEADERS = mapOf(
            "User-Agent" to UA,
            "Accept" to "application/json",
            "Referer" to "https://www.viduki.net/"
        )
        private val CF_HEADERS = mapOf(
            "User-Agent" to UA,
            "Accept" to "*/*",
            "Origin" to CINEFORK_ORIGIN,
            "Referer" to "$CINEFORK_ORIGIN/"
        )
        private val XPASS_HEADERS = mapOf(
            "User-Agent" to UA,
            "Origin" to "https://play.xpass.top",
            "Referer" to "https://play.xpass.top/"
        )

        @Volatile
        private var cachedCineKeyHex: String = ""
    }

    override val mainPage = mainPageOf(
        mainPage("trending/all/day", "Trending Today", horizontalImages = true),
        mainPage("trending/movie/week", "Trending Movies"),
        mainPage("trending/tv/week", "Trending Series"),
        mainPage("movie/popular", "Popular Movies"),
        mainPage("tv/popular", "Popular Series"),
        mainPage("movie/top_rated", "Top Rated Movies"),
        mainPage("tv/top_rated", "Top Rated Series"),
        mainPage("movie/now_playing", "Now Playing"),
        mainPage("movie/upcoming", "Upcoming Movies"),
        mainPage("tv/on_the_air", "On The Air TV"),
        mainPage("tv/airing_today", "Airing Today TV"),
    )

    private fun enc(v: String): String = URLEncoder.encode(v, "UTF-8")

    private suspend fun tmdbGet(path: String): JSONObject? {
        val sep = if ('?' in path) "&" else "?"
        val url = "$TMDB_PROXY/$path${sep}language=en-US"
        return runCatching { JSONObject(app.get(url, headers = TMDB_HEADERS, timeout = 20L).text) }.getOrNull()
    }

    private fun imgW500(p: String?): String? = p?.trim()?.takeIf { it.isNotBlank() && it != "null" }?.let { IMG_W500 + it }
    private fun imgW1280(p: String?): String? = p?.trim()?.takeIf { it.isNotBlank() && it != "null" }?.let { IMG_W1280 + it }

    private fun toSearchCard(item: JSONObject, forceType: String? = null, horizontal: Boolean = false): SearchResponse? {
        val id = item.optInt("id", 0)
        if (id <= 0) return null
        val mType = forceType ?: item.optString("media_type").ifBlank {
            if (item.optString("first_air_date").isNotBlank()) "tv" else "movie"
        }
        if (mType != "movie" && mType != "tv") return null
        val title = listOf("title", "name", "original_title", "original_name")
            .firstNotNullOfOrNull { item.optString(it).trim().takeIf { v -> v.isNotBlank() && v != "null" } }
            ?: return null
        val poster = if (horizontal) {
            imgW1280(item.optString("backdrop_path")) ?: imgW500(item.optString("poster_path"))
        } else {
            imgW500(item.optString("poster_path")) ?: imgW1280(item.optString("backdrop_path"))
        } ?: return null
        val yearInt = item.optString("release_date").ifBlank { item.optString("first_air_date") }
            .take(4).toIntOrNull()?.takeIf { it > 1900 }
        val vote = item.optDouble("vote_average", 0.0)
        val scoreObj = if (!vote.isNaN() && vote > 0.0) Score.from10(vote) else null

        return if (mType == "movie") {
            newMovieSearchResponse(title, "movie::$id", TvType.Movie, fix = false) {
                this.posterUrl = poster
                this.year = yearInt
                this.score = scoreObj
            }
        } else {
            newTvSeriesSearchResponse(title, "tv::$id", TvType.TvSeries, fix = false) {
                this.posterUrl = poster
                this.year = yearInt
                this.score = scoreObj
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val feed = request.data.ifBlank { "trending/all/day" }
        val forceType = when {
            feed.startsWith("movie/") || feed.startsWith("trending/movie/") -> "movie"
            feed.startsWith("tv/") || feed.startsWith("trending/tv/") -> "tv"
            else -> null
        }
        val pagesToFetch = if (page <= 1 && !request.horizontalImages) listOf(1, 2) else listOf(page)
        val fetched = pagesToFetch.amap { p -> tmdbGet("$feed?page=$p") }
        val seen = HashSet<String>()
        val cards = mutableListOf<SearchResponse>()
        var totalPages = 1
        for (json in fetched) {
            if (json == null) continue
            totalPages = maxOf(totalPages, json.optInt("total_pages", 1))
            val arr = json.optJSONArray("results") ?: continue
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val card = toSearchCard(obj, forceType, request.horizontalImages) ?: continue
                if (seen.add(card.url)) cards.add(card)
            }
        }
        val lastFetched = if (page <= 1 && !request.horizontalImages) minOf(2, totalPages) else page
        return newHomePageResponse(
            HomePageList(request.name, cards, request.horizontalImages),
            hasNext = lastFetched < totalPages && cards.isNotEmpty()
        )
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query, 1).items.take(10)

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val q = query.trim()
        if (q.isBlank()) return newSearchResponseList(emptyList(), false)
        val json = tmdbGet("search/multi?query=${enc(q)}&page=$page")
            ?: return newSearchResponseList(emptyList(), false)
        val arr = json.optJSONArray("results") ?: JSONArray()
        val cards = mutableListOf<SearchResponse>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            toSearchCard(obj)?.let { cards.add(it) }
        }
        val totalPages = json.optInt("total_pages", 1)
        return newSearchResponseList(cards, hasNext = page < totalPages && cards.isNotEmpty())
    }

    private fun parseTargetId(raw: String): Triple<String, String, Pair<Int, Int>> {
        val cleaned = raw.trim().removePrefix(mainUrl).removePrefix("/")
        val parts = cleaned.split("::")
        return if (parts.size >= 2 && (parts[0] == "movie" || parts[0] == "tv")) {
            val s = parts.getOrNull(2)?.toIntOrNull() ?: 1
            val e = parts.getOrNull(3)?.toIntOrNull() ?: 1
            Triple(parts[0], parts[1], s to e)
        } else {
            Triple("movie", parts.firstOrNull().orEmpty(), 1 to 1)
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val (mediaType, id, _) = parseTargetId(url)
        if (id.isBlank()) return null
        val detail = tmdbGet("$mediaType/${enc(id)}?append_to_response=credits,recommendations") ?: return null
        val title = listOf("title", "name", "original_title", "original_name")
            .firstNotNullOfOrNull { detail.optString(it).trim().takeIf { v -> v.isNotBlank() && v != "null" } }
            ?: return null
        val poster = imgW500(detail.optString("poster_path"))
        val bg = imgW1280(detail.optString("backdrop_path")) ?: poster
        val yearInt = detail.optString("release_date").ifBlank { detail.optString("first_air_date") }
            .take(4).toIntOrNull()?.takeIf { it > 1900 }
        val vote = detail.optDouble("vote_average", 0.0)
        val dur = detail.optInt("runtime", 0).takeIf { it > 0 }
            ?: detail.optJSONArray("episode_run_time")?.optInt(0, 0)?.takeIf { it > 0 }

        val tagsList = mutableListOf<String>()
        detail.optJSONArray("genres")?.let { gArr ->
            for (i in 0 until gArr.length()) {
                gArr.optJSONObject(i)?.optString("name")?.takeIf { it.isNotBlank() }?.let { tagsList.add(it) }
            }
        }
        val actorPairs = mutableListOf<Pair<Actor, String?>>()
        detail.optJSONObject("credits")?.optJSONArray("cast")?.let { cArr ->
            for (i in 0 until minOf(cArr.length(), 16)) {
                val c = cArr.optJSONObject(i) ?: continue
                val an = c.optString("name").trim()
                if (an.isNotBlank()) {
                    actorPairs.add(Actor(an, imgW500(c.optString("profile_path"))) to c.optString("character").takeIf { it.isNotBlank() })
                }
            }
        }
        val recs = mutableListOf<SearchResponse>()
        detail.optJSONObject("recommendations")?.optJSONArray("results")?.let { rArr ->
            for (i in 0 until minOf(rArr.length(), 18)) {
                rArr.optJSONObject(i)?.let { rObj -> toSearchCard(rObj, mediaType)?.let { recs.add(it) } }
            }
        }

        if (mediaType == "movie") {
            return newMovieLoadResponse(title, "movie::$id", TvType.Movie, "movie::$id") {
                this.posterUrl = poster
                this.backgroundPosterUrl = bg
                this.year = yearInt
                this.plot = detail.optString("overview")
                this.duration = dur
                if (!vote.isNaN() && vote > 0.0) this.score = Score.from10(vote)
                if (tagsList.isNotEmpty()) this.tags = tagsList
                if (actorPairs.isNotEmpty()) addActors(actorPairs)
                if (recs.isNotEmpty()) this.recommendations = recs
            }
        }

        // Load ALL TV seasons concurrently via amap (no 4-season cap)
        val rawSeasons = detail.optJSONArray("seasons") ?: JSONArray()
        val realSeasons = mutableListOf<Pair<Int, String>>()
        for (i in 0 until rawSeasons.length()) {
            val sObj = rawSeasons.optJSONObject(i) ?: continue
            val sNum = sObj.optInt("season_number", 0)
            if (sNum <= 0) continue
            val sName = sObj.optString("name").takeIf { it.isNotBlank() && it != "null" } ?: "Season $sNum"
            realSeasons.add(sNum to sName)
        }
        if (realSeasons.isEmpty()) realSeasons.add(1 to "Season 1")

        val seasonNamesList = realSeasons.map { (sNum, sName) -> SeasonData(season = sNum, name = sName) }
        val seasonResults = realSeasons.amap { (sNum, _) ->
            sNum to tmdbGet("tv/${enc(id)}/season/$sNum")
        }
        val episodesList = mutableListOf<Episode>()
        for ((sNum, sJson) in seasonResults.sortedBy { it.first }) {
            val epsArr = sJson?.optJSONArray("episodes") ?: continue
            for (j in 0 until epsArr.length()) {
                val ep = epsArr.optJSONObject(j) ?: continue
                val eNum = ep.optInt("episode_number", j + 1)
                val epTitle = ep.optString("name").takeIf { it.isNotBlank() && it != "null" } ?: "Episode $eNum"
                val still = imgW500(ep.optString("still_path")) ?: bg
                val epPlot = ep.optString("overview").takeIf { it != "null" }.orEmpty()
                val epRt = ep.optInt("runtime", 0).takeIf { it > 0 }
                episodesList.add(
                    buildEpisode("tv::$id::$sNum::$eNum") {
                        this.name = epTitle
                        this.season = sNum
                        this.episode = eNum
                        this.posterUrl = still
                        this.description = epPlot
                        this.runTime = epRt
                    }
                )
            }
        }

        val showSt = when (detail.optString("status").lowercase()) {
            "ended", "canceled" -> ShowStatus.Completed
            "returning series", "in production" -> ShowStatus.Ongoing
            else -> null
        }

        return newTvSeriesLoadResponse(title, "tv::$id", TvType.TvSeries, episodesList) {
            this.posterUrl = poster
            this.backgroundPosterUrl = bg
            this.year = yearInt
            this.plot = detail.optString("overview")
            this.duration = dur
            this.showStatus = showSt
            if (!vote.isNaN() && vote > 0.0) this.score = Score.from10(vote)
            if (tagsList.isNotEmpty()) this.tags = tagsList
            if (seasonNamesList.isNotEmpty()) this.seasonNames = seasonNamesList
            if (actorPairs.isNotEmpty()) addActors(actorPairs)
            if (recs.isNotEmpty()) this.recommendations = recs
        }
    }

    // ---------- Cinefork WASM Key + ChaCha20 XOR ----------

    private fun readVarUInt(buf: ByteArray, pos: Int): Pair<Int, Int> {
        var result = 0
        var shift = 0
        var p = pos
        while (p < buf.size && shift < 35) {
            val b = buf[p++].toInt() and 0xFF
            result = result or ((b and 0x7F) shl shift)
            if ((b and 0x80) == 0) break
            shift += 7
        }
        return result to p
    }

    private fun extractWasmCustomSectionHex(wasm: ByteArray, sectionName: String): String {
        if (wasm.size < 8) return ""
        var pos = 8
        val target = sectionName.toByteArray(Charsets.UTF_8)
        while (pos < wasm.size) {
            val secId = wasm[pos++].toInt() and 0xFF
            val (secLen, afterLen) = readVarUInt(wasm, pos)
            val secEnd = afterLen + secLen
            if (secEnd > wasm.size) break
            if (secId == 0) {
                val (nameLen, nameStart) = readVarUInt(wasm, afterLen)
                val nameEnd = nameStart + nameLen
                if (nameEnd <= secEnd && wasm.copyOfRange(nameStart, nameEnd).contentEquals(target)) {
                    val payload = wasm.copyOfRange(nameEnd, secEnd)
                    val sb = StringBuilder(payload.size * 2)
                    for (b in payload) {
                        val v = b.toInt() and 0xFF
                        sb.append("0123456789abcdef"[v ushr 4])
                        sb.append("0123456789abcdef"[v and 0x0F])
                    }
                    return sb.toString()
                }
            }
            pos = secEnd
        }
        return ""
    }

    private suspend fun getCineforkKeyHex(): String {
        cachedCineKeyHex.takeIf { it.length == 64 }?.let { return it }
        return runCatching {
            val bytes = app.get("$CINEFORK_ORIGIN/wasm/crypto.wasm", headers = CF_HEADERS, timeout = 15L)
                .okhttpResponse.body?.bytes() ?: return ""
            val hex = extractWasmCustomSectionHex(bytes, "cinekey")
            if (hex.length == 64) {
                cachedCineKeyHex = hex
                hex
            } else ""
        }.getOrDefault("")
    }

    private fun rotl32(v: Int, bits: Int): Int = (v shl bits) or (v ushr (32 - bits))
    private fun qr(s: IntArray, a: Int, b: Int, c: Int, d: Int) {
        s[a] += s[b]; s[d] = rotl32(s[d] xor s[a], 16)
        s[c] += s[d]; s[b] = rotl32(s[b] xor s[c], 12)
        s[a] += s[b]; s[d] = rotl32(s[d] xor s[a], 8)
        s[c] += s[d]; s[b] = rotl32(s[b] xor s[c], 7)
    }
    private fun readLeInt(src: ByteArray, off: Int): Int =
        (src[off].toInt() and 0xFF) or
            ((src[off + 1].toInt() and 0xFF) shl 8) or
            ((src[off + 2].toInt() and 0xFF) shl 16) or
            ((src[off + 3].toInt() and 0xFF) shl 24)

    private fun chacha20Xor(keyHex: String, cipherBytes: ByteArray): String {
        if (cipherBytes.size <= 13 || keyHex.length != 64) return ""
        val key = ByteArray(32) { i -> keyHex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        val nonce = cipherBytes.copyOfRange(1, 13)
        val data = cipherBytes.copyOfRange(13, cipherBytes.size)
        val state = IntArray(16)
        val work = IntArray(16)
        val ks = ByteArray(64)
        val out = ByteArray(data.size)
        state[0] = 0x61707865; state[1] = 0x3320646e; state[2] = 0x79622d32; state[3] = 0x6b206574
        for (i in 0 until 8) state[4 + i] = readLeInt(key, i * 4)
        for (i in 0 until 3) state[13 + i] = readLeInt(nonce, i * 4)
        var counter = 1
        var off = 0
        while (off < data.size) {
            state[12] = counter
            state.copyInto(work)
            repeat(10) {
                qr(work, 0, 4, 8, 12); qr(work, 1, 5, 9, 13); qr(work, 2, 6, 10, 14); qr(work, 3, 7, 11, 15)
                qr(work, 0, 5, 10, 15); qr(work, 1, 6, 11, 12); qr(work, 2, 7, 8, 13); qr(work, 3, 4, 9, 14)
            }
            for (i in 0 until 16) {
                val v = work[i] + state[i]
                ks[i * 4] = (v and 0xFF).toByte()
                ks[i * 4 + 1] = ((v ushr 8) and 0xFF).toByte()
                ks[i * 4 + 2] = ((v ushr 16) and 0xFF).toByte()
                ks[i * 4 + 3] = ((v ushr 24) and 0xFF).toByte()
            }
            val n = minOf(64, data.size - off)
            for (i in 0 until n) out[off + i] = (data[off + i].toInt() xor ks[i].toInt()).toByte()
            off += 64
            counter++
        }
        return String(out, Charsets.UTF_8)
    }

    private suspend fun fetchCineforkJson(keyHex: String, path: String): JSONObject? {
        return runCatching {
            val resp = app.get("$CINEFORK_ORIGIN$path", headers = CF_HEADERS, timeout = 15L)
            if (resp.code !in 200..299) return null
            val bytes = resp.okhttpResponse.body?.bytes() ?: return null
            val decoded = chacha20Xor(keyHex, bytes).trim()
            if (decoded.isBlank()) null else JSONObject(decoded)
        }.getOrNull()
    }

    private suspend fun probeHlsHeight(url: String, headers: Map<String, String>): Int? {
        val resp = runCatching { app.get(url, headers = headers, timeout = 10L) }.getOrNull() ?: return null
        if (resp.code !in 200..299 || !resp.text.contains("#EXTM3U")) return null
        var maxH = 0
        Regex("""RESOLUTION=\d+x(\d+)""", RegexOption.IGNORE_CASE).findAll(resp.text).forEach { m ->
            val h = m.groupValues[1].toIntOrNull() ?: 0
            if (h > maxH) maxH = h
        }
        return if (maxH > 0) maxH else Qualities.Unknown.value
    }

    private data class CfServer(val kind: String, val label: String, val path: String)

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val (mediaType, id, se) = parseTargetId(data)
        if (id.isBlank()) return false
        val keyHex = getCineforkKeyHex()
        if (keyHex.isBlank()) return false

        val isMovie = mediaType == "movie"
        val s = se.first
        val e = se.second
        val servers = listOf(
            CfServer("sources", "Lyra", if (isMovie) "/api/ext/flux/api/movie/$id?server=Lyra&worker=1&data=en" else "/api/ext/flux/api/tv/$id/$s/$e?server=Lyra&worker=1&data=en"),
            CfServer("multi", "VidShared", if (isMovie) "/api/ext/drift/api/movie/$id?server=vs&worker=1&data=en" else "/api/ext/drift/api/tv/$id/$s/$e?server=vs&worker=1&data=en"),
            CfServer("multi", "TodayFiles", if (isMovie) "/api/ext/ember/api/movie/$id?server=td&worker=1&data=en" else "/api/ext/ember/api/tv/$id/$s/$e?server=td&worker=1&data=en"),
            CfServer("sources", "Nova", if (isMovie) "/api/ext/astro/api/movie/$id?server=nova&worker=1&data=en" else "/api/ext/astro/api/tv/$id/$s/$e?server=nova&worker=1&data=en"),
            CfServer("sources", "Atlas", if (isMovie) "/api/ext/astro/api/movie/$id?server=atlas&worker=1&data=en" else "/api/ext/astro/api/tv/$id/$s/$e?server=atlas&worker=1&data=en"),
            CfServer("play4u", "Play4u", if (isMovie) "/api/ext/cobalt/api/movie/$id?worker=1&data=en" else "/api/ext/cobalt/api/tv/$id/$s/$e?worker=1&data=en"),
            CfServer("xpass", "XPass", if (isMovie) "/api/ext/krypton/movie/$id?server=1&worker=1&data=en" else "/api/ext/krypton/tv/$id/$s/$e?server=1&worker=1&data=en"),
        )

        val emitted = AtomicBoolean(false)
        servers.amap { srv ->
            val json = fetchCineforkJson(keyHex, srv.path) ?: return@amap
            when (srv.kind) {
                "sources" -> {
                    val arr = json.optJSONArray("sources") ?: return@amap
                    val items = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                    items.amap { src ->
                        val u = src.optString("url").trim()
                        if (u.startsWith("http")) {
                            val q = probeHlsHeight(u, CF_HEADERS) ?: return@amap
                            val lang = src.optString("language").trim()
                            val label = if (lang.isNotBlank() && !lang.equals("English", true)) "${srv.label} ($lang)" else srv.label
                            callback.invoke(
                                newExtractorLink(name, label, u, ExtractorLinkType.M3U8) {
                                    this.referer = "$CINEFORK_ORIGIN/"
                                    this.headers = CF_HEADERS
                                    this.quality = q
                                }
                            )
                            emitted.set(true)
                        }
                    }
                }
                "multi" -> {
                    val arr = json.optJSONArray("servers") ?: return@amap
                    val items = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                    items.amap { item ->
                        val u = item.optString("hls").ifBlank { item.optString("url") }.trim()
                        if (u.startsWith("http")) {
                            val q = probeHlsHeight(u, CF_HEADERS) ?: return@amap
                            val ft = item.optString("file_title").lowercase()
                            val isHi = "hindi" in ft || "dual" in ft || "multi" in ft
                            val label = if (isHi) "${srv.label} [Multi]" else srv.label
                            callback.invoke(
                                newExtractorLink(name, label, u, ExtractorLinkType.M3U8) {
                                    this.referer = "$CINEFORK_ORIGIN/"
                                    this.headers = CF_HEADERS
                                    this.quality = q
                                }
                            )
                            emitted.set(true)
                        }
                    }
                }
                "play4u" -> {
                    val m3u8 = json.optJSONObject("stream")?.optString("m3u8")?.trim().orEmpty()
                    if (m3u8.startsWith("http")) {
                        val q = probeHlsHeight(m3u8, CF_HEADERS) ?: return@amap
                        callback.invoke(
                            newExtractorLink(name, "${srv.label} [Multi]", m3u8, ExtractorLinkType.M3U8) {
                                this.referer = "$CINEFORK_ORIGIN/"
                                this.headers = CF_HEADERS
                                this.quality = q
                            }
                        )
                        emitted.set(true)
                    }
                }
                "xpass" -> {
                    val arr = json.optJSONArray("servers") ?: return@amap
                    val cands = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.filter { sObj ->
                        val n = sObj.optString("name").uppercase()
                        val u = sObj.optString("url").trim()
                        u.startsWith("http") && !n.startsWith("TOK") && !n.startsWith("VXR") && !n.startsWith("VRK")
                    }.take(6)
                    cands.amap { cand ->
                        val plJson = runCatching {
                            JSONObject(app.get(cand.optString("url"), headers = XPASS_HEADERS, timeout = 12L).text)
                        }.getOrNull() ?: return@amap
                        val fileUrl = plJson.optJSONArray("playlist")?.optJSONObject(0)
                            ?.optJSONArray("sources")?.optJSONObject(0)?.optString("file")?.trim().orEmpty()
                        if (fileUrl.startsWith("http")) {
                            val q = probeHlsHeight(fileUrl, XPASS_HEADERS) ?: return@amap
                            val label = cand.optString("name").trim().ifBlank { "XPass" }
                            callback.invoke(
                                newExtractorLink(name, label, fileUrl, ExtractorLinkType.M3U8) {
                                    this.referer = "https://play.xpass.top/"
                                    this.headers = XPASS_HEADERS
                                    this.quality = q
                                }
                            )
                            emitted.set(true)
                        }
                    }
                }
            }
        }
        return emitted.get()
    }
}
