package wot.kinomi.provider.data

data class ProviderInfo(
    val key: String,
    val apiName: String,
    val lang: String,
    val sourceLabel: String,
    val displayName: String,
    val shortDisplayName: String,
    val isDuplicateName: Boolean,
    val iconUrl: String? = null,
    val sourcePlugin: String? = null
)

data class RepoInfo(
    val name: String,
    val url: String,
    val iconUrl: String? = null,
    val description: String? = null
)

data class SitePluginInfo(
    val internalName: String,
    val name: String,
    val url: String,
    val repoUrl: String,
    val version: Int,
    val status: Int,
    val language: String?,
    val description: String?,
    val tvTypes: List<String>,
    val iconUrl: String?
)

data class InstalledPluginInfo(
    val internalName: String,
    val filePath: String,
    val url: String,
    val isOnline: Boolean,
    val version: Int,
    val sourceLabel: String,
    val providedEntries: List<ProviderInfo>,
    val iconUrl: String? = null,
    val cachedIconPath: String? = null,
    val hasSettings: Boolean = false
)

sealed class AddSourceOutcome {
    data class RepositoryAdded(
        val repository: RepoInfo,
        val plugins: List<SitePluginInfo>,
        val addedChildRepos: Int = 0,
        val isMetaRepoSynced: Boolean = false
    ) : AddSourceOutcome()

    data class DirectPluginInstalled(
        val pluginName: String,
        val addedApis: List<String>,
        val addedRepos: Int,
        val wasUpdate: Boolean = false
    ) : AddSourceOutcome()
}

data class BatchInstallOutcome(
    val installedCount: Int,
    val failedCount: Int,
    val totalTargeted: Int,
    val addedRepos: Int = 0
)

data class HomeLoadResult(
    val featuredItems: List<MediaCardItem>,
    val sections: List<HomeSection>,
    val errorMessage: String? = null
)

data class PageLoadResult(
    val items: List<MediaCardItem>,
    val hasNext: Boolean
)

enum class CacheCategory {
    HttpNetwork,
    Images,
    ProviderIcons,
    RepositoryLists,
    WebCookies,
    All
}

data class CacheBreakdown(
    val httpCacheBytes: Long = 0L,
    val imageCacheBytes: Long = 0L,
    val providerIconsBytes: Long = 0L,
    val repoCatalogBytes: Long = 0L,
    val webCookiesBytes: Long = 0L
) {
    val totalBytes: Long
        get() = httpCacheBytes + imageCacheBytes + providerIconsBytes + repoCatalogBytes + webCookiesBytes
}
