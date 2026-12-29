package wot.kinomi.provider.controller

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.util.Log
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageData
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.network.CloudflareSession
import com.lagradost.cloudstream3.network.CloudflareVerifier
import com.lagradost.cloudstream3.plugins.SitePlugin
import com.lagradost.cloudstream3.ui.settings.extensions.RepositoryData
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import wot.kinomi.provider.data.AddSourceOutcome
import wot.kinomi.provider.data.BatchInstallOutcome
import wot.kinomi.provider.data.AniSkipClient
import wot.kinomi.provider.data.CacheBreakdown
import wot.kinomi.provider.data.CacheCategory
import wot.kinomi.provider.data.HomeLoadResult
import wot.kinomi.provider.data.HomeSection
import wot.kinomi.provider.data.InstalledPluginInfo
import wot.kinomi.provider.data.MainPageRef
import wot.kinomi.provider.data.MediaCardItem
import wot.kinomi.provider.data.MetaEpisodeItem
import wot.kinomi.provider.data.MetaUiData
import wot.kinomi.provider.data.PageLoadResult
import wot.kinomi.provider.data.ProviderInfo
import wot.kinomi.provider.data.ProviderSearchGroup
import wot.kinomi.provider.data.RepoInfo
import wot.kinomi.provider.data.SitePluginInfo
import wot.kinomi.provider.data.SkipSegmentInfo
import wot.kinomi.provider.data.StreamServerItem
import wot.kinomi.provider.data.SubtitleTrackItem
import wot.kinomi.provider.data.TmdbSuggestion
import wot.kinomi.provider.data.TmdbSuggestionsApi
import wot.kinomi.provider.data.toMainPageRef
import wot.kinomi.provider.data.toMediaCardItem
import wot.kinomi.provider.data.toMetaUiData
import okhttp3.OkHttpClient
import wot.kinomi.provider.engine.AddSourceResult
import wot.kinomi.provider.engine.ExtensionController
import wot.kinomi.provider.engine.InstalledExtensionInfo
import wot.kinomi.provider.engine.PluginIconCache
import wot.kinomi.provider.engine.ProviderEntry
import wot.kinomi.provider.engine.abbreviateProviderName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Collections
import javax.net.ssl.SSLHandshakeException

/**
 * Single authoritative entry point between `:app` and `:provider`.
 * All provider setup, extension engine state, network calls, parsing, and CloudStream execution
 * live behind this controller so `:app` interacts only with clean domain models.
 */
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

    val cloudflarePendingUrl: StateFlow<String?>
        get() = CloudflareVerifier.pendingVerificationUrl

    val cloudflareVerificationCounter: StateFlow<Long>
        get() = CloudflareVerifier.verificationCompleteCounter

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

    fun attachActivity(activity: Activity) {
        runCatching { CommonActivity.setActivityInstance(activity) }
    }

    fun detachActivity(activity: Activity) {
        runCatching {
            if (CommonActivity.activity === activity) {
                CommonActivity.setActivityInstance(null)
            }
        }
    }

    fun shouldAllowPluginDialogNow(): Boolean =
        System.currentTimeMillis() <= ExtensionController.pluginSettingsAllowedUntilMs

    suspend fun initialize(context: Context) {
        ExtensionController.initialize(context)
    }

    fun reinitNetworkClients(context: Context) {
        ExtensionController.reinitNetworkClients(context)
    }

    fun playbackOkHttpClient(): OkHttpClient = com.lagradost.cloudstream3.app.baseClient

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

    fun cancelRepoPreload() {
        ExtensionController.cancelRepoPreload()
    }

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
        return ExtensionController.installPlugin(context, plugin.repoUrl, sitePlugin)
    }

    suspend fun installAllPluginsInRepo(context: Context, repoUrl: String): Result<BatchInstallOutcome> {
        return ExtensionController.installAllPluginsInRepo(context, repoUrl).map { res ->
            BatchInstallOutcome(
                installedCount = res.installedCount,
                failedCount = res.failedCount,
                totalTargeted = res.totalTargeted,
                addedRepos = res.addedRepos
            )
        }
    }

    suspend fun uninstallPlugin(filePath: String): Result<Unit> =
        ExtensionController.uninstallPlugin(filePath)

    suspend fun uninstallPlugin(context: Context, repoUrl: String, internalName: String): Result<Unit> =
        ExtensionController.uninstallPlugin(context, repoUrl, internalName)

    suspend fun removeRepository(context: Context, repoUrl: String): Result<Unit> =
        ExtensionController.removeRepository(context, repoUrl)

    fun openPluginSettings(context: Context, filePath: String): Result<Unit> =
        ExtensionController.openPluginSettings(context, filePath)

    fun getCachedIconPath(context: Context, url: String?): String? =
        PluginIconCache.getCachedIconFile(context, url)?.absolutePath

    fun abbreviateName(name: String): String = abbreviateProviderName(name)

    // ==================== CLOUDFLARE FACADE ====================

    fun cloudflareHostOf(url: String): String? = CloudflareSession.hostOf(url)

    fun cloudflareClearanceFor(url: String): String? = CloudflareVerifier.clearanceFor(url)

    fun cloudflareUserAgent(): String = CloudflareSession.effectiveUserAgent()

    fun isCloudflareChallengeTitle(title: String?): Boolean = CloudflareVerifier.isChallengeTitle(title)

    fun onCloudflareSolved(url: String) = CloudflareVerifier.onInteractiveSolved(url)

    fun dismissCloudflareVerification() = CloudflareVerifier.dismissVerification()

    // ==================== HOME / CATALOG API ====================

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
        val api = entry.api
        if (!api.hasMainPage) {
            return@withContext HomeLoadResult(
                featuredItems = emptyList(),
                sections = emptyList(),
                errorMessage = "${entry.shortDisplayName} does not expose a home feed. Try searching instead."
            )
        }

        val pages: List<MainPageData> = api.mainPage.ifEmpty {
            listOf(MainPageData(name = "Featured", data = "", horizontalImages = false))
        }

        val fetchedSections = mutableListOf<HomeSection>()
        var lastError: String? = null

        for (batch in pages.chunked(3)) {
            val batchResults = coroutineScope {
                batch.map { pageData ->
                    async {
                        try {
                            val req = MainPageRequest(
                                name = pageData.name,
                                data = pageData.data,
                                horizontalImages = pageData.horizontalImages
                            )
                            val response = withTimeoutOrNull(360_000L) {
                                api.getMainPage(1, req)
                            }
                            if (response != null) {
                                response.items.mapNotNull { homeList ->
                                    val items = homeList.list.map {
                                        it.toMediaCardItem(
                                            isHorizontal = homeList.isHorizontalImages || pageData.horizontalImages,
                                            apiKey = entry.key
                                        )
                                    }.distinctBy { it.url }
                                    if (items.isEmpty()) null else HomeSection(
                                        id = "${entry.key}_${pageData.name}_${homeList.name}",
                                        title = homeList.name.ifBlank { pageData.name.ifBlank { "Featured" } },
                                        items = items,
                                        isHorizontal = homeList.isHorizontalImages || pageData.horizontalImages,
                                        mainPageRef = pageData.toMainPageRef(),
                                        hasNext = response.hasNext
                                    )
                                }
                            } else {
                                emptyList()
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            Log.w(TAG, "Page load failed for ${entry.displayName}/${pageData.name}", t)
                            lastError = formatFriendlyError(t, entry.shortDisplayName)
                            emptyList()
                        }
                    }
                }.awaitAll().flatten()
            }

            if (batchResults.isNotEmpty()) {
                fetchedSections.addAll(batchResults)
                val deduped = fetchedSections.distinctBy { it.title }
                val featured = deduped.firstOrNull()?.items?.take(7).orEmpty()
                onBatchLoaded(
                    HomeLoadResult(
                        featuredItems = featured,
                        sections = deduped,
                        errorMessage = null
                    )
                )
            }
        }

        val finalSections = fetchedSections.distinctBy { it.title }
        val finalFeatured = finalSections.firstOrNull()?.items?.take(7).orEmpty()
        HomeLoadResult(
            featuredItems = finalFeatured,
            sections = finalSections,
            errorMessage = if (finalSections.isEmpty()) {
                lastError ?: "No titles returned by ${entry.shortDisplayName}. Tap Retry or switch providers."
            } else null
        )
    }

    suspend fun loadHomeCategoryPage(
        apiKey: String,
        apiName: String,
        mainPageRef: MainPageRef,
        page: Int
    ): PageLoadResult = withContext(Dispatchers.IO) {
        val api = ExtensionController.resolveApi(apiKey, apiName)
            ?: return@withContext PageLoadResult(emptyList(), hasNext = false)
        val req = MainPageRequest(
            name = mainPageRef.name,
            data = mainPageRef.data,
            horizontalImages = mainPageRef.horizontalImages
        )
        val resp = withTimeoutOrNull(35_000L) { api.getMainPage(page, req) }
        val newItems = resp?.items?.flatMap { hl ->
            hl.list.map {
                it.toMediaCardItem(isHorizontal = hl.isHorizontalImages, apiKey = apiKey)
            }
        }.orEmpty()
        PageLoadResult(
            items = newItems,
            hasNext = resp?.hasNext == true && newItems.isNotEmpty()
        )
    }

    // ==================== SEARCH & SUGGESTIONS API ====================

    suspend fun suggestTmdb(query: String, limit: Int = 8): List<TmdbSuggestion> =
        TmdbSuggestionsApi.suggest(query, limit)

    fun supportsQuickSearch(providerKey: String?): Boolean {
        val entry = ExtensionController.getProviderByKey(providerKey) ?: return false
        return entry.api.hasQuickSearch
    }

    suspend fun quickSearch(providerKey: String, query: String): List<MediaCardItem> =
        withContext(Dispatchers.IO) {
            val entry = ExtensionController.getProviderByKey(providerKey) ?: return@withContext emptyList()
            if (!entry.api.hasQuickSearch) return@withContext emptyList()
            val res = withTimeoutOrNull(12_000L) { entry.api.quickSearch(query) }
            res.orEmpty()
                .map { it.toMediaCardItem(apiKey = entry.key) }
                .distinctBy { it.url }
                .take(8)
        }

    suspend fun searchProvider(
        apiKey: String?,
        apiName: String?,
        query: String,
        page: Int
    ): PageLoadResult = withContext(Dispatchers.IO) {
        val entry = ExtensionController.resolveProvider(apiKey, apiName)
        val api = entry?.api ?: ExtensionController.resolveApi(apiKey, apiName)
            ?: return@withContext PageLoadResult(emptyList(), hasNext = false)
        val resolvedKey = entry?.key ?: apiKey.orEmpty()
        val resp = withTimeoutOrNull(360_000L) { api.search(query, page) }
        val items = resp?.items
            ?.map { it.toMediaCardItem(apiKey = resolvedKey) }
            ?.distinctBy { it.url }
            .orEmpty()
        PageLoadResult(
            items = items,
            hasNext = resp?.hasNext == true && items.isNotEmpty()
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
                        val respList = withTimeoutOrNull(35_000L) {
                            entry.api.search(query, 1)
                        }
                        val items = respList?.items
                            ?.map { it.toMediaCardItem(apiKey = entry.key) }
                            ?.distinctBy { it.url }
                            .orEmpty()
                        if (items.isNotEmpty()) {
                            onGroupFound(
                                ProviderSearchGroup(
                                    providerKey = entry.key,
                                    displayName = entry.shortDisplayName,
                                    apiName = entry.api.name,
                                    items = items,
                                    hasMore = respList?.hasNext == true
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
        val api = entry?.api ?: ExtensionController.resolveApi(item.apiKey, item.apiName)
            ?: throw IllegalStateException("Provider \"${abbreviateProviderName(item.apiName)}\" is not loaded. Check Providers tab.")

        val shortName = entry?.shortDisplayName ?: abbreviateProviderName(api.name)
        val response = withTimeoutOrNull(360_000L) {
            api.load(item.url)
        } ?: throw IllegalStateException("$shortName timed out or returned empty details. Tap Retry to try again.")

        val resolvedKey = entry?.key ?: ExtensionController.providerKeyOf(api)
        response.toMetaUiData(
            apiKey = resolvedKey,
            sourceDisplayName = shortName
        )
    }

    suspend fun loadStreamsRealtime(
        meta: MetaUiData,
        episode: MetaEpisodeItem?,
        onServerFound: suspend (StreamServerItem) -> Unit,
        onSubtitlesUpdated: suspend (List<SubtitleTrackItem>) -> Unit
    ) = withContext(Dispatchers.IO) {
        val api = ExtensionController.resolveApi(meta.apiKey, meta.apiName)
            ?: throw IllegalStateException("Provider is not loaded.")

        loadCloudStreamLinksRealtime(
            api = api,
            meta = meta,
            episode = episode,
            onServerFound = onServerFound,
            onSubtitlesUpdated = onSubtitlesUpdated
        )
    }



    private suspend fun loadCloudStreamLinksRealtime(
        api: MainAPI,
        meta: MetaUiData,
        episode: MetaEpisodeItem?,
        onServerFound: suspend (StreamServerItem) -> Unit,
        onSubtitlesUpdated: suspend (List<SubtitleTrackItem>) -> Unit
    ) {
        val targets: List<Pair<String, String?>> = if (episode != null) {
            val subUrl = episode.subData?.trim()?.takeIf { it.isNotBlank() }
            val dubUrl = episode.dubData?.trim()?.takeIf { it.isNotBlank() }
            when {
                subUrl != null && dubUrl != null && subUrl != dubUrl ->
                    listOf(subUrl to "Sub", dubUrl to "Dub")
                subUrl != null ->
                    listOf(subUrl to if (episode.hasSub) "Sub" else null)
                dubUrl != null ->
                    listOf(dubUrl to if (episode.hasDub) "Dub" else null)
                else ->
                    listOf(
                        episode.data to when {
                            episode.hasSub && !episode.hasDub -> "Sub"
                            episode.hasDub && !episode.hasSub -> "Dub"
                            else -> null
                        }
                    )
            }
        } else {
            val movieData = meta.movieDataUrl?.takeIf { it.isNotBlank() } ?: meta.url
            listOf(movieData to null)
        }

        val uniqueSubKeys = Collections.synchronizedSet(HashSet<String>())
        val collectedSubs = Collections.synchronizedList(mutableListOf<SubtitleTrackItem>())

        coroutineScope {
            targets.map { (targetData, audioTag) ->
                async(Dispatchers.IO) {
                    if (targetData.isBlank()) return@async
                    withTimeoutOrNull(360_000L) {
                        runCatching {
                            api.loadLinks(
                                data = targetData,
                                isCasting = false,
                                subtitleCallback = { subFile ->
                                    val cleanSubUrl = subFile.url.trim()
                                    if (cleanSubUrl.isNotBlank() && uniqueSubKeys.add("${cleanSubUrl}::${subFile.lang}")) {
                                        val langCode = subFile.langTag?.takeIf { it.isNotBlank() } ?: subFile.lang
                                        val track = SubtitleTrackItem(
                                            id = "cs_sub_${collectedSubs.size}_${cleanSubUrl.hashCode()}",
                                            label = formatSubtitleLabel(subFile.lang.ifBlank { langCode }),
                                            language = langCode,
                                            url = cleanSubUrl,
                                            mimeType = inferSubtitleMimeType(cleanSubUrl),
                                            headers = subFile.headers.orEmpty()
                                        )
                                        val snapshot = synchronized(collectedSubs) {
                                            collectedSubs.add(track)
                                            collectedSubs.toList()
                                        }
                                        kotlinx.coroutines.runBlocking {
                                            onSubtitlesUpdated(snapshot)
                                        }
                                    }
                                },
                                callback = { link ->
                                    val subSnapshot = synchronized(collectedSubs) { collectedSubs.toList() }
                                    val item = link.toStreamServerItem(api.name, audioTag, subSnapshot)
                                    if (item != null) {
                                        kotlinx.coroutines.runBlocking {
                                            onServerFound(item)
                                        }
                                    }
                                }
                            )
                        }.onFailure { err ->
                            if (err is CancellationException) throw err
                            Log.w(TAG, "loadLinks error for $targetData", err)
                        }
                    }
                }
            }.awaitAll()
        }
    }

    private fun ExtractorLink.toStreamServerItem(
        providerName: String,
        audioTag: String?,
        currentSubs: List<SubtitleTrackItem>
    ): StreamServerItem? {
        val cleanUrl = url.trim()
        if (cleanUrl.isBlank()) return null
        val qLabel = Qualities.getStringByInt(quality).ifBlank {
            extractQualityFromText("$name $source") ?: ""
        }
        val typeLabel = when (type) {
            ExtractorLinkType.M3U8 -> "HLS"
            ExtractorLinkType.DASH -> "DASH"
            ExtractorLinkType.TORRENT, ExtractorLinkType.MAGNET -> "TORRENT"
            ExtractorLinkType.VIDEO -> if (cleanUrl.contains(".mkv", ignoreCase = true)) "MKV" else "MP4"
            else -> when {
                cleanUrl.contains(".m3u8", ignoreCase = true) -> "HLS"
                cleanUrl.contains(".mpd", ignoreCase = true) -> "DASH"
                cleanUrl.contains(".mkv", ignoreCase = true) -> "MKV"
                else -> "VIDEO"
            }
        }
        val resolvedMime = when (type) {
            ExtractorLinkType.M3U8 -> "application/x-mpegURL"
            ExtractorLinkType.DASH -> "application/dash+xml"
            else -> inferVideoMimeType(cleanUrl)
        }
        val strippedName = stripProviderPrefix(name, providerName)
        val strippedSource = stripProviderPrefix(source, providerName)
        val hostInfo = runCatching { Uri.parse(cleanUrl).host }.getOrNull()?.removePrefix("www.")
        val cleanName = strippedName.ifBlank { strippedSource.ifBlank { hostInfo ?: "Server" } }
        val cleanSource = strippedSource.takeIf { it.isNotBlank() && !it.equals(cleanName, ignoreCase = true) } ?: ""
        val extra = listOfNotNull(
            cleanSource.takeIf { it.isNotBlank() },
            hostInfo?.takeIf { !it.equals(cleanName, ignoreCase = true) }
        ).joinToString(" • ").ifBlank { null }
        val combinedText = "$cleanName $cleanSource"
        val resolvedAudio = audioTag ?: detectAudioTag(combinedText)
        val parsedSize = parseSizeBytesFromText(combinedText)
        val parsedLangs = detectLanguagesFromText(combinedText)
        val parsedSeeders = parseSeedersFromText(combinedText)
        val displayFullTitle = if (cleanSource.isNotBlank()) {
            "$cleanName\n$cleanSource"
        } else {
            cleanName
        }
        return StreamServerItem(
            id = "${cleanUrl}_${cleanName}_${resolvedAudio.orEmpty()}",
            name = cleanName,
            source = cleanSource,
            url = cleanUrl,
            qualityLabel = qLabel,
            audioTag = resolvedAudio,
            typeBadge = typeLabel,
            extraInfo = extra,
            subtitleCount = currentSubs.size,
            headers = getAllHeaders(),
            mimeType = resolvedMime,
            subtitles = currentSubs,
            sizeBytes = parsedSize,
            languages = parsedLangs,
            fullTitle = displayFullTitle,
            seeders = parsedSeeders
        )
    }



    private fun inferVideoMimeType(url: String): String? {
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        return when {
            path.endsWith(".m3u8") || url.contains(".m3u8", ignoreCase = true) -> "application/x-mpegURL"
            path.endsWith(".mpd") || url.contains(".mpd", ignoreCase = true) -> "application/dash+xml"
            path.endsWith(".mkv") -> "video/x-matroska"
            path.endsWith(".webm") -> "video/webm"
            path.endsWith(".mp4") || path.endsWith(".m4v") -> "video/mp4"
            else -> null
        }
    }

    private fun inferSubtitleMimeType(url: String): String? {
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        return when {
            path.endsWith(".vtt") || url.contains(".vtt", ignoreCase = true) -> "text/vtt"
            path.endsWith(".srt") || url.contains(".srt", ignoreCase = true) -> "application/x-subrip"
            path.endsWith(".ass") || path.endsWith(".ssa") -> "text/x-ssa"
            path.endsWith(".ttml") || path.endsWith(".dfxp") -> "application/ttml+xml"
            else -> "application/x-subrip"
        }
    }

    private fun formatSubtitleLabel(rawLang: String): String {
        val trimmed = rawLang.trim()
        if (trimmed.isBlank()) return "Subtitle"
        if (trimmed.length in 2..3) {
            val display = java.util.Locale(trimmed).getDisplayLanguage(java.util.Locale.ENGLISH)
            if (display.isNotBlank() && !display.equals(trimmed, ignoreCase = true)) {
                return display
            }
        }
        return trimmed.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
    }

    private fun formatBytesCompact(bytes: Long): String {
        if (bytes < 1024L * 1024L) return "${(bytes / 1024.0).toInt()} KB"
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1024.0) {
            String.format(java.util.Locale.US, "%.2f GB", mb / 1024.0)
        } else {
            String.format(java.util.Locale.US, "%.0f MB", mb)
        }
    }

    private fun parseSizeBytesFromText(text: String): Long? {
        val match = Regex("""(\d+(?:[.,]\d+)?)\s*(TB|TiB|GB|GiB|MB|MiB|KB|KiB)\b""", RegexOption.IGNORE_CASE)
            .find(text) ?: return null
        val num = match.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
        val unit = match.groupValues[2].uppercase(java.util.Locale.US)
        val multiplier = when (unit) {
            "TB", "TIB" -> 1024.0 * 1024.0 * 1024.0 * 1024.0
            "GB", "GIB" -> 1024.0 * 1024.0 * 1024.0
            "MB", "MIB" -> 1024.0 * 1024.0
            "KB", "KIB" -> 1024.0
            else -> 1.0
        }
        return (num * multiplier).toLong().takeIf { it > 0L }
    }

    private fun parseSeedersFromText(text: String): Int? {
        val match = Regex("""(?:👤|seed(?:er)?s?)[\s:]*(\d+)""", RegexOption.IGNORE_CASE)
            .find(text) ?: return null
        return match.groupValues[1].toIntOrNull()
    }

    private fun detectLanguagesFromText(text: String): List<String> {
        val lower = text.lowercase()
        val found = linkedSetOf<String>()
        if (Regex("""\bdual[\s._-]?audio\b""").containsMatchIn(lower)) found.add("Dual Audio")
        if (Regex("""\bmulti[\s._-]?audio\b""").containsMatchIn(lower)) found.add("Multi Audio")
        if (text.contains("🇺🇸") || text.contains("🇬🇧") || Regex("""\b(english|eng)\b""").containsMatchIn(lower)) found.add("English")
        if (text.contains("🇮🇳") || Regex("""\b(hindi|hin)\b""").containsMatchIn(lower)) found.add("Hindi")
        if (text.contains("🇯🇵") || Regex("""\b(japanese|jap|jpn)\b""").containsMatchIn(lower)) found.add("Japanese")
        if (text.contains("🇰🇷") || Regex("""\b(korean|kor)\b""").containsMatchIn(lower)) found.add("Korean")
        if (text.contains("🇪🇸") || text.contains("🇲🇽") || Regex("""\b(spanish|esp|spa|latino|castellano)\b""").containsMatchIn(lower)) found.add("Spanish")
        if (text.contains("🇫🇷") || Regex("""\b(french|fre|fra|vff|truefrench)\b""").containsMatchIn(lower)) found.add("French")
        if (text.contains("🇩🇪") || Regex("""\b(german|ger|deu)\b""").containsMatchIn(lower)) found.add("German")
        if (text.contains("🇮🇹") || Regex("""\b(italian|ita)\b""").containsMatchIn(lower)) found.add("Italian")
        if (text.contains("🇵🇹") || text.contains("🇧🇷") || Regex("""\b(portuguese|por|pt-br)\b""").containsMatchIn(lower)) found.add("Portuguese")
        if (text.contains("🇷🇺") || Regex("""\b(russian|rus)\b""").containsMatchIn(lower)) found.add("Russian")
        if (text.contains("🇨🇳") || Regex("""\b(chinese|chi|zho|mandarin|cantonese)\b""").containsMatchIn(lower)) found.add("Chinese")
        if (text.contains("🇸🇦") || Regex("""\b(arabic|ara)\b""").containsMatchIn(lower)) found.add("Arabic")
        if (text.contains("🇹🇷") || Regex("""\b(turkish|tur)\b""").containsMatchIn(lower)) found.add("Turkish")
        if (Regex("""\btamil\b""").containsMatchIn(lower)) found.add("Tamil")
        if (Regex("""\btelugu\b""").containsMatchIn(lower)) found.add("Telugu")
        if (Regex("""\bmalayalam\b""").containsMatchIn(lower)) found.add("Malayalam")
        if (Regex("""\bpunjabi\b""").containsMatchIn(lower)) found.add("Punjabi")
        return found.toList()
    }

    private fun detectAudioTag(text: String): String? {
        val lower = text.lowercase()
        return when {
            Regex("""\bdual[\s._-]?audio\b""").containsMatchIn(lower) -> "Dual Audio"
            Regex("""\bmulti[\s._-]?audio\b""").containsMatchIn(lower) -> "Multi Audio"
            Regex("\\bdub(bed)?\\b").containsMatchIn(lower) -> "Dub"
            Regex("\\bsub(bed)?\\b").containsMatchIn(lower) -> "Sub"
            else -> null
        }
    }

    private fun extractQualityFromText(text: String): String? {
        val lower = text.lowercase()
        return when {
            lower.contains("2160p") || Regex("\\b4k\\b").containsMatchIn(lower) || lower.contains("uhd") -> "4K"
            lower.contains("1440p") -> "1440p"
            lower.contains("1080p") || lower.contains("fhd") -> "1080p"
            lower.contains("720p") -> "720p"
            lower.contains("480p") -> "480p"
            lower.contains("360p") -> "360p"
            else -> null
        }
    }



    fun stripProviderPrefix(rawText: String, providerName: String): String {
        val text = rawText.trim()
        val prov = providerName.trim()
        if (text.isBlank() || prov.isBlank()) return text
        if (text.equals(prov, ignoreCase = true)) return ""
        val escaped = Regex.escape(prov)
        val leading = Regex("^\\s*$escaped\\s*(?:[-–—:|•/]+|\\s+)\\s*", RegexOption.IGNORE_CASE)
        val trailing = Regex("\\s*(?:[-–—:|•/]+|\\s+)\\s*$escaped\\s*$", RegexOption.IGNORE_CASE)
        val bracketed = Regex("\\s*[\\[(]$escaped[\\])]\\s*", RegexOption.IGNORE_CASE)
        var cleaned = text.replace(bracketed, " ").replace(leading, "").replace(trailing, "").trim()
        if (cleaned.equals(prov, ignoreCase = true)) return ""
        return cleaned
    }

    // ==================== MAPPERS & ERRORS ====================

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
        apiName = api.name,
        lang = api.lang,
        sourceLabel = sourceLabel,
        displayName = displayName,
        shortDisplayName = shortDisplayName,
        isDuplicateName = isDuplicateName,
        iconUrl = iconUrl,
        sourcePlugin = api.sourcePlugin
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
        internalName = pluginData.internalName,
        filePath = pluginData.filePath,
        url = pluginData.url.orEmpty(),
        isOnline = pluginData.isOnline,
        version = pluginData.version,
        sourceLabel = sourceLabel,
        providedEntries = providedEntries.map { it.toProviderInfo() },
        iconUrl = iconUrl,
        cachedIconPath = cachedIconPath,
        hasSettings = hasSettings
    )
}
