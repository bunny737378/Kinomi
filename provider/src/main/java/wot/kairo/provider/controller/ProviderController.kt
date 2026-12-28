package wot.kairo.provider.controller

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import wot.kairo.provider.engine.JsStreamEmitter
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import wot.kairo.provider.data.AddSourceOutcome
import wot.kairo.provider.data.AniSkipClient
import wot.kairo.provider.data.CacheBreakdown
import wot.kairo.provider.data.CacheCategory
import wot.kairo.provider.data.HomeLoadResult
import wot.kairo.provider.data.HomeSection
import wot.kairo.provider.data.InstalledPluginInfo
import wot.kairo.provider.data.MainPageRef
import wot.kairo.provider.data.MediaCardItem
import wot.kairo.provider.data.MetaActorItem
import wot.kairo.provider.data.MetaEpisodeItem
import wot.kairo.provider.data.MetaSeasonGroup
import wot.kairo.provider.data.MetaUiData
import wot.kairo.provider.data.PageLoadResult
import wot.kairo.provider.data.ProviderInfo
import wot.kairo.provider.data.ProviderSearchGroup
import wot.kairo.provider.data.RepoInfo
import wot.kairo.provider.data.SitePluginInfo
import wot.kairo.provider.data.SkipSegmentInfo
import wot.kairo.provider.data.StreamServerItem
import wot.kairo.provider.data.StremioAddonInfo
import wot.kairo.provider.data.SubtitleTrackItem
import wot.kairo.provider.data.TmdbSuggestion
import wot.kairo.provider.data.TmdbSuggestionsApi
import wot.kairo.provider.engine.AddSourceResult
import wot.kairo.provider.engine.ExtensionController
import wot.kairo.provider.engine.InstalledExtensionInfo
import wot.kairo.provider.engine.KinomiHttp
import wot.kairo.provider.engine.PluginIconCache
import wot.kairo.provider.engine.ProviderEntry
import wot.kairo.provider.engine.RepositoryData
import wot.kairo.provider.engine.SitePlugin
import wot.kairo.provider.engine.abbreviateProviderName
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Collections
import javax.net.ssl.SSLHandshakeException

object ProviderController {
    private const val TAG = "ProviderController"
    const val DNS_PREF_KEY = "dns_pref"

    private val facadeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val isBooting: StateFlow<Boolean>
        get() = ExtensionController.isBooting

    val loadingRepos: StateFlow<Set<String>>
        get() = ExtensionController.loadingRepos

    val isPreloadingRepos: StateFlow<Boolean>
        get() = ExtensionController.isPreloadingRepos

    val installingKeys: StateFlow<Set<String>>
        get() = ExtensionController.installingKeys

    private val _cloudflarePendingUrl = MutableStateFlow<String?>(null)
    val cloudflarePendingUrl: StateFlow<String?> = _cloudflarePendingUrl.asStateFlow()

    private val _cloudflareVerificationCounter = MutableStateFlow(0L)
    val cloudflareVerificationCounter: StateFlow<Long> = _cloudflareVerificationCounter.asStateFlow()

    val repositories: StateFlow<List<RepoInfo>> = ExtensionController.repositories
        .map { list -> list.map { it.toRepoInfo() } }
        .stateIn(facadeScope, SharingStarted.Eagerly, emptyList())

    val repoPlugins: StateFlow<Map<String, List<SitePluginInfo>>> = ExtensionController.repoPlugins
        .map { map ->
            map.mapValues { (repoUrl, plugins) ->
                plugins.map { it.toSitePluginInfo(repoUrl) }
            }
        }
        .stateIn(facadeScope, SharingStarted.Eagerly, emptyMap())

    val loadedProviders: StateFlow<List<ProviderInfo>> = ExtensionController.loadedProviders
        .map { list -> list.map { it.toProviderInfo() } }
        .stateIn(facadeScope, SharingStarted.Eagerly, emptyList())

    val activeProvider: StateFlow<ProviderInfo?> = ExtensionController.activeProvider
        .map { it?.toProviderInfo() }
        .stateIn(facadeScope, SharingStarted.Eagerly, null)

    val installedPlugins: StateFlow<List<InstalledPluginInfo>> = ExtensionController.installedPlugins
        .map { list -> list.map { it.toInstalledPluginInfo() } }
        .stateIn(facadeScope, SharingStarted.Eagerly, emptyList())

    private val _stremioAddons = MutableStateFlow<List<StremioAddonInfo>>(emptyList())
    val stremioAddons: StateFlow<List<StremioAddonInfo>> = _stremioAddons.asStateFlow()

    fun attachActivity(activity: Activity) = Unit
    fun detachActivity(activity: Activity) = Unit
    fun shouldAllowPluginDialogNow(): Boolean = false

    suspend fun initialize(context: Context) {
        ExtensionController.initialize(context)
    }

    fun reinitNetworkClients(context: Context) {
        ExtensionController.reinitNetworkClients(context)
    }

    fun playbackOkHttpClient(): OkHttpClient = KinomiHttp.baseClient

    fun clearHttpCache(context: Context): Long =
        ExtensionController.clearHttpCache(context)

    fun getCacheBreakdown(context: Context): CacheBreakdown =
        ExtensionController.getCacheBreakdown(context)

    fun clearCacheCategory(context: Context, category: CacheCategory): Long =
        ExtensionController.clearCacheCategory(context, category)

    fun clearMetaItemCache(urls: Collection<String>) {
        ExtensionController.clearMetaItemCache(urls)
    }

    fun clearPlayerTempCaches(context: Context) {
        ExtensionController.clearPlayerTempCaches(context)
    }

    fun autoClearTempCaches(context: Context, maxAgeMs: Long = 1000L * 60L * 60L * 6L): Long =
        ExtensionController.autoClearTempCaches(context, maxAgeMs)

    suspend fun fetchAniSkipSegments(
        title: String,
        episodeNumber: Int,
        year: Int? = null,
        metaUrl: String? = null,
        isAnimeLike: Boolean = true
    ): List<SkipSegmentInfo> = AniSkipClient.fetchSkipSegments(
        title = title,
        episodeNumber = episodeNumber,
        year = year,
        metaUrl = metaUrl,
        isAnimeLike = isAnimeLike
    )

    fun cancelRepoPreload() = ExtensionController.cancelRepoPreload()

    fun selectProvider(providerKey: String) {
        val entry = ExtensionController.getProviderByKey(providerKey) ?: return
        ExtensionController.selectProvider(entry)
    }

    fun getProviderByKey(providerKey: String?): ProviderInfo? =
        ExtensionController.getProviderByKey(providerKey)?.toProviderInfo()

    fun isPluginInstalled(repoUrl: String, internalName: String, pluginUrl: String): Boolean =
        ExtensionController.isPluginInstalled(repoUrl, internalName, pluginUrl)

    fun installedVersion(repoUrl: String, internalName: String, pluginUrl: String): Int? =
        ExtensionController.installedVersion(repoUrl, internalName, pluginUrl)

    suspend fun preloadAllRepositories(force: Boolean = false) {
        ExtensionController.preloadAllRepositories(force = force)
    }

    suspend fun addSourceFromInput(context: Context, rawInput: String): Result<AddSourceOutcome> {
        return ExtensionController.addSourceFromInput(context, rawInput).map { res ->
            when (res) {
                is AddSourceResult.RepositoryAdded -> AddSourceOutcome.RepositoryAdded(
                    repository = res.repository.toRepoInfo(),
                    plugins = res.plugins.map { it.toSitePluginInfo(res.repository.url) },
                    addedChildRepos = res.addedChildRepos,
                    isMetaRepoSynced = res.isMetaRepoSynced
                )
                is AddSourceResult.DirectPluginInstalled -> AddSourceOutcome.DirectPluginInstalled(
                    pluginName = res.pluginName,
                    addedApis = res.addedApis,
                    addedRepos = res.addedRepos,
                    wasUpdate = res.wasUpdate
                )
            }
        }
    }

    suspend fun loadRepositoryPlugins(repoUrl: String, force: Boolean = false): Result<List<SitePluginInfo>> {
        val repoData = ExtensionController.repositories.value.firstOrNull { it.url == repoUrl }
            ?: RepositoryData(iconUrl = null, name = repoUrl.substringAfterLast('/'), url = repoUrl)
        return ExtensionController.loadRepositoryPlugins(repoData, force = force)
            .map { list -> list.map { it.toSitePluginInfo(repoUrl) } }
    }

    suspend fun installPlugin(context: Context, plugin: SitePluginInfo): Result<String> {
        val sitePlugin = ExtensionController.repoPlugins.value[plugin.repoUrl]
            ?.firstOrNull { it.internalName == plugin.internalName && it.url == plugin.url }
            ?: SitePlugin(
                url = plugin.url,
                status = plugin.status,
                version = plugin.version,
                apiVersion = 1,
                name = plugin.name,
                internalName = plugin.internalName,
                authors = emptyList(),
                description = plugin.description,
                repositoryUrl = plugin.repoUrl,
                language = plugin.language,
                iconUrl = plugin.iconUrl,
                tvTypes = plugin.tvTypes,
                fileSize = null,
                fileHash = null
            )
        return ExtensionController.installPlugin(context, sitePlugin)
    }

    suspend fun uninstallPlugin(filePath: String): Result<Unit> =
        ExtensionController.uninstallPlugin(filePath)

    suspend fun uninstallPlugin(context: Context, repoUrl: String, internalName: String): Result<Unit> =
        ExtensionController.uninstallPlugin(context, repoUrl, internalName)

    suspend fun removeRepository(context: Context, repoUrl: String): Result<Unit> =
        ExtensionController.removeRepository(context, repoUrl)

    fun getPluginSettingValues(context: Context, internalName: String): Map<String, String> =
        ExtensionController.getPluginSettingValues(context, internalName)

    fun savePluginSettingValues(context: Context, internalName: String, values: Map<String, String>) =
        ExtensionController.savePluginSettingValues(context, internalName, values)

    fun clearPluginSettingValues(context: Context, internalName: String) =
        ExtensionController.clearPluginSettingValues(context, internalName)

    fun openPluginSettings(context: Context, filePath: String): Result<Unit> =
        ExtensionController.openPluginSettings(context, filePath)

    suspend fun addStremioAddon(context: Context, rawUrl: String): Result<StremioAddonInfo> =
        Result.failure(UnsupportedOperationException("Use Kinomi JS providers"))

    suspend fun refreshStremioAddon(context: Context, manifestUrl: String): Result<StremioAddonInfo> =
        Result.failure(UnsupportedOperationException("Use Kinomi JS providers"))

    fun toggleStremioAddon(context: Context, manifestUrl: String): Boolean = false
    fun removeStremioAddon(context: Context, manifestUrl: String) = Unit
    fun normalizeStremioManifestUrl(rawUrl: String): String? = null
    fun configureStremioUrlFromRawInput(rawUrl: String): String? = null

    fun getCachedIconPath(context: Context, url: String?): String? =
        PluginIconCache.getCachedIconFile(context, url)?.absolutePath

    fun abbreviateName(name: String): String = abbreviateProviderName(name)

    fun cloudflareHostOf(url: String): String? = null
    fun cloudflareClearanceFor(url: String): String? = null
    fun cloudflareUserAgent(): String = KinomiHttp.DEFAULT_USER_AGENT
    fun isCloudflareChallengeTitle(title: String?): Boolean = false
    fun onCloudflareSolved(url: String) = Unit
    fun dismissCloudflareVerification() = Unit

    // ==================== HOME / CATALOG API ====================

    private data class CatalogEntrySpec(
        val groupKey: String,
        val id: String,
        val title: String,
        val isHorizontal: Boolean,
        val isSpotlight: Boolean
    )

    suspend fun loadHomePageBatched(
        providerKey: String,
        onBatchLoaded: suspend (HomeLoadResult) -> Unit
    ): HomeLoadResult = withContext(Dispatchers.IO) {
        val entry = ExtensionController.getProviderByKey(providerKey)
            ?: return@withContext HomeLoadResult(
                featuredItems = emptyList(),
                sections = emptyList(),
                errorMessage = "Provider is not loaded."
            )

        val runtime = entry.runtime
        val catalogObj = runCatching { JSONObject(runtime.callRequest("catalog")) }.getOrNull()
        val specs = mutableListOf<CatalogEntrySpec>()
        if (catalogObj != null) {
            val keys = catalogObj.keys()
            while (keys.hasNext()) {
                val catKey = keys.next()
                val arr = catalogObj.optJSONArray(catKey) ?: continue
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val id = item.optString("i", "").trim()
                    if (id.isBlank()) continue
                    val title = item.optString("nm", catKey).ifBlank { catKey }
                    val isHoriz = item.optBoolean("horizontal", false) ||
                        catKey.equals("Spotlight", ignoreCase = true)
                    val isSpot = catKey.equals("Spotlight", ignoreCase = true) ||
                        id.equals("slug-trending", ignoreCase = true) ||
                        id.equals("spotlight", ignoreCase = true)
                    specs.add(CatalogEntrySpec(catKey, id, title, isHoriz, isSpot))
                }
            }
        }

        if (specs.isEmpty()) {
            return@withContext HomeLoadResult(
                featuredItems = emptyList(),
                sections = emptyList(),
                errorMessage = "${entry.shortDisplayName} returned an empty catalog."
            )
        }

        var featuredItems = emptyList<MediaCardItem>()
        val fetchedSections = mutableListOf<HomeSection>()
        var lastError: String? = null

        for (batch in specs.chunked(3)) {
            val batchResults = coroutineScope {
                batch.map { spec ->
                    async(Dispatchers.IO) {
                        try {
                            val raw = withTimeoutOrNull(35_000L) {
                                runtime.callRequest("home", mapOf("id" to spec.id, "page" to "1"))
                            } ?: return@async null
                            val respObj = JSONObject(raw)
                            val cards = parseCardsArray(
                                arr = respObj.optJSONArray("data"),
                                apiName = runtime.displayName,
                                apiKey = entry.key,
                                isHorizontal = spec.isHorizontal
                            )
                            val hasNext = respObj.optBoolean("hasNext", false)
                            spec to Pair(cards, hasNext)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            Log.w(TAG, "Home load failed for ${entry.displayName}/${spec.id}", t)
                            lastError = formatFriendlyError(t, entry.shortDisplayName)
                            null
                        }
                    }
                }.awaitAll().filterNotNull()
            }

            var changed = false
            for ((spec, pair) in batchResults) {
                val (cards, hasNext) = pair
                if (cards.isEmpty()) continue
                changed = true
                if (spec.isSpotlight && featuredItems.isEmpty()) {
                    featuredItems = cards.take(8)
                    if (specs.size > 1) continue
                }
                fetchedSections.add(
                    HomeSection(
                        id = "${entry.key}_${spec.id}",
                        title = spec.title,
                        items = cards,
                        isHorizontal = spec.isHorizontal,
                        mainPageRef = MainPageRef(
                            name = spec.title,
                            data = spec.id,
                            horizontalImages = spec.isHorizontal
                        ),
                        hasNext = hasNext
                    )
                )
            }

            if (changed) {
                val deduped = fetchedSections.distinctBy { it.title }
                val effectiveFeatured = if (featuredItems.isNotEmpty()) {
                    featuredItems
                } else {
                    deduped.firstOrNull()?.items?.take(7).orEmpty()
                }
                onBatchLoaded(
                    HomeLoadResult(
                        featuredItems = effectiveFeatured,
                        sections = deduped,
                        errorMessage = null
                    )
                )
            }
        }

        val finalSections = fetchedSections.distinctBy { it.title }
        val finalFeatured = if (featuredItems.isNotEmpty()) {
            featuredItems
        } else {
            finalSections.firstOrNull()?.items?.take(7).orEmpty()
        }

        HomeLoadResult(
            featuredItems = finalFeatured,
            sections = finalSections,
            errorMessage = if (finalSections.isEmpty() && finalFeatured.isEmpty()) {
                lastError ?: "No titles returned by ${entry.shortDisplayName}. Tap Retry."
            } else null
        )
    }

    suspend fun loadHomeCategoryPage(
        apiKey: String,
        apiName: String,
        mainPageRef: MainPageRef,
        page: Int
    ): PageLoadResult = withContext(Dispatchers.IO) {
        val entry = ExtensionController.resolveProvider(apiKey, apiName)
            ?: return@withContext PageLoadResult(emptyList(), hasNext = false)
        val raw = withTimeoutOrNull(35_000L) {
            entry.runtime.callRequest(
                "home",
                mapOf("id" to mainPageRef.data, "page" to page.toString())
            )
        } ?: return@withContext PageLoadResult(emptyList(), hasNext = false)

        val obj = runCatching { JSONObject(raw) }.getOrNull()
            ?: return@withContext PageLoadResult(emptyList(), hasNext = false)
        val items = parseCardsArray(
            arr = obj.optJSONArray("data"),
            apiName = entry.runtime.displayName,
            apiKey = entry.key,
            isHorizontal = mainPageRef.horizontalImages
        )
        PageLoadResult(
            items = items,
            hasNext = obj.optBoolean("hasNext", false) && items.isNotEmpty()
        )
    }

    // ==================== SEARCH & SUGGESTIONS API ====================

    suspend fun suggestTmdb(query: String, limit: Int = 8): List<TmdbSuggestion> =
        TmdbSuggestionsApi.suggest(query, limit)

    fun supportsQuickSearch(providerKey: String?): Boolean {
        val entry = ExtensionController.getProviderByKey(providerKey) ?: return false
        return entry.runtime.hasQuickSearch
    }

    suspend fun quickSearch(providerKey: String, query: String): List<MediaCardItem> =
        withContext(Dispatchers.IO) {
            val entry = ExtensionController.getProviderByKey(providerKey) ?: return@withContext emptyList()
            if (!entry.runtime.hasQuickSearch) return@withContext emptyList()
            val raw = withTimeoutOrNull(12_000L) {
                entry.runtime.callRequest("qsearch", mapOf("searchKey" to query))
            } ?: return@withContext emptyList()
            val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return@withContext emptyList()
            parseCardsArray(obj.optJSONArray("data"), entry.runtime.displayName, entry.key, false).take(8)
        }

    suspend fun searchProvider(
        apiKey: String?,
        apiName: String?,
        query: String,
        page: Int
    ): PageLoadResult = withContext(Dispatchers.IO) {
        val entry = ExtensionController.resolveProvider(apiKey, apiName)
            ?: return@withContext PageLoadResult(emptyList(), hasNext = false)
        val raw = withTimeoutOrNull(35_000L) {
            entry.runtime.callRequest(
                "allsearch",
                mapOf("searchKey" to query, "page" to page.toString())
            )
        } ?: return@withContext PageLoadResult(emptyList(), hasNext = false)
        val obj = runCatching { JSONObject(raw) }.getOrNull()
            ?: return@withContext PageLoadResult(emptyList(), hasNext = false)
        val items = parseCardsArray(obj.optJSONArray("data"), entry.runtime.displayName, entry.key, false)
        PageLoadResult(
            items = items,
            hasNext = obj.optBoolean("hasNext", false) && items.isNotEmpty()
        )
    }

    suspend fun searchAllProvidersRealtime(
        query: String,
        onGroupFound: suspend (ProviderSearchGroup) -> Unit
    ) = withContext(Dispatchers.IO) {
        val providers = ExtensionController.loadedProviders.value
        if (providers.isEmpty()) return@withContext
        coroutineScope {
            providers.map { entry ->
                async(Dispatchers.IO) {
                    try {
                        val raw = withTimeoutOrNull(30_000L) {
                            entry.runtime.callRequest(
                                "allsearch",
                                mapOf("searchKey" to query, "page" to "1")
                            )
                        } ?: return@async
                        val obj = JSONObject(raw)
                        val items = parseCardsArray(
                            obj.optJSONArray("data"),
                            entry.runtime.displayName,
                            entry.key,
                            false
                        )
                        if (items.isNotEmpty()) {
                            onGroupFound(
                                ProviderSearchGroup(
                                    providerKey = entry.key,
                                    displayName = entry.shortDisplayName,
                                    apiName = entry.displayName,
                                    items = items,
                                    hasMore = obj.optBoolean("hasNext", false)
                                )
                            )
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        Log.w(TAG, "Global search error on ${entry.displayName}", t)
                    }
                }
            }.awaitAll()
        }
    }

    // ==================== META & STREAMS API ====================

    suspend fun loadMeta(item: MediaCardItem): MetaUiData = withContext(Dispatchers.IO) {
        val entry = ExtensionController.resolveProvider(item.apiKey, item.apiName)
            ?: throw IllegalStateException("Provider \"${abbreviateProviderName(item.apiName)}\" is not loaded.")
        val runtime = entry.runtime
        val mediaType = if (item.shortType.equals("MOVIE", ignoreCase = true) ||
            item.type.equals("Movie", ignoreCase = true)
        ) "movie" else "tv"

        coroutineScope {
            val metaDef = async(Dispatchers.IO) {
                withTimeoutOrNull(35_000L) {
                    runtime.callRequest("meta", mapOf("id" to item.url, "type" to mediaType))
                }
            }
            val seasonsDef = async(Dispatchers.IO) {
                withTimeoutOrNull(35_000L) {
                    runtime.callRequest("season_info", mapOf("id" to item.url, "type" to mediaType))
                }
            }

            val metaRaw = metaDef.await()
                ?: throw IllegalStateException("${entry.shortDisplayName} timed out loading details.")
            val metaObj = runCatching { JSONObject(metaRaw) }.getOrNull()
                ?: throw IllegalStateException("Invalid response from ${entry.shortDisplayName}.")
            val basic = metaObj.optJSONObject("basic")
                ?: throw IllegalStateException("${entry.shortDisplayName} returned empty metadata.")

            val title = basic.optString("Title", item.title).ifBlank { item.title }
            val resolvedId = basic.optString("Id", item.url).ifBlank { item.url }
            val rawType = basic.optString("Type", mediaType)
            val isMovie = rawType.equals("movie", ignoreCase = true)
            val poster = basic.optString("Img", "").takeIf { it.isNotBlank() } ?: item.posterUrl
            val bg = basic.optString("Bg", "").takeIf { it.isNotBlank() } ?: poster
            val year = basic.optInt("Year", 0).takeIf { it > 1900 } ?: item.year
            val score = basic.optString("Score", "").takeIf { it.isNotBlank() && it != "null" } ?: item.score
            val duration = basic.optInt("Duration", 0).takeIf { it > 0 }
            val rating = basic.optString("Rating", "").takeIf { it.isNotBlank() && it != "null" }
            val status = basic.optString("Status", "").takeIf { it.isNotBlank() && it != "null" }
            val plot = basic.optString("Plot", "")

            val tags = buildList {
                val arr = basic.optJSONArray("Tags")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val t = arr.optString(i, "").trim()
                        if (t.isNotBlank()) add(t)
                    }
                }
            }

            val actors = buildList {
                val arr = metaObj.optJSONArray("actors")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val a = arr.optJSONObject(i) ?: continue
                        val name = a.optString("name", "").trim()
                        if (name.isBlank()) continue
                        add(
                            MetaActorItem(
                                name = name,
                                role = a.optString("role", "").takeIf { it.isNotBlank() },
                                imageUrl = a.optString("img", "").takeIf { it.isNotBlank() }
                            )
                        )
                    }
                }
            }

            val recs = parseCardsArray(
                arr = metaObj.optJSONArray("recommend"),
                apiName = runtime.displayName,
                apiKey = entry.key,
                isHorizontal = false
            )

            val seasonsObj = seasonsDef.await()?.let { runCatching { JSONObject(it) }.getOrNull() }
            val epArr = seasonsObj?.optJSONArray("episodes")
            val parsedEpisodes = mutableListOf<MetaEpisodeItem>()
            if (epArr != null) {
                for (i in 0 until epArr.length()) {
                    val e = epArr.optJSONObject(i) ?: continue
                    val epNo = e.optInt("ep_no", i + 1)
                    val epId = e.optString("id", "").trim()
                    if (epId.isBlank()) continue
                    val epTitle = e.optString("title", "Episode $epNo").ifBlank { "Episode $epNo" }
                    val epImg = e.optString("img", "").takeIf { it.isNotBlank() }
                    val epPlot = e.optString("plot", "").takeIf { it.isNotBlank() }
                    val hasSub = e.optBoolean("hasSub", true)
                    val hasDub = e.optBoolean("hasDub", false)
                    parsedEpisodes.add(
                        MetaEpisodeItem(
                            number = epNo,
                            season = 1,
                            title = epTitle,
                            data = epId,
                            posterUrl = epImg,
                            description = epPlot,
                            score = null,
                            runTime = duration,
                            airDateMs = null,
                            hasSub = hasSub,
                            hasDub = hasDub,
                            subData = if (hasSub) epId else null,
                            dubData = if (hasDub) epId else null
                        )
                    )
                }
            }

            val isMovieLike = isMovie && parsedEpisodes.size <= 1
            val movieData = if (isMovieLike) {
                parsedEpisodes.firstOrNull()?.data ?: resolvedId
            } else null

            val seasons = if (isMovieLike) {
                emptyList()
            } else {
                val seasonGroupName = seasonsObj?.optJSONArray("seasons")
                    ?.optJSONObject(0)
                    ?.optString("name", "Season 1")
                    ?.ifBlank { "Season 1" }
                    ?: "Season 1"
                if (parsedEpisodes.isNotEmpty()) {
                    listOf(
                        MetaSeasonGroup(
                            seasonNumber = 1,
                            displayName = seasonGroupName,
                            episodes = parsedEpisodes
                        )
                    )
                } else {
                    emptyList()
                }
            }

            val anySub = parsedEpisodes.any { it.hasSub } || item.hasSub
            val anyDub = parsedEpisodes.any { it.hasDub } || item.hasDub

            MetaUiData(
                title = title,
                url = resolvedId,
                apiName = runtime.displayName,
                apiKey = entry.key,
                sourceDisplayName = entry.shortDisplayName,
                typeLabel = if (isMovie) "Movie" else "Anime",
                isMovieLike = isMovieLike,
                movieDataUrl = movieData,
                posterUrl = poster,
                backgroundUrl = bg,
                logoUrl = null,
                posterHeaders = item.posterHeaders,
                year = year,
                score = score,
                durationMinutes = duration,
                contentRating = rating,
                showStatus = status,
                plot = plot,
                tags = tags,
                actors = actors,
                recommendations = recs,
                comingSoon = status.equals("NOT_YET_RELEASED", ignoreCase = true) && parsedEpisodes.isEmpty(),
                seasons = seasons,
                hasAnySub = anySub,
                hasAnyDub = anyDub,
                dubStatusMap = if (seasons.isNotEmpty()) mapOf("all" to seasons) else emptyMap(),
                defaultDubKey = "all"
            )
        }
    }

    suspend fun loadStreamsRealtime(
        meta: MetaUiData,
        episode: MetaEpisodeItem?,
        onServerFound: suspend (StreamServerItem) -> Unit,
        onSubtitlesUpdated: suspend (List<SubtitleTrackItem>) -> Unit
    ) = withContext(Dispatchers.IO) {
        val entry = ExtensionController.resolveProvider(meta.apiKey, meta.apiName)
            ?: throw IllegalStateException("Provider is not loaded.")
        val targetId = episode?.data?.takeIf { it.isNotBlank() }
            ?: meta.movieDataUrl?.takeIf { it.isNotBlank() }
            ?: meta.url
        val mediaType = if (meta.isMovieLike) "movie" else "tv"

        val collectedSubs = Collections.synchronizedList(mutableListOf<SubtitleTrackItem>())
        val seenSubUrls = Collections.synchronizedSet(HashSet<String>())
        val seenServers = Collections.synchronizedSet(HashSet<String>())
        val serverCounter = AtomicInteger(0)

        fun parseSubsArray(arr: JSONArray?, hdrs: Map<String, String>, serverIdx: Int): List<SubtitleTrackItem> {
            if (arr == null) return emptyList()
            val added = mutableListOf<SubtitleTrackItem>()
            for (j in 0 until arr.length()) {
                val tr = arr.optJSONObject(j) ?: continue
                val subUrl = tr.optString("url", "").trim()
                if (subUrl.isBlank()) continue
                val lang = tr.optString("lang", "en").ifBlank { "en" }
                val lbl = tr.optString("label", lang).ifBlank { lang }
                val subItem = SubtitleTrackItem(
                    id = "sub_${serverIdx}_${j}_${subUrl.hashCode()}",
                    label = lbl,
                    language = lang,
                    url = subUrl,
                    mimeType = inferSubtitleMimeType(subUrl),
                    headers = hdrs
                )
                added.add(subItem)
                if (seenSubUrls.add("${subUrl}::$lbl")) {
                    collectedSubs.add(subItem)
                }
            }
            return added
        }

        fun parseServerObject(sObj: JSONObject): Pair<StreamServerItem, List<SubtitleTrackItem>>? {
            val streamUrl = sObj.optString("url", "").trim()
            if (streamUrl.isBlank()) return null

            val idx = serverCounter.getAndIncrement()
            val rawName = stripProviderPrefix(sObj.optString("nm", "Server ${idx + 1}").trim(), entry.runtime.displayName, entry.shortDisplayName)
            val rawType = sObj.optString("type", "hls").trim().lowercase()
            val hdrs = parseStringMap(sObj.optJSONObject("headers"))
            val audioTag = sObj.optString("audioTag", "").takeIf { it.isNotBlank() }
                ?: detectAudioTag(rawName)

            val dedupKey = "${streamUrl}::${rawName}::${audioTag.orEmpty()}"
            if (!seenServers.add(dedupKey)) return null

            val extSubsArr = sObj.optJSONObject("subtitles")?.optJSONArray("external")
            val streamSubs = parseSubsArray(extSubsArr, hdrs, idx)

            val qArr = sObj.optJSONArray("qualities")
            val qualities = buildList {
                if (qArr != null) {
                    for (q in 0 until qArr.length()) {
                        val v = qArr.optString(q, "").trim()
                        if (v.isNotBlank()) add(v)
                    }
                }
            }
            val topQuality = qualities.firstOrNull { !it.equals("Auto", ignoreCase = true) }
                ?: qualities.firstOrNull()
                ?: extractQualityFromText(rawName)
                ?: ""

            val typeBadge = when {
                rawType.contains("dash") || streamUrl.contains(".mpd", ignoreCase = true) -> "DASH"
                rawType.contains("mkv") || streamUrl.contains(".mkv", ignoreCase = true) -> "MKV"
                rawType.contains("mp4") || streamUrl.contains(".mp4", ignoreCase = true) -> "MP4"
                else -> "HLS"
            }

            val resolvedMime = when (typeBadge) {
                "HLS" -> "application/x-mpegURL"
                "DASH" -> "application/dash+xml"
                "MP4" -> inferVideoMimeType(streamUrl) ?: "video/mp4"
                "MKV" -> inferVideoMimeType(streamUrl) ?: "video/x-matroska"
                else -> inferVideoMimeType(streamUrl)
            }

            val hostInfo = runCatching { Uri.parse(streamUrl).host }.getOrNull()?.removePrefix("www.")
            val extra = listOfNotNull(
                qualities.takeIf { it.isNotEmpty() }?.joinToString("/"),
                hostInfo
            ).joinToString(" • ").ifBlank { null }

            val item = StreamServerItem(
                id = "${idx}_${streamUrl.hashCode()}",
                name = rawName,
                source = entry.shortDisplayName,
                url = streamUrl,
                qualityLabel = topQuality,
                audioTag = audioTag,
                typeBadge = typeBadge,
                extraInfo = extra,
                subtitleCount = streamSubs.size,
                headers = hdrs,
                mimeType = resolvedMime,
                subtitles = streamSubs,
                languages = emptyList(),
                fullTitle = rawName
            )
            return item to streamSubs
        }

        val emitter = JsStreamEmitter(
            onEmit = { jsonLine ->
                val obj = runCatching { JSONObject(jsonLine) }.getOrNull() ?: return@JsStreamEmitter
                val parsed = parseServerObject(obj) ?: return@JsStreamEmitter
                runBlocking {
                    if (parsed.second.isNotEmpty()) {
                        onSubtitlesUpdated(collectedSubs.toList())
                    }
                    onServerFound(parsed.first)
                }
            },
            onSubs = { subsJson ->
                val arr = runCatching { JSONArray(subsJson) }.getOrNull() ?: return@JsStreamEmitter
                val added = parseSubsArray(arr, emptyMap(), serverCounter.get())
                if (added.isNotEmpty()) {
                    runBlocking {
                        onSubtitlesUpdated(collectedSubs.toList())
                    }
                }
            }
        )

        suspend fun emitParsedObject(sObj: JSONObject) {
            val parsed = parseServerObject(sObj) ?: return
            if (parsed.second.isNotEmpty()) {
                onSubtitlesUpdated(collectedSubs.toList())
            }
            onServerFound(parsed.first)
        }

        if (entry.runtime.hasParallelStreams) {
            val descRaw = withTimeoutOrNull(25_000L) {
                entry.runtime.callRequest(
                    "stream_servers",
                    mapOf("id" to targetId, "type" to mediaType)
                )
            } ?: return@withContext

            val descriptors = mutableListOf<JSONObject>()
            val trimmed = descRaw.trim()
            if (trimmed.startsWith("[")) {
                val arr = runCatching { JSONArray(trimmed) }.getOrNull()
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { descriptors.add(it) }
                    }
                }
            } else if (trimmed.startsWith("{")) {
                val obj = runCatching { JSONObject(trimmed) }.getOrNull()
                if (obj != null) {
                    val fastSubs = parseSubsArray(obj.optJSONArray("subtitles"), emptyMap(), -1)
                    if (fastSubs.isNotEmpty()) {
                        onSubtitlesUpdated(collectedSubs.toList())
                    }
                    val arr = obj.optJSONArray("servers")
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            arr.optJSONObject(i)?.let { descriptors.add(it) }
                        }
                    }
                }
            }

            if (descriptors.isEmpty()) return@withContext

            val concurrency = minOf(8, descriptors.size)
            val semaphore = Semaphore(concurrency)
            val workerPool = java.util.concurrent.ConcurrentLinkedQueue<wot.kairo.provider.engine.JsProviderRuntime>()

            coroutineScope {
                descriptors.map { descObj ->
                    async(Dispatchers.IO) {
                        semaphore.withPermit {
                            val worker = workerPool.poll() ?: entry.runtime.createWorkerRuntime()
                            try {
                                val resRaw = withTimeoutOrNull(18_000L) {
                                    worker.callRequestWithEmitter(
                                        "stream_resolve",
                                        mapOf(
                                            "id" to targetId,
                                            "type" to mediaType,
                                            "server" to descObj.toString()
                                        ),
                                        emitter
                                    )
                                } ?: return@withPermit

                                val rTrim = resRaw.trim()
                                if (rTrim.startsWith("[")) {
                                    val arr = runCatching { JSONArray(rTrim) }.getOrNull() ?: return@withPermit
                                    for (j in 0 until arr.length()) {
                                        val sObj = arr.optJSONObject(j) ?: continue
                                        emitParsedObject(sObj)
                                    }
                                } else if (rTrim.startsWith("{")) {
                                    val sObj = runCatching { JSONObject(rTrim) }.getOrNull() ?: return@withPermit
                                    if (sObj.has("url")) {
                                        emitParsedObject(sObj)
                                    } else {
                                        val arr = sObj.optJSONArray("streams") ?: return@withPermit
                                        for (j in 0 until arr.length()) {
                                            arr.optJSONObject(j)?.let { emitParsedObject(it) }
                                        }
                                    }
                                }
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                Log.w(TAG, "Parallel stream resolve failed for ${entry.displayName}: ${t.message}")
                            } finally {
                                workerPool.offer(worker)
                            }
                        }
                    }
                }.awaitAll()
            }
            return@withContext
        }

        val raw = withTimeoutOrNull(60_000L) {
            entry.runtime.callRequestWithEmitter(
                "stream",
                mapOf("id" to targetId, "type" to mediaType),
                emitter
            )
        } ?: return@withContext

        // Fallback/dedup pass for providers that return a JSON array instead of (or in addition to) emitting live
        val streamsArr = runCatching { JSONArray(raw) }.getOrNull() ?: return@withContext
        for (i in 0 until streamsArr.length()) {
            val sObj = streamsArr.optJSONObject(i) ?: continue
            emitParsedObject(sObj)
        }
    }

    // ==================== PARSING & ERROR HELPERS ====================

    private fun parseCardsArray(
        arr: JSONArray?,
        apiName: String,
        apiKey: String,
        isHorizontal: Boolean
    ): List<MediaCardItem> {
        if (arr == null) return emptyList()
        val seen = HashSet<String>()
        return buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id", "").trim()
                val title = obj.optString("titel", "").trim()
                if (id.isBlank() || title.isBlank() || !seen.add(id)) continue
                val img = obj.optString("Img", "").trim().takeIf { it.isNotBlank() }
                val rawType = obj.optString("Type", "tv").lowercase()
                val isMovie = rawType == "movie"
                val hasSub = if (obj.has("hasSub")) obj.optBoolean("hasSub", true) else true
                val hasDub = obj.optBoolean("hasDub", false)
                val subCount = if (obj.has("subCount") && !obj.isNull("subCount")) obj.optInt("subCount") else null
                val dubCount = if (obj.has("dubCount") && !obj.isNull("dubCount")) obj.optInt("dubCount") else null
                val epCount = if (obj.has("episodeCount") && !obj.isNull("episodeCount")) obj.optInt("episodeCount") else null
                val score = obj.optString("score", "").takeIf { it.isNotBlank() && it != "null" }
                val year = obj.optInt("year", 0).takeIf { it in 1920..2035 }
                add(
                    MediaCardItem(
                        title = title,
                        url = id,
                        apiName = apiName,
                        apiKey = apiKey,
                        posterUrl = img,
                        posterHeaders = emptyMap(),
                        type = if (isMovie) "Movie" else "Anime",
                        shortType = if (isMovie) "MOVIE" else "ANIME",
                        quality = null,
                        score = score,
                        year = year,
                        hasSub = hasSub,
                        hasDub = hasDub,
                        subEpisodes = subCount,
                        dubEpisodes = dubCount,
                        episodeCount = epCount,
                        isHorizontal = isHorizontal || obj.optBoolean("isHorizontal", false)
                    )
                )
            }
        }
    }

    private fun parseStringMap(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val map = LinkedHashMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = obj.optString(k, "")
            if (k.isNotBlank() && v.isNotBlank()) map[k] = v
        }
        return map
    }

    private fun inferVideoMimeType(url: String): String? {
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        return when {
            path.endsWith(".m3u8") || path.endsWith(".txt") -> "application/x-mpegURL"
            path.endsWith(".mpd") -> "application/dash+xml"
            path.endsWith(".mkv") -> "video/x-matroska"
            path.endsWith(".webm") -> "video/webm"
            path.endsWith(".mp4") || path.endsWith(".m4v") -> "video/mp4"
            else -> null
        }
    }

    private fun inferSubtitleMimeType(url: String): String? {
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        return when {
            path.endsWith(".vtt") || path.endsWith(".txt") -> "text/vtt"
            path.endsWith(".srt") -> "application/x-subrip"
            path.endsWith(".ass") || path.endsWith(".ssa") -> "text/x-ssa"
            else -> "text/vtt"
        }
    }

    private fun detectAudioTag(text: String): String? {
        val lower = text.lowercase()
        return when {
            lower.contains("[dub]") || Regex("\\bdub(bed)?\\b").containsMatchIn(lower) -> "Dub"
            lower.contains("[h-sub]") -> "H-Sub"
            lower.contains("[raw]") -> "Raw"
            lower.contains("[sub]") || Regex("\\bsub(bed)?\\b").containsMatchIn(lower) -> "Sub"
            else -> null
        }
    }

    internal fun stripProviderPrefix(rawName: String, displayName: String, shortName: String): String {
        var result = rawName.trim()
        val prefixes = listOf(displayName, shortName)
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinctBy { it.lowercase() }
            .sortedByDescending { it.length }
        for (p in prefixes) {
            val rx = Regex("^" + Regex.escape(p) + "[\\s:\\-•|]+", RegexOption.IGNORE_CASE)
            val cleaned = result.replaceFirst(rx, "").trim()
            if (cleaned.isNotBlank()) {
                result = cleaned
                break
            }
        }
        return result.ifBlank { rawName.trim() }
    }

    private fun extractQualityFromText(text: String): String? {
        val lower = text.lowercase()
        return when {
            lower.contains("2160p") || lower.contains("4k") -> "4K"
            lower.contains("1080p") -> "1080p"
            lower.contains("720p") -> "720p"
            lower.contains("480p") -> "480p"
            lower.contains("360p") -> "360p"
            else -> null
        }
    }

    fun formatFriendlyError(t: Throwable, sourceName: String): String {
        return when (t) {
            is SocketTimeoutException -> "Connection timed out while contacting $sourceName. Tap Retry."
            is UnknownHostException -> "Cannot reach $sourceName. Check your internet or try changing DoH DNS in Settings."
            is SSLHandshakeException -> "SSL error connecting to $sourceName. Try switching DNS in Settings."
            else -> {
                val raw = t.message?.trim().orEmpty()
                if (raw.isBlank() || raw.contains("Coroutine", ignoreCase = true) || raw.contains("cancelled", ignoreCase = true)) {
                    "Connection interrupted while loading from $sourceName. Tap Retry."
                } else {
                    raw
                }
            }
        }
    }

    private fun ProviderEntry.toProviderInfo(): ProviderInfo = ProviderInfo(
        key = key,
        apiName = displayName,
        lang = runtime.language,
        sourceLabel = sourceLabel,
        displayName = displayName,
        shortDisplayName = shortDisplayName,
        isDuplicateName = isDuplicateName,
        isStremio = isStremio,
        iconUrl = iconUrl,
        sourcePlugin = sourcePlugin
    )

    private fun RepositoryData.toRepoInfo(): RepoInfo = RepoInfo(
        name = name,
        url = url,
        iconUrl = iconUrl,
        description = description
    )

    private fun SitePlugin.toSitePluginInfo(repoUrl: String): SitePluginInfo = SitePluginInfo(
        internalName = internalName,
        name = name,
        url = url,
        repoUrl = repoUrl,
        version = version,
        status = status,
        language = language,
        description = description,
        tvTypes = tvTypes.orEmpty(),
        iconUrl = iconUrl
    )

    private fun InstalledExtensionInfo.toInstalledPluginInfo(): InstalledPluginInfo = InstalledPluginInfo(
        internalName = internalName,
        filePath = filePath,
        url = url,
        isOnline = isOnline,
        version = version,
        sourceLabel = sourceLabel,
        providedEntries = providedEntries.map { it.toProviderInfo() },
        iconUrl = iconUrl,
        cachedIconPath = cachedIconPath,
        hasSettings = hasSettings,
        settingsSchema = settingsSchema
    )
}
