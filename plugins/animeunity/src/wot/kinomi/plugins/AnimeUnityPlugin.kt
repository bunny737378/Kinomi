package wot.kinomi.plugins

import android.content.Context
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

class AnimeUnityPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(AnimeUnityProvider())
    }
}

class AnimeUnityProvider : MainAPI() {
    override var mainUrl = "https://animeunity.cv"
    override var name = "AnimeUnity"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override var lang = "it"
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    private fun buildEpisode(epData: String, init: Episode.() -> Unit): Episode =
        newEpisode(url = epData, initializer = init, fix = false)

    companion object {
        private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
        private val HTML_HEADERS = mapOf(
            "User-Agent" to UA,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Referer" to "https://animeunity.cv/"
        )
        private val API_HEADERS = mapOf(
            "User-Agent" to UA,
            "Accept" to "application/json, text/plain, */*",
            "Referer" to "https://animeunity.cv/",
            "X-Requested-With" to "XMLHttpRequest"
        )
    }

    override val mainPage = mainPageOf(
        mainPage("home", "Latest Episodes"),
        mainPage("latest", "Latest Additions"),
        mainPage("topday", "Top Anime Today"),
        mainPage("ongoing", "Currently Airing"),
        mainPage("movies", "Anime Movies"),
        mainPage("tv", "TV Series"),
        mainPage("upcoming", "Coming Soon"),
    )

    private fun enc(v: String): String = URLEncoder.encode(v, "UTF-8")

    private fun decodeEntities(text: String?): String {
        if (text.isNullOrEmpty()) return ""
        var out = text
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#039;", "'")
            .replace("&#39;", "'")
            .replace("&#x27;", "'")
            .replace("&apos;", "'")
            .replace("&#8217;", "'")
            .replace("&#8211;", "-")
            .replace("&nbsp;", " ")
        out = Regex("&#(\\d+);").replace(out) { m ->
            m.groupValues[1].toIntOrNull()?.toChar()?.toString() ?: m.value
        }
        out = Regex("&#x([0-9a-fA-F]+);", RegexOption.IGNORE_CASE).replace(out) { m ->
            m.groupValues[1].toIntOrNull(16)?.toChar()?.toString() ?: m.value
        }
        return out
    }

    private fun stripTags(text: String?): String =
        decodeEntities(text.orEmpty().replace(Regex("<[^>]*>"), " ")).replace(Regex("\\s+"), " ").trim()

    private fun absUrl(url: String?): String {
        val u = url.orEmpty().trim()
        return when {
            u.isBlank() || u.startsWith("data:image", ignoreCase = true) -> ""
            u.startsWith("http://") || u.startsWith("https://") -> u
            u.startsWith("//") -> "https:$u"
            u.startsWith("/") -> "$mainUrl$u"
            else -> "$mainUrl/$u"
        }
    }

    private fun parseScore10(raw: String?): Score? {
        val n = raw?.trim()?.replace(",", ".")?.toDoubleOrNull() ?: return null
        if (n.isNaN() || n <= 0.0) return null
        return Score.from10(if (n in 10.01..100.0) n / 10.0 else n)
    }

    private fun isBadCardTitle(text: String): Boolean {
        val t = text.replace(Regex("\\s+"), " ").trim()
        if (t.isBlank() || t.length > 90) return true
        if (Regex("^[\\d\\s.,%:\\-]+$").matches(t)) return true
        if (Regex("^(ep\\.?|episode)\\s*\\d+$", RegexOption.IGNORE_CASE).matches(t)) return true
        if (Regex("^(sub|dub|ita|jpn|tv|film|movie|ona|ova|special|cm|pv)$", RegexOption.IGNORE_CASE).matches(t)) return true
        if (Regex("^(19|20)\\d{2}$").matches(t)) return true
        return false
    }

    private fun parseCards(html: String): List<SearchResponse> {
        data class Acc(
            val path: String,
            var title: String = "",
            var img: String = "",
            var isMovie: Boolean = false,
            var year: Int? = null,
            var score: Score? = null,
            var hasSub: Boolean = false,
            var hasDub: Boolean = false
        )
        val map = linkedMapOf<String, Acc>()
        val re = Regex("""<a\b[^>]*href="([^"]*?/anime/(\d+-[a-z0-9-]+)(?:/\d+)?)"[^>]*>([\s\S]*?)</a>""", RegexOption.IGNORE_CASE)
        for (m in re.findAll(html)) {
            val path = "/anime/${m.groupValues[2]}"
            val inner = m.groupValues[3]
            val imgM = Regex("""<img\b[^>]*?(?:data-src|src)="([^"]+)"""", RegexOption.IGNORE_CASE).find(inner)
            val altM = Regex("""<img\b[^>]*?\balt="([^"]*)"""", RegexOption.IGNORE_CASE).find(inner)
            val text = stripTags(inner)
            val altTitle = altM?.let { decodeEntities(it.groupValues[1]).replace(Regex("\\s+"), " ").trim() }.orEmpty()

            val acc = map[path] ?: run {
                if (imgM == null && isBadCardTitle(altTitle) && isBadCardTitle(text)) continue
                Acc(path).also { map[path] = it }
            }
            if (imgM != null && acc.img.isBlank()) {
                val u = absUrl(decodeEntities(imgM.groupValues[1]))
                if (u.isNotBlank()) acc.img = u
            }
            if (altTitle.isNotBlank() && !isBadCardTitle(altTitle)) acc.title = altTitle
            if (acc.title.isBlank() && !isBadCardTitle(text)) acc.title = text

            if (text.length < 200) {
                if (acc.year == null) {
                    acc.year = Regex("\\b((?:19|20)\\d{2})\\b").find(text)?.groupValues?.get(1)?.toIntOrNull()
                }
                if (acc.score == null) {
                    val sm = Regex("\\b(\\d{1,2})[.,](\\d{2})\\b").find(text)
                    acc.score = if (sm != null) {
                        parseScore10("${sm.groupValues[1]}.${sm.groupValues[2]}")
                    } else {
                        Regex("\\b(\\d{1,3})\\s*%").find(text)?.groupValues?.get(1)?.let { parseScore10(it) }
                    }
                }
            }
            if (text.length < 120) {
                if (Regex("\\b(film|movie)\\b", RegexOption.IGNORE_CASE).containsMatchIn(text)) acc.isMovie = true
                if (Regex("\\bsub\\b", RegexOption.IGNORE_CASE).containsMatchIn(text)) acc.hasSub = true
                if (Regex("\\bdub\\b", RegexOption.IGNORE_CASE).containsMatchIn(text)) acc.hasDub = true
            }
        }
        return map.values.filter { it.title.isNotBlank() }.map { acc ->
            newAnimeSearchResponse(acc.title, acc.path, if (acc.isMovie) TvType.AnimeMovie else TvType.Anime, fix = false) {
                this.posterUrl = acc.img.ifBlank { null }
                this.year = acc.year
                this.score = acc.score
                if (acc.hasSub || acc.hasDub) addDubStatus(dubExist = acc.hasDub, subExist = acc.hasSub)
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val cid = request.data.ifBlank { "home" }
        val p = maxOf(1, page)
        if (cid == "home" && p > 1) return newHomePageResponse(request.name, emptyList(), false)

        val baseRoute = when (cid) {
            "latest" -> "$mainUrl/archive?sort_by=latest"
            "topday" -> "$mainUrl/top-anime?period=day"
            "ongoing" -> "$mainUrl/archive?status=ongoing"
            "movies" -> "$mainUrl/archive?type=movie"
            "tv" -> "$mainUrl/archive?type=tv"
            "upcoming" -> "$mainUrl/archive?status=upcoming"
            else -> "$mainUrl/"
        }
        val url = if (cid != "home" && p > 1) {
            baseRoute + (if ('?' in baseRoute) "&" else "?") + "page=$p"
        } else {
            baseRoute
        }
        val html = runCatching {
            val resp = app.get(url, headers = HTML_HEADERS, timeout = 20L)
            if (resp.code in 200..299) resp.text else ""
        }.getOrDefault("")
        if (html.isBlank()) return newHomePageResponse(request.name, emptyList(), false)

        var cards = parseCards(html)
        if (cid == "home") cards = cards.take(30)
        val hasNext = cid != "home" && cards.isNotEmpty() && "page=${p + 1}" in html
        return newHomePageResponse(HomePageList(request.name, cards, request.horizontalImages), hasNext = hasNext)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> =
        search(query, 1).items.take(8)

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val q = query.trim()
        if (q.isBlank() || page > 1) return newSearchResponseList(emptyList(), false)
        val jsonText = runCatching {
            val resp = app.get("$mainUrl/api/search?q=${enc(q)}", headers = API_HEADERS, timeout = 20L)
            if (resp.code in 200..299) resp.text else ""
        }.getOrDefault("")
        if (jsonText.isBlank()) return newSearchResponseList(emptyList(), false)

        val arr = runCatching { JSONObject(jsonText).optJSONArray("data") }.getOrNull()
            ?: return newSearchResponseList(emptyList(), false)
        val cards = mutableListOf<SearchResponse>()
        for (i in 0 until arr.length()) {
            val node = arr.optJSONObject(i) ?: continue
            val id = node.optInt("id", 0)
            val slug = node.optString("slug").trim()
            if (id <= 0 || slug.isBlank()) continue
            val title = listOf("title", "title_it", "title_ja")
                .firstNotNullOfOrNull { node.optString(it).trim().takeIf { v -> v.isNotBlank() && v != "null" } }
                ?: slug
            val poster = node.optJSONObject("images")?.optString("poster")?.trim().orEmpty()
            var hasSub = false
            var hasDub = false
            var subCnt = 0
            var dubCnt = 0
            node.optJSONArray("variants")?.let { vArr ->
                for (vi in 0 until vArr.length()) {
                    val v = vArr.optJSONObject(vi) ?: continue
                    val l = v.optString("language").lowercase()
                    val c = v.optInt("episodes_count", 0)
                    if (l == "ita") { hasDub = true; dubCnt = maxOf(dubCnt, c) }
                    if (l == "jpn") { hasSub = true; subCnt = maxOf(subCnt, c) }
                }
            }
            val tvType = if (node.optString("type").equals("movie", ignoreCase = true)) TvType.AnimeMovie else TvType.Anime
            cards.add(
                newAnimeSearchResponse(title, "/anime/$id-$slug", tvType, fix = false) {
                    this.posterUrl = poster.ifBlank { null }
                    this.year = node.optInt("year", 0).takeIf { it > 1900 }
                    this.score = parseScore10(node.optString("score"))
                    if (hasSub || hasDub) {
                        addDubStatus(
                            dubExist = hasDub,
                            subExist = hasSub,
                            dubEpisodes = dubCnt.takeIf { it > 0 },
                            subEpisodes = subCnt.takeIf { it > 0 }
                        )
                    }
                }
            )
        }
        return newSearchResponseList(cards, hasNext = false)
    }

    private fun isAnimeLike(obj: JSONObject): Boolean {
        val hasTitle = listOf("title", "title_it", "title_ja").any { obj.optString(it).isNotBlank() }
        return hasTitle && (obj.has("images") || obj.has("slug") || obj.has("genres") || obj.has("synopsis") || obj.has("description") || obj.has("year"))
    }

    private fun findAnimeInDataPage(html: String): JSONObject? {
        val m = Regex("""data-page="([^"]+)"""").find(html) ?: Regex("""data-page='([^']+)'""").find(html) ?: return null
        val page = runCatching { JSONObject(decodeEntities(m.groupValues[1])) }.getOrNull() ?: return null
        val props = page.optJSONObject("props") ?: page
        listOf(
            props.optJSONObject("anime"),
            props.optJSONObject("animeData"),
            props.optJSONObject("anime_data"),
            props.optJSONObject("series"),
            props.optJSONObject("data")?.optJSONObject("anime")
        ).forEach { cand -> if (cand != null && isAnimeLike(cand)) return cand }

        val queue = ArrayDeque<JSONObject>()
        queue.addLast(props)
        var guard = 0
        while (queue.isNotEmpty() && guard < 80) {
            guard++
            val cur = queue.removeFirst()
            if (isAnimeLike(cur)) return cur
            val keys = cur.keys()
            while (keys.hasNext()) {
                val child = cur.optJSONObject(keys.next())
                if (child != null) queue.addLast(child)
            }
        }
        return null
    }

    private suspend fun fetchAllEpisodes(localId: String): List<JSONObject> {
        val firstJson = runCatching {
            val resp = app.get("$mainUrl/api/anime/${enc(localId)}/episodes?start=1", headers = API_HEADERS, timeout = 20L)
            if (resp.code in 200..299) JSONObject(resp.text) else null
        }.getOrNull() ?: return emptyList()

        val firstEps = firstJson.optJSONArray("episodes") ?: return emptyList()
        val all = mutableListOf<JSONObject>()
        for (i in 0 until firstEps.length()) firstEps.optJSONObject(i)?.let { all.add(it) }

        val total = firstJson.optInt("total", all.size)
        val tabSize = firstJson.optInt("tab_size", 120).coerceAtLeast(1)
        if (all.size >= total || firstEps.length() == 0) return all

        val starts = mutableListOf<Int>()
        var s = 1 + tabSize
        while (s <= total && starts.size < 25) {
            starts.add(s)
            s += tabSize
        }
        val extraPages = starts.amap { st ->
            val obj = runCatching {
                val resp = app.get("$mainUrl/api/anime/${enc(localId)}/episodes?start=$st", headers = API_HEADERS, timeout = 20L)
                if (resp.code in 200..299) JSONObject(resp.text) else null
            }.getOrNull()
            st to (obj?.optJSONArray("episodes") ?: JSONArray())
        }.sortedBy { it.first }

        for ((_, arr) in extraPages) {
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { all.add(it) }
        }
        return all
    }

    override suspend fun load(url: String): LoadResponse? {
        var path = url.trim().removePrefix(mainUrl)
        if (!path.startsWith("/")) path = "/$path"
        val localId = Regex("(?:^|/anime/)(\\d+)(?:-|/|\\z)").find(path)?.groupValues?.get(1) ?: return null
        val slug = Regex("(?:^|/anime/)\\d+-([a-z0-9-]+)", RegexOption.IGNORE_CASE).find(path)?.groupValues?.get(1).orEmpty()

        val html = runCatching {
            val resp = app.get(absUrl(path), headers = HTML_HEADERS, timeout = 20L)
            if (resp.code in 200..299) resp.text else ""
        }.getOrDefault("")
        if (html.isBlank()) return null

        val node = findAnimeInDataPage(html) ?: JSONObject()
        val h1Title = Regex("<h1[^>]*>([\\s\\S]*?)</h1>", RegexOption.IGNORE_CASE).find(html)?.let { stripTags(it.groupValues[1]) }.orEmpty()
        val ogTitle = (Regex("""<meta[^>]+property="og:title"[^>]+content="([^"]+)"""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)
            ?: Regex("""<meta[^>]+content="([^"]+)"[^>]+property="og:title"""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1))
            ?.let { decodeEntities(it).replace(Regex("\\s*-\\s*AnimeUnity.*$", RegexOption.IGNORE_CASE), "").replace(Regex("\\s+Streaming SUB ITA.*$", RegexOption.IGNORE_CASE), "").trim() }
            .orEmpty()

        val title = listOf("title", "title_it", "title_ja")
            .firstNotNullOfOrNull { node.optString(it).trim().takeIf { v -> v.isNotBlank() && v != "null" } }
            ?: h1Title.ifBlank { ogTitle }.ifBlank { path }

        val ogImg = (Regex("""<meta[^>]+property="og:image"[^>]+content="([^"]+)"""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)
            ?: Regex("""<meta[^>]+content="([^"]+)"[^>]+property="og:image"""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1))
            ?.let { absUrl(decodeEntities(it)) }.orEmpty()
        val poster = node.optJSONObject("images")?.optString("poster")?.takeIf { it.isNotBlank() && it != "null" } ?: ogImg.ifBlank { null }
        val bg = node.optJSONObject("images")?.let { imgs ->
            imgs.optString("banner").ifBlank { imgs.optString("cover") }.takeIf { it.isNotBlank() && it != "null" }
        } ?: ogImg.ifBlank { null } ?: poster

        val descMeta = (Regex("""<meta[^>]+name="description"[^>]+content="([^"]+)"""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)
            ?: Regex("""<meta[^>]+property="og:description"[^>]+content="([^"]+)"""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1))
            ?.let { decodeEntities(it).trim() }.orEmpty()
        val plot = stripTags(node.optString("synopsis").ifBlank { node.optString("description") }.ifBlank { node.optString("plot") })
            .ifBlank { descMeta }

        val tags = mutableListOf<String>()
        val gArr = node.optJSONArray("genres") ?: node.optJSONArray("tags")
        if (gArr != null) {
            for (i in 0 until gArr.length()) {
                val g = gArr.opt(i)
                val gt = when (g) {
                    is String -> g
                    is JSONObject -> g.optString("name").ifBlank { g.optString("title") }
                    else -> ""
                }.trim()
                if (gt.isNotBlank() && gt.length < 40 && gt !in tags) tags.add(gt)
            }
        }
        if (tags.isEmpty()) {
            Regex("""<a\b[^>]*href="[^"]*genre[^"]*"[^>]*>([\s\S]*?)</a>""", RegexOption.IGNORE_CASE).findAll(html).forEach { gm ->
                val gt = stripTags(gm.groupValues[1])
                if (gt.length in 2..29 && gt !in tags && tags.size < 10) tags.add(gt)
            }
        }

        val yearVal = node.optInt("year", 0).takeIf { it > 1900 }
            ?: Regex("year_from=(\\d{4})").find(html)?.groupValues?.get(1)?.toIntOrNull()
            ?: Regex("Anno[\\s\\S]{0,300}?((?:19|20)\\d{2})", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)?.toIntOrNull()

        val scoreVal = parseScore10(node.optString("score"))
            ?: Regex("Valutazione[\\s\\S]{0,250}?(\\d{1,2})[.,](\\d{1,2})", RegexOption.IGNORE_CASE).find(html)?.let {
                parseScore10("${it.groupValues[1]}.${it.groupValues[2]}")
            }

        val durVal = node.optInt("episode_runtime", 0).takeIf { it > 0 }
            ?: node.optInt("duration", 0).takeIf { it > 0 }
            ?: Regex("Durata[\\s\\S]{0,200}?(\\d{1,4})\\s*min", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)?.toIntOrNull()

        val rawStatus = node.optString("default_status").ifBlank { node.optString("status") }.lowercase()
        val showStat = when {
            "ongoing" in rawStatus || "releasing" in rawStatus || Regex("In corso", RegexOption.IGNORE_CASE).containsMatchIn(html) -> ShowStatus.Ongoing
            "completed" in rawStatus || "finished" in rawStatus || Regex("Completato", RegexOption.IGNORE_CASE).containsMatchIn(html) -> ShowStatus.Completed
            else -> null
        }

        val isMovie = "movie" in node.optString("type").lowercase() || "film" in node.optString("type").lowercase()
        val tvType = if (isMovie) TvType.AnimeMovie else TvType.Anime
        val recs = parseCards(html).filter { it.url != path }.take(12)

        val rawEpisodes = fetchAllEpisodes(localId)
        val subEps = mutableListOf<Episode>()
        val dubEps = mutableListOf<Episode>()
        val noneEps = mutableListOf<Episode>()

        for ((idx, ep) in rawEpisodes.withIndex()) {
            val epId = ep.optInt("id", 0)
            if (epId <= 0) continue
            val epNo = ep.optInt("number", 0).takeIf { it > 0 }
                ?: ep.optInt("seq_number_start", idx + 1).coerceAtLeast(1)

            var hasSub = false
            var hasDub = false
            ep.optJSONArray("videos")?.let { vArr ->
                for (vi in 0 until vArr.length()) {
                    val v = vArr.optJSONObject(vi) ?: continue
                    if (v.optBoolean("is_hidden", false)) continue
                    val l = v.optString("language").lowercase()
                    if (l == "ita") hasDub = true
                    if (l == "jpn") hasSub = true
                }
            }
            val epTitle = if (isMovie && rawEpisodes.size == 1) "Full Movie" else "Episode $epNo"
            val epObj = buildEpisode("$localId::$slug::$epId") {
                this.name = epTitle
                this.season = 1
                this.episode = epNo
                this.posterUrl = bg ?: poster
            }
            if (hasSub) subEps.add(epObj)
            if (hasDub) dubEps.add(epObj)
            if (!hasSub && !hasDub) noneEps.add(epObj)
        }

        return newAnimeLoadResponse(title, path, tvType) {
            this.posterUrl = poster
            this.backgroundPosterUrl = bg
            this.year = yearVal
            this.score = scoreVal
            this.duration = durVal
            this.plot = plot
            this.showStatus = showStat
            if (tags.isNotEmpty()) this.tags = tags
            if (recs.isNotEmpty()) this.recommendations = recs
            addEpisodes(DubStatus.Subbed, subEps)
            addEpisodes(DubStatus.Dubbed, dubEps)
            if (subEps.isEmpty() && dubEps.isEmpty()) addEpisodes(DubStatus.None, noneEps)
        }
    }

    private fun extractEmbedUrl(html: String): String {
        val dm = Regex("""data-page="([^"]+)"""").find(html) ?: Regex("""data-page='([^']+)'""").find(html)
        if (dm != null) {
            val props = runCatching { JSONObject(decodeEntities(dm.groupValues[1])).optJSONObject("props") }.getOrNull()
            if (props != null) {
                listOf(props, props.optJSONObject("data"), props.optJSONObject("video"), props.optJSONObject("episode")).forEach { scope ->
                    val eu = scope?.optString("embedUrl")?.ifBlank { scope.optString("embed_url") }?.trim().orEmpty()
                    if (eu.isNotBlank() && eu != "null") return eu
                }
            }
        }
        return Regex("""<iframe\b[^>]*src="([^"]*vixcloud[^"]*)"""", RegexOption.IGNORE_CASE).find(html)?.let {
            decodeEntities(it.groupValues[1])
        }.orEmpty()
    }

    private fun appendMasterParams(baseUrl: String, html: String, embedUrl: String): String {
        var url = baseUrl
        val pm = Regex("""window\.masterPlaylist\s*=\s*\{[\s\S]*?params\s*:\s*\{([\s\S]*?)\}""").find(html)
        if (pm != null) {
            Regex("""['"]?([A-Za-z_${'$'}][\w${'$'}]*)['"]?\s*:\s*(['"])(.*?)\2""").findAll(pm.groupValues[1]).forEach { mm ->
                val k = mm.groupValues[1]
                val v = mm.groupValues[3]
                if (v.isNotBlank()) url += (if ('?' in url) "&" else "?") + enc(k) + "=" + enc(v)
            }
        }
        val fhdM = Regex("[?&]canPlayFHD=([^&]*)").find(embedUrl)
        if (fhdM != null && fhdM.groupValues[1].isNotBlank() && fhdM.groupValues[1] != "0") {
            url += (if ('?' in url) "&" else "?") + "h=1"
        }
        return url
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val parts = data.trim().removePrefix(mainUrl).removePrefix("/").split("::")
        val animeId = parts.getOrNull(0).orEmpty()
        val slug = parts.getOrNull(1).orEmpty()
        val episodeId = parts.getOrNull(2).orEmpty()
        if (animeId.isBlank() || episodeId.isBlank()) return false

        val dlText = runCatching {
            val resp = app.get("$mainUrl/api/episodes/${enc(episodeId)}/downloads", headers = API_HEADERS, timeout = 20L)
            if (resp.code in 200..299) resp.text else ""
        }.getOrDefault("")
        val downloads = runCatching { JSONArray(dlText) }.getOrNull() ?: return false

        val langVideos = linkedMapOf<String, String>()
        for (i in 0 until downloads.length()) {
            val v = downloads.optJSONObject(i) ?: continue
            val vid = v.optString("id").takeIf { it.isNotBlank() && it != "null" } ?: continue
            val rends = v.optJSONArray("renditions")
            if (rends != null && rends.length() == 0) continue
            val langKey = v.optString("language").ifBlank { "jpn" }.lowercase()
            if (langKey !in langVideos) langVideos[langKey] = vid
        }
        if (langVideos.isEmpty()) return false

        val emitMutex = Mutex()
        val seenUrls = HashSet<String>()
        var foundAny = false

        langVideos.toList().amap { (langKey, vid) ->
            val watchPath = if (slug.isNotBlank()) "/anime/$animeId-$slug/$vid" else "/anime/$animeId/$vid"
            val pageHtml = runCatching {
                val resp = app.get("$mainUrl$watchPath", headers = HTML_HEADERS, timeout = 20L)
                if (resp.code in 200..299) resp.text else ""
            }.getOrDefault("")
            if (pageHtml.isBlank()) return@amap

            val embedUrl = extractEmbedUrl(pageHtml)
            if (embedUrl.isBlank()) return@amap

            val embedHtml = runCatching {
                val resp = app.get(embedUrl, headers = mapOf("User-Agent" to UA, "Referer" to "$mainUrl/"), timeout = 20L)
                if (resp.code in 200..299) resp.text else ""
            }.getOrDefault("")
            if (embedHtml.isBlank()) return@amap

            val tag = if (langKey == "ita") "Italian" else "Japanese"
            val wsM = Regex("""window\.streams\s*=\s*(\[[^\]]*\]);""").find(embedHtml)
            val streamsArr = wsM?.let { runCatching { JSONArray(it.groupValues[1]) }.getOrNull() }

            if (streamsArr != null && streamsArr.length() > 0) {
                val limit = minOf(2, streamsArr.length())
                for (si in 0 until limit) {
                    val entry = streamsArr.optJSONObject(si) ?: continue
                    val rawUrl = entry.optString("url").trim()
                    if (rawUrl.isBlank()) continue
                    val playUrl = appendMasterParams(rawUrl, embedHtml, embedUrl)
                    val origin = Regex("^(https?://[^/]+)", RegexOption.IGNORE_CASE).find(playUrl)?.groupValues?.get(1)
                    val hdrs = buildMap {
                        put("User-Agent", UA)
                        put("Referer", embedUrl)
                        if (!origin.isNullOrBlank()) put("Origin", origin)
                    }
                    val check = runCatching { app.get(playUrl, headers = hdrs, timeout = 12L) }.getOrNull()
                    val code = check?.code ?: 0
                    if (code == 400 || code == 403 || code == 404 || code == 410 || code >= 500) continue
                    val body = check?.text.orEmpty()
                    if (code in 200..299 && body.isNotBlank() && "#EXTM3U" !in body) continue
                    val maxH = Regex("RESOLUTION=\\d+x(\\d+)", RegexOption.IGNORE_CASE)
                        .findAll(body).mapNotNull { it.groupValues[1].toIntOrNull() }.maxOrNull()
                        ?: Qualities.Unknown.value
                    val srvName = entry.optString("name").ifBlank { "Server${si + 1}" }
                    emitMutex.withLock {
                        if (seenUrls.add(playUrl)) {
                            callback.invoke(
                                newExtractorLink(name, "$srvName [$tag]", playUrl, ExtractorLinkType.M3U8) {
                                    this.referer = embedUrl
                                    this.headers = hdrs
                                    this.quality = maxH
                                }
                            )
                            foundAny = true
                        }
                    }
                }
            } else {
                val direct = Regex("""https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""", RegexOption.IGNORE_CASE)
                    .find(embedHtml.replace("\\/", "/"))?.value.orEmpty()
                if (direct.isNotBlank()) {
                    val origin = Regex("^(https?://[^/]+)", RegexOption.IGNORE_CASE).find(direct)?.groupValues?.get(1)
                    val hdrs = buildMap {
                        put("User-Agent", UA)
                        put("Referer", embedUrl)
                        if (!origin.isNullOrBlank()) put("Origin", origin)
                    }
                    val check = runCatching { app.get(direct, headers = hdrs, timeout = 12L) }.getOrNull()
                    val code = check?.code ?: 0
                    val body = check?.text.orEmpty()
                    if (code !in setOf(400, 403, 404, 410) && code < 500 && !(code in 200..299 && body.isNotBlank() && "#EXTM3U" !in body)) {
                        val maxH = Regex("RESOLUTION=\\d+x(\\d+)", RegexOption.IGNORE_CASE)
                            .findAll(body).mapNotNull { it.groupValues[1].toIntOrNull() }.maxOrNull()
                            ?: Qualities.Unknown.value
                        emitMutex.withLock {
                            if (seenUrls.add(direct)) {
                                callback.invoke(
                                    newExtractorLink(name, "VixCloud [$tag]", direct, ExtractorLinkType.M3U8) {
                                        this.referer = embedUrl
                                        this.headers = hdrs
                                        this.quality = maxH
                                    }
                                )
                                foundAny = true
                            }
                        }
                    }
                }
            }

            val dlM = Regex("""window\.downloadUrl\s*=\s*['"`]([^'"`]+)['"`]""").find(embedHtml)
            val dlUrl = dlM?.groupValues?.get(1)
                ?.replace("\\u0026", "&")?.replace("&amp;", "&")?.replace("\\/", "/")?.trim().orEmpty()
            if (dlUrl.isNotBlank()) {
                val dlHdrs = mapOf("User-Agent" to UA, "Referer" to "$mainUrl/", "Origin" to mainUrl)
                emitMutex.withLock {
                    if (seenUrls.add(dlUrl)) {
                        callback.invoke(
                            newExtractorLink(name, "Download [$tag]", dlUrl, ExtractorLinkType.VIDEO) {
                                this.referer = "$mainUrl/"
                                this.headers = dlHdrs
                                this.quality = Qualities.P1080.value
                            }
                        )
                        foundAny = true
                    }
                }
            }
        }

        return foundAny
    }
}
