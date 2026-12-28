package wot.kairo.provider.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.jsoup.Jsoup
import wot.kairo.provider.engine.KinomiHttp
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

data class TmdbSuggestion(
    val title: String,
    val mediaType: String,
    val year: String? = null
)

object TmdbSuggestionsApi {
    private val webHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.9"
    )
    private val cache = ConcurrentHashMap<String, List<TmdbSuggestion>>()

    private data class Candidate(
        val title: String,
        val mediaType: String,
        val year: String?,
        val popularity: Double,
        val sourceWeight: Double
    )

    suspend fun suggest(rawQuery: String, limit: Int = 8): List<TmdbSuggestion> {
        val query = rawQuery.trim()
        if (query.length < 2) return emptyList()
        val cacheKey = query.lowercase()
        cache[cacheKey]?.let { return it.take(limit) }

        val encoded = runCatching { URLEncoder.encode(query, "UTF-8") }.getOrNull() ?: return emptyList()
        val allCandidates = coroutineScope {
            val jobs = listOf(
                async(Dispatchers.IO) { withTimeoutOrNull(4500L) { fetchFromAniList(query) }.orEmpty() },
                async(Dispatchers.IO) { withTimeoutOrNull(4500L) { fetchFromMalPrefix(encoded) }.orEmpty() },
                async(Dispatchers.IO) { withTimeoutOrNull(4500L) { fetchFromTmdbWeb(encoded) }.orEmpty() }
            )
            jobs.awaitAll().flatten()
        }
        if (allCandidates.isEmpty()) return emptyList()

        val normalizedQuery = query.lowercase()
        data class Merged(
            val title: String,
            val mediaType: String,
            var year: String?,
            var score: Double,
            var hitCount: Int
        )

        val mergedMap = LinkedHashMap<String, Merged>()
        for (cand in allCandidates) {
            val cleanTitle = cand.title.trim()
            if (cleanTitle.isBlank()) continue
            val key = "${cleanTitle.lowercase().replace(Regex("[^a-z0-9\\s]"), "").trim()}|${cand.mediaType}"
            val lower = cleanTitle.lowercase()
            val prefixBonus = when {
                lower == normalizedQuery -> 500.0
                lower.startsWith(normalizedQuery) -> 220.0
                lower.contains(normalizedQuery) -> 80.0
                else -> 0.0
            }
            val itemScore = cand.sourceWeight + (cand.popularity.coerceAtMost(500.0) * 0.25) + prefixBonus
            val existing = mergedMap[key]
            if (existing == null) {
                mergedMap[key] = Merged(cleanTitle, cand.mediaType, cand.year, itemScore, 1)
            } else {
                existing.hitCount += 1
                existing.score += cand.sourceWeight * 0.65
                if (existing.year.isNullOrBlank() && !cand.year.isNullOrBlank()) {
                    existing.year = cand.year
                }
            }
        }

        val ranked = mergedMap.values
            .sortedWith(compareByDescending<Merged> { it.hitCount > 1 }.thenByDescending { it.score })
            .take(limit)
            .map { TmdbSuggestion(title = it.title, mediaType = it.mediaType, year = it.year) }

        if (ranked.isNotEmpty()) {
            if (cache.size > 140) cache.clear()
            cache[cacheKey] = ranked
        }
        return ranked
    }

    private fun fetchFromTmdbWeb(encodedQuery: String): List<Candidate> {
        return try {
            val url = "https://www.themoviedb.org/search?query=$encodedQuery"
            val html = KinomiHttp.get(url, headers = webHeaders, timeoutSec = 5L, cacheMinutes = 15).body
            if (html.isBlank()) return emptyList()
            val doc = Jsoup.parse(html)
            val cards = doc.select("div.card.v4.tight, div.search_results div.card")
            val results = ArrayList<Candidate>(10)
            cards.forEachIndexed { idx, card ->
                val link = card.selectFirst("a.result[href], div.title a[href]") ?: return@forEachIndexed
                val href = link.attr("href")
                val mediaType = when {
                    href.contains("/movie/") -> "movie"
                    href.contains("/tv/") -> "tv"
                    else -> return@forEachIndexed
                }
                val title = card.selectFirst("h2")?.text()?.trim() ?: link.text().trim()
                if (title.isBlank()) return@forEachIndexed
                val rawDate = card.selectFirst("span.release_date")?.text()?.trim().orEmpty()
                val year = Regex("\\b(19\\d{2}|20\\d{2})\\b").find(rawDate)?.groupValues?.getOrNull(1)
                results.add(Candidate(title, mediaType, year, (100.0 - idx * 5.0).coerceAtLeast(10.0), 105.0))
            }
            results
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun fetchFromAniList(query: String): List<Candidate> {
        return try {
            val gql = """
                query (${"$"}s: String, ${"$"}n: Int) {
                  Page(perPage: ${"$"}n) {
                    media(search: ${"$"}s, type: ANIME, sort: [SEARCH_MATCH, POPULARITY_DESC]) {
                      title { english romaji }
                      format
                      startDate { year }
                      popularity
                    }
                  }
                }
            """.trimIndent()
            val payload = JSONObject().apply {
                put("query", gql)
                put("variables", JSONObject().apply {
                    put("s", query)
                    put("n", 8)
                })
            }.toString()
            val resp = KinomiHttp.post(
                url = "https://graphql.anilist.co",
                headers = mapOf(
                    "Accept" to "application/json",
                    "Content-Type" to "application/json",
                    "User-Agent" to webHeaders["User-Agent"]!!
                ),
                body = payload,
                timeoutSec = 5L
            )
            if (resp.status !in 200..299 || resp.body.isBlank()) return emptyList()
            val mediaArr = JSONObject(resp.body)
                .optJSONObject("data")
                ?.optJSONObject("Page")
                ?.optJSONArray("media") ?: return emptyList()
            buildList {
                for (i in 0 until mediaArr.length()) {
                    val m = mediaArr.optJSONObject(i) ?: continue
                    val titleObj = m.optJSONObject("title") ?: continue
                    val english = titleObj.optString("english", "").trim().takeIf { it.isNotBlank() && it != "null" }
                    val romaji = titleObj.optString("romaji", "").trim().takeIf { it.isNotBlank() && it != "null" }
                    val title = english ?: romaji ?: continue
                    val format = m.optString("format", "").uppercase()
                    val mediaType = if (format == "MOVIE") "movie" else "tv"
                    val year = m.optJSONObject("startDate")
                        ?.optInt("year", 0)
                        ?.takeIf { it in 1920..2035 }
                        ?.toString()
                    val pop = m.optInt("popularity", 0).toDouble() / 1000.0
                    add(Candidate(title, mediaType, year, pop, 120.0))
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun fetchFromMalPrefix(encodedQuery: String): List<Candidate> {
        return try {
            val url = "https://myanimelist.net/search/prefix.json?type=anime&keyword=$encodedQuery&v=1"
            val text = KinomiHttp.get(
                url = url,
                headers = webHeaders + ("Accept" to "application/json"),
                timeoutSec = 5L,
                cacheMinutes = 15
            ).body
            if (!text.trimStart().startsWith("{")) return emptyList()
            val categories = JSONObject(text).optJSONArray("categories") ?: return emptyList()
            val results = ArrayList<Candidate>(8)
            for (c in 0 until categories.length()) {
                val cat = categories.optJSONObject(c) ?: continue
                val items = cat.optJSONArray("items") ?: continue
                for (i in 0 until items.length()) {
                    val obj = items.optJSONObject(i) ?: continue
                    val name = obj.optString("name", "").trim()
                    if (name.isBlank()) continue
                    val payload = obj.optJSONObject("payload")
                    val rawMediaType = payload?.optString("media_type", "").orEmpty()
                    val mediaType = if (rawMediaType.equals("Movie", ignoreCase = true)) "movie" else "tv"
                    val aired = payload?.optString("aired", "").orEmpty()
                    val year = Regex("\\b(19\\d{2}|20\\d{2})\\b").find(aired)?.groupValues?.getOrNull(1)
                    results.add(Candidate(name, mediaType, year, (60.0 - i * 4.0).coerceAtLeast(10.0), 95.0))
                }
            }
            results
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            emptyList()
        }
    }
}
