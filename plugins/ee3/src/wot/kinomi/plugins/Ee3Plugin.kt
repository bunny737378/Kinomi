package wot.kinomi.plugins

import android.app.AlertDialog
import android.content.Context
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.FormBody
import okhttp3.MultipartBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.Calendar

class Ee3Plugin : Plugin() {
    override fun load(context: Context) {
        val provider = Ee3Provider()
        registerMainAPI(provider)
        openSettings = { ctx ->
            provider.showAccountDialog(ctx)
        }
    }
}

class Ee3Provider : MainAPI() {
    override var mainUrl = "https://ee3.me"
    override var name = "EE3"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override var lang = "en"
    override val supportedTypes = setOf(TvType.Movie)

    companion object {
        private const val TMDB_W500 = "https://image.tmdb.org/t/p/w500"
        private const val TMDB_W1280 = "https://image.tmdb.org/t/p/w1280"
        private const val UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        private const val INVITE_CODE = "mpgh"

        private const val KEY_USER = "kinomi_ee3_user"
        private const val KEY_PASS = "kinomi_ee3_pass"
        private const val KEY_COOKIE = "kinomi_ee3_cookie"
        private const val KEY_COOKIE_EXP = "kinomi_ee3_cookie_exp"

        private val authMutex = Mutex()

        private val LANG_NAMES = mapOf(
            "en" to "English", "es" to "Spanish", "fr" to "French", "de" to "German",
            "it" to "Italian", "pt" to "Portuguese", "hi" to "Hindi", "ja" to "Japanese",
            "ko" to "Korean", "zh" to "Chinese", "ru" to "Russian", "ar" to "Arabic",
            "nl" to "Dutch", "sv" to "Swedish", "pl" to "Polish", "tr" to "Turkish",
            "ta" to "Tamil", "te" to "Telugu"
        )
    }

    override val mainPage = mainPageOf(
        mainPage("hp:Trending", "Trending", horizontalImages = true),
        mainPage("hp:recently_added", "Recently Added"),
        mainPage("hp:Popular", "Popular Movies"),
        mainPage("hp:Top Rated", "Top Rated"),
        mainPage("hp:New Releases", "New Releases"),
        mainPage("hp:genre:Action", "Action"),
        mainPage("hp:genre:Thriller", "Thriller"),
        mainPage("hp:genre:Comedy", "Comedy"),
        mainPage("hp:genre:Drama", "Drama"),
        mainPage("hp:genre:Science Fiction", "Sci-Fi"),
        mainPage("hp:genre:Horror", "Horror"),
        mainPage("hp:Hidden Gems", "Hidden Gems"),
        mainPage("hp:Quick Watches", "Quick Watches"),
    )

    fun showAccountDialog(ctx: Context) {
        val currentUser = CloudStreamApp.getKey<String>(KEY_USER).orEmpty()
        val currentPass = CloudStreamApp.getKey<String>(KEY_PASS).orEmpty()

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (16 * ctx.resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, 0)
        }
        val info = TextView(ctx).apply {
            text = if (currentUser.isNotBlank()) {
                "Signed in as: $currentUser (auto-created or custom account). You can override credentials below or tap Reset to auto-register a new account."
            } else {
                "An account is automatically created on first use, or enter your existing EE3 credentials below:"
            }
            textSize = 13f
        }
        val userField = EditText(ctx).apply {
            hint = "Username"
            setText(currentUser)
        }
        val passField = EditText(ctx).apply {
            hint = "Password"
            setText(currentPass)
        }
        container.addView(info)
        container.addView(userField)
        container.addView(passField)

        AlertDialog.Builder(ctx)
            .setTitle("EE3 Account")
            .setView(container)
            .setPositiveButton("Save") { _, _ ->
                val u = userField.text?.toString()?.trim().orEmpty()
                val p = passField.text?.toString()?.trim().orEmpty()
                if (u.isNotBlank() && p.isNotBlank()) {
                    CloudStreamApp.setKey(KEY_USER, u)
                    CloudStreamApp.setKey(KEY_PASS, p)
                    CloudStreamApp.removeKey(KEY_COOKIE)
                    CloudStreamApp.removeKey(KEY_COOKIE_EXP)
                    android.widget.Toast.makeText(ctx, "Saved EE3 credentials", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
            .setNeutralButton("Auto-Generate New") { _, _ ->
                CloudStreamApp.removeKey(KEY_USER)
                CloudStreamApp.removeKey(KEY_PASS)
                CloudStreamApp.removeKey(KEY_COOKIE)
                CloudStreamApp.removeKey(KEY_COOKIE_EXP)
                android.widget.Toast.makeText(ctx, "A new EE3 account will be created automatically", android.widget.Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun enc(v: String): String = URLEncoder.encode(v, "UTF-8")

    private fun randomCreds(): Pair<String, String> {
        val alpha = "abcdefghijklmnopqrstuvwxyz0123456789"
        val passChars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        val rng = SecureRandom()
        val u = buildString {
            append('u')
            repeat(14) { append(alpha[rng.nextInt(alpha.length)]) }
        }
        val p = buildString {
            repeat(15) { append(passChars[rng.nextInt(passChars.length)]) }
        }
        return u to p
    }

    private fun extractSessionCookie(headers: okhttp3.Headers): String {
        for (sc in headers.values("Set-Cookie")) {
            val m = Regex("""(session=[^;\s,]+)""", RegexOption.IGNORE_CASE).find(sc)
            if (m != null) return m.groupValues[1]
        }
        return ""
    }

    private fun clearSession() {
        CloudStreamApp.removeKey(KEY_COOKIE)
        CloudStreamApp.removeKey(KEY_COOKIE_EXP)
    }

    private suspend fun signupAndLogin(): String {
        val (user, pass) = randomCreds()
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("username", user)
            .addFormDataPart("email", "$user@gmail.com")
            .addFormDataPart("password", pass)
            .addFormDataPart("code", INVITE_CODE)
            .build()

        val resp = runCatching {
            app.post(
                "$mainUrl/register?/register",
                headers = mapOf(
                    "User-Agent" to UA,
                    "Origin" to mainUrl,
                    "Referer" to "$mainUrl/register",
                    "x-sveltekit-action" to "true",
                    "Accept" to "application/json"
                ),
                requestBody = body,
                timeout = 20L
            )
        }.getOrNull()

        if (resp != null && resp.code in 200..399 && !resp.text.contains("\"type\":\"failure\"")) {
            CloudStreamApp.setKey(KEY_USER, user)
            CloudStreamApp.setKey(KEY_PASS, pass)
            val cookie = extractSessionCookie(resp.okhttpResponse.headers)
            if (cookie.isNotBlank()) {
                val exp = System.currentTimeMillis() + 6L * 24L * 3600L * 1000L
                CloudStreamApp.setKey(KEY_COOKIE, cookie)
                CloudStreamApp.setKey(KEY_COOKIE_EXP, exp.toString())
                return cookie
            }
            return loginWith(user, pass)
        }
        return ""
    }

    private suspend fun loginWith(user: String, pass: String): String {
        val form = FormBody.Builder()
            .add("username", user)
            .add("password", pass)
            .add("redirectTo", "")
            .build()
        val resp = runCatching {
            app.post(
                "$mainUrl/login",
                headers = mapOf(
                    "User-Agent" to UA,
                    "Origin" to mainUrl,
                    "Referer" to "$mainUrl/login",
                    "x-sveltekit-action" to "true",
                    "Accept" to "application/json"
                ),
                requestBody = form,
                timeout = 20L
            )
        }.getOrNull() ?: return ""

        val cookie = extractSessionCookie(resp.okhttpResponse.headers)
        if (cookie.isNotBlank() && resp.code in 200..399) {
            val exp = System.currentTimeMillis() + 6L * 24L * 3600L * 1000L
            CloudStreamApp.setKey(KEY_COOKIE, cookie)
            CloudStreamApp.setKey(KEY_COOKIE_EXP, exp.toString())
            return cookie
        }
        return ""
    }

    private suspend fun ensureCookie(forceRefresh: Boolean = false): String = authMutex.withLock {
        if (!forceRefresh) {
            val saved = CloudStreamApp.getKey<String>(KEY_COOKIE).orEmpty()
            val exp = CloudStreamApp.getKey<String>(KEY_COOKIE_EXP)?.toLongOrNull() ?: 0L
            if (saved.isNotBlank() && System.currentTimeMillis() < exp - 60_000L) {
                return@withLock saved
            }
        }
        val user = CloudStreamApp.getKey<String>(KEY_USER).orEmpty().trim()
        val pass = CloudStreamApp.getKey<String>(KEY_PASS).orEmpty().trim()
        if (user.isNotBlank() && pass.isNotBlank()) {
            val logged = loginWith(user, pass)
            if (logged.isNotBlank()) return@withLock logged
        }
        signupAndLogin()
    }

    private fun isLoginRedirect(body: String): Boolean {
        val head = body.take(600).lowercase()
        return "<title>login" in head || "name=\"username\"" in head || "placeholder=\"username\"" in head
    }

    private suspend fun ee3GetJson(url: String): JSONObject? {
        var cookie = ensureCookie(false)
        if (cookie.isBlank()) return null
        repeat(2) { attempt ->
            val resp = runCatching {
                app.get(
                    url,
                    headers = mapOf("User-Agent" to UA, "Cookie" to cookie, "Accept" to "application/json"),
                    timeout = 20L
                )
            }.getOrNull()
            if (resp != null && resp.code in 200..299 && resp.text.isNotBlank() && !isLoginRedirect(resp.text)) {
                return runCatching { JSONObject(resp.text) }.getOrNull()
            }
            if (attempt == 0 && (resp == null || resp.code == 401 || resp.code == 403 || isLoginRedirect(resp.text))) {
                clearSession()
                cookie = ensureCookie(true)
                if (cookie.isBlank()) return null
            }
        }
        return null
    }

    private suspend fun ee3GetArray(url: String): JSONArray? {
        var cookie = ensureCookie(false)
        if (cookie.isBlank()) return null
        repeat(2) { attempt ->
            val resp = runCatching {
                app.get(
                    url,
                    headers = mapOf("User-Agent" to UA, "Cookie" to cookie, "Accept" to "application/json"),
                    timeout = 20L
                )
            }.getOrNull()
            if (resp != null && resp.code in 200..299 && resp.text.isNotBlank() && !isLoginRedirect(resp.text)) {
                return runCatching { JSONArray(resp.text) }.getOrNull()
            }
            if (attempt == 0) {
                clearSession()
                cookie = ensureCookie(true)
                if (cookie.isBlank()) return null
            }
        }
        return null
    }

    private suspend fun ee3PostJson(url: String, jsonBody: String, refererPath: String): JSONObject? {
        var cookie = ensureCookie(false)
        if (cookie.isBlank()) return null
        repeat(2) { attempt ->
            val resp = runCatching {
                app.post(
                    url,
                    headers = mapOf(
                        "User-Agent" to UA,
                        "Cookie" to cookie,
                        "Origin" to mainUrl,
                        "Referer" to "$mainUrl$refererPath",
                        "Content-Type" to "application/json",
                        "Accept" to "application/json"
                    ),
                    json = JSONObject(jsonBody).let { obj ->
                        val m = mutableMapOf<String, Any>()
                        obj.keys().forEach { k -> m[k] = obj.get(k) }
                        m
                    },
                    timeout = 20L
                )
            }.getOrNull()
            if (resp != null && resp.code in 200..299 && resp.text.isNotBlank() && !isLoginRedirect(resp.text)) {
                return runCatching { JSONObject(resp.text) }.getOrNull()
            }
            if (attempt == 0 && (resp == null || resp.code == 401 || resp.code == 403 || isLoginRedirect(resp.text))) {
                clearSession()
                cookie = ensureCookie(true)
                if (cookie.isBlank()) return null
            }
        }
        return null
    }

    private fun decodeSvelteValue(dataArr: JSONArray, rawVal: Any?, depth: Int = 0): Any? {
        if (depth > 14 || rawVal == null || rawVal === JSONObject.NULL) return null
        if (rawVal is Int) {
            if (rawVal < 0 || rawVal >= dataArr.length()) return rawVal
            return decodeSvelteRaw(dataArr, dataArr.opt(rawVal), depth + 1)
        }
        return decodeSvelteRaw(dataArr, rawVal, depth + 1)
    }

    private fun decodeSvelteRaw(dataArr: JSONArray, v: Any?, depth: Int): Any? {
        if (v == null || v === JSONObject.NULL) return null
        return when (v) {
            is Boolean, is Number, is String -> v
            is JSONArray -> {
                if (v.length() == 2 && (v.optString(0) == "Date" || v.optString(0) == "URL")) {
                    v.opt(1)
                } else if (v.length() == 2 && v.optString(0) == "Set" && v.optJSONArray(1) != null) {
                    val inner = v.getJSONArray(1)
                    JSONArray().apply {
                        for (i in 0 until inner.length()) put(decodeSvelteValue(dataArr, inner.opt(i), depth + 1))
                    }
                } else {
                    JSONArray().apply {
                        for (i in 0 until v.length()) put(decodeSvelteValue(dataArr, v.opt(i), depth + 1))
                    }
                }
            }
            is JSONObject -> {
                JSONObject().apply {
                    v.keys().forEach { k -> put(k, decodeSvelteValue(dataArr, v.opt(k), depth + 1)) }
                }
            }
            else -> v
        }
    }

    private fun decodePageNode(json: JSONObject?, nodeIndex: Int = 2): JSONObject? {
        val nodes = json?.optJSONArray("nodes") ?: return null
        val node = nodes.optJSONObject(nodeIndex) ?: return null
        val dataArr = node.optJSONArray("data") ?: return null
        if (dataArr.length() == 0) return null
        return decodeSvelteValue(dataArr, 0, 0) as? JSONObject
    }

    private fun toSearchCard(item: JSONObject, horizontal: Boolean): SearchResponse? {
        val id = item.optString("id").trim()
        if (id.isBlank()) return null
        val td = item.optJSONObject("tmdb_data") ?: item
        val title = td.optString("title").ifBlank { item.optString("title") }.trim()
        if (title.isBlank()) return null
        val pPath = td.optString("poster_path").ifBlank { item.optString("poster_path") }.takeIf { it.isNotBlank() && it != "null" }
        val bPath = td.optString("backdrop_path").ifBlank { item.optString("backdrop_path") }.takeIf { it.isNotBlank() && it != "null" }
        val img = if (horizontal) {
            bPath?.let { TMDB_W1280 + it } ?: pPath?.let { TMDB_W500 + it }
        } else {
            pPath?.let { TMDB_W500 + it } ?: bPath?.let { TMDB_W1280 + it }
        } ?: return null
        val yearInt = td.optString("release_date").ifBlank { item.optString("release_date") }.take(4).toIntOrNull()?.takeIf { it > 1900 }
        val vote = td.optDouble("vote_average", 0.0).takeIf { !it.isNaN() && it > 0.0 }
            ?: item.optDouble("vote_average", 0.0).takeIf { !it.isNaN() && it > 0.0 }
        return newMovieSearchResponse(title, "ee3::$id", TvType.Movie, fix = false) {
            this.posterUrl = img
            this.year = yearInt
            if (vote != null) this.score = Score.from10(vote)
        }
    }

    private fun feedQueryUrl(feedName: String, page: Int): String {
        val yr = Calendar.getInstance().get(Calendar.YEAR) - 1
        val base = "$mainUrl/api/movies?perPage=50&page=$page"
        return when {
            feedName == "Popular" -> "$base&sort=-popularity"
            feedName == "Top Rated" -> "$base&sort=-tmdb_data.vote_average&min_vote_count=1000&min_rating=7"
            feedName == "Trending" -> "$base&sort=-vote_count&year_from=$yr"
            feedName == "Quick Watches" -> "$base&sort=-vote_count&max_runtime=100"
            feedName == "Hidden Gems" -> "$base&sort=-tmdb_data.vote_average&max_vote_count=1000&min_rating=7"
            feedName == "recently_added" || feedName == "New Releases" -> "$base&sort=-release_date"
            feedName.startsWith("genre:") -> "$base&genre=${enc(feedName.removePrefix("genre:"))}&sort=-popularity"
            else -> "$base&sort=-popularity"
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val feedName = request.data.removePrefix("hp:")
        if (page == 1 && !feedName.startsWith("genre:") && feedName != "New Releases") {
            val hpJson = ee3GetJson("$mainUrl/__data.json")
            val decoded = decodePageNode(hpJson, 2)
            if (decoded != null) {
                var arr: JSONArray? = null
                if (feedName == "recently_added") {
                    arr = decoded.optJSONArray("recently_added")
                } else {
                    val lists = decoded.optJSONArray("homepage_lists")
                    if (lists != null) {
                        for (i in 0 until lists.length()) {
                            val lst = lists.optJSONObject(i) ?: continue
                            if (lst.optString("name") == feedName) {
                                arr = lst.optJSONObject("expand")?.optJSONArray("movies")
                                break
                            }
                        }
                    }
                }
                if (arr != null && arr.length() >= 15) {
                    val cards = mutableListOf<SearchResponse>()
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { toSearchCard(it, request.horizontalImages)?.let { c -> cards.add(c) } }
                    }
                    if (cards.isNotEmpty()) {
                        return newHomePageResponse(HomePageList(request.name, cards, request.horizontalImages), hasNext = true)
                    }
                }
            }
        }

        val json = ee3GetJson(feedQueryUrl(feedName, page))
            ?: return newHomePageResponse(HomePageList(request.name, emptyList(), request.horizontalImages), hasNext = false)
        val items = json.optJSONArray("items") ?: JSONArray()
        val cards = mutableListOf<SearchResponse>()
        for (i in 0 until items.length()) {
            items.optJSONObject(i)?.let { toSearchCard(it, request.horizontalImages)?.let { c -> cards.add(c) } }
        }
        val totalPages = json.optInt("totalPages", 1)
        return newHomePageResponse(
            HomePageList(request.name, cards, request.horizontalImages),
            hasNext = page < totalPages && cards.isNotEmpty()
        )
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query, 1).items.take(10)

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val q = query.trim()
        if (q.isBlank()) return newSearchResponseList(emptyList(), false)
        val json = ee3GetJson("$mainUrl/api/movies?query=${enc(q)}&page=$page&perPage=50")
            ?: return newSearchResponseList(emptyList(), false)
        val items = json.optJSONArray("items") ?: JSONArray()
        val cards = mutableListOf<SearchResponse>()
        for (i in 0 until items.length()) {
            items.optJSONObject(i)?.let { toSearchCard(it, false)?.let { c -> cards.add(c) } }
        }
        val totalPages = json.optInt("totalPages", 1)
        return newSearchResponseList(cards, hasNext = page < totalPages && cards.isNotEmpty())
    }

    override suspend fun load(url: String): LoadResponse? {
        val id = url.trim().removePrefix(mainUrl).removePrefix("/").removePrefix("ee3::").trim()
        if (id.isBlank()) return null
        val json = ee3GetJson("$mainUrl/movies/${enc(id)}/__data.json") ?: return null
        val decoded = decodePageNode(json, 2) ?: return null
        val movie = decoded.optJSONObject("movie") ?: return null
        val td = movie.optJSONObject("tmdb_data") ?: JSONObject()
        val title = td.optString("title").ifBlank { movie.optString("title") }.ifBlank { "Movie" }
        val pPath = td.optString("poster_path").ifBlank { movie.optString("poster_path") }.takeIf { it.isNotBlank() && it != "null" }
        val bPath = td.optString("backdrop_path").ifBlank { movie.optString("backdrop_path") }.takeIf { it.isNotBlank() && it != "null" }
        val poster = pPath?.let { TMDB_W500 + it }
        val bg = bPath?.let { TMDB_W1280 + it } ?: poster
        val yearInt = td.optString("release_date").ifBlank { movie.optString("release_date") }.take(4).toIntOrNull()?.takeIf { it > 1900 }
        val vote = td.optDouble("vote_average", 0.0)
        val dur = td.optInt("runtime", 0).takeIf { it > 0 } ?: movie.optInt("runtime", 0).takeIf { it > 0 }

        val tagsList = mutableListOf<String>()
        td.optJSONArray("genres")?.let { gArr ->
            for (i in 0 until gArr.length()) {
                gArr.optJSONObject(i)?.optString("name")?.takeIf { it.isNotBlank() }?.let { tagsList.add(it) }
            }
        }
        val actorPairs = mutableListOf<Pair<Actor, String?>>()
        val creditsObj = decoded.optJSONObject("credits")
            ?: movie.optString("credits").takeIf { it.startsWith("{") }?.let { runCatching { JSONObject(it) }.getOrNull() }
        val castArr = creditsObj?.optJSONArray("cast") ?: decoded.optJSONArray("credits") ?: JSONArray()
        for (i in 0 until minOf(castArr.length(), 16)) {
            val a = castArr.optJSONObject(i) ?: continue
            val an = a.optString("name").trim()
            if (an.isNotBlank()) {
                val aImg = a.optString("profile_path").takeIf { it.isNotBlank() && it != "null" }?.let { TMDB_W500 + it }
                actorPairs.add(Actor(an, aImg) to a.optString("character").takeIf { it.isNotBlank() && it != "null" })
            }
        }

        return newMovieLoadResponse(title, "ee3::$id", TvType.Movie, id) {
            this.posterUrl = poster
            this.backgroundPosterUrl = bg
            this.year = yearInt
            this.plot = td.optString("overview")
            this.duration = dur
            if (!vote.isNaN() && vote > 0.0) this.score = Score.from10(vote)
            if (tagsList.isNotEmpty()) this.tags = tagsList
            if (actorPairs.isNotEmpty()) addActors(actorPairs)
        }
    }

    private suspend fun ensureReadyStatus(id: String, initialStatus: JSONObject?): JSONObject? {
        var st = initialStatus ?: JSONObject()
        if (st.optString("state") == "ready" && st.optString("localUrl").isNotBlank()) return st
        val moviePath = "/movies/${enc(id)}"
        val playUrl = "$mainUrl/api/movies/${enc(id)}/play"
        val statusUrl = "$mainUrl/api/movies/${enc(id)}/status"

        if (st.optString("state") == "failed" && !st.optBoolean("retryable", true)) return null

        val state0 = st.optString("state")
        if (state0.isBlank() || state0 == "none" || (state0 == "failed" && st.optBoolean("retryable", true))) {
            val res = ee3PostJson(playUrl, """{"retry":${state0 == "failed"}}""", moviePath)
            res?.optJSONObject("data")?.let { st = it }
            if (st.optString("state") == "ready" && st.optString("localUrl").isNotBlank()) return st
            if (st.optString("state") == "failed" && !st.optBoolean("retryable", true)) return null
        }

        var retriedOnce = (st.optString("state") == "failed")
        for (i in 0 until 140) {
            delay(2500L)
            val polled = ee3GetJson(statusUrl) ?: continue
            st = polled
            val sName = st.optString("state")
            if (sName == "ready" && st.optString("localUrl").isNotBlank()) return st
            if (sName == "failed") {
                if (st.optBoolean("retryable", false) && !retriedOnce) {
                    retriedOnce = true
                    ee3PostJson(playUrl, """{"retry":true}""", moviePath)?.optJSONObject("data")?.let { st = it }
                    if (st.optString("state") == "ready" && st.optString("localUrl").isNotBlank()) return st
                    continue
                }
                return null
            }
            if (sName == "none") {
                ee3PostJson(playUrl, """{"retry":false}""", moviePath)?.optJSONObject("data")?.let { st = it }
                if (st.optString("state") == "ready" && st.optString("localUrl").isNotBlank()) return st
                if (st.optString("state") == "failed" && !st.optBoolean("retryable", true)) return null
            }
        }
        return null
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val id = data.trim().removePrefix(mainUrl).removePrefix("/").removePrefix("ee3::").trim()
        if (id.isBlank()) return false

        val cookie = ensureCookie(false)
        if (cookie.isBlank()) return false

        val json = ee3GetJson("$mainUrl/movies/${enc(id)}/__data.json") ?: return false
        val decoded = decodePageNode(json, 2) ?: return false

        val st = ensureReadyStatus(id, decoded.optJSONObject("status")) ?: return false
        val freshCookie = ensureCookie(false)
        if (freshCookie.isBlank()) return false

        val localUrl = st.optString("localUrl").trim()
        if (localUrl.isBlank()) return false
        val streamUrl = if (localUrl.startsWith("http")) localUrl else "$mainUrl$localUrl"
        val qualityStr = st.optString("quality").trim().ifBlank { "1080p" }
        val qVal = Regex("""(\d+)p""", RegexOption.IGNORE_CASE).find(qualityStr)?.groupValues?.get(1)?.toIntOrNull()
            ?: Qualities.P1080.value

        val movie = decoded.optJSONObject("movie") ?: JSONObject()
        val td = movie.optJSONObject("tmdb_data") ?: JSONObject()
        val tmdbId = movie.optString("tmdb_id").ifBlank { td.optString("id") }.trim()

        val streamHeaders = mapOf(
            "Cookie" to freshCookie,
            "Referer" to "$mainUrl/movies/${enc(id)}",
            "User-Agent" to UA
        )

        // Fetch and emit subtitles BEFORE callback so stream carries subtitles immediately
        if (tmdbId.isNotBlank() && tmdbId != "0") {
            var subArr = decoded.optJSONArray("subtitles") ?: JSONArray()
            if (subArr.length() == 0) {
                subArr = ee3GetArray("$mainUrl/api/subtitles/${enc(tmdbId)}") ?: JSONArray()
                if (subArr.length() == 0) {
                    ee3PostJson("$mainUrl/api/subtitles/${enc(tmdbId)}/request", "{}", "/")
                    subArr = ee3GetArray("$mainUrl/api/subtitles/${enc(tmdbId)}") ?: JSONArray()
                }
            }
            for (i in 0 until subArr.length()) {
                val fn = subArr.optString(i).trim()
                if (fn.isBlank()) continue
                val code = fn.substringBefore('.').lowercase().ifBlank { "en" }
                val baseLang = LANG_NAMES[code] ?: code.uppercase()
                val label = if ("synced" in fn.lowercase()) "$baseLang (Synced)" else baseLang
                val subUrl = "$mainUrl/api/subtitles/${enc(tmdbId)}/${enc(fn)}?v=0"
                subtitleCallback.invoke(
                    newSubtitleFile(label, subUrl) {
                        this.headers = streamHeaders
                    }
                )
            }
        }

        callback.invoke(
            newExtractorLink(
                source = name,
                name = "Direct $qualityStr",
                url = streamUrl,
                type = ExtractorLinkType.VIDEO
            ) {
                this.referer = "$mainUrl/movies/${enc(id)}"
                this.headers = streamHeaders
                this.quality = qVal
            }
        )
        return true
    }
}
