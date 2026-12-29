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
import java.security.MessageDigest

class HDPlay4uPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(HDPlay4uProvider())
    }
}

class HDPlay4uProvider : MainAPI() {
    override var mainUrl = "https://hdplay4u.net"
    override var name = "HDPlay4u"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override var lang = "hi"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private fun buildEpisode(epData: String, init: Episode.() -> Unit): Episode =
        newEpisode(url = epData, initializer = init, fix = false)

    companion object {
        private const val TMDB_W500 = "https://image.tmdb.org/t/p/w500"
        private const val TMDB_W1280 = "https://image.tmdb.org/t/p/w1280"
        private const val SEAL_KEY = "f7329be5140bfa12d1865b74cb5b39a310bf83344e86a977dce89065d549f926"
        private const val UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        private val REQ_HEADERS = mapOf(
            "User-Agent" to UA,
            "Referer" to "https://hdplay4u.net/",
            "Accept" to "application/json,text/html,*/*"
        )
        private val STREAM_HEADERS = mapOf(
            "User-Agent" to UA,
            "Referer" to "https://hdplay4u.net/",
            "Origin" to "https://hdplay4u.net"
        )
    }

    override val mainPage = mainPageOf(
        mainPage("lang=hi", "Hindi Dubbed"),
        mainPage("type=movie", "Latest Movies"),
        mainPage("type=series", "Latest Series"),
        mainPage("industry=bollywood", "Bollywood"),
        mainPage("industry=hollywood", "Hollywood"),
        mainPage("tag=south", "South Indian"),
        mainPage("industry=korean", "Korean Dramas"),
        mainPage("tag=netflix", "Netflix"),
        mainPage("genre=action", "Action"),
        mainPage("genre=thriller", "Thriller"),
        mainPage("genre=comedy", "Comedy"),
        mainPage("genre=horror", "Horror"),
        mainPage("lang=ta", "Tamil Audio"),
        mainPage("lang=te", "Telugu Audio"),
    )

    private fun enc(v: String): String = URLEncoder.encode(v, "UTF-8")

    private fun imgUrl(path: String?, isBackdrop: Boolean): String? {
        val s = path?.trim().orEmpty()
        if (s.isBlank() || s == "null") return null
        if (s.startsWith("http")) return s
        val norm = if (s.startsWith("/")) s else "/$s"
        return (if (isBackdrop) TMDB_W1280 else TMDB_W500) + norm
    }

    private fun toSearchCard(item: JSONObject): SearchResponse? {
        val title = item.optString("title").trim()
        val imdb = listOf("imdb_id", "imdb", "key")
            .firstNotNullOfOrNull { item.optString(it).trim().takeIf { v -> v.isNotBlank() && v != "null" } }
            ?: return null
        if (title.isBlank()) return null

        val mediaType = item.optString("media_type").trim().lowercase()
        val watch = item.optString("watch").trim()
        val isSeries = mediaType == "series" || mediaType == "tv" || watch.startsWith("/series/")
        val poster = listOf("poster", "poster_sm", "poster_url", "poster_path")
            .firstNotNullOfOrNull { imgUrl(item.optString(it), false) }
            ?: imgUrl(item.optString("backdrop_path"), true)
            ?: imgUrl(item.optString("backdrop"), true)
        val yearInt = item.optString("year").trim().take(4).toIntOrNull()?.takeIf { it > 1900 }
        val voteVal = item.optDouble("vote_average", 0.0)
        val scoreObj = if (!voteVal.isNaN() && voteVal > 0.0) Score.from10(voteVal) else null

        return if (isSeries) {
            newTvSeriesSearchResponse(title, "tv::$imdb", TvType.TvSeries, fix = false) {
                this.posterUrl = poster
                this.year = yearInt
                this.score = scoreObj
            }
        } else {
            newMovieSearchResponse(title, "movie::$imdb", TvType.Movie, fix = false) {
                this.posterUrl = poster
                this.year = yearInt
                this.score = scoreObj
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val feed = request.data.ifBlank { "type=movie" }
        val pagesToFetch = if (page <= 1) listOf(1, 2) else listOf(page)
        val fetched = pagesToFetch.amap { p ->
            runCatching {
                val url = "$mainUrl/api/search.php?$feed&page=$p"
                val text = app.get(url, headers = REQ_HEADERS, timeout = 20L).text
                JSONObject(text)
            }.getOrNull()
        }
        val seen = HashSet<String>()
        val cards = mutableListOf<SearchResponse>()
        var maxPages = 1
        for (json in fetched) {
            if (json == null) continue
            maxPages = maxOf(maxPages, json.optInt("pages", 1))
            val arr = json.optJSONArray("items") ?: continue
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val card = toSearchCard(obj) ?: continue
                if (seen.add(card.url)) cards.add(card)
            }
        }
        val lastFetched = if (page <= 1) minOf(2, maxPages) else page
        return newHomePageResponse(
            HomePageList(request.name, cards, request.horizontalImages),
            hasNext = lastFetched < maxPages && cards.isNotEmpty()
        )
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> {
        return search(query, 1).items.take(10)
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val q = query.trim()
        if (q.isBlank()) return newSearchResponseList(emptyList(), false)
        val json = runCatching {
            val url = "$mainUrl/api/search.php?q=${enc(q)}&page=$page"
            JSONObject(app.get(url, headers = REQ_HEADERS, timeout = 20L).text)
        }.getOrNull() ?: return newSearchResponseList(emptyList(), false)

        val arr = json.optJSONArray("items") ?: JSONArray()
        val seen = HashSet<String>()
        val cards = mutableListOf<SearchResponse>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val card = toSearchCard(obj) ?: continue
            if (seen.add(card.url)) cards.add(card)
        }
        val pages = json.optInt("pages", 1)
        return newSearchResponseList(cards, hasNext = page < pages && cards.isNotEmpty())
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

    private fun parsePaPlay(html: String): JSONObject? {
        val idx = html.indexOf("window.__PA_PLAY__")
        if (idx < 0) return null
        val eq = html.indexOf('=', idx)
        if (eq < 0) return null
        val start = html.indexOf('{', eq)
        if (start < 0) return null
        var depth = 0
        var inStr = false
        var esc = false
        for (i in start until html.length) {
            val ch = html[i]
            if (esc) { esc = false; continue }
            if (inStr) {
                if (ch == '\\') esc = true
                else if (ch == '"') inStr = false
                continue
            }
            when (ch) {
                '"' -> inStr = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) {
                        return runCatching { JSONObject(html.substring(start, i + 1)) }.getOrNull()
                    }
                }
            }
        }
        return null
    }

    override suspend fun load(url: String): LoadResponse? {
        val (mediaType, id, _) = parseTargetId(url)
        if (id.isBlank()) return null

        if (mediaType == "tv") {
            val arr = runCatching {
                JSONArray(app.get("$mainUrl/series/${enc(id)}?info=1", headers = REQ_HEADERS, timeout = 25L).text)
            }.getOrNull() ?: return null
            if (arr.length() < 15) return null

            val title = arr.optString(2).ifBlank { "Series" }
            val overview = arr.optString(4)
            val yearInt = arr.optString(6).ifBlank { arr.optString(5) }.take(4).toIntOrNull()?.takeIf { it > 1900 }
            val scoreVal = arr.optDouble(8, 0.0).let { if (it > 0.0) it / 10.0 else 0.0 }
            val tagsList = mutableListOf<String>()
            arr.optJSONArray(9)?.let { gArr ->
                for (i in 0 until gArr.length()) gArr.optString(i).takeIf { it.isNotBlank() }?.let { tagsList.add(it) }
            }
            val poster = imgUrl(arr.optString(12), false)
            val bg = imgUrl(arr.optString(13), true) ?: poster
            val castNames = mutableListOf<String>()
            arr.optJSONArray(14)?.let { cArr ->
                for (i in 0 until minOf(cArr.length(), 16)) {
                    cArr.optString(i).takeIf { it.isNotBlank() }?.let { castNames.add(it) }
                }
            }

            val episodesList = mutableListOf<Episode>()
            val seasonNamesList = mutableListOf<SeasonData>()
            val seasonsArr = arr.optJSONArray(19) ?: JSONArray()
            for (i in 0 until seasonsArr.length()) {
                val sr = seasonsArr.optJSONArray(i) ?: continue
                val sNum = sr.optInt(0, i + 1).let { if (it <= 0) i + 1 else it }
                val sName = sr.optString(1).takeIf { it.isNotBlank() && it != "null" } ?: "Season $sNum"
                seasonNamesList.add(SeasonData(season = sNum, name = sName))

                val epRaw = sr.optJSONArray(7)
                val epCount = sr.optInt(5, 0)
                if (epRaw != null && epRaw.length() > 0) {
                    for (j in 0 until epRaw.length()) {
                        val er = epRaw.optJSONArray(j) ?: continue
                        val eNum = er.optInt(0, j + 1).let { if (it <= 0) j + 1 else it }
                        val epTitle = er.optString(1).takeIf { it.isNotBlank() && it != "null" } ?: "Episode $eNum"
                        val epPlot = er.optString(2).takeIf { it != "null" }.orEmpty()
                        val epStill = imgUrl(er.optString(4), true) ?: bg
                        episodesList.add(
                            buildEpisode("tv::$id::$sNum::$eNum") {
                                this.name = epTitle
                                this.season = sNum
                                this.episode = eNum
                                this.posterUrl = epStill
                                this.description = epPlot
                            }
                        )
                    }
                } else if (epCount > 0) {
                    for (eNum in 1..epCount) {
                        episodesList.add(
                            buildEpisode("tv::$id::$sNum::$eNum") {
                                this.name = "Episode $eNum"
                                this.season = sNum
                                this.episode = eNum
                                this.posterUrl = bg
                            }
                        )
                    }
                }
            }

            return newTvSeriesLoadResponse(title, "tv::$id", TvType.TvSeries, episodesList) {
                this.posterUrl = poster
                this.backgroundPosterUrl = bg
                this.year = yearInt
                this.plot = overview
                this.tags = tagsList
                if (scoreVal > 0.0) this.score = Score.from10(scoreVal)
                if (seasonNamesList.isNotEmpty()) this.seasonNames = seasonNamesList
                if (castNames.isNotEmpty()) addActors(castNames)
            }
        }

        val html = app.get("$mainUrl/watch/${enc(id)}", headers = REQ_HEADERS, timeout = 25L).text
        val pa = parsePaPlay(html) ?: return null
        val mv = pa.optJSONObject("movie") ?: JSONObject()
        val it = pa.optJSONObject("item") ?: JSONObject()
        val title = mv.optString("title").ifBlank { it.optString("title") }.ifBlank { "Movie" }
        val poster = mv.optString("poster_url").ifBlank { it.optString("poster") }.takeIf { it.isNotBlank() }
        val bg = mv.optString("cover_url").ifBlank { it.optString("cover") }.takeIf { it.isNotBlank() } ?: poster
        val yearInt = mv.optString("release_date").ifBlank { it.optString("release_date") }.take(4).toIntOrNull()?.takeIf { y -> y > 1900 }
        val voteVal = it.optDouble("vote_average", 0.0)
        val dur = mv.optInt("runtime_minutes", 0).takeIf { d -> d > 0 } ?: it.optInt("runtime_minutes", 0).takeIf { d -> d > 0 }
        val tagsList = mutableListOf<String>()
        it.optJSONArray("categories")?.let { arr ->
            for (i in 0 until arr.length()) arr.optString(i).takeIf { s -> s.isNotBlank() }?.let { s -> tagsList.add(s) }
        }
        val actorPairs = mutableListOf<Pair<Actor, String?>>()
        it.optJSONArray("cast")?.let { arr ->
            for (i in 0 until minOf(arr.length(), 16)) {
                val obj = arr.optJSONObject(i)
                if (obj != null) {
                    val an = obj.optString("name").trim()
                    if (an.isNotBlank()) {
                        actorPairs.add(Actor(an, imgUrl(obj.optString("profile_path"), false)) to obj.optString("character").takeIf { c -> c.isNotBlank() })
                    }
                } else {
                    val an = arr.optString(i).trim()
                    if (an.isNotBlank()) actorPairs.add(Actor(an, null) to "Cast")
                }
            }
        }

        return newMovieLoadResponse(title, "movie::$id", TvType.Movie, "movie::$id") {
            this.posterUrl = poster
            this.backgroundPosterUrl = bg
            this.year = yearInt
            this.plot = mv.optString("overview").ifBlank { it.optString("overview") }
            this.duration = dur
            if (voteVal > 0.0) this.score = Score.from10(voteVal)
            if (tagsList.isNotEmpty()) this.tags = tagsList
            if (actorPairs.isNotEmpty()) addActors(actorPairs)
        }
    }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim().lowercase()
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            out[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }

    private fun solvePowXor(kObj: JSONObject): JSONArray? {
        val salt = kObj.optString("s")
        val challengeHex = kObj.optString("c")
        val base64Data = kObj.optString("b")
        val maxN = kObj.optInt("m", 200_000).let { if (it > 0) it else 200_000 }
        if (salt.isBlank() || challengeHex.length != 64 || base64Data.isBlank()) return null

        val target = hexToBytes(challengeHex)
        val md = MessageDigest.getInstance("SHA-256")
        val saltBytes = salt.toByteArray(Charsets.UTF_8)
        var found = -1
        for (n in 0..maxN) {
            md.reset()
            md.update(saltBytes)
            md.update(n.toString().toByteArray(Charsets.UTF_8))
            if (md.digest().contentEquals(target)) {
                found = n
                break
            }
        }
        if (found < 0) return null

        md.reset()
        val key = md.digest("$salt:$found:$SEAL_KEY".toByteArray(Charsets.UTF_8))
        val data = Base64.decode(base64Data, Base64.DEFAULT)
        val out = ByteArray(data.size)
        val ctrBuf = ByteArray(4)
        var off = 0
        var ctr = 0
        while (off < data.size) {
            ctrBuf[0] = ((ctr ushr 24) and 0xFF).toByte()
            ctrBuf[1] = ((ctr ushr 16) and 0xFF).toByte()
            ctrBuf[2] = ((ctr ushr 8) and 0xFF).toByte()
            ctrBuf[3] = (ctr and 0xFF).toByte()
            md.reset()
            md.update(key)
            md.update(ctrBuf)
            val block = md.digest()
            val chunk = minOf(32, data.size - off)
            for (i in 0 until chunk) {
                out[off + i] = (data[off + i].toInt() xor block[i].toInt()).toByte()
            }
            off += 32
            ctr++
        }
        return runCatching { JSONArray(String(out, Charsets.UTF_8)) }.getOrNull()
    }

    private fun swapHost(rawUrl: String, newOrigin: String): String {
        val origin = newOrigin.trimEnd('/')
        val idx = rawUrl.indexOf("://")
        if (idx < 0) return rawUrl
        val pathIdx = rawUrl.indexOf('/', idx + 3)
        return if (pathIdx < 0) origin else origin + rawUrl.substring(pathIdx)
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val (mediaType, id, se) = parseTargetId(data)
        if (id.isBlank()) return false
        val watchUrl = if (mediaType == "tv") {
            "$mainUrl/series/${enc(id)}/s-${se.first}/ep-${se.second}"
        } else {
            "$mainUrl/watch/${enc(id)}"
        }
        val html = app.get(watchUrl, headers = REQ_HEADERS, timeout = 25L).text
        val pa = parsePaPlay(html) ?: return false
        val kObj = pa.optJSONObject("k") ?: return false
        val ops = solvePowXor(kObj) ?: return false

        val primaryUrls = mutableListOf<String>()
        val mirrorOrigins = mutableListOf<String>()
        for (i in 0 until ops.length()) {
            val pair = ops.optJSONArray(i) ?: continue
            if (pair.length() < 2) continue
            val p = pair.optJSONArray(0) ?: continue
            if (p.length() == 2 && p.optString(0) == "p" && p.optString(1) == "rv") {
                val rvArr = pair.optJSONArray(1) ?: continue
                for (r in 0 until rvArr.length()) {
                    val o = rvArr.optString(r).trim().trimEnd('/')
                    if (o.startsWith("http") && o !in mirrorOrigins) mirrorOrigins.add(o)
                }
            } else if (p.length() == 4 && p.optString(0) == "p" && p.optString(1) == "streams" && p.optString(3) == "m3u8_url") {
                val u = pair.optString(1).trim()
                if (u.startsWith("http") && u !in primaryUrls) primaryUrls.add(u)
            }
        }
        if (primaryUrls.isEmpty()) return false

        val candidates = mutableListOf<Pair<String, String>>()
        primaryUrls.forEachIndexed { sIdx, baseUrl ->
            val sfx = if (primaryUrls.size > 1) " #${sIdx + 1}" else ""
            candidates.add("Direct$sfx" to baseUrl)
            mirrorOrigins.take(4).forEachIndexed { mIdx, mOrigin ->
                val swapped = swapHost(baseUrl, mOrigin)
                if (swapped != baseUrl) candidates.add("Mirror ${mIdx + 2}$sfx" to swapped)
            }
        }

        val emitted = java.util.concurrent.atomic.AtomicBoolean(false)
        candidates.amap { (srvName, streamUrl) ->
            runCatching {
                val resp = app.get(streamUrl, headers = STREAM_HEADERS, timeout = 12L)
                if (resp.code !in 200..299 || !resp.text.contains("#EXTM3U")) return@runCatching
                val body = resp.text
                var maxHeight = 0
                Regex("""RESOLUTION=\d+x(\d+)""", RegexOption.IGNORE_CASE).findAll(body).forEach { m ->
                    val h = m.groupValues[1].toIntOrNull() ?: 0
                    if (h > maxHeight) maxHeight = h
                }
                val audios = mutableListOf<String>()
                Regex("""#EXT-X-MEDIA:[^\r\n]*TYPE=AUDIO[^\r\n]*NAME="([^"]+)"""", RegexOption.IGNORE_CASE)
                    .findAll(body).forEach { m ->
                        val a = m.groupValues[1].trim()
                        if (a.isNotBlank() && a !in audios) audios.add(a)
                    }
                val label = if (audios.isNotEmpty()) "$srvName (${audios.joinToString("/")})" else srvName
                callback.invoke(
                    newExtractorLink(
                        source = name,
                        name = label,
                        url = streamUrl,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = "$mainUrl/"
                        this.headers = STREAM_HEADERS
                        this.quality = if (maxHeight > 0) maxHeight else Qualities.Unknown.value
                    }
                )
                emitted.set(true)
            }
        }
        return emitted.get()
    }
}
