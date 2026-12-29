package wot.kinomi.plugins

import android.content.Context
import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class AniDapPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(AniDapProvider())
    }
}

class AniDapProvider : MainAPI() {
    override var mainUrl = "https://anidap.lol"
    override var name = "AniDap"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override var lang = "en"
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    private fun buildEpisode(epData: String, init: Episode.() -> Unit): Episode =
        newEpisode(url = epData, initializer = init, fix = false)

    companion object {
        private const val GQL = "https://graphql.anidap.lol/graphql"
        private const val CHAD_API = "https://chad.anidap.lol/rest/api"
        private const val SOURCES_API = "https://pp.animex.one/rest/api"
        private const val VIDCLOUD_GATEWAY = "https://s.vidcloud.se"
        private const val ANIEMBED_ORIGIN = "https://aniembed.se"
        private const val ANIEMBED_REFERER = "https://aniembed.se/"
        private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private val GQL_HEADERS = mapOf(
            "User-Agent" to UA,
            "Referer" to "https://anidap.lol/",
            "Origin" to "https://anidap.lol",
            "Accept" to "application/json"
        )
        private val EMBED_HEADERS = mapOf(
            "User-Agent" to UA,
            "Referer" to ANIEMBED_REFERER,
            "Origin" to ANIEMBED_ORIGIN,
            "Accept" to "application/json"
        )
        private val STREAM_HEADERS = mapOf(
            "User-Agent" to UA,
            "Origin" to ANIEMBED_ORIGIN,
            "Referer" to ANIEMBED_REFERER
        )
        private val TOKEN_HOSTS = mapOf(
            "zuna" to "https://sv.123movieshd.se",
            "yuki" to "https://sc.123movieshd.se",
            "beep" to "https://sc.123movieshd.se",
            "kite" to "https://sc.123movieshd.se"
        )
        private val PNG_SIG = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        private val RANDOM = SecureRandom()

        private const val CARD_FIELDS = """
            id
            anilistId
            titleEnglish
            titleRomaji
            format
            status
            episodeCount
            subCount
            dubCount
            averageScore
            seasonYear
            season
            duration
            coverImage
            bannerImage
            backdropUrl
            color
            genres
            studios
            description
        """
    }

    override val mainPage = mainPageOf(
        mainPage("slug-trending", "Trending Anime", horizontalImages = true),
        mainPage("airing", "Latest Episodes"),
        mainPage("popular", "Most Popular"),
        mainPage("top-rated", "Top Rated"),
        mainPage("movies", "Anime Movies"),
        mainPage("newest", "New Releases"),
        mainPage("completed", "Completed Series"),
    )

    private fun enc(v: String): String = URLEncoder.encode(v, "UTF-8")

    private suspend fun gqlPost(query: String, variables: Map<String, Any>): JSONObject? {
        return runCatching {
            val resp = app.post(
                GQL,
                headers = GQL_HEADERS,
                json = mapOf("query" to query, "variables" to variables),
                timeout = 20L
            )
            JSONObject(resp.text).optJSONObject("data")
        }.getOrNull()
    }

    private fun pickTitle(node: JSONObject, fallback: String): String {
        return listOf("titleEnglish", "titleRomaji", "title")
            .firstNotNullOfOrNull { k ->
                node.optString(k).trim().takeIf { it.isNotBlank() && it != "null" }
            } ?: fallback
    }

    private fun pickCover(raw: Any?): String? {
        return when (raw) {
            is JSONObject -> listOf("extraLarge", "large", "medium")
                .firstNotNullOfOrNull { raw.optString(it).trim().takeIf { v -> v.isNotBlank() && v != "null" } }
            is String -> raw.trim().takeIf { it.isNotBlank() && it != "null" }
            else -> null
        }
    }

    private fun stripHtml(text: String?): String {
        if (text.isNullOrBlank()) return ""
        return text
            .replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("<[^>]+>"), "")
            .replace("&quot;", "\"")
            .replace("&#039;", "'")
            .replace("&apos;", "'")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
    }

    private fun isMovieFormat(fmt: String?): Boolean = fmt?.trim()?.equals("MOVIE", ignoreCase = true) == true

    private fun toSearchCard(node: JSONObject, preferHorizontal: Boolean = false): SearchResponse? {
        val slug = node.optString("id").ifBlank { node.optString("animeId") }.trim()
        if (slug.isBlank() || slug == "null") return null
        val title = pickTitle(node, slug)
        val poster = pickCover(node.opt("coverImage")) ?: pickCover(node.optString("image"))
        val backdrop = node.optString("backdropUrl").takeIf { it.isNotBlank() && it != "null" }
            ?: node.optString("bannerImage").takeIf { it.isNotBlank() && it != "null" }
        val img = if (preferHorizontal) (backdrop ?: poster) else (poster ?: backdrop)
        if (img.isNullOrBlank()) return null

        val subCnt = node.optInt("subCount", -1).takeIf { it >= 0 }
        val dubCnt = node.optInt("dubCount", -1).takeIf { it >= 0 }
        val avg = node.optDouble("averageScore", 0.0)
        val score10 = if (!avg.isNaN() && avg > 0.0) Score.from10(if (avg > 10.0) avg / 10.0 else avg) else null
        val yearInt = node.optInt("seasonYear", 0).takeIf { it > 1900 }
        val tvType = if (isMovieFormat(node.optString("format"))) TvType.AnimeMovie else TvType.Anime

        return newAnimeSearchResponse(title, slug, tvType, fix = false) {
            this.posterUrl = img
            this.year = yearInt
            this.score = score10
            if (subCnt != null || dubCnt != null) {
                addDubStatus(
                    dubExist = (dubCnt ?: 0) > 0,
                    subExist = (subCnt ?: 0) > 0,
                    dubEpisodes = dubCnt?.takeIf { it > 0 },
                    subEpisodes = subCnt?.takeIf { it > 0 }
                )
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val cid = request.data.ifBlank { "popular" }
        val p = maxOf(1, page)
        val isSpotlight = cid == "slug-trending" || cid == "spotlight"
        val limit = if (isSpotlight) 12 else 30
        val offset = (p - 1) * limit

        var filter = mapOf<String, Any>("statusIn" to listOf("RELEASING", "FINISHED"), "episodeCountMin" to 1, "isAdult" to false)
        var sortField = "TRENDING"
        when (cid) {
            "airing", "recents" -> {
                filter = mapOf("statusIn" to listOf("RELEASING"), "episodeCountMin" to 1, "isAdult" to false)
                sortField = "UPDATED_AT"
            }
            "popular", "top-airing" -> sortField = "POPULARITY"
            "movies" -> {
                filter = mapOf("formatIn" to listOf("MOVIE"), "statusIn" to listOf("FINISHED", "RELEASING"), "episodeCountMin" to 1, "isAdult" to false)
                sortField = "AVERAGE_SCORE"
            }
            "top-rated" -> sortField = "AVERAGE_SCORE"
            "completed" -> {
                filter = mapOf("statusIn" to listOf("FINISHED"), "episodeCountMin" to 1, "isAdult" to false)
                sortField = "POPULARITY"
            }
            "newest" -> sortField = "UPDATED_AT"
        }

        val query = """
            query CatalogAnime(${'$'}filter: AnimeCatalogFilterInput, ${'$'}sort: [AnimeSortInput!], ${'$'}limit: Int!, ${'$'}offset: Int!) {
              catalogAnime(filter: ${'$'}filter, sort: ${'$'}sort, limit: ${'$'}limit, offset: ${'$'}offset) {
                totalCount
                hasNextPage
                items { $CARD_FIELDS }
              }
            }
        """.trimIndent()

        val data = gqlPost(
            query,
            mapOf(
                "filter" to filter,
                "sort" to listOf(mapOf("field" to sortField, "direction" to "DESC")),
                "limit" to limit,
                "offset" to offset
            )
        )
        val block = data?.optJSONObject("catalogAnime") ?: return newHomePageResponse(request.name, emptyList(), false)
        val items = block.optJSONArray("items") ?: JSONArray()
        val cards = (0 until items.length()).mapNotNull { i ->
            items.optJSONObject(i)?.let { toSearchCard(it, isSpotlight) }
        }
        val hasNext = block.optBoolean("hasNextPage", false) && cards.isNotEmpty()
        return newHomePageResponse(HomePageList(request.name, cards, request.horizontalImages), hasNext = hasNext)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> =
        runSearch(query, 1, 10).first

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val (cards, hasNext) = runSearch(query, page, 24)
        return newSearchResponseList(cards, hasNext = hasNext)
    }

    private suspend fun runSearch(query: String, page: Int, limit: Int): Pair<List<SearchResponse>, Boolean> {
        val q = query.trim()
        if (q.isBlank()) return emptyList<SearchResponse>() to false
        val p = maxOf(1, page)
        val offset = (p - 1) * limit
        val gql = """
            query SearchAnime(${'$'}query: String!, ${'$'}limit: Int!, ${'$'}offset: Int!) {
              searchAnime(query: ${'$'}query, limit: ${'$'}limit, offset: ${'$'}offset, includeAdult: false) {
                totalCount
                hasNextPage
                items { $CARD_FIELDS }
              }
            }
        """.trimIndent()
        val data = gqlPost(gql, mapOf("query" to q, "limit" to limit, "offset" to offset))
            ?: return emptyList<SearchResponse>() to false
        val block = data.optJSONObject("searchAnime") ?: return emptyList<SearchResponse>() to false
        val arr = block.optJSONArray("items") ?: JSONArray()
        val cards = (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { toSearchCard(it, false) }
        }
        return cards to (block.optBoolean("hasNextPage", false) && cards.isNotEmpty())
    }

    override suspend fun load(url: String): LoadResponse? = coroutineScope {
        val slug = url.trim().removePrefix(mainUrl).removePrefix("/").substringBefore("::")
        if (slug.isBlank()) return@coroutineScope null

        val linkedFields = "animeId anilistId title titleEnglish titleRomaji relation relationType format status episodeCount averageScore seasonYear image coverImage subCount dubCount"
        val detailGql = """
            query AnimeDetail(${'$'}id: String!) {
              anime(id: ${'$'}id) {
                $CARD_FIELDS
                rating
                source
                popularity
                trailerId
                relations { $linkedFields }
                recommendations { $linkedFields }
                seasons { $linkedFields }
              }
            }
        """.trimIndent()

        val detailDeferred = async { gqlPost(detailGql, mapOf("id" to slug)) }
        val epsDeferred = async {
            runCatching {
                app.get("$CHAD_API/episodes?id=${enc(slug)}", headers = GQL_HEADERS, timeout = 20L).text
            }.getOrNull()
        }

        val node = detailDeferred.await()?.optJSONObject("anime") ?: return@coroutineScope null
        val realSlug = node.optString("id").ifBlank { slug }
        val title = pickTitle(node, realSlug)
        val poster = pickCover(node.opt("coverImage"))
        val bg = node.optString("backdropUrl").takeIf { it.isNotBlank() && it != "null" }
            ?: node.optString("bannerImage").takeIf { it.isNotBlank() && it != "null" }
            ?: poster
        val isMovie = isMovieFormat(node.optString("format"))
        val tvType = if (isMovie) TvType.AnimeMovie else TvType.Anime
        val anilistId = node.optInt("anilistId", 0).takeIf { it > 0 }
        val subCount = node.optInt("subCount", -1)
        val dubCount = node.optInt("dubCount", -1)
        val epCountTotal = node.optInt("episodeCount", 1).coerceAtLeast(1)

        val tags = mutableListOf<String>()
        node.optJSONArray("genres")?.let { arr ->
            for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let { if (it !in tags) tags.add(it) }
        }
        node.optJSONArray("studios")?.let { arr ->
            for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let { if (it !in tags) tags.add(it) }
        }

        val recs = mutableListOf<SearchResponse>()
        val seenRec = HashSet<String>().apply { add(realSlug) }
        listOf("recommendations", "relations", "seasons").forEach { key ->
            val arr = node.optJSONArray(key) ?: return@forEach
            for (i in 0 until arr.length()) {
                val r = arr.optJSONObject(i) ?: continue
                val rid = r.optString("animeId").ifBlank { r.optString("id") }.trim()
                if (rid.isBlank() || !seenRec.add(rid)) continue
                toSearchCard(r, false)?.let { recs.add(it) }
            }
        }

        val epRaw = epsDeferred.await().orEmpty().trim()
        val epArray = runCatching {
            if (epRaw.startsWith("[")) JSONArray(epRaw)
            else if (epRaw.startsWith("{")) JSONObject(epRaw).optJSONArray("data") ?: JSONArray()
            else JSONArray()
        }.getOrDefault(JSONArray())

        val subEps = mutableListOf<Episode>()
        val dubEps = mutableListOf<Episode>()
        val noneEps = mutableListOf<Episode>()

        fun addBuiltEpisode(
            epNum: Int,
            epTitle: String,
            epPoster: String?,
            epPlot: String?,
            hasSub: Boolean,
            hasDub: Boolean
        ) {
            val dataToken = "$realSlug::$epNum::${anilistId ?: 0}"
            val epObj = buildEpisode(dataToken) {
                this.name = epTitle
                this.season = 1
                this.episode = epNum
                this.posterUrl = epPoster ?: bg
                this.description = epPlot
            }
            if (hasSub) subEps.add(epObj)
            if (hasDub) dubEps.add(epObj)
            if (!hasSub && !hasDub) noneEps.add(epObj)
        }

        if (epArray.length() > 0) {
            for (i in 0 until epArray.length()) {
                val e = epArray.optJSONObject(i) ?: continue
                val epNum = e.optInt("number", i + 1).coerceAtLeast(1)
                val titles = e.optJSONObject("titles")
                val epTitle = titles?.optString("en")?.trim()?.takeIf { it.isNotBlank() && it != "null" }
                    ?: e.optString("title").trim().takeIf { it.isNotBlank() && it != "null" }
                    ?: if (isMovie && epArray.length() == 1) "Full Movie" else "Episode $epNum"
                val hasSub = if (e.has("hasSub")) e.optBoolean("hasSub") else (subCount < 0 || (subCount > 0 && epNum <= subCount))
                val hasDub = if (e.has("hasDub")) e.optBoolean("hasDub") else (dubCount > 0 && epNum <= dubCount)
                val epImg = e.optString("img").trim().takeIf { it.isNotBlank() && it != "null" }
                val epDesc = stripHtml(e.optString("description")).takeIf { it.isNotBlank() }
                addBuiltEpisode(epNum, epTitle, epImg, epDesc, hasSub, hasDub)
            }
        } else {
            val count = if (isMovie || epCountTotal <= 1) 1 else epCountTotal
            for (k in 1..count) {
                val hasSub = subCount < 0 || (subCount > 0 && k <= subCount)
                val hasDub = dubCount > 0 && k <= dubCount
                addBuiltEpisode(
                    k,
                    if (isMovie && count == 1) "Full Movie" else "Episode $k",
                    null,
                    null,
                    hasSub,
                    hasDub
                )
            }
        }

        val avg = node.optDouble("averageScore", 0.0)
        val rawStatus = node.optString("status").uppercase()
        val parsedStatus = when {
            "RELEASING" in rawStatus -> ShowStatus.Ongoing
            "FINISHED" in rawStatus -> ShowStatus.Completed
            else -> null
        }

        newAnimeLoadResponse(title, realSlug, tvType) {
            this.posterUrl = poster
            this.backgroundPosterUrl = bg
            this.year = node.optInt("seasonYear", 0).takeIf { it > 1900 }
            this.plot = stripHtml(node.optString("description"))
            this.duration = node.optInt("duration", 0).takeIf { it > 0 }
            if (!avg.isNaN() && avg > 0.0) this.score = Score.from10(if (avg > 10.0) avg / 10.0 else avg)
            this.showStatus = parsedStatus
            if (tags.isNotEmpty()) this.tags = tags
            if (recs.isNotEmpty()) this.recommendations = recs
            addEpisodes(DubStatus.Subbed, subEps)
            addEpisodes(DubStatus.Dubbed, dubEps)
            if (subEps.isEmpty() && dubEps.isEmpty()) addEpisodes(DubStatus.None, noneEps)
        }
    }

    private fun normalizeProviderType(key: String): String = when (key) {
        "subProviders" -> "sub"
        "dubProviders" -> "dub"
        "hSubProviders", "hsubProviders" -> "h-sub"
        "rawProviders" -> "raw"
        else -> key.removeSuffix("Providers")
            .replace(Regex("([a-z0-9])([A-Z])"), "$1-$2")
            .lowercase()
            .ifBlank { key.lowercase() }
    }

    private fun resolveTokenUrl(rawUrl: String, pid: String, kind: String): String {
        if (rawUrl.startsWith("http://") || rawUrl.startsWith("https://")) return rawUrl
        val host = TOKEN_HOSTS[pid.lowercase()] ?: return rawUrl
        if (!Regex("^v1\\.[A-Za-z0-9_-]+\\.[0-9a-f]{64}$").matches(rawUrl)) return ""
        return "$host/uwu/$rawUrl/$kind.txt"
    }

    private fun isThumbnailTrack(tr: JSONObject): Boolean {
        val kind = tr.optString("kind").trim()
        val label = tr.optString("label").trim()
        val lang = tr.optString("lang").ifBlank { tr.optString("language") }.trim()
        val url = tr.optString("vtt_url").ifBlank { tr.optString("url") }.trim()
        if (Regex("(?:storyboard|thumbnail|thumbs)", RegexOption.IGNORE_CASE).containsMatchIn("$kind $label")) return true
        if (Regex("(?:thumbs|thumbnails|sprite|storyboard)(?:[._-][^/]*)?\\.vtt(?:$|[?#])", RegexOption.IGNORE_CASE).containsMatchIn(url)) return true
        if (kind.equals("captions", ignoreCase = true) && label.isBlank() && lang.isBlank()) return true
        return false
    }

    private fun inferLinkType(url: String, declared: String): ExtractorLinkType {
        val t = declared.lowercase()
        val u = url.lowercase()
        return when {
            "dash" in t || ".mpd" in u -> ExtractorLinkType.DASH
            "mp4" in t || ".mp4" in u || ".m4v" in u || ".mkv" in u -> ExtractorLinkType.VIDEO
            else -> ExtractorLinkType.M3U8
        }
    }

    private suspend fun verifyAndProbeQuality(url: String, type: ExtractorLinkType): Int? {
        if (type != ExtractorLinkType.M3U8) return Qualities.Unknown.value
        val resp = runCatching { app.get(url, headers = STREAM_HEADERS, timeout = 12L) }.getOrNull()
        val code = resp?.code ?: 0
        if (code == 400 || code == 403 || code == 404 || code == 410 || code >= 500) return null
        val body = resp?.text.orEmpty()
        if (code in 200..299 && body.isNotBlank() && "#EXTM3U" !in body) return null
        val maxH = Regex("RESOLUTION=\\d+x(\\d+)", RegexOption.IGNORE_CASE)
            .findAll(body)
            .mapNotNull { it.groupValues[1].toIntOrNull() }
            .maxOrNull()
        return maxH ?: Qualities.Unknown.value
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean = coroutineScope {
        val parts = data.trim().removePrefix(mainUrl).removePrefix("/").split("::")
        val slug = parts.getOrNull(0).orEmpty()
        val epNum = parts.getOrNull(1)?.ifBlank { "1" } ?: "1"
        var anilistId = parts.getOrNull(2)?.toIntOrNull() ?: 0
        if (slug.isBlank()) return@coroutineScope false

        if (anilistId <= 0) {
            anilistId = gqlPost("query (\$id: String!) { anime(id: \$id) { anilistId } }", mapOf("id" to slug))
                ?.optJSONObject("anime")?.optInt("anilistId", 0) ?: 0
        }

        val chadDeferred = async {
            runCatching {
                val url = "$CHAD_API/servers?id=${enc(slug)}&epNum=${enc(epNum)}"
                JSONObject(app.get(url, headers = EMBED_HEADERS, timeout = 15L).text)
            }.getOrNull()
        }
        val anmxDeferred = async {
            if (anilistId <= 0) null else runCatching {
                val hdrs = mapOf("User-Agent" to UA, "Referer" to "$ANIEMBED_ORIGIN/e/$anilistId/$epNum")
                val resp = app.get("$ANIEMBED_ORIGIN/api/anmx/$anilistId/${enc(epNum)}", headers = hdrs, timeout = 15L)
                if (resp.code == 200) JSONObject(resp.text) else null
            }.getOrNull()
        }

        val chadJson = chadDeferred.await()
        val anmxJson = anmxDeferred.await()

        data class ServerTask(
            val pid: String,
            val typ: String,
            val tip: String,
            val anmxEpId: Long = 0L,
            val anmxLayout: String = ""
        )

        val tasks = mutableListOf<ServerTask>()
        val seenChad = HashSet<String>()

        chadJson?.keys()?.forEach { key ->
            val arr = chadJson.optJSONArray(key) ?: return@forEach
            val typ = normalizeProviderType(key)
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val pid = item.optString("id").trim()
                if (pid.isBlank() || pid.equals("anmx", ignoreCase = true)) continue
                val tip = item.optString("tip").substringBefore(",").trim()
                if (seenChad.add("$pid::$typ")) {
                    tasks.add(ServerTask(pid = pid, typ = typ, tip = tip))
                }
            }
        }

        val epObj = anmxJson?.optJSONObject("episode")
        val anmxEpId = epObj?.optLong("episodeId", 0L) ?: 0L
        val anmxLayout = epObj?.optString("audioLayout")?.lowercase().orEmpty()
        if (anmxEpId > 0L && anmxLayout in setOf("sub", "dub", "both")) {
            tasks.add(ServerTask(pid = "anmx", typ = anmxLayout, tip = "Vidcloud", anmxEpId = anmxEpId, anmxLayout = anmxLayout))
        }

        if (tasks.isEmpty()) return@coroutineScope false

        val emitMutex = Mutex()
        var foundAny = false

        tasks.amap { task ->
            if (task.pid == "anmx") {
                val anmxArr = runCatching { resolveAnmx(task.anmxEpId) }.getOrNull() ?: return@amap
                for (ei in 0 until anmxArr.length()) {
                    val entry = anmxArr.optJSONObject(ei) ?: continue
                    val subs = mutableListOf<Pair<String, String>>()
                    entry.optJSONArray("tracks")?.let { tArr ->
                        for (ti in 0 until tArr.length()) {
                            val tr = tArr.optJSONObject(ti) ?: continue
                            if (isThumbnailTrack(tr)) continue
                            val u = tr.optString("vtt_url").ifBlank { tr.optString("url") }.trim()
                            if (u.isNotBlank()) {
                                val lbl = tr.optString("label").ifBlank { "English" }.trim()
                                subs.add(lbl to u)
                            }
                        }
                    }

                    val rawSrc = entry.opt("source")
                    val srcList = when (rawSrc) {
                        is JSONArray -> (0 until rawSrc.length()).mapNotNull { idx ->
                            when (val el = rawSrc.opt(idx)) {
                                is JSONObject -> el
                                is String -> JSONObject().put("src", el).put("type", "hls")
                                else -> null
                            }
                        }
                        is JSONObject -> listOf(rawSrc)
                        else -> emptyList()
                    }
                    for (s in srcList) {
                        val sUrl = s.optString("src").ifBlank { s.optString("url") }.trim()
                        if (sUrl.isBlank()) continue
                        val lbl = s.optString("label").lowercase()
                        val tag = when (lbl) {
                            "sub", "dub" -> lbl.uppercase()
                            else -> if (task.anmxLayout == "both") "SUB/DUB" else task.anmxLayout.uppercase()
                        }
                        val extType = inferLinkType(sUrl, s.optString("type"))
                        val q = verifyAndProbeQuality(sUrl, extType) ?: continue
                        val srvTitle = "Vidcloud [$tag]"
                        emitMutex.withLock {
                            for ((slbl, su) in subs) {
                                subtitleCallback.invoke(newSubtitleFile(slbl, su) { this.headers = STREAM_HEADERS })
                            }
                            callback.invoke(
                                newExtractorLink(name, srvTitle, sUrl, extType) {
                                    this.referer = ANIEMBED_REFERER
                                    this.headers = STREAM_HEADERS
                                    this.quality = q
                                }
                            )
                            foundAny = true
                        }
                    }
                }
                return@amap
            }

            val qs = "id=${enc(slug)}&epNum=${enc(epNum)}&type=${enc(task.typ)}&providerId=${enc(task.pid)}"
            var payload: JSONObject? = null
            for (host in listOf(SOURCES_API, CHAD_API)) {
                val resp = runCatching { app.get("$host/sources?$qs", headers = EMBED_HEADERS, timeout = 15L) }.getOrNull() ?: continue
                if (resp.code == 200 && resp.text.isNotBlank()) {
                    payload = runCatching { JSONObject(resp.text) }.getOrNull()
                    if (payload != null) break
                } else if (resp.code in 400..499) {
                    break
                }
            }
            val srcs = payload?.optJSONArray("sources") ?: return@amap
            if (srcs.length() == 0) return@amap

            val subs = mutableListOf<Pair<String, String>>()
            payload.optJSONArray("tracks")?.let { tArr ->
                for (ti in 0 until tArr.length()) {
                    val tr = tArr.optJSONObject(ti) ?: continue
                    if (isThumbnailTrack(tr)) continue
                    val u = resolveTokenUrl(tr.optString("url").trim(), task.pid, "asset")
                    if (u.isNotBlank()) {
                        val lbl = tr.optString("label").ifBlank { tr.optString("lang").ifBlank { "Subtitles" } }.trim()
                        subs.add(lbl to u)
                    }
                }
            }

            for (si in 0 until srcs.length()) {
                val src = srcs.optJSONObject(si) ?: continue
                val resolvedUrl = resolveTokenUrl(src.optString("url").trim(), task.pid, "master")
                if (resolvedUrl.isBlank()) continue
                val extType = inferLinkType(resolvedUrl, src.optString("type"))
                val q = verifyAndProbeQuality(resolvedUrl, extType) ?: continue
                val tipPart = if (task.tip.isNotBlank()) " (${task.tip})" else ""
                val srvTitle = "${task.pid.uppercase()} [${task.typ.uppercase()}]$tipPart"
                emitMutex.withLock {
                    for ((slbl, su) in subs) {
                        subtitleCallback.invoke(newSubtitleFile(slbl, su) { this.headers = STREAM_HEADERS })
                    }
                    callback.invoke(
                        newExtractorLink(name, srvTitle, resolvedUrl, extType) {
                            this.referer = ANIEMBED_REFERER
                            this.headers = STREAM_HEADERS
                            this.quality = q
                        }
                    )
                    foundAny = true
                }
            }
        }

        foundAny
    }

    // Pure-Kotlin Vidcloud ANMX resolver (P-256 ECDH + HKDF + AES-GCM + PNG chunks + Xorshift32 unmask)
    private suspend fun resolveAnmx(episodeId: Long): JSONArray {
        val gwHeaders = mapOf(
            "Origin" to ANIEMBED_ORIGIN,
            "Referer" to ANIEMBED_REFERER,
            "User-Agent" to UA
        )
        val bootResp = app.get("$VIDCLOUD_GATEWAY/i/1448b", headers = gwHeaders, timeout = 15L)
        val bootBuf = bootResp.okhttpResponse.body?.bytes() ?: ByteArray(0)
        if (bootResp.code !in 200..299 || bootBuf.isEmpty()) error("Vidcloud boot HTTP ${bootResp.code}")

        val bootJson = JSONObject(String(extractPngChunk(bootBuf, "pbCf"), Charsets.UTF_8))
        val pubRaw = b64UrlDecode(bootJson.getString("publicKey"))
        val chal = b64UrlDecode(bootJson.getString("challenge"))
        val epoch = bootJson.getLong("epoch")
        val bootTime = bootJson.getLong("time")
        if (pubRaw.size != 65 || pubRaw[0] != 0x04.toByte() || chal.size != 16) error("Invalid bootstrap")

        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), RANDOM)
        val kp = kpg.generateKeyPair()
        val myEcPub = kp.public as ECPublicKey
        val serverPoint = ECPoint(
            BigInteger(1, pubRaw.copyOfRange(1, 33)),
            BigInteger(1, pubRaw.copyOfRange(33, 65))
        )
        val serverPubKey = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(serverPoint, myEcPub.params))
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(kp.private)
        ka.doPhase(serverPubKey, true)
        val shared = ka.generateSecret()

        val prk = hmacSha256(chal, shared)
        val aesKey = hmacSha256(prk, "vhost/runtime/v2:POST:/i/1448x\u0001".toByteArray(Charsets.ISO_8859_1))

        val myPub = ByteArray(65)
        myPub[0] = 0x04
        toFixed32(myEcPub.w.affineX).copyInto(myPub, destinationOffset = 1)
        toFixed32(myEcPub.w.affineY).copyInto(myPub, destinationOffset = 33)

        val aad = ByteBuffer.allocate(4 + 4 + 8 + 2 + myPub.size + 2).order(ByteOrder.BIG_ENDIAN).apply {
            put("VHR2".toByteArray(Charsets.US_ASCII))
            put(byteArrayOf(2, 0, 0, 0))
            putLong(epoch)
            putShort(myPub.size.toShort())
            put(myPub)
            putShort(0)
        }.array()

        val iv = ByteArray(12).also { RANDOM.nextBytes(it) }
        val nonce = ByteArray(16).also { RANDOM.nextBytes(it) }
        val originBytes = ANIEMBED_ORIGIN.toByteArray(Charsets.UTF_8)
        val plaintext = ByteBuffer.allocate(1 + 8 + 8 + 16 + 2 + originBytes.size + chal.size)
            .order(ByteOrder.BIG_ENDIAN)
            .apply {
                put(1.toByte())
                putLong(episodeId)
                putLong(bootTime)
                put(nonce)
                putShort(originBytes.size.toShort())
                put(originBytes)
                put(chal)
            }.array()

        val encCipher = Cipher.getInstance("AES/GCM/NoPadding")
        encCipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, iv))
        encCipher.updateAAD(aad)
        val encWithTag = encCipher.doFinal(plaintext)

        val reqBytes = ByteArrayOutputStream(aad.size + iv.size + encWithTag.size).apply {
            write(aad); write(iv); write(encWithTag)
        }.toByteArray()

        val xResp = app.post(
            "$VIDCLOUD_GATEWAY/i/1448x",
            headers = gwHeaders,
            requestBody = reqBytes.toRequestBody("application/octet-stream".toMediaType()),
            timeout = 15L
        )
        val xBuf = xResp.okhttpResponse.body?.bytes() ?: ByteArray(0)
        if (xResp.code !in 200..299 || xBuf.isEmpty()) error("Vidcloud exchange HTTP ${xResp.code}")

        val env = extractPngChunk(xBuf, "vpAg")
        if (env.size < 33 || env[0] != 'V'.code.toByte() || env[1] != 'H'.code.toByte() ||
            env[2] != 'S'.code.toByte() || env[3] != '2'.code.toByte() || env[4] != 2.toByte()
        ) error("Invalid envelope")

        val decCipher = Cipher.getInstance("AES/GCM/NoPadding")
        decCipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, env.copyOfRange(5, 17)))
        decCipher.updateAAD(env.copyOfRange(0, 5))
        val decrypted = decCipher.doFinal(env, 17, env.size - 17)
        val unmasked = unmaskXorshift32(decrypted)
        val payloadJson = JSONObject(String(unmasked, 4, unmasked.size - 4, Charsets.UTF_8))
        return payloadJson.optJSONArray("p") ?: JSONArray()
    }

    private fun extractPngChunk(blob: ByteArray, targetTag: String): ByteArray {
        if (blob.size < 20) error("Invalid PNG envelope")
        for (i in 0 until 8) if (blob[i] != PNG_SIG[i]) error("Invalid PNG signature")
        var off = 8
        while (off + 12 <= blob.size) {
            val len = ((blob[off].toInt() and 0xFF) shl 24) or
                ((blob[off + 1].toInt() and 0xFF) shl 16) or
                ((blob[off + 2].toInt() and 0xFF) shl 8) or
                (blob[off + 3].toInt() and 0xFF)
            if (len < 0 || off + 12 + len > blob.size) error("Truncated chunk")
            val tag = String(blob, off + 4, 4, Charsets.US_ASCII)
            if (tag == targetTag) return blob.copyOfRange(off + 8, off + 8 + len)
            off += 12 + len
        }
        error("Missing chunk $targetTag")
    }

    private fun unmaskXorshift32(dec: ByteArray): ByteArray {
        if (dec.size < 5) return dec
        val out = dec.copyOf()
        var seed = (((out[0].toLong() and 0xFF) shl 24) or
            ((out[1].toLong() and 0xFF) shl 16) or
            ((out[2].toLong() and 0xFF) shl 8) or
            (out[3].toLong() and 0xFF)) and 0xFFFFFFFFL
        if (seed == 0L) seed = 0x9E3779B9L
        for (idx in 4 until out.size) {
            seed = (seed xor ((seed shl 13) and 0xFFFFFFFFL)) and 0xFFFFFFFFL
            seed = (seed xor (seed ushr 17)) and 0xFFFFFFFFL
            seed = (seed xor ((seed shl 5) and 0xFFFFFFFFL)) and 0xFFFFFFFFL
            out[idx] = (out[idx].toInt() xor ((seed ushr 24) and 0xFFL).toInt()).toByte()
        }
        return out
    }

    private fun b64UrlDecode(s: String): ByteArray {
        var b64 = s.replace('-', '+').replace('_', '/')
        val pad = (4 - (b64.length % 4)) % 4
        repeat(pad) { b64 += '=' }
        return Base64.decode(b64, Base64.DEFAULT)
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun toFixed32(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        return when {
            raw.size == 32 -> raw
            raw.size > 32 -> raw.copyOfRange(raw.size - 32, raw.size)
            else -> ByteArray(32).also { dst -> raw.copyInto(dst, destinationOffset = 32 - raw.size) }
        }
    }
}
