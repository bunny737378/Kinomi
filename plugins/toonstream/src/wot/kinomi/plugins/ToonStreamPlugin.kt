package wot.kinomi.plugins

import android.content.Context
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

class ToonStreamPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(ToonStreamProvider())
    }
}

class ToonStreamProvider : MainAPI() {
    override var mainUrl = "https://toonstream.us"
    override var name = "ToonStream"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override var lang = "hi"
    override val supportedTypes = setOf(TvType.TvSeries, TvType.Movie)

    private fun buildEpisode(epData: String, init: Episode.() -> Unit): Episode =
        newEpisode(url = epData, initializer = init, fix = false)

    companion object {
        private const val TB_MIRROR = "https://tooniboy.xyz"
        private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
        private val TS_HEADERS = mapOf(
            "User-Agent" to UA,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Referer" to "https://toonstream.us/"
        )
    }

    override val mainPage = mainPageOf(
        mainPage("home", "Recently Added"),
        mainPage("category/hindi", "Hindi Dubbed"),
        mainPage("category/anime", "Anime Series"),
        mainPage("category/cartoon", "Cartoons & Animation"),
        mainPage("category/movies", "Animated Movies"),
        mainPage("category/action", "Action"),
        mainPage("category/adventure", "Adventure"),
        mainPage("category/fantasy", "Fantasy"),
        mainPage("category/comedy", "Comedy"),
        mainPage("category/crunchyroll", "Crunchyroll"),
        mainPage("category/netflix", "Netflix"),
        mainPage("category/tamil", "Tamil Dubbed"),
        mainPage("category/telugu", "Telugu Dubbed"),
        mainPage("category/english", "English"),
    )

    private fun enc(v: String): String = URLEncoder.encode(v, "UTF-8")

    private fun decodeEntities(text: String?): String {
        if (text.isNullOrEmpty()) return ""
        return text
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#039;", "'")
            .replace("&#39;", "'")
            .replace("&#8217;", "'")
            .replace("&#8211;", "-")
            .replace("&nbsp;", " ")
    }

    private fun stripTags(text: String?): String =
        decodeEntities(text.orEmpty().replace(Regex("<[^>]*>"), " ")).replace(Regex("\\s+"), " ").trim()

    private fun absUrl(url: String?, base: String = mainUrl): String {
        val u = url.orEmpty().trim()
        return when {
            u.isBlank() || u.startsWith("data:image", ignoreCase = true) -> ""
            u.startsWith("http://") || u.startsWith("https://") -> u
            u.startsWith("//") -> "https:$u"
            u.startsWith("/") -> "${base.trimEnd('/')}$u"
            else -> "${base.trimEnd('/')}/$u"
        }
    }

    private fun parseArticles(html: String): List<SearchResponse> {
        val items = mutableListOf<SearchResponse>()
        val seen = HashSet<String>()
        val re = Regex("<article[^>]*>[\\s\\S]*?</article>", RegexOption.IGNORE_CASE)
        for (m in re.findAll(html)) {
            val blk = m.value
            val hrefM = Regex("""href="([^"]*/(?:series|movies)/[^"]+)"""", RegexOption.IGNORE_CASE).find(blk) ?: continue
            val path = hrefM.groupValues[1].replace(Regex("^https?://[^/]+", RegexOption.IGNORE_CASE), "").trim()
            if (path.isBlank() || path.startsWith("/category/") || path == "/movies/" || path == "/series/") continue
            if (!seen.add(path)) continue

            val titleM = Regex("""<h[23][^>]*class="[^"]*entry-title[^"]*"[^>]*>([\s\S]*?)</h[23]>""", RegexOption.IGNORE_CASE).find(blk)
            val altM = Regex("""<img[^>]+alt="([^"]+)"""", RegexOption.IGNORE_CASE).find(blk)
            val title = titleM?.let { stripTags(it.groupValues[1]) }
                ?: altM?.let { decodeEntities(it.groupValues[1]).trim() }
                ?: continue
            if (title.isBlank()) continue

            val imgM = Regex("""<img[^>]+(?:data-src|src)="([^"]+)"""", RegexOption.IGNORE_CASE).find(blk)
            val img = absUrl(imgM?.groupValues?.get(1))
            val scoreVal = Regex("""TMDB</span>\s*([0-9.]+)""", RegexOption.IGNORE_CASE)
                .find(blk)?.groupValues?.get(1)?.toDoubleOrNull()?.takeIf { it > 0.0 }
                ?.let { Score.from10(it) }

            val card = if ("/movies/" in path) {
                newMovieSearchResponse(title, path, TvType.Movie, fix = false) {
                    this.posterUrl = img.ifBlank { null }
                    this.score = scoreVal
                }
            } else {
                newTvSeriesSearchResponse(title, path, TvType.TvSeries, fix = false) {
                    this.posterUrl = img.ifBlank { null }
                    this.score = scoreVal
                }
            }
            items.add(card)
        }
        return items
    }

    private suspend fun getHtml(url: String, headers: Map<String, String> = TS_HEADERS): String {
        return runCatching {
            val resp = app.get(url, headers = headers, timeout = 20L)
            if (resp.code in 200..299) resp.text else ""
        }.getOrDefault("")
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val cid = request.data.ifBlank { "home" }
        val p = maxOf(1, page)
        if (cid == "home") {
            if (p > 1) return newHomePageResponse(request.name, emptyList(), false)
            val html = getHtml("$mainUrl/home")
            val items = parseArticles(html)
            return newHomePageResponse(HomePageList(request.name, items, request.horizontalImages), hasNext = false)
        }

        val pagesToFetch = if (p == 1) listOf(1, 2) else listOf(p)
        val bodies = pagesToFetch.amap { pg ->
            pg to getHtml("$mainUrl/$cid?type=all&page=$pg")
        }.sortedBy { it.first }

        val cards = mutableListOf<SearchResponse>()
        val seen = HashSet<String>()
        var hasMore = false
        for ((pg, body) in bodies) {
            if (body.isBlank()) continue
            val items = parseArticles(body)
            for (item in items) {
                if (seen.add(item.url)) cards.add(item)
            }
            hasMore = "page=${pg + 1}" in body && items.isNotEmpty()
        }
        return newHomePageResponse(HomePageList(request.name, cards, request.horizontalImages), hasNext = hasMore && cards.isNotEmpty())
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        val jsonText = runCatching {
            val resp = app.get(
                "$mainUrl/search/all?q=${enc(q)}",
                headers = mapOf("User-Agent" to UA, "Accept" to "application/json", "Referer" to "$mainUrl/home"),
                timeout = 15L
            )
            if (resp.code in 200..299) resp.text else ""
        }.getOrDefault("")
        if (jsonText.isNotBlank()) {
            val arr = runCatching { JSONObject(jsonText).optJSONArray("data") }.getOrNull()
            if (arr != null && arr.length() > 0) {
                val out = mutableListOf<SearchResponse>()
                for (i in 0 until minOf(10, arr.length())) {
                    val item = arr.optJSONObject(i) ?: continue
                    val u = item.optString("url").trim()
                    val t = item.optString("title").trim()
                    if (u.isBlank() || t.isBlank()) continue
                    val isMov = item.optString("type").equals("movie", ignoreCase = true) || "/movies/" in u
                    out.add(
                        if (isMov) newMovieSearchResponse(t, u, TvType.Movie, fix = false)
                        else newTvSeriesSearchResponse(t, u, TvType.TvSeries, fix = false)
                    )
                }
                if (out.isNotEmpty()) return out
            }
        }
        return search(q, 1).items.take(10)
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val q = query.trim()
        if (q.isBlank()) return newSearchResponseList(emptyList(), false)
        val p = maxOf(1, page)
        val url = "$mainUrl/s?q=${enc(q)}" + if (p > 1) "&page=$p" else ""
        val html = getHtml(url)
        if (html.isBlank()) return newSearchResponseList(emptyList(), false)
        val items = parseArticles(html)
        val hasNext = "page=${p + 1}" in html && items.isNotEmpty()
        return newSearchResponseList(items, hasNext = hasNext)
    }

    private fun parseEpisodesFromHtml(html: String, defaultSeason: Int, fallbackBg: String?): List<Episode> {
        val eps = mutableListOf<Episode>()
        val seen = HashSet<String>()
        val re = Regex("<article[^>]*episodes[^>]*>[\\s\\S]*?</article>", RegexOption.IGNORE_CASE)
        for (m in re.findAll(html)) {
            val blk = m.value
            val hrefM = Regex("""href="([^"]*/episode/[^"]+)"""", RegexOption.IGNORE_CASE).find(blk) ?: continue
            val epPath = hrefM.groupValues[1].replace(Regex("^https?://[^/]+", RegexOption.IGNORE_CASE), "").trim()
            if (epPath.isBlank() || !seen.add(epPath)) continue

            val numM = Regex("(\\d+)x(\\d+)", RegexOption.IGNORE_CASE).find(epPath)
            val sNo = numM?.groupValues?.get(1)?.toIntOrNull() ?: defaultSeason
            val epNo = numM?.groupValues?.get(2)?.toIntOrNull() ?: (eps.size + 1)
            val imgM = Regex("""<img[^>]+(?:data-src|src)="([^"]+)"""", RegexOption.IGNORE_CASE).find(blk)
            val epImg = absUrl(imgM?.groupValues?.get(1)).ifBlank { fallbackBg.orEmpty() }
            val titleM = Regex("""<h[23][^>]*class="[^"]*entry-title[^"]*"[^>]*>([\s\S]*?)</h[23]>""", RegexOption.IGNORE_CASE).find(blk)
            val epTitle = titleM?.let { stripTags(it.groupValues[1]) }?.takeIf { it.isNotBlank() } ?: "Episode $epNo"

            eps.add(
                buildEpisode(epPath) {
                    this.name = epTitle
                    this.season = sNo
                    this.episode = epNo
                    this.posterUrl = epImg.ifBlank { null }
                }
            )
        }
        if (eps.isEmpty()) {
            val lr = Regex("""href="([^"]*/episode/[^"]+)"""", RegexOption.IGNORE_CASE)
            for (lm in lr.findAll(html)) {
                val epPath = lm.groupValues[1].replace(Regex("^https?://[^/]+", RegexOption.IGNORE_CASE), "").trim()
                if (epPath.isBlank() || !seen.add(epPath)) continue
                val numM = Regex("(\\d+)x(\\d+)", RegexOption.IGNORE_CASE).find(epPath)
                val sNo = numM?.groupValues?.get(1)?.toIntOrNull() ?: defaultSeason
                val epNo = numM?.groupValues?.get(2)?.toIntOrNull() ?: (eps.size + 1)
                eps.add(
                    buildEpisode(epPath) {
                        this.name = "Episode $epNo"
                        this.season = sNo
                        this.episode = epNo
                        this.posterUrl = fallbackBg
                    }
                )
            }
        }
        return eps.sortedBy { it.episode ?: Int.MAX_VALUE }
    }

    override suspend fun load(url: String): LoadResponse? {
        var path = url.trim().removePrefix(mainUrl).removePrefix(TB_MIRROR)
        if (!path.startsWith("/") && !path.startsWith("http")) path = "/$path"
        if (path.isBlank()) return null

        val html = getHtml(absUrl(path)).ifBlank { getHtml(absUrl(path, TB_MIRROR)) }
        if (html.isBlank()) return null

        val title = (Regex("""<h1[^>]*class="[^"]*entry-title[^"]*"[^>]*>([\s\S]*?)</h1>""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)
            ?: Regex("""<meta[^>]+property="og:title"[^>]+content="([^"]+)"""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1))
            ?.let { stripTags(it).replace(Regex("\\s*-\\s*ToonStream.*$", RegexOption.IGNORE_CASE), "").replace(Regex("\\s*Series\\s*$", RegexOption.IGNORE_CASE), "").trim() }
            ?: path

        val poster = absUrl(
            Regex("""<div[^>]*class="[^"]*post-thumbnail[^"]*"[^>]*>[\s\S]{0,300}<img[^>]+src="([^"]+)"""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)
                ?: Regex("""<meta[^>]+property="og:image"[^>]+content="([^"]+)"""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)
        ).ifBlank { null }

        val bg = absUrl(
            Regex("""<img[^>]+class="[^"]*TPostBg[^"]*"[^>]+src="([^"]+)"""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)
                ?: Regex("""https://image\.tmdb\.org/t/p/w1280/[^"'\s<>]+""", RegexOption.IGNORE_CASE).find(html)?.value
        ).ifBlank { poster }

        val plot = (Regex("""<div[^>]*class="[^"]*description[^"]*"[^>]*>([\s\S]*?)</div>""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)
            ?: Regex("""<meta[^>]+name="description"[^>]+content="([^"]+)"""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1))
            ?.let { stripTags(it) }.orEmpty()

        val scoreVal = Regex("""TMDB</span>\s*([0-9.]+)""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1)?.toDoubleOrNull()?.takeIf { it > 0.0 }
            ?.let { Score.from10(it) }

        val yearVal = (Regex("""<span[^>]*class="[^"]*year[^"]*"[^>]*>(\d{4})</span>""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)
            ?: Regex("""\b(19\d{2}|20[0-3]\d)\b""").find(html)?.groupValues?.get(1))
            ?.toIntOrNull()

        val tags = mutableListOf<String>()
        Regex("""<a[^>]+href="[^"]*/category/[^"]+"[^>]*>([^<]+)</a>""", RegexOption.IGNORE_CASE).findAll(html).forEach { gm ->
            val gt = stripTags(gm.groupValues[1])
            if (gt.isNotBlank() && gt.length < 30 && gt !in tags && tags.size < 12) tags.add(gt)
        }

        val recs = parseArticles(html).filter { it.url != path }.take(14)
        val isMovie = "/movies/" in path

        if (isMovie) {
            return newMovieLoadResponse(title, path, TvType.Movie, path) {
                this.posterUrl = poster
                this.backgroundPosterUrl = bg
                this.year = yearVal
                this.plot = plot
                this.score = scoreVal
                if (tags.isNotEmpty()) this.tags = tags
                if (recs.isNotEmpty()) this.recommendations = recs
            }
        }

        // Parse ALL seasons and fetch seasons 1..N concurrently via amap (no artificial cap)
        val seasonTabs = linkedMapOf<Int, String>()
        Regex("""data-season="(\d+)"[^>]*data-url="([^"]+)"""", RegexOption.IGNORE_CASE).findAll(html).forEach { sm ->
            val sNo = sm.groupValues[1].toIntOrNull() ?: return@forEach
            val sUrl = sm.groupValues[2].trim()
            if (sNo > 0 && sUrl.isNotBlank() && sNo !in seasonTabs) {
                seasonTabs[sNo] = sUrl
            }
        }

        val initialEps = parseEpisodesFromHtml(html, seasonTabs.keys.firstOrNull() ?: 1, bg)
        val allEpisodes = mutableListOf<Episode>()
        val initialSeasonNo = initialEps.firstOrNull()?.season ?: (seasonTabs.keys.firstOrNull() ?: 1)

        if (seasonTabs.size <= 1) {
            allEpisodes.addAll(initialEps)
        } else {
            // Keep episodes already present on current page if matching, and fetch all other season pages concurrently
            val seenSeasonEp = HashSet<Pair<Int, Int>>()
            if (initialEps.isNotEmpty()) {
                initialEps.forEach { ep ->
                    if (seenSeasonEp.add((ep.season ?: initialSeasonNo) to (ep.episode ?: 0))) {
                        allEpisodes.add(ep)
                    }
                }
            }
            val otherSeasons = seasonTabs.entries.filter { (sNo, _) ->
                !(initialEps.isNotEmpty() && sNo == initialSeasonNo)
            }
            val fetchedSeasons = otherSeasons.amap { (sNo, sUrl) ->
                val full = absUrl(sUrl)
                val sHtml = getHtml(full).ifBlank { getHtml(absUrl(sUrl, TB_MIRROR)) }
                sNo to parseEpisodesFromHtml(sHtml, sNo, bg)
            }
            for ((sNo, eps) in fetchedSeasons.sortedBy { it.first }) {
                eps.forEach { ep ->
                    if (seenSeasonEp.add((ep.season ?: sNo) to (ep.episode ?: 0))) {
                        allEpisodes.add(ep)
                    }
                }
            }
        }

        val finalEpisodes = allEpisodes.sortedWith(compareBy<Episode> { it.season ?: 1 }.thenBy { it.episode ?: Int.MAX_VALUE })
        val seasonNamesList = (if (seasonTabs.isNotEmpty()) seasonTabs.keys.sorted() else finalEpisodes.mapNotNull { it.season }.distinct().sorted())
            .ifEmpty { listOf(1) }
            .map { sNo -> SeasonData(season = sNo, name = "Season $sNo") }

        return newTvSeriesLoadResponse(title, path, TvType.TvSeries, finalEpisodes) {
            this.posterUrl = poster
            this.backgroundPosterUrl = bg
            this.year = yearVal
            this.plot = plot
            this.score = scoreVal
            if (tags.isNotEmpty()) this.tags = tags
            if (recs.isNotEmpty()) this.recommendations = recs
            this.seasonNames = seasonNamesList
        }
    }

    private suspend fun verifyM3u8(url: String, headers: Map<String, String>): Int? {
        val resp = runCatching { app.get(url, headers = headers, timeout = 12L) }.getOrNull()
        val code = resp?.code ?: 0
        if (code == 400 || code == 403 || code == 404 || code == 410 || code >= 500) return null
        val body = resp?.text.orEmpty()
        if (code in 200..299 && body.isNotBlank() && "#EXTM3U" !in body) return null
        val maxH = Regex("RESOLUTION=\\d+x(\\d+)", RegexOption.IGNORE_CASE)
            .findAll(body).mapNotNull { it.groupValues[1].toIntOrNull() }.maxOrNull()
        return maxH ?: Qualities.Unknown.value
    }

    private fun extractOrigin(url: String, fallback: String): String =
        Regex("^(https?://[^/]+)", RegexOption.IGNORE_CASE).find(url)?.groupValues?.get(1) ?: fallback

    private fun labelForHost(url: String): String {
        val lower = url.lowercase()
        return when {
            "rubystm." in lower || "streamruby." in lower -> "Ruby"
            "vidara." in lower -> "Vidara"
            "ravok." in lower -> "Ravok"
            "vidmoly." in lower -> "Vidmoly"
            "filesforever." in lower || "gdmirrorbot." in lower -> "GDMirror"
            "streamhg." in lower || "hanerix." in lower || "wishfast." in lower || "streamwish." in lower || "hglink." in lower -> "StreamHG"
            "earnvids." in lower || "morencius." in lower || "vidhide." in lower -> "EarnVids"
            "lulustream." in lower || "luplaylu." in lower -> "LuluStream"
            "bysetayico." in lower || "filemoon." in lower -> "Filemoon"
            "voe.sx" in lower -> "VOE"
            "abyssplayer." in lower || "abysscdn." in lower -> "Abyss"
            "upns." in lower || "cloudy." in lower -> "Upns"
            "turbonewvid." in lower -> "TurboVid"
            else -> runCatching {
                val host = java.net.URI(url).host.orEmpty().removePrefix("www.")
                host.substringBefore(".").replaceFirstChar { it.uppercase() }.ifBlank { "Server" }
            }.getOrDefault("Server")
        }
    }

    private data class ResolvedMedia(
        val label: String,
        val url: String,
        val type: ExtractorLinkType,
        val headers: Map<String, String>,
        val referer: String,
        val quality: Int,
        val subs: List<Pair<String, String>> = emptyList()
    )

    private suspend fun resolveFileSunnySubs(embedUrl: String): List<Pair<String, String>> {
        val code = Regex("filesunny[^/]*/([a-zA-Z0-9_-]+)", RegexOption.IGNORE_CASE).find(embedUrl)?.groupValues?.get(1)
            ?: return emptyList()
        val origin = extractOrigin(embedUrl, "https://filesunny-play.com")
        val jsonText = runCatching {
            val resp = app.get(
                "$origin/api/stream?s=${enc(code)}",
                headers = mapOf("User-Agent" to UA, "Referer" to embedUrl, "Accept" to "application/json"),
                timeout = 12L
            )
            if (resp.code in 200..299) resp.text else ""
        }.getOrDefault("")
        if (jsonText.isBlank()) return emptyList()
        val out = mutableListOf<Pair<String, String>>()
        runCatching {
            val arr = JSONObject(jsonText).optJSONObject("data")?.optJSONArray("subtitles") ?: return out
            for (i in 0 until arr.length()) {
                val tr = arr.optJSONObject(i) ?: continue
                val u = tr.optString("url").trim()
                if (u.isBlank()) continue
                val lbl = tr.optString("label").ifBlank { tr.optString("lang").ifBlank { "Subtitle" } }.trim()
                out.add(lbl to u)
            }
        }
        return out
    }

    private suspend fun resolveSingleEmbed(embedUrl: String): List<ResolvedMedia> {
        val lower = embedUrl.lowercase()
        val results = mutableListOf<ResolvedMedia>()

        // 1. RubyStm / StreamRuby
        if ("rubystm." in lower || "streamruby." in lower) {
            val code = Regex("/e/([a-zA-Z0-9]+)").find(embedUrl)?.groupValues?.get(1) ?: return emptyList()
            val origin = extractOrigin(embedUrl, "https://rubystm.com")
            val body = runCatching {
                app.post(
                    "$origin/dl",
                    headers = mapOf("User-Agent" to UA, "Origin" to origin, "Referer" to embedUrl),
                    data = mapOf("op" to "embed", "file_code" to code, "auto" to "1", "referer" to "$TB_MIRROR/"),
                    timeout = 15L
                ).text
            }.getOrDefault("")
            val m3u8 = Regex("""https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""", RegexOption.IGNORE_CASE).find(body.replace("\\/", "/"))?.value
            if (!m3u8.isNullOrBlank()) {
                val hdrs = mapOf("User-Agent" to UA, "Origin" to origin, "Referer" to "$origin/")
                val q = verifyM3u8(m3u8, hdrs)
                if (q != null) {
                    results.add(ResolvedMedia("Ruby", m3u8, ExtractorLinkType.M3U8, hdrs, "$origin/", q))
                    return results
                }
            }
        }

        // 2. Vidara
        if ("vidara." in lower) {
            val code = Regex("/e/([a-zA-Z0-9]+)").find(embedUrl)?.groupValues?.get(1)
            if (!code.isNullOrBlank()) {
                val origin = extractOrigin(embedUrl, "https://vidara.to")
                val jsonText = runCatching {
                    val resp = app.post(
                        "$origin/api/stream",
                        headers = mapOf("User-Agent" to UA, "Origin" to origin, "Referer" to embedUrl, "Accept" to "application/json"),
                        json = mapOf("filecode" to code, "device" to "desktop"),
                        timeout = 15L
                    )
                    if (resp.code in 200..299) resp.text else ""
                }.getOrDefault("")
                if (jsonText.isNotBlank()) {
                    val obj = runCatching { JSONObject(jsonText) }.getOrNull()
                    val streamUrl = obj?.optString("streaming_url")?.ifBlank { obj.optString("url") }?.ifBlank { obj.optString("file") }?.trim().orEmpty()
                    if (streamUrl.isNotBlank()) {
                        val hdrs = mapOf("User-Agent" to UA, "Origin" to origin, "Referer" to "$origin/")
                        val q = verifyM3u8(streamUrl, hdrs)
                        if (q != null) {
                            val subs = mutableListOf<Pair<String, String>>()
                            obj?.optJSONArray("subtitles")?.let { sArr ->
                                for (i in 0 until sArr.length()) {
                                    val tr = sArr.optJSONObject(i) ?: continue
                                    val fp = tr.optString("file_path").ifBlank { tr.optString("url") }.trim()
                                    val lbl = tr.optString("language").ifBlank { "English" }.trim()
                                    if (fp.isNotBlank()) subs.add(lbl to fp)
                                }
                            }
                            results.add(ResolvedMedia("Vidara", streamUrl, ExtractorLinkType.M3U8, hdrs, "$origin/", q, subs))
                            return results
                        }
                    }
                }
            }
        }

        // 3. Ravok
        if ("ravok." in lower) {
            val hash = Regex("/video/([a-fA-F0-9]+)").find(embedUrl)?.groupValues?.get(1)
            if (!hash.isNullOrBlank()) {
                val origin = extractOrigin(embedUrl, "https://ravok.buzz")
                val jsonText = runCatching {
                    val resp = app.post(
                        "$origin/player/index.php?data=${enc(hash)}&do=getVideo",
                        headers = mapOf(
                            "User-Agent" to UA,
                            "Origin" to origin,
                            "Referer" to embedUrl,
                            "X-Requested-With" to "XMLHttpRequest"
                        ),
                        data = mapOf("hash" to hash, "r" to "$TB_MIRROR/"),
                        timeout = 15L
                    )
                    if (resp.code in 200..299) resp.text else ""
                }.getOrDefault("")
                val obj = runCatching { JSONObject(jsonText) }.getOrNull()
                val streamUrl = obj?.optString("securedLink")?.ifBlank { obj.optString("videoSource") }
                    ?.replace("\\/", "/")?.trim().orEmpty()
                if (streamUrl.isNotBlank()) {
                    val hdrs = mapOf("User-Agent" to UA, "Origin" to origin, "Referer" to "$origin/")
                    val q = verifyM3u8(streamUrl, hdrs)
                    if (q != null) {
                        results.add(ResolvedMedia("Ravok", streamUrl, ExtractorLinkType.M3U8, hdrs, "$origin/", q))
                        return results
                    }
                }
            }
        }

        // 4. Vidmoly direct regex
        if ("vidmoly." in lower) {
            val html = runCatching {
                app.get(embedUrl, headers = mapOf("User-Agent" to UA, "Referer" to "$TB_MIRROR/"), timeout = 15L).text
            }.getOrDefault("")
            val m3u8 = Regex("""sources\s*:\s*\[\s*\{\s*file\s*:\s*['"]([^'"]+\.m3u8[^'"]*)['"]""", RegexOption.IGNORE_CASE)
                .find(html.replace("\\/", "/"))?.groupValues?.get(1)
            if (!m3u8.isNullOrBlank()) {
                val origin = extractOrigin(embedUrl, "https://vidmoly.net")
                val hdrs = mapOf("User-Agent" to UA, "Origin" to origin, "Referer" to "$origin/")
                val q = verifyM3u8(m3u8, hdrs)
                if (q != null) {
                    results.add(ResolvedMedia("Vidmoly", m3u8, ExtractorLinkType.M3U8, hdrs, "$origin/", q))
                    return results
                }
            }
        }

        // 5. Generic packed / direct script scrape (StreamHG, EarnVids, LuluStream, Filemoon, VOE, etc.)
        val label = labelForHost(embedUrl)
        val origin = extractOrigin(embedUrl, TB_MIRROR)
        val embedHtml = runCatching {
            val resp = app.get(embedUrl, headers = mapOf("User-Agent" to UA, "Referer" to "$TB_MIRROR/"), timeout = 15L)
            if (resp.code in 200..299) resp.text else ""
        }.getOrDefault("")
        if (embedHtml.isNotBlank()) {
            val unpacked = runCatching { getAndUnpack(embedHtml) }.getOrDefault("")
            val pool = (if (unpacked.isNotBlank()) "$unpacked\n$embedHtml" else embedHtml).replace("\\/", "/")
            val m3u8 = Regex("""https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""", RegexOption.IGNORE_CASE).find(pool)?.value
            if (!m3u8.isNullOrBlank()) {
                val hdrs = mapOf("User-Agent" to UA, "Origin" to origin, "Referer" to "$origin/")
                val q = verifyM3u8(m3u8, hdrs)
                if (q != null) {
                    results.add(ResolvedMedia(label, m3u8, ExtractorLinkType.M3U8, hdrs, "$origin/", q))
                    return results
                }
            }
        }

        // 6. CloudStream built-in extractors (GDMirrorbot/filesforever, LuluStream, Vidara, Filemoon/ByseSX, StreamWish, VidHidePro, Voe, Vidmoly)
        val builtInLinks = mutableListOf<ExtractorLink>()
        val builtInSubs = mutableListOf<Pair<String, String>>()
        runCatching {
            loadExtractor(
                embedUrl,
                "$TB_MIRROR/",
                subtitleCallback = { s -> builtInSubs.add(s.lang to s.url) },
                callback = { l -> builtInLinks.add(l) }
            )
        }
        for (l in builtInLinks) {
            val isHls = l.type == ExtractorLinkType.M3U8 || ".m3u8" in l.url.lowercase()
            val hdrs = l.headers.ifEmpty { mapOf("User-Agent" to UA, "Referer" to "$origin/") }
            if (isHls) {
                val q = verifyM3u8(l.url, hdrs) ?: continue
                results.add(ResolvedMedia(l.name.ifBlank { label }, l.url, ExtractorLinkType.M3U8, hdrs, l.referer.ifBlank { "$origin/" }, maxOf(q, l.quality), builtInSubs))
            } else {
                results.add(ResolvedMedia(l.name.ifBlank { label }, l.url, l.type, hdrs, l.referer.ifBlank { "$origin/" }, l.quality, builtInSubs))
            }
        }
        return results
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean = coroutineScope {
        var path = data.trim().removePrefix(mainUrl).removePrefix(TB_MIRROR)
        if (!path.startsWith("/") && !path.startsWith("http")) path = "/$path"
        if (path.isBlank()) return@coroutineScope false

        val cleanPath = path.replace(Regex("^https?://[^/]+", RegexOption.IGNORE_CASE), "")
        val html = getHtml("$TB_MIRROR$cleanPath", mapOf("User-Agent" to UA, "Referer" to "$mainUrl/"))
            .ifBlank { getHtml("$mainUrl$cleanPath") }
        if (html.isBlank()) return@coroutineScope false

        val embedUrls = linkedSetOf<String>()
        Regex("""<iframe[^>]+(?:src|data-src)="([^"]+)"""", RegexOption.IGNORE_CASE).findAll(html).forEach { m ->
            val u = absUrl(decodeEntities(m.groupValues[1]), TB_MIRROR)
            if (u.isNotBlank() && "youtube.com" !in u.lowercase() && "youtu.be" !in u.lowercase()) {
                embedUrls.add(u)
            }
        }
        if (embedUrls.isEmpty()) return@coroutineScope false

        val sunnyUrls = embedUrls.filter { "filesunny" in it.lowercase() }
        val videoEmbeds = embedUrls.filterNot { "filesunny" in it.lowercase() }

        val sunnyDeferred = async {
            sunnyUrls.amap { resolveFileSunnySubs(it) }.flatten()
        }

        val resolvedAll = videoEmbeds.amap { eu ->
            runCatching { resolveSingleEmbed(eu) }.getOrDefault(emptyList())
        }.flatten()

        val sharedSubs = sunnyDeferred.await()
        if (resolvedAll.isEmpty()) return@coroutineScope false

        val emitMutex = Mutex()
        val seenStreamUrls = HashSet<String>()
        var foundAny = false

        for (media in resolvedAll) {
            if (!seenStreamUrls.add(media.url)) continue
            val allSubs = (sharedSubs + media.subs).distinctBy { it.second }
            val cleanName = media.label.replace(Regex("^ToonStream\\s*", RegexOption.IGNORE_CASE), "").trim()
                .ifBlank { "Server" }
            emitMutex.withLock {
                for ((slbl, su) in allSubs) {
                    subtitleCallback.invoke(newSubtitleFile(slbl, su))
                }
                callback.invoke(
                    newExtractorLink(name, cleanName, media.url, media.type) {
                        this.referer = media.referer
                        this.headers = media.headers
                        this.quality = media.quality
                    }
                )
                foundAny = true
            }
        }
        foundAny
    }
}
