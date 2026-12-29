package wot.kinomi.plugins

import android.content.Context
import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class AniyanPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(AniyanProvider())
    }
}

class AniyanProvider : MainAPI() {
    override var mainUrl = "https://aniyan.to"
    override var name = "Aniyan"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override var lang = "en"
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    private fun buildEpisode(epData: String, init: Episode.() -> Unit): Episode =
        newEpisode(url = epData, initializer = init, fix = false)

    companion object {
        private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
        private val API_HEADERS = mapOf(
            "User-Agent" to UA,
            "Accept" to "application/json, text/plain, */*",
            "Referer" to "https://aniyan.to/"
        )
        private const val MEGAPLAY_ENC_KEY = "i?LMTAx0Q6,:}50U"
        private const val MEGAPLAY_ENC_IV = "W0;27ToaUpl_P%'c"
        private const val MEGAPLAY_TOKEN_SECRET = "MpCdnT0k3n!9f2K#xQ7vL5mR8wN1pY4s"
    }

    override val mainPage = mainPageOf(
        mainPage("spotlight", "Spotlight Anime", horizontalImages = true),
        mainPage("trending", "Trending Now"),
        mainPage("latest", "Latest Episodes"),
        mainPage("popular", "Most Popular"),
        mainPage("new", "New Releases"),
        mainPage("ongoing", "Currently Airing"),
        mainPage("completed", "Completed Series"),
    )

    private fun enc(v: String): String = URLEncoder.encode(v, "UTF-8")

    private suspend fun getJson(url: String, headers: Map<String, String> = API_HEADERS): JSONObject? {
        return runCatching {
            val resp = app.get(url, headers = headers, timeout = 20L)
            if (resp.code in 200..299 && resp.text.isNotBlank()) JSONObject(resp.text) else null
        }.getOrNull()
    }

    private fun stripHtml(text: String?): String {
        if (text.isNullOrBlank()) return ""
        return text
            .replace(Regex("<[^>]*>"), " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#039;", "'")
            .replace("&#39;", "'")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun isMovieType(t: String?): Boolean = t?.lowercase()?.contains("movie") == true

    private fun toSearchCard(node: JSONObject, horizontal: Boolean = false): SearchResponse? {
        val slug = node.optString("slug").trim()
        if (slug.isBlank() || slug == "null") return null
        val title = listOf("title", "alternative")
            .firstNotNullOfOrNull { node.optString(it).trim().takeIf { v -> v.isNotBlank() && v != "null" } }
            ?: slug
        val poster = node.optString("poster").trim().ifBlank { node.optString("background_image").trim() }
        val bg = node.optString("spotlight_bg").trim()
            .ifBlank { node.optString("background_image").trim() }
            .ifBlank { poster }
        val img = if (horizontal) bg else poster
        if (img.isBlank() || img == "null") return null

        val subCnt = node.optInt("sub_count", -1).let { if (it >= 0) it else node.optInt("is_sub", 0) }
        val dubCnt = node.optInt("dub_count", -1).let { if (it >= 0) it else node.optInt("is_dub", 0) }
        val scoreNum = node.optDouble("score", 0.0)
        val scoreObj = if (!scoreNum.isNaN() && scoreNum > 0.0) Score.from10(scoreNum) else null
        val yearInt = node.optInt("year", 0).takeIf { it > 1900 }
        val tvType = if (isMovieType(node.optString("type"))) TvType.AnimeMovie else TvType.Anime

        return newAnimeSearchResponse(title, slug, tvType, fix = false) {
            this.posterUrl = img
            this.year = yearInt
            this.score = scoreObj
            if (subCnt > 0 || dubCnt > 0) {
                addDubStatus(
                    dubExist = dubCnt > 0,
                    subExist = subCnt > 0,
                    dubEpisodes = dubCnt.takeIf { it > 0 },
                    subEpisodes = subCnt.takeIf { it > 0 }
                )
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val cid = request.data.ifBlank { "trending" }
        val p = maxOf(1, page)

        if (cid == "spotlight") {
            if (p > 1) return newHomePageResponse(request.name, emptyList(), false)
            val data = getJson("$mainUrl/data/home") ?: return newHomePageResponse(request.name, emptyList(), false)
            val animeArr = data.optJSONArray("anime") ?: JSONArray()
            val byId = HashMap<String, JSONObject>()
            for (i in 0 until animeArr.length()) {
                val obj = animeArr.optJSONObject(i) ?: continue
                val id = obj.optString("id")
                if (id.isNotBlank()) byId[id] = obj
            }
            val spotlightIds = data.optJSONObject("lists")?.optJSONArray("spotlight")
            val cards = mutableListOf<SearchResponse>()
            if (spotlightIds != null && spotlightIds.length() > 0) {
                for (i in 0 until spotlightIds.length()) {
                    val id = spotlightIds.optString(i)
                    byId[id]?.let { toSearchCard(it, horizontal = true)?.let { c -> cards.add(c) } }
                }
            }
            if (cards.isEmpty()) {
                for (i in 0 until minOf(10, animeArr.length())) {
                    animeArr.optJSONObject(i)?.let { toSearchCard(it, horizontal = true)?.let { c -> cards.add(c) } }
                }
            }
            return newHomePageResponse(HomePageList(request.name, cards, true), hasNext = false)
        }

        val view = when (cid) {
            "latest", "popular", "new", "ongoing", "completed" -> cid
            else -> "trending"
        }
        val data = getJson("$mainUrl/data/browse?view=${enc(view)}&page=$p")
            ?: return newHomePageResponse(request.name, emptyList(), false)
        val arr = data.optJSONArray("anime") ?: JSONArray()
        val cards = (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { toSearchCard(it, false) }
        }
        val total = data.optInt("total", 0)
        val hasNext = if (total > 0) (p * 21 < total) else (cards.size >= 21)
        return newHomePageResponse(HomePageList(request.name, cards, request.horizontalImages), hasNext = hasNext && cards.isNotEmpty())
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        val data = getJson("$mainUrl/data/suggest?q=${enc(q)}") ?: return emptyList()
        val arr = data.optJSONArray("anime") ?: return emptyList()
        return (0 until minOf(10, arr.length())).mapNotNull { i ->
            arr.optJSONObject(i)?.let { toSearchCard(it, false) }
        }
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val q = query.trim()
        if (q.isBlank()) return newSearchResponseList(emptyList(), false)
        val p = maxOf(1, page)
        val data = getJson("$mainUrl/data/browse?view=search&keyword=${enc(q)}&page=$p")
            ?: return newSearchResponseList(emptyList(), false)
        val arr = data.optJSONArray("anime") ?: JSONArray()
        val cards = (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { toSearchCard(it, false) }
        }
        val total = data.optInt("total", 0)
        val hasNext = if (total > 0) (p * 21 < total) else (cards.size >= 21)
        return newSearchResponseList(cards, hasNext = hasNext && cards.isNotEmpty())
    }

    override suspend fun load(url: String): LoadResponse? {
        val slug = url.trim().removePrefix(mainUrl).removePrefix("/").substringBefore("::")
        if (slug.isBlank()) return null

        val data = getJson("$mainUrl/data/anime?slug=${enc(slug)}") ?: return null
        val animeArr = data.optJSONArray("anime") ?: return null
        val node = animeArr.optJSONObject(0) ?: return null

        val title = listOf("title", "alternative")
            .firstNotNullOfOrNull { node.optString(it).trim().takeIf { v -> v.isNotBlank() && v != "null" } }
            ?: slug
        val poster = node.optString("poster").trim().takeIf { it.isNotBlank() && it != "null" }
        val bg = node.optString("spotlight_bg").trim()
            .ifBlank { node.optString("background_image").trim() }
            .takeIf { it.isNotBlank() && it != "null" } ?: poster
        val isMovie = isMovieType(node.optString("type"))
        val tvType = if (isMovie) TvType.AnimeMovie else TvType.Anime

        val tags = mutableListOf<String>()
        listOf("genres", "studios").forEach { key ->
            val arr = node.optJSONArray(key) ?: return@forEach
            for (i in 0 until arr.length()) {
                val item = arr.opt(i)
                val label = when (item) {
                    is JSONObject -> item.optString("name").ifBlank { item.optString("title") }.ifBlank { item.optString("slug") }
                    is String -> item
                    else -> ""
                }.trim()
                if (label.isNotBlank() && label !in tags) tags.add(label)
            }
        }

        val recs = mutableListOf<SearchResponse>()
        val seenRec = HashSet<String>().apply { add(slug) }
        listOf("related", "seasons").forEach { key ->
            val arr = data.optJSONArray(key) ?: return@forEach
            for (i in 0 until arr.length()) {
                val r = arr.optJSONObject(i) ?: continue
                val rSlug = r.optString("slug").trim()
                if (rSlug.isBlank() || !seenRec.add(rSlug)) continue
                toSearchCard(r, false)?.let { recs.add(it) }
            }
        }

        val chapters = node.optJSONArray("chapters") ?: JSONArray()
        val fallbackMal = node.optString("mal_id").takeIf { it.isNotBlank() && it != "null" }.orEmpty()
        val subEps = mutableListOf<Episode>()
        val dubEps = mutableListOf<Episode>()
        val noneEps = mutableListOf<Episode>()

        for (i in 0 until chapters.length()) {
            val ch = chapters.optJSONObject(i) ?: continue
            val epNo = ch.optInt("chapter_number", i + 1).coerceAtLeast(1)
            val cid = ch.optString("id").takeIf { it.isNotBlank() && it != "null" }.orEmpty()
            val sid = ch.optString("s_id").takeIf { it.isNotBlank() && it != "null" }.orEmpty()
            val malId = ch.optString("mal_id").takeIf { it.isNotBlank() && it != "null" } ?: fallbackMal
            val hasSub = ch.optInt("is_sub", 0) > 0
            val hasDub = ch.optInt("is_dub", 0) > 0
            val epTitle = if (isMovie && chapters.length() == 1) {
                "Full Movie"
            } else {
                ch.optString("title").ifBlank { ch.optString("jp_title") }.trim()
                    .takeIf { it.isNotBlank() && it != "null" } ?: "Episode $epNo"
            }

            val epObj = buildEpisode("$slug::$cid::$sid::$malId::$epNo") {
                this.name = epTitle
                this.season = 1
                this.episode = epNo
                this.posterUrl = bg ?: poster
            }
            if (hasSub) subEps.add(epObj)
            if (hasDub) dubEps.add(epObj)
            if (!hasSub && !hasDub) noneEps.add(epObj)
        }

        val scoreNum = node.optDouble("score", 0.0)
        val durNum = Regex("\\d+").find(node.optString("duration"))?.value?.toIntOrNull()
        val rawStatus = node.optString("status").lowercase()
        val parsedStatus = when {
            "airing" in rawStatus || "ongoing" in rawStatus -> ShowStatus.Ongoing
            "completed" in rawStatus || "finished" in rawStatus -> ShowStatus.Completed
            else -> null
        }

        return newAnimeLoadResponse(title, slug, tvType) {
            this.posterUrl = poster
            this.backgroundPosterUrl = bg
            this.year = node.optInt("year", 0).takeIf { it > 1900 }
            this.plot = stripHtml(node.optString("description").ifBlank { node.optString("short_description") })
            this.duration = durNum
            this.showStatus = parsedStatus
            if (!scoreNum.isNaN() && scoreNum > 0.0) this.score = Score.from10(scoreNum)
            if (tags.isNotEmpty()) this.tags = tags
            if (recs.isNotEmpty()) this.recommendations = recs
            addEpisodes(DubStatus.Subbed, subEps)
            addEpisodes(DubStatus.Dubbed, dubEps)
            if (subEps.isEmpty() && dubEps.isEmpty()) addEpisodes(DubStatus.None, noneEps)
        }
    }

    private fun decryptAesCbc(b64UrlCipher: String): String {
        return runCatching {
            var b64 = b64UrlCipher.trim().replace('-', '+').replace('_', '/')
            val pad = (4 - (b64.length % 4)) % 4
            repeat(pad) { b64 += '=' }
            val cipherBytes = Base64.decode(b64, Base64.DEFAULT)
            val key32 = ByteArray(32).also { dst ->
                val raw = MEGAPLAY_ENC_KEY.toByteArray(Charsets.UTF_8)
                raw.copyInto(dst, endIndex = minOf(32, raw.size))
            }
            val iv16 = ByteArray(16).also { dst ->
                val raw = MEGAPLAY_ENC_IV.toByteArray(Charsets.UTF_8)
                raw.copyInto(dst, endIndex = minOf(16, raw.size))
            }
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key32, "AES"), IvParameterSpec(iv16))
            String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
        }.getOrDefault("")
    }

    private fun b64UrlEncode(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING)

    private fun hmacSha256B64Url(secret: String, data: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return b64UrlEncode(mac.doFinal(data.toByteArray(Charsets.UTF_8)))
    }

    private fun buildSignedCdnUrl(fileUrl: String, audioType: String): String {
        var url = fileUrl.trim()
        if (url.isBlank()) return ""
        val typeParam = if (audioType.equals("dub", ignoreCase = true)) "dub" else "sub"
        if (Regex("/master\\.m3u8(?:\\?|$)", RegexOption.IGNORE_CASE).containsMatchIn(url) &&
            !Regex("[?&]t=").containsMatchIn(url)
        ) {
            url += (if ('?' in url) "&" else "?") + "t=" + enc(typeParam)
        }
        val km = Regex("/([a-f0-9]{32})/([a-f0-9]{32})/", RegexOption.IGNORE_CASE).find(url)
        if (km != null) {
            runCatching {
                val exp = (System.currentTimeMillis() / 1000L) + 90L
                val payload = "$exp|${km.groupValues[1].lowercase()}/${km.groupValues[2].lowercase()}"
                val p64 = b64UrlEncode(payload.toByteArray(Charsets.UTF_8))
                val sig64 = hmacSha256B64Url(MEGAPLAY_TOKEN_SECRET, payload)
                if (p64.isNotBlank() && sig64.isNotBlank()) {
                    val tok = "$p64.$sig64"
                    url += (if ('?' in url) "&" else "?") + "token=" + enc(tok)
                }
            }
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
        val slug = parts.getOrNull(0).orEmpty()
        val chapterId = parts.getOrNull(1).orEmpty()
        val malId = parts.getOrNull(3).orEmpty()
        val epNum = parts.getOrNull(4)?.ifBlank { "1" } ?: "1"

        val serversMap = mutableMapOf<String, MutableList<Pair<String, String>>>()
        if (chapterId.isNotBlank()) {
            val srvResp = getJson(
                "$mainUrl/data/servers?chapter=${enc(chapterId)}",
                headers = mapOf("User-Agent" to UA, "Referer" to "$mainUrl/watch/$slug", "Accept" to "application/json")
            )
            val srvObj = srvResp?.optJSONObject("servers")
            srvObj?.keys()?.forEach { bucket ->
                val arr = srvObj.optJSONArray(bucket) ?: return@forEach
                val list = serversMap.getOrPut(bucket) { mutableListOf() }
                for (i in 0 until arr.length()) {
                    val srv = arr.optJSONObject(i) ?: continue
                    val link = srv.optString("link").trim()
                    val sName = srv.optString("name").ifBlank { "Server" }.trim()
                    if (link.isNotBlank()) list.add(sName to link)
                }
            }
        }

        if (serversMap.isEmpty() && malId.isNotBlank()) {
            serversMap["sub"] = mutableListOf("Vidstream-2" to "https://megaplay.buzz/stream/mal/${enc(malId)}/${enc(epNum)}/sub")
            serversMap["dub"] = mutableListOf("Vidstream-2" to "https://megaplay.buzz/stream/mal/${enc(malId)}/${enc(epNum)}/dub")
        }

        data class SrvTask(val srvName: String, val link: String, val typ: String)
        val tasks = mutableListOf<SrvTask>()
        val seen = HashSet<String>()
        val orderedBuckets = (listOf("sub", "dub", "hsub", "raw") + serversMap.keys).distinct()
        for (typ in orderedBuckets) {
            serversMap[typ].orEmpty().forEach { (srvName, link) ->
                if (seen.add("$link::$typ")) {
                    tasks.add(SrvTask(srvName, link, typ))
                }
            }
        }
        if (tasks.isEmpty()) return false

        val emitMutex = Mutex()
        var foundAny = false

        tasks.amap { task ->
            val origin = Regex("^(https?://[^/]+)", RegexOption.IGNORE_CASE).find(task.link)?.groupValues?.get(1)
                ?: "https://megaplay.buzz"
            val html = runCatching {
                app.get(task.link, headers = mapOf("User-Agent" to UA, "Referer" to "$mainUrl/"), timeout = 15L).text
            }.getOrNull() ?: return@amap
            val dataId = Regex("""data-id="([^"]+)"""").find(html)?.groupValues?.get(1)?.trim() ?: return@amap

            val payload = getJson(
                "$origin/stream/getSources?id=${enc(dataId)}&platform=OTHER&st=other",
                headers = mapOf(
                    "User-Agent" to UA,
                    "Referer" to task.link,
                    "X-Requested-With" to "XMLHttpRequest",
                    "Accept" to "application/json, text/plain, */*"
                )
            ) ?: return@amap

            var rawFile = when (val sObj = payload.opt("sources")) {
                is JSONObject -> sObj.optString("file").trim()
                is JSONArray -> sObj.optJSONObject(0)?.optString("file")?.trim().orEmpty()
                else -> ""
            }
            if (rawFile.isBlank() && payload.has("enc")) {
                val dec = decryptAesCbc(payload.optString("enc"))
                rawFile = runCatching { JSONObject(dec).optString("file").trim() }.getOrDefault("")
            }
            if (rawFile.isBlank()) return@amap

            val signedUrl = buildSignedCdnUrl(rawFile, task.typ)
            if (signedUrl.isBlank()) return@amap

            val streamHeaders = mapOf("User-Agent" to UA, "Origin" to origin, "Referer" to "$origin/")
            val m3u8Check = runCatching { app.get(signedUrl, headers = streamHeaders, timeout = 12L) }.getOrNull()
            val code = m3u8Check?.code ?: 0
            if (code == 400 || code == 403 || code == 404 || code == 410 || code >= 500) return@amap
            val m3u8Body = m3u8Check?.text.orEmpty()
            if (code in 200..299 && m3u8Body.isNotBlank() && "#EXTM3U" !in m3u8Body) return@amap
            val maxH = Regex("RESOLUTION=\\d+x(\\d+)", RegexOption.IGNORE_CASE)
                .findAll(m3u8Body).mapNotNull { it.groupValues[1].toIntOrNull() }.maxOrNull()
                ?: Qualities.Unknown.value

            val subs = mutableListOf<Pair<String, String>>()
            payload.optJSONArray("tracks")?.let { tArr ->
                for (i in 0 until tArr.length()) {
                    val tr = tArr.optJSONObject(i) ?: continue
                    if (tr.optString("kind").equals("thumbnails", ignoreCase = true)) continue
                    val u = tr.optString("file").ifBlank { tr.optString("url") }.trim()
                    if (u.isBlank()) continue
                    val lbl = tr.optString("label").ifBlank { "English" }.trim()
                    subs.add(lbl to u)
                }
            }

            val cleanName = "${task.srvName} [${task.typ.uppercase()}]"
            emitMutex.withLock {
                for ((slbl, su) in subs) {
                    subtitleCallback.invoke(newSubtitleFile(slbl, su) { this.headers = streamHeaders })
                }
                callback.invoke(
                    newExtractorLink(name, cleanName, signedUrl, ExtractorLinkType.M3U8) {
                        this.referer = "$origin/"
                        this.headers = streamHeaders
                        this.quality = maxH
                    }
                )
                foundAny = true
            }
        }

        return foundAny
    }
}
