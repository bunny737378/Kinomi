package wot.kinomi.plugins

import android.content.Context
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.utils.*
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID

class SonyMxPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(SonyMxProvider())
    }
}

class SonyMxProvider : MainAPI() {
    override var mainUrl = "https://www.sonyliv.com"
    override var name = "SonyMx"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override var lang = "hi"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    companion object {
        private const val API_V2 = "https://apiv2.sonyliv.com"
        private const val API_V3 = "https://apiv3.sonyliv.com"
        private const val PAGE_STEP = 15
        private const val TOKEN_TTL_MS = 25 * 60 * 1000L
        private const val MAX_SHOW_BUNDLES = 6
        private const val BUNDLE_FETCH_SIZE = 100

        private const val UA =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

        private val STREAM_HEADERS = mapOf(
            "User-Agent" to UA,
            "Origin" to "https://www.sonyliv.com",
            "Referer" to "https://www.sonyliv.com/",
        )

        private val RESOLUTION_REGEX = Regex("""RESOLUTION=\d+x(\d+)""", RegexOption.IGNORE_CASE)

        @Volatile
        private var cachedToken: String? = null

        @Volatile
        private var tokenFetchedAtMs: Long = 0L
    }

    override val mainPage = mainPageOf(
        mainPage("featured", "Featured Free"),
        mainPage("shows", "Free TV Shows"),
        mainPage("movies", "Free Movies"),
        mainPage("comedy", "Free Comedy"),
        mainPage("drama", "Free Drama"),
        mainPage("action", "Free Action & Thriller"),
    )

    private fun enc(v: String): String = URLEncoder.encode(v, "UTF-8")

    private fun buildEpisode(epData: String, init: Episode.() -> Unit): Episode =
        newEpisode(url = epData, initializer = init, fix = false)

    private suspend fun getSecurityToken(forceRefresh: Boolean = false): String? {
        val now = System.currentTimeMillis()
        val existing = cachedToken
        if (!forceRefresh && !existing.isNullOrBlank() && (now - tokenFetchedAtMs) < TOKEN_TTL_MS) {
            return existing
        }
        return runCatching {
            val res = app.get(
                url = "$API_V2/AGL/1.4/A/ENG/WEB/ALL/GETTOKEN",
                headers = mapOf(
                    "User-Agent" to UA,
                    "Accept" to "application/json",
                    "Origin" to "https://www.sonyliv.com",
                    "Referer" to "https://www.sonyliv.com/",
                ),
                timeout = 15L,
            )
            if (!res.isSuccessful) return@runCatching null
            val token = JSONObject(res.text).optString("resultObj").trim()
            if (token.length > 20) {
                cachedToken = token
                tokenFetchedAtMs = System.currentTimeMillis()
                token
            } else {
                null
            }
        }.getOrNull()
    }

    private fun apiHeaders(token: String, playbackSession: Boolean = false): Map<String, String> {
        val map = LinkedHashMap<String, String>(6)
        map["User-Agent"] = UA
        map["Accept"] = "application/json"
        map["Origin"] = "https://www.sonyliv.com"
        map["Referer"] = "https://www.sonyliv.com/"
        map["security_token"] = token
        if (playbackSession) {
            map["x-playback-session-id"] = "${UUID.randomUUID()}-${System.currentTimeMillis()}"
        }
        return map
    }

    private suspend fun apiGetJson(url: String, playbackSession: Boolean = false): JSONObject? {
        val firstToken = getSecurityToken(false) ?: return null
        val first = runCatching {
            app.get(url = url, headers = apiHeaders(firstToken, playbackSession), timeout = 20L)
        }.getOrNull()

        if (first != null && first.code != 401 && first.code != 403) {
            val parsed = runCatching { JSONObject(first.text) }.getOrNull()
            if (parsed != null) {
                val msg = parsed.optString("message").lowercase(Locale.ENGLISH)
                val code = parsed.optString("resultCode").uppercase(Locale.ENGLISH)
                if (!(code == "KO" && (msg.contains("token") || msg.contains("auth") || msg.contains("session")))) {
                    return parsed
                }
            }
        }

        // Refresh anonymous token once and retry
        val refreshedToken = getSecurityToken(true) ?: return null
        val retry = runCatching {
            app.get(url = url, headers = apiHeaders(refreshedToken, playbackSession), timeout = 20L)
        }.getOrNull() ?: return null
        if (!retry.isSuccessful) return null
        return runCatching { JSONObject(retry.text) }.getOrNull()
    }

    /**
     * Strict client-side free-only check.
     * SonyLIV's search endpoint ignores server-side free filters, so every item
     * across Home, Search, Detail, and Episodes MUST pass this check.
     */
    private fun isFreeInIndia(meta: JSONObject?): Boolean {
        if (meta == null) return false
        if (meta.optBoolean("isEncrypted", false)) return false
        if (meta.optBoolean("isLive", false)) return false
        val emf = meta.optJSONObject("emfAttributes") ?: return false
        val freeCountries = emf.optString("Free_countries").trim()
        if (freeCountries.isEmpty()) return false
        return freeCountries.split(',').any { it.trim().equals("_in", ignoreCase = true) }
    }

    private fun pickImage(meta: JSONObject, portrait: Boolean): String? {
        val emf = meta.optJSONObject("emfAttributes")
        val keys = if (portrait) {
            listOf(
                "image_600x900_clean",
                "portrait_thumb",
                "img_poster_2000_3000",
                "poster",
                "thumbnail",
                "landscape_thumb",
            )
        } else {
            listOf(
                "detail_cover_bg_V2",
                "detail_cover_bg",
                "img_cover_3840_2160",
                "tv_background_image",
                "masthead_background",
                "landscape_thumb",
                "thumbnail",
            )
        }
        for (k in keys) {
            val v = emf?.optString(k)?.trim().orEmpty()
            if (v.startsWith("http")) return v
        }
        val pic = meta.optString("pictureUrl").trim()
        if (pic.startsWith("http")) return pic
        return null
    }

    private fun extractId(container: JSONObject): String {
        val raw = container.optString("id").trim()
        if (raw.isNotBlank() && raw != "null") return raw
        val metaId = container.optJSONObject("metadata")?.optString("contentId")?.trim().orEmpty()
        return if (metaId != "null") metaId else ""
    }

    private fun parseYear(meta: JSONObject): Int? {
        val y = meta.optString("year").trim().take(4).toIntOrNull()
        if (y != null && y in 1920..2100) return y
        val air = meta.optString("originalAirDate").trim().take(4).toIntOrNull()
        return air?.takeIf { it in 1920..2100 }
    }

    private fun parseGenres(meta: JSONObject): List<String> {
        val arr = meta.optJSONArray("genres") ?: return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val g = arr.optString(i).trim()
            if (g.isNotBlank() && g != "null") out.add(g)
        }
        return out
    }

    private fun toSearchResponse(container: JSONObject): SearchResponse? {
        val meta = container.optJSONObject("metadata") ?: return null
        if (!isFreeInIndia(meta)) return null
        val id = extractId(container)
        val title = meta.optString("title").trim()
        if (id.isBlank() || title.isBlank()) return null
        val subtype = meta.optString("contentSubtype").trim().uppercase(Locale.ENGLISH)
        val isMovie = subtype == "MOVIE" || subtype == "MOVIE_BUNDLE"
        val isShow = subtype == "SHOW"
        if (!isMovie && !isShow) return null

        val poster = pickImage(meta, portrait = true) ?: pickImage(meta, portrait = false)
        val year = parseYear(meta)

        return if (isMovie) {
            newMovieSearchResponse(title, "movie::$id", TvType.Movie, fix = false) {
                this.posterUrl = poster
                this.year = year
            }
        } else {
            newTvSeriesSearchResponse(title, "show::$id", TvType.TvSeries, fix = false) {
                this.posterUrl = poster
                this.year = year
            }
        }
    }

    private suspend fun fetchSearchVodBatch(
        filterQuery: String,
        startOffset: Int,
        batchPages: Int,
    ): Pair<List<SearchResponse>, Int> {
        val offsets = (0 until batchPages).map { startOffset + it * PAGE_STEP }
        val responses = offsets.amap { from ->
            val to = from + PAGE_STEP - 1
            val url = "$API_V3/AGL/4.9/A/ENG/WEB/IN/FL/TRAY/SEARCH/VOD?$filterQuery&from=$from&to=$to&kids_safe=false"
            apiGetJson(url)
        }
        var maxTotal = 0
        val seen = HashSet<String>()
        val cards = ArrayList<SearchResponse>()
        for (json in responses) {
            val ro = json?.optJSONObject("resultObj") ?: continue
            val total = ro.optInt("total", 0)
            if (total > maxTotal) maxTotal = total
            val arr = ro.optJSONArray("containers") ?: continue
            for (i in 0 until arr.length()) {
                val c = arr.optJSONObject(i) ?: continue
                val card = toSearchResponse(c) ?: continue
                if (seen.add(card.url)) {
                    cards.add(card)
                }
            }
        }
        return cards to maxTotal
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val feed = request.data
        if (feed == "featured") {
            if (page > 1) {
                return newHomePageResponse(HomePageList(request.name, emptyList(), false), hasNext = false)
            }
            val json = apiGetJson("$API_V3/AGL/4.9/A/ENG/WEB/IN/FL/TRAY/EXTCOLLECTION/5237?from=0&to=49&kids_safe=false")
            val arr = json?.optJSONObject("resultObj")?.optJSONArray("containers") ?: JSONArray()
            val seen = HashSet<String>()
            val cards = ArrayList<SearchResponse>()
            for (i in 0 until arr.length()) {
                val c = arr.optJSONObject(i) ?: continue
                val card = toSearchResponse(c) ?: continue
                if (seen.add(card.url)) cards.add(card)
            }
            return newHomePageResponse(
                HomePageList(request.name, cards, request.horizontalImages),
                hasNext = false,
            )
        }

        val (filterQuery, batchPages) = when (feed) {
            "movies" -> "filter_contentSubtype=MOVIE" to 8
            "shows" -> "filter_contentSubtype=SHOW" to 3
            "comedy" -> "filter_contentSubtype=SHOW&filter_genres=Comedy" to 3
            "drama" -> "filter_contentSubtype=SHOW&filter_genres=Drama" to 3
            "action" -> "filter_contentSubtype=SHOW&filter_genres=Action,Thriller" to 3
            else -> "filter_contentSubtype=SHOW" to 3
        }

        val startOffset = (page - 1) * batchPages * PAGE_STEP
        val (cards, total) = fetchSearchVodBatch(filterQuery, startOffset, batchPages)
        val nextOffset = startOffset + batchPages * PAGE_STEP
        val hasNext = nextOffset < total

        return newHomePageResponse(
            HomePageList(request.name, cards, request.horizontalImages),
            hasNext = hasNext,
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val filter = "filter_contentSubtype=SHOW,MOVIE&filter_title=${enc(q)}"
        val (cards, _) = fetchSearchVodBatch(filter, startOffset = 0, batchPages = 3)
        return cards
    }

    private fun normalizeIdAndType(rawUrl: String): Pair<String, String> {
        val s = rawUrl.trim()
        if (s.startsWith("movie::")) return "movie" to s.removePrefix("movie::").trim()
        if (s.startsWith("show::")) return "show" to s.removePrefix("show::").trim()
        if (s.startsWith("ep::")) return "ep" to s.removePrefix("ep::").trim()
        val digits = Regex("""(\d{6,})""").findAll(s).lastOrNull()?.groupValues?.get(1).orEmpty()
        return "auto" to (digits.ifBlank { s })
    }

    override suspend fun load(url: String): LoadResponse? {
        val (hintType, id) = normalizeIdAndType(url)
        if (id.isBlank()) return null

        val json = apiGetJson("$API_V2/AGL/1.9/R/ENG/WEB/IN/DL/DETAIL/$id?kids_safe=false&from=0&to=49")
            ?: return null
        val root = json.optJSONObject("resultObj")?.optJSONArray("containers")?.optJSONObject(0)
            ?: return null
        val meta = root.optJSONObject("metadata") ?: return null
        val title = meta.optString("title").trim()
        if (title.isBlank()) return null

        val subtype = meta.optString("contentSubtype").trim().uppercase(Locale.ENGLISH)
        val isMovie = hintType == "movie" || subtype == "MOVIE" || subtype == "MOVIE_BUNDLE"
        val poster = pickImage(meta, portrait = true) ?: pickImage(meta, portrait = false)
        val backdrop = pickImage(meta, portrait = false) ?: poster
        val plot = meta.optString("longDescription").trim().ifBlank {
            meta.optString("shortDescription").trim()
        }.ifBlank { null }
        val year = parseYear(meta)
        val genres = parseGenres(meta)
        val durationSec = meta.optInt("duration", 0)
        val durationMin = if (durationSec > 0) (durationSec / 60).coerceAtLeast(1) else null

        if (isMovie) {
            if (!isFreeInIndia(meta)) return null
            val playId = extractId(root).ifBlank { id }
            return newMovieLoadResponse(title, "movie::$playId", TvType.Movie, "movie::$playId") {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.year = year
                this.plot = plot
                this.duration = durationMin
                if (genres.isNotEmpty()) this.tags = genres
            }
        }

        // Show / Series: gather episodes strictly filtered by isFreeInIndia
        val children = root.optJSONArray("containers") ?: JSONArray()
        val bundleItems = ArrayList<Triple<Int, String, String>>() // (seasonNum, bundleId, label)

        for (i in 0 until children.length()) {
            val ch = children.optJSONObject(i) ?: continue
            val chMeta = ch.optJSONObject("metadata") ?: continue
            val chSub = chMeta.optString("contentSubtype").trim().uppercase(Locale.ENGLISH)
            val chId = extractId(ch)
            if (chId.isBlank()) continue
            if (chSub == "SEASON" || chSub == "EPISODE_RANGE") {
                val chTitle = chMeta.optString("title").trim().ifBlank { "Season ${bundleItems.size + 1}" }
                bundleItems.add(Triple(bundleItems.size + 1, chId, chTitle))
            }
        }

        val episodes = ArrayList<Episode>()
        val seasonNames = ArrayList<SeasonData>()
        val seenEpIds = HashSet<String>()

        if (bundleItems.isNotEmpty()) {
            val selectedBundles = bundleItems.take(MAX_SHOW_BUNDLES)
            val bundleResults = selectedBundles.amap { (sNum, bundleId, label) ->
                val bUrl = "$API_V2/AGL/1.4/R/ENG/WEB/IN/CONTENT/DETAIL/BUNDLE/$bundleId?from=0&to=${BUNDLE_FETCH_SIZE - 1}&orderBy=episodeNumber&sortOrder=asc&kids_safe=false&id=$bundleId"
                Triple(sNum, label, apiGetJson(bUrl))
            }

            for ((sNum, label, bJson) in bundleResults) {
                val bRoot = bJson?.optJSONObject("resultObj")?.optJSONArray("containers")?.optJSONObject(0)
                    ?: continue
                val epArr = bRoot.optJSONArray("containers") ?: continue
                var addedForSeason = 0
                for (j in 0 until epArr.length()) {
                    val epObj = epArr.optJSONObject(j) ?: continue
                    val epMeta = epObj.optJSONObject("metadata") ?: continue
                    val epSub = epMeta.optString("contentSubtype").trim().uppercase(Locale.ENGLISH)
                    if (epSub == "SEASON" || epSub == "EPISODE_RANGE") continue
                    if (!isFreeInIndia(epMeta)) continue
                    val epId = extractId(epObj)
                    if (epId.isBlank() || !seenEpIds.add(epId)) continue

                    val epNum = epMeta.optInt("episodeNumber", addedForSeason + 1).takeIf { it > 0 }
                        ?: (addedForSeason + 1)
                    val epName = epMeta.optString("episodeTitle").trim().ifBlank {
                        epMeta.optString("title").trim()
                    }.ifBlank { "Episode $epNum" }
                    val epThumb = pickImage(epMeta, portrait = false) ?: pickImage(epMeta, portrait = true) ?: poster
                    val epDesc = epMeta.optString("shortDescription").trim().ifBlank {
                        epMeta.optString("longDescription").trim()
                    }.ifBlank { null }
                    val epDurSec = epMeta.optInt("duration", 0)
                    val epRunTime = if (epDurSec > 0) (epDurSec / 60).coerceAtLeast(1) else null

                    episodes.add(
                        buildEpisode("ep::$epId") {
                            this.name = epName
                            this.season = sNum
                            this.episode = epNum
                            this.posterUrl = epThumb
                            this.description = epDesc
                            this.runTime = epRunTime
                        }
                    )
                    addedForSeason++
                }
                if (addedForSeason > 0) {
                    seasonNames.add(SeasonData(season = sNum, name = label))
                }
            }
        } else {
            // Direct episodes under root container
            for (i in 0 until children.length()) {
                val epObj = children.optJSONObject(i) ?: continue
                val epMeta = epObj.optJSONObject("metadata") ?: continue
                val epSub = epMeta.optString("contentSubtype").trim().uppercase(Locale.ENGLISH)
                if (epSub != "EPISODE" && epSub != "VIDEO" && epSub != "MOVIE") continue
                if (!isFreeInIndia(epMeta)) continue
                val epId = extractId(epObj)
                if (epId.isBlank() || !seenEpIds.add(epId)) continue
                val epNum = epMeta.optInt("episodeNumber", episodes.size + 1).takeIf { it > 0 }
                    ?: (episodes.size + 1)
                val epName = epMeta.optString("episodeTitle").trim().ifBlank {
                    epMeta.optString("title").trim()
                }.ifBlank { "Episode $epNum" }
                val epThumb = pickImage(epMeta, portrait = false) ?: poster
                val epDesc = epMeta.optString("shortDescription").trim().ifBlank { null }
                val epDurSec = epMeta.optInt("duration", 0)
                val epRunTime = if (epDurSec > 0) (epDurSec / 60).coerceAtLeast(1) else null

                episodes.add(
                    buildEpisode("ep::$epId") {
                        this.name = epName
                        this.season = 1
                        this.episode = epNum
                        this.posterUrl = epThumb
                        this.description = epDesc
                        this.runTime = epRunTime
                    }
                )
            }
        }

        // Never return a show with zero free unencrypted episodes
        if (episodes.isEmpty()) return null

        val showId = extractId(root).ifBlank { id }
        return newTvSeriesLoadResponse(title, "show::$showId", TvType.TvSeries, episodes) {
            this.posterUrl = poster
            this.backgroundPosterUrl = backdrop
            this.year = year
            this.plot = plot
            if (genres.isNotEmpty()) this.tags = genres
            if (seasonNames.isNotEmpty()) this.seasonNames = seasonNames
        }
    }

    private fun mapSubLang(raw: String): String {
        return when (raw.trim().uppercase(Locale.ENGLISH)) {
            "ENG", "EN" -> "English"
            "HIN", "HI" -> "Hindi"
            "TAM", "TA" -> "Tamil"
            "TEL", "TE" -> "Telugu"
            "MAL", "ML" -> "Malayalam"
            "KAN", "KN" -> "Kannada"
            "BEN", "BN" -> "Bengali"
            "MAR", "MR" -> "Marathi"
            "GUJ", "GU" -> "Gujarati"
            "PUN", "PA" -> "Punjabi"
            else -> raw.trim().ifBlank { "English" }
        }
    }

    private fun parseMaxHeight(manifest: String): Int {
        var maxH = 0
        for (m in RESOLUTION_REGEX.findAll(manifest)) {
            val h = m.groupValues[1].toIntOrNull() ?: 0
            if (h > maxH) maxH = h
        }
        return maxH
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val (_, videoId) = normalizeIdAndType(data)
        if (videoId.isBlank()) return false

        val json = apiGetJson(
            url = "$API_V2/AGL/1.5/A/ENG/WEB/IN/CONTENT/VIDEOURL/VOD/$videoId",
            playbackSession = true,
        ) ?: return false

        val ro = json.optJSONObject("resultObj") ?: return false
        // Strictly reject encrypted / DRM streams
        if (ro.optBoolean("isEncrypted", false)) return false

        val rawUrl = ro.optString("videoURL").trim()
        if (rawUrl.isBlank() || !rawUrl.startsWith("http")) return false
        if (rawUrl.contains("sonygdrm", ignoreCase = true)) return false

        // Emit real subtitles from API
        val subs = ro.optJSONArray("subtitle")
        if (subs != null) {
            val seenSubs = HashSet<String>()
            for (i in 0 until subs.length()) {
                val s = subs.optJSONObject(i) ?: continue
                val subUrl = s.optString("subtitleUrl").trim()
                if (!subUrl.startsWith("http") || !seenSubs.add(subUrl)) continue
                val langLabel = mapSubLang(s.optString("subtitleLanguageName"))
                subtitleCallback.invoke(
                    newSubtitleFile(langLabel, subUrl) {
                        this.headers = STREAM_HEADERS
                    }
                )
            }
        }

        // Prefer unencrypted HLS (.m3u8) first
        val hlsCandidate = when {
            rawUrl.contains(".m3u8", ignoreCase = true) -> rawUrl
            rawUrl.contains(".mpd", ignoreCase = true) && rawUrl.contains("/DASH/") ->
                rawUrl.replace(".mpd", ".m3u8").replace("/DASH/", "/HLS/")
            else -> null
        }

        if (!hlsCandidate.isNullOrBlank()) {
            val hlsCheck = runCatching {
                val resp = app.get(hlsCandidate, headers = STREAM_HEADERS, timeout = 15L)
                if (resp.isSuccessful) resp.text else null
            }.getOrNull()

            if (
                !hlsCheck.isNullOrBlank() &&
                hlsCheck.contains("#EXTM3U") &&
                !hlsCheck.contains("#EXT-X-KEY", ignoreCase = true)
            ) {
                val maxH = parseMaxHeight(hlsCheck)
                callback.invoke(
                    newExtractorLink(
                        source = name,
                        name = "SonyLIV Free HLS",
                        url = hlsCandidate,
                        type = ExtractorLinkType.M3U8,
                    ) {
                        this.referer = "$mainUrl/"
                        this.headers = STREAM_HEADERS
                        this.quality = if (maxH > 0) maxH else Qualities.Unknown.value
                    }
                )
                return true
            }
        }

        // Fallback to unencrypted DASH (.mpd) only if clean (no ContentProtection)
        if (rawUrl.contains(".mpd", ignoreCase = true)) {
            val mpdCheck = runCatching {
                val resp = app.get(rawUrl, headers = STREAM_HEADERS, timeout = 15L)
                if (resp.isSuccessful) resp.text else null
            }.getOrNull()

            if (
                !mpdCheck.isNullOrBlank() &&
                mpdCheck.contains("<MPD", ignoreCase = true) &&
                !mpdCheck.contains("ContentProtection", ignoreCase = true)
            ) {
                callback.invoke(
                    newExtractorLink(
                        source = name,
                        name = "SonyLIV Free DASH",
                        url = rawUrl,
                        type = ExtractorLinkType.DASH,
                    ) {
                        this.referer = "$mainUrl/"
                        this.headers = STREAM_HEADERS
                        this.quality = Qualities.Unknown.value
                    }
                )
                return true
            }
        }

        return false
    }
}
