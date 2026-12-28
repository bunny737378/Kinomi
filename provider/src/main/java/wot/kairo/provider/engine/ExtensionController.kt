package wot.kairo.provider.engine

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import wot.kairo.provider.data.CacheBreakdown
import wot.kairo.provider.data.CacheCategory
import wot.kairo.provider.data.ProviderSettingField
import java.io.File
import java.util.concurrent.ConcurrentHashMap

data class RepositoryData(
    val iconUrl: String?,
    val name: String,
    val url: String,
    val description: String? = null
)

data class SitePlugin(
    val url: String,
    val status: Int,
    val version: Int,
    val apiVersion: Int,
    val name: String,
    val internalName: String,
    val authors: List<String>,
    val description: String?,
    val repositoryUrl: String,
    val language: String?,
    val iconUrl: String?,
    val tvTypes: List<String>?,
    val fileSize: Long?,
    val fileHash: String?
)

data class ProviderEntry(
    val key: String,
    val runtime: JsProviderRuntime,
    val sourceLabel: String,
    val displayName: String,
    val shortDisplayName: String,
    val isDuplicateName: Boolean,
    val isStremio: Boolean = false,
    val iconUrl: String? = null,
    val sourcePlugin: String
)

data class InstalledExtensionInfo(
    val internalName: String,
    val filePath: String,
    val url: String,
    val isOnline: Boolean,
    val version: Int,
    val sourceLabel: String,
    val providedEntries: List<ProviderEntry>,
    val iconUrl: String? = null,
    val cachedIconPath: String? = null,
    val hasSettings: Boolean = false,
    val settingsSchema: List<ProviderSettingField> = emptyList()
)

sealed class AddSourceResult {
    data class RepositoryAdded(
        val repository: RepositoryData,
        val plugins: List<SitePlugin>,
        val addedChildRepos: Int = 0,
        val isMetaRepoSynced: Boolean = false
    ) : AddSourceResult()

    data class DirectPluginInstalled(
        val pluginName: String,
        val addedApis: List<String>,
        val addedRepos: Int,
        val wasUpdate: Boolean = false
    ) : AddSourceResult()
}

fun abbreviateProviderName(rawName: String): String {
    val trimmed = rawName.trim()
    if (trimmed.isBlank()) return trimmed
    val suffixMatch = Regex("^(.*?)(\\s*\\([^)]+\\))$").matchEntire(trimmed)
    val base = suffixMatch?.groupValues?.getOrNull(1)?.trim() ?: trimmed
    val suffix = suffixMatch?.groupValues?.getOrNull(2).orEmpty()
    val words = base.split(Regex("[\\s_\\-/|+]+"))
        .map { it.trim() }
        .filter { token -> token.any { ch -> ch.isLetterOrDigit() } }
    if (words.size <= 2) return trimmed
    val acronym = buildString {
        for (word in words) {
            val firstChar = word.firstOrNull { it.isLetterOrDigit() } ?: continue
            append(firstChar.uppercaseChar())
        }
    }
    return if (acronym.length >= 2) "$acronym$suffix" else trimmed
}

object ExtensionController {
    private const val TAG = "ExtensionController"
    const val DEFAULT_REPO_URL =
        "https://raw.githubusercontent.com/bunny737378/Kinomi/provider/pro.json"
    private const val DEFAULT_REPO_NAME = "Kinomi Providers"
    private const val PREFS_NAME = "kinomi_extensions"
    private const val KEY_REPOS_JSON = "repos_json"
    private const val KEY_ACTIVE_PROVIDER = "active_provider_key"
    private const val PROVIDERS_DIR = "kinomi_providers"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _isBooting = MutableStateFlow(true)
    val isBooting: StateFlow<Boolean> = _isBooting.asStateFlow()

    private val _repositories = MutableStateFlow<List<RepositoryData>>(emptyList())
    val repositories: StateFlow<List<RepositoryData>> = _repositories.asStateFlow()

    private val _repoPlugins = MutableStateFlow<Map<String, List<SitePlugin>>>(emptyMap())
    val repoPlugins: StateFlow<Map<String, List<SitePlugin>>> = _repoPlugins.asStateFlow()

    private val _loadingRepos = MutableStateFlow<Set<String>>(emptySet())
    val loadingRepos: StateFlow<Set<String>> = _loadingRepos.asStateFlow()

    private val _isPreloadingRepos = MutableStateFlow(false)
    val isPreloadingRepos: StateFlow<Boolean> = _isPreloadingRepos.asStateFlow()

    private val _installingKeys = MutableStateFlow<Set<String>>(emptySet())
    val installingKeys: StateFlow<Set<String>> = _installingKeys.asStateFlow()

    private val _installedPlugins = MutableStateFlow<List<InstalledExtensionInfo>>(emptyList())
    val installedPlugins: StateFlow<List<InstalledExtensionInfo>> = _installedPlugins.asStateFlow()

    private val _loadedProviders = MutableStateFlow<List<ProviderEntry>>(emptyList())
    val loadedProviders: StateFlow<List<ProviderEntry>> = _loadedProviders.asStateFlow()

    private val _activeProvider = MutableStateFlow<ProviderEntry?>(null)
    val activeProvider: StateFlow<ProviderEntry?> = _activeProvider.asStateFlow()

    private val runtimes = ConcurrentHashMap<String, JsProviderRuntime>()
    private var appContext: Context? = null
    private var preloadJob: Job? = null
    private var initialized = false

    suspend fun initialize(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        KinomiHttp.init(ctx)

        if (!initialized) {
            _isBooting.value = true
        }

        withContext(Dispatchers.IO) {
            try {
                loadSavedRepositories(ctx)
                reloadInstalledProvidersFromDisk(ctx)

                val defaultRepo = _repositories.value.firstOrNull { it.url == DEFAULT_REPO_URL }
                    ?: RepositoryData(null, DEFAULT_REPO_NAME, DEFAULT_REPO_URL, "Official Kinomi JS providers")
                if (_loadedProviders.value.isEmpty()) {
                    val pluginsRes = loadRepositoryPlugins(defaultRepo, force = true)
                    val firstPlugin = pluginsRes.getOrNull()?.firstOrNull { it.internalName == "anidap" }
                        ?: pluginsRes.getOrNull()?.firstOrNull()
                    if (firstPlugin != null) {
                        installPlugin(ctx, firstPlugin)
                    }
                } else {
                    val pluginsRes = runCatching { loadRepositoryPlugins(defaultRepo, force = true) }.getOrNull()
                    val remoteList = pluginsRes?.getOrNull().orEmpty()
                    val installedMap = _installedPlugins.value.associateBy { it.internalName.lowercase() }
                    remoteList.forEach { remote ->
                        val local = installedMap[remote.internalName.lowercase()]
                        if (local != null && remote.version > local.version) {
                            runCatching { installPlugin(ctx, remote) }
                        }
                    }
                }
                initialized = true
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "Initialization warning: ${t.message}")
            } finally {
                _isBooting.value = false
            }
        }
    }

    fun reinitNetworkClients(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        KinomiHttp.reinit(ctx)
    }

    private fun providersRootDir(context: Context): File =
        File(context.applicationContext.filesDir, PROVIDERS_DIR).apply { mkdirs() }

    private fun loadSavedRepositories(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_REPOS_JSON, null)
        val list = mutableListOf<RepositoryData>()
        if (!raw.isNullOrBlank()) {
            runCatching {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val url = obj.optString("url", "").trim()
                    if (url.isBlank()) continue
                    list.add(
                        RepositoryData(
                            iconUrl = obj.optString("iconUrl", "").takeIf { it.isNotBlank() },
                            name = obj.optString("name", "").ifBlank { deriveRepoName(url) },
                            url = url,
                            description = obj.optString("description", "").takeIf { it.isNotBlank() }
                        )
                    )
                }
            }
        }
        if (list.none { it.url == DEFAULT_REPO_URL }) {
            list.add(
                0,
                RepositoryData(
                    iconUrl = "https://raw.githubusercontent.com/bunny737378/Kinomi/provider/anidap/anidap.png",
                    name = DEFAULT_REPO_NAME,
                    url = DEFAULT_REPO_URL,
                    description = "Official Kinomi anime & streaming providers"
                )
            )
            saveRepositories(context, list)
        }
        _repositories.value = list
    }

    private fun saveRepositories(context: Context, list: List<RepositoryData>) {
        val arr = JSONArray()
        list.forEach { r ->
            arr.put(JSONObject().apply {
                put("name", r.name)
                put("url", r.url)
                put("iconUrl", r.iconUrl ?: "")
                put("description", r.description ?: "")
            })
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_REPOS_JSON, arr.toString())
            .apply()
    }

    private fun reloadInstalledProvidersFromDisk(context: Context) {
        val root = providersRootDir(context)
        val loadedRuntimes = LinkedHashMap<String, JsProviderRuntime>()
        val installedList = mutableListOf<InstalledExtensionInfo>()
        val entries = mutableListOf<ProviderEntry>()

        val dirs = root.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name.lowercase() }.orEmpty()
        for (dir in dirs) {
            runCatching {
                val manifestFile = File(dir, "manifest.json")
                if (!manifestFile.isFile) return@runCatching
                val manifest = JSONObject(manifestFile.readText(Charsets.UTF_8))
                val id = manifest.optString("id", dir.name).trim().ifBlank { dir.name }
                val name = manifest.optString("name", id).trim().ifBlank { id }
                val version = manifest.optInt("version", 1)
                val lang = manifest.optString("language", "en").ifBlank { "en" }
                val desc = manifest.optString("description", "").takeIf { it.isNotBlank() }
                val tvTypesArr = manifest.optJSONArray("tvTypes")
                val tvTypes = buildList {
                    if (tvTypesArr != null) {
                        for (i in 0 until tvTypesArr.length()) {
                            val t = tvTypesArr.optString(i, "").trim()
                            if (t.isNotBlank()) add(t)
                        }
                    }
                }
                val metaFile = File(dir, "source_meta.json")
                val metaObj = if (metaFile.isFile) runCatching { JSONObject(metaFile.readText()) }.getOrNull() else null
                val sourceUrl = metaObj?.optString("manifestUrl", "").orEmpty()
                val sourceRepoUrl = metaObj?.optString("repoUrl", "").orEmpty()
                val iconUrl = metaObj?.optString("iconUrl", "")?.takeIf { it.isNotBlank() }
                    ?: manifest.optString("icon", "").takeIf { it.startsWith("http") }

                val catalogFileName = manifest.optString("catalog", "catalog.json").ifBlank { "catalog.json" }
                val catalogFile = File(dir, catalogFileName)
                val catalogText = if (catalogFile.isFile) catalogFile.readText(Charsets.UTF_8) else "{}"

                val scriptsArr = manifest.optJSONArray("scripts") ?: JSONArray()
                val scriptPairs = mutableListOf<Pair<String, String>>()
                for (i in 0 until scriptsArr.length()) {
                    val sName = scriptsArr.optString(i, "").trim()
                    if (sName.isBlank()) continue
                    val sFile = File(dir, sName)
                    if (!sFile.isFile) throw IllegalStateException("Missing script $sName")
                    scriptPairs.add(sName to sFile.readText(Charsets.UTF_8))
                }
                if (scriptPairs.isEmpty()) throw IllegalStateException("No scripts in $id")

                val settingsArr = manifest.optJSONArray("settings")
                val settingsSchema = buildList {
                    if (settingsArr != null) {
                        for (i in 0 until settingsArr.length()) {
                            val obj = settingsArr.optJSONObject(i) ?: continue
                            val key = obj.optString("key", "").trim()
                            if (key.isBlank()) continue
                            add(
                                ProviderSettingField(
                                    key = key,
                                    label = obj.optString("label", key).ifBlank { key },
                                    type = obj.optString("type", "text").ifBlank { "text" },
                                    hint = obj.optString("hint", ""),
                                    required = obj.optBoolean("required", false)
                                )
                            )
                        }
                    }
                }
                val storageBridge = JsStorageBridge(createProviderStorageStore(context, id))

                val runtime = JsProviderRuntime(
                    providerId = id,
                    displayName = name,
                    version = version,
                    language = lang,
                    iconUrl = iconUrl,
                    description = desc,
                    tvTypes = tvTypes,
                    catalogJson = catalogText,
                    scripts = scriptPairs,
                    storageBridge = storageBridge
                )
                loadedRuntimes[id] = runtime

                val sourceLabel = _repositories.value
                    .firstOrNull { it.url == sourceRepoUrl }
                    ?.name
                    ?: "Kinomi JS"

                val entry = ProviderEntry(
                    key = id,
                    runtime = runtime,
                    sourceLabel = sourceLabel,
                    displayName = name,
                    shortDisplayName = abbreviateProviderName(name),
                    isDuplicateName = false,
                    isStremio = false,
                    iconUrl = iconUrl,
                    sourcePlugin = dir.absolutePath
                )
                entries.add(entry)

                val cachedIcon = PluginIconCache.getCachedIconFile(context, iconUrl)?.absolutePath
                    ?: File(dir, manifest.optString("icon", "")).takeIf { it.isFile }?.absolutePath

                installedList.add(
                    InstalledExtensionInfo(
                        internalName = id,
                        filePath = dir.absolutePath,
                        url = sourceUrl,
                        isOnline = true,
                        version = version,
                        sourceLabel = sourceLabel,
                        providedEntries = listOf(entry),
                        iconUrl = iconUrl,
                        cachedIconPath = cachedIcon,
                        hasSettings = settingsSchema.isNotEmpty(),
                        settingsSchema = settingsSchema
                    )
                )
            }.onFailure { err ->
                Log.w(TAG, "Failed loading provider from ${dir.name}: ${err.message}")
            }
        }

        runtimes.clear()
        runtimes.putAll(loadedRuntimes)
        _installedPlugins.value = installedList
        _loadedProviders.value = entries

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedKey = prefs.getString(KEY_ACTIVE_PROVIDER, null)
        val selected = entries.firstOrNull { it.key == savedKey } ?: entries.firstOrNull()
        _activeProvider.value = selected
        if (selected != null) {
            prefs.edit().putString(KEY_ACTIVE_PROVIDER, selected.key).apply()
        }
    }

    fun selectProvider(entry: ProviderEntry) {
        _activeProvider.value = entry
        appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?.edit()
            ?.putString(KEY_ACTIVE_PROVIDER, entry.key)
            ?.apply()
    }

    fun getProviderByKey(key: String?): ProviderEntry? {
        if (key.isNullOrBlank()) return _activeProvider.value
        return _loadedProviders.value.firstOrNull { it.key.equals(key, ignoreCase = true) }
    }

    fun resolveProvider(apiKey: String?, apiName: String?): ProviderEntry? {
        val list = _loadedProviders.value
        if (!apiKey.isNullOrBlank()) {
            list.firstOrNull { it.key.equals(apiKey, ignoreCase = true) }?.let { return it }
        }
        if (!apiName.isNullOrBlank()) {
            list.firstOrNull { it.displayName.equals(apiName, ignoreCase = true) }?.let { return it }
        }
        return _activeProvider.value ?: list.firstOrNull()
    }

    fun isPluginInstalled(repoUrl: String, internalName: String, pluginUrl: String): Boolean {
        return _installedPlugins.value.any {
            it.internalName.equals(internalName, ignoreCase = true) ||
                (pluginUrl.isNotBlank() && it.url == pluginUrl)
        }
    }

    fun installedVersion(repoUrl: String, internalName: String, pluginUrl: String): Int? {
        return _installedPlugins.value.firstOrNull {
            it.internalName.equals(internalName, ignoreCase = true) ||
                (pluginUrl.isNotBlank() && it.url == pluginUrl)
        }?.version
    }

    suspend fun loadRepositoryPlugins(
        repoData: RepositoryData,
        force: Boolean = false
    ): Result<List<SitePlugin>> = withContext(Dispatchers.IO) {
        if (!force) {
            _repoPlugins.value[repoData.url]?.let { existing ->
                if (existing.isNotEmpty()) return@withContext Result.success(existing)
            }
        }
        _loadingRepos.value = _loadingRepos.value + repoData.url
        try {
            val resp = KinomiHttp.get(repoData.url, timeoutSec = 20L)
            if (resp.status !in 200..299) {
                return@withContext Result.failure(IllegalStateException("HTTP ${resp.status} loading ${repoData.url}"))
            }
            val list = parseProJsonEntries(
                body = resp.body,
                repoUrl = repoData.url,
                fetchManifest = { mUrl ->
                    runCatching {
                        val mResp = KinomiHttp.get(mUrl, timeoutSec = 10L)
                        if (mResp.status in 200..299) JSONObject(mResp.body) else null
                    }.getOrNull()
                }
            )
            if (list.isNotEmpty() || !_repoPlugins.value.containsKey(repoData.url)) {
                _repoPlugins.value = _repoPlugins.value + (repoData.url to list)
            }
            Result.success(list)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            _loadingRepos.value = _loadingRepos.value - repoData.url
        }
    }

    internal fun parseProJsonEntries(
        body: String,
        repoUrl: String,
        fetchManifest: (String) -> JSONObject? = { null }
    ): List<SitePlugin> {
        val arr = JSONArray(body.trim())
        val repoBase = repoUrl.substringBeforeLast('/') + "/"
        return buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                // Support both {id, icon, manifest} and {internalName, iconUrl, url} pro.json schemas
                val id = obj.optString("id", "").trim()
                    .ifBlank { obj.optString("internalName", "").trim() }
                if (id.isBlank()) continue
                val name = obj.optString("name", id).ifBlank { id }
                val rawIcon = obj.optString("icon", "").trim()
                    .ifBlank { obj.optString("iconUrl", "").trim() }
                val iconUrl = when {
                    rawIcon.startsWith("http", ignoreCase = true) -> rawIcon
                    rawIcon.isNotBlank() -> "$repoBase$id/$rawIcon"
                    else -> "$repoBase$id/$id.png"
                }
                val manifestUrl = obj.optString("manifest", "").trim()
                    .ifBlank { obj.optString("url", "").trim() }
                    .ifBlank { "$repoBase$id/manifest.json" }
                val manifestMeta = fetchManifest(manifestUrl)

                val tvTypes = buildList {
                    val typesArr = manifestMeta?.optJSONArray("tvTypes") ?: obj.optJSONArray("tvTypes")
                    if (typesArr != null) {
                        for (t in 0 until typesArr.length()) {
                            val v = typesArr.optString(t, "").trim()
                            if (v.isNotBlank()) add(v)
                        }
                    }
                }

                val versionVal = manifestMeta?.optInt("version", obj.optInt("version", 1))
                    ?: obj.optInt("version", 1)
                val langVal = manifestMeta?.optString("language", "")?.takeIf { it.isNotBlank() }
                    ?: obj.optString("language", "en").ifBlank { "en" }

                add(
                    SitePlugin(
                        url = manifestUrl,
                        status = 1,
                        version = versionVal,
                        apiVersion = 1,
                        name = name,
                        internalName = id,
                        authors = emptyList(),
                        description = obj.optString("description", "").takeIf { it.isNotBlank() }
                            ?: manifestMeta?.optString("description", "")?.takeIf { it.isNotBlank() },
                        repositoryUrl = repoUrl,
                        language = langVal,
                        iconUrl = iconUrl,
                        tvTypes = tvTypes,
                        fileSize = null,
                        fileHash = null
                    )
                )
            }
        }
    }

    suspend fun preloadAllRepositories(force: Boolean = false) {
        if (_isPreloadingRepos.value && !force) return
        preloadJob?.cancel()
        preloadJob = scope.async {
            _isPreloadingRepos.value = true
            try {
                coroutineScope {
                    _repositories.value.map { repo ->
                        async { loadRepositoryPlugins(repo, force = force) }
                    }.awaitAll()
                }
            } finally {
                _isPreloadingRepos.value = false
            }
        }
        preloadJob?.join()
    }

    fun cancelRepoPreload() {
        preloadJob?.cancel()
        preloadJob = null
        _isPreloadingRepos.value = false
    }

    suspend fun addSourceFromInput(context: Context, rawInput: String): Result<AddSourceResult> =
        withContext(Dispatchers.IO) {
            val ctx = context.applicationContext
            val input = rawInput.trim()
            if (input.isBlank()) {
                return@withContext Result.failure(IllegalArgumentException("Enter a pro.json, manifest.json, or GitHub URL"))
            }

            if (input.endsWith("manifest.json", ignoreCase = true)) {
                val manifestResp = runCatching { KinomiHttp.get(input, timeoutSec = 15L) }.getOrNull()
                if (manifestResp == null || manifestResp.status !in 200..299) {
                    return@withContext Result.failure(IllegalStateException("Failed to fetch manifest.json"))
                }
                val mObj = JSONObject(manifestResp.body)
                val id = mObj.optString("id", "").ifBlank { input.substringBeforeLast('/').substringAfterLast('/') }
                val name = mObj.optString("name", id)
                val base = input.substringBeforeLast('/') + "/"
                val icon = mObj.optString("icon", "").let { if (it.startsWith("http")) it else "$base$it" }
                val sitePlugin = SitePlugin(
                    url = input,
                    status = 1,
                    version = mObj.optInt("version", 1),
                    apiVersion = 1,
                    name = name,
                    internalName = id,
                    authors = emptyList(),
                    description = mObj.optString("description", "").takeIf { it.isNotBlank() },
                    repositoryUrl = "",
                    language = mObj.optString("language", "en"),
                    iconUrl = icon.takeIf { it.isNotBlank() },
                    tvTypes = emptyList(),
                    fileSize = null,
                    fileHash = null
                )
                return@withContext installPlugin(ctx, sitePlugin).map {
                    AddSourceResult.DirectPluginInstalled(
                        pluginName = name,
                        addedApis = listOf(name),
                        addedRepos = 0,
                        wasUpdate = false
                    )
                }
            }

            val resolvedProUrl = resolveProJsonUrl(input)
                ?: return@withContext Result.failure(IllegalStateException("Could not find a valid pro.json at \"$input\""))

            val repo = RepositoryData(
                iconUrl = null,
                name = deriveRepoName(resolvedProUrl),
                url = resolvedProUrl,
                description = null
            )
            val pluginsRes = loadRepositoryPlugins(repo, force = true)
            if (pluginsRes.isFailure) {
                return@withContext Result.failure(
                    pluginsRes.exceptionOrNull() ?: IllegalStateException("Failed loading repository")
                )
            }
            val current = _repositories.value.toMutableList()
            if (current.none { it.url == resolvedProUrl }) {
                current.add(repo)
                _repositories.value = current
                saveRepositories(ctx, current)
            }
            Result.success(
                AddSourceResult.RepositoryAdded(
                    repository = repo,
                    plugins = pluginsRes.getOrDefault(emptyList())
                )
            )
        }

    private fun resolveProJsonUrl(raw: String): String? {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.endsWith(".json", ignoreCase = true)) {
            val resp = runCatching { KinomiHttp.get(trimmed, timeoutSec = 10L) }.getOrNull()
            if (resp != null && resp.status in 200..299 && resp.body.trimStart().startsWith("[")) {
                return trimmed
            }
            return null
        }

        val candidates = mutableListOf<String>()
        val ghMatch = Regex("""^https?://github\.com/([^/]+)/([^/]+)(?:/tree/([^/]+)(.*))?$""", RegexOption.IGNORE_CASE)
            .matchEntire(trimmed)
        if (ghMatch != null) {
            val owner = ghMatch.groupValues[1]
            val repo = ghMatch.groupValues[2].removeSuffix(".git")
            val branch = ghMatch.groupValues[3]
            val subPath = ghMatch.groupValues[4].trim('/')
            val branches = if (branch.isNotBlank()) listOf(branch) else listOf("provider", "main", "master")
            branches.forEach { b ->
                val prefix = if (subPath.isNotBlank()) "$b/$subPath" else b
                candidates.add("https://raw.githubusercontent.com/$owner/$repo/$prefix/pro.json")
            }
        } else if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
            candidates.add("$trimmed/pro.json")
        }

        for (candidate in candidates) {
            val resp = runCatching { KinomiHttp.get(candidate, timeoutSec = 10L) }.getOrNull()
            if (resp != null && resp.status in 200..299 && resp.body.trimStart().startsWith("[")) {
                return candidate
            }
        }
        return null
    }

    private fun deriveRepoName(url: String): String {
        if (url == DEFAULT_REPO_URL) return DEFAULT_REPO_NAME
        val parts = url.removePrefix("https://raw.githubusercontent.com/")
            .split('/')
            .filter { it.isNotBlank() }
        return if (parts.size >= 2) "${parts[0]}/${parts[1]}" else url.substringAfter("://").substringBefore('/')
    }

    suspend fun installPlugin(context: Context, plugin: SitePlugin): Result<String> = withContext(Dispatchers.IO) {
        val ctx = context.applicationContext
        val installKey = "${plugin.repositoryUrl}::${plugin.internalName}::${plugin.url}"
        _installingKeys.value = _installingKeys.value + installKey
        try {
            val manifestResp = KinomiHttp.get(plugin.url, timeoutSec = 20L)
            if (manifestResp.status !in 200..299) {
                return@withContext Result.failure(IllegalStateException("HTTP ${manifestResp.status} downloading manifest"))
            }
            val manifestObj = JSONObject(manifestResp.body)
            val id = manifestObj.optString("id", plugin.internalName).trim().ifBlank { plugin.internalName }
            val baseDirUrl = plugin.url.substringBeforeLast('/') + "/"
            val targetDir = File(providersRootDir(ctx), id)
            val stageDir = File(providersRootDir(ctx), ".stage_${id}_${System.currentTimeMillis()}").apply { mkdirs() }

            try {
                File(stageDir, "manifest.json").writeText(manifestObj.toString(2), Charsets.UTF_8)

                val catalogFileName = manifestObj.optString("catalog", "catalog.json").ifBlank { "catalog.json" }
                val catalogResp = KinomiHttp.get("$baseDirUrl$catalogFileName", timeoutSec = 20L)
                if (catalogResp.status in 200..299 && catalogResp.body.isNotBlank()) {
                    File(stageDir, catalogFileName).writeText(catalogResp.body, Charsets.UTF_8)
                } else {
                    File(stageDir, catalogFileName).writeText("{}", Charsets.UTF_8)
                }

                val scriptsArr = manifestObj.optJSONArray("scripts")
                    ?: throw IllegalStateException("Manifest missing scripts array")
                for (i in 0 until scriptsArr.length()) {
                    val scriptName = scriptsArr.optString(i, "").trim()
                    if (scriptName.isBlank()) continue
                    val scriptResp = KinomiHttp.get("$baseDirUrl$scriptName", timeoutSec = 20L)
                    if (scriptResp.status !in 200..299 || scriptResp.body.isBlank()) {
                        throw IllegalStateException("Failed downloading script $scriptName (HTTP ${scriptResp.status})")
                    }
                    val scriptFile = File(stageDir, scriptName)
                    scriptFile.parentFile?.mkdirs()
                    scriptFile.writeText(scriptResp.body, Charsets.UTF_8)
                }

                val iconFileName = manifestObj.optString("icon", "").trim()
                val resolvedIconUrl = when {
                    !plugin.iconUrl.isNullOrBlank() -> plugin.iconUrl
                    iconFileName.startsWith("http", ignoreCase = true) -> iconFileName
                    iconFileName.isNotBlank() -> "$baseDirUrl$iconFileName"
                    else -> null
                }
                if (resolvedIconUrl != null) {
                    PluginIconCache.cacheIcon(ctx, resolvedIconUrl)
                }

                val metaObj = JSONObject().apply {
                    put("manifestUrl", plugin.url)
                    put("repoUrl", plugin.repositoryUrl)
                    put("iconUrl", resolvedIconUrl ?: "")
                }
                File(stageDir, "source_meta.json").writeText(metaObj.toString(), Charsets.UTF_8)

                if (targetDir.exists()) targetDir.deleteRecursively()
                if (!stageDir.renameTo(targetDir)) {
                    stageDir.copyRecursively(targetDir, overwrite = true)
                    stageDir.deleteRecursively()
                }
            } catch (t: Throwable) {
                stageDir.deleteRecursively()
                throw t
            }

            val prevVersion = _installedPlugins.value
                .firstOrNull { it.internalName.equals(id, ignoreCase = true) }
                ?.version
            reloadInstalledProvidersFromDisk(ctx)
            val verb = if (prevVersion != null) "Updated" else "Installed"
            Result.success("$verb ${plugin.name}")
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            _installingKeys.value = _installingKeys.value - installKey
        }
    }

    suspend fun uninstallPlugin(filePath: String): Result<Unit> = withContext(Dispatchers.IO) {
        val ctx = appContext ?: return@withContext Result.failure(IllegalStateException("Context unavailable"))
        runCatching {
            File(filePath).deleteRecursively()
            reloadInstalledProvidersFromDisk(ctx)
        }
    }

    suspend fun uninstallPlugin(context: Context, repoUrl: String, internalName: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            val ctx = context.applicationContext
            runCatching {
                val target = _installedPlugins.value.firstOrNull {
                    it.internalName.equals(internalName, ignoreCase = true)
                }
                if (target != null) {
                    File(target.filePath).deleteRecursively()
                } else {
                    File(providersRootDir(ctx), internalName).deleteRecursively()
                }
                reloadInstalledProvidersFromDisk(ctx)
            }
        }

    suspend fun removeRepository(context: Context, repoUrl: String): Result<Unit> = withContext(Dispatchers.IO) {
        val ctx = context.applicationContext
        runCatching {
            val updated = _repositories.value.filterNot { it.url == repoUrl }
            _repositories.value = updated
            _repoPlugins.value = _repoPlugins.value - repoUrl
            saveRepositories(ctx, updated)
        }
    }

    private fun createProviderStorageStore(context: Context, providerId: String): ProviderStorageStore {
        val safeId = providerId.lowercase().replace(Regex("[^a-z0-9._-]"), "_")
        val prefs = context.applicationContext.getSharedPreferences("kinomi_provider_storage_$safeId", Context.MODE_PRIVATE)
        return object : ProviderStorageStore {
            override fun get(key: String): String = prefs.getString(key, "").orEmpty()
            override fun set(key: String, value: String?) {
                if (value == null) prefs.edit().remove(key).apply()
                else prefs.edit().putString(key, value).apply()
            }
            override fun remove(key: String) {
                prefs.edit().remove(key).apply()
            }
            override fun clear() {
                prefs.edit().clear().apply()
            }
        }
    }

    fun getPluginSettingValues(context: Context, internalName: String): Map<String, String> {
        val info = _installedPlugins.value.firstOrNull { it.internalName.equals(internalName, ignoreCase = true) }
            ?: return emptyMap()
        val store = createProviderStorageStore(context, info.internalName)
        return info.settingsSchema.associate { it.key to store.get(it.key) }
    }

    fun savePluginSettingValues(context: Context, internalName: String, values: Map<String, String>) {
        val store = createProviderStorageStore(context, internalName)
        values.forEach { (k, v) ->
            val trimmed = v.trim()
            if (trimmed.isEmpty()) store.remove(k) else store.set(k, trimmed)
        }
        // Clear any cached session token so the provider logs in fresh with updated credentials.
        store.remove("sessionCookie")
        store.remove("sessionCookieExp")
    }

    fun clearPluginSettingValues(context: Context, internalName: String) {
        createProviderStorageStore(context, internalName).clear()
    }

    fun openPluginSettings(context: Context, filePath: String): Result<Unit> =
        Result.failure(IllegalStateException("This provider has no additional settings."))

    fun getCacheBreakdown(context: Context): CacheBreakdown {
        val appCtx = context.applicationContext
        val httpBytes = KinomiHttp.getHttpCacheSizeBytes(appCtx)
        val imageBytes = KinomiHttp.getImageCacheSizeBytes(appCtx)
        val iconsBytes = PluginIconCache.getCacheSizeBytes(appCtx)
        val repoCatalogBytes = _repoPlugins.value.values.sumOf { list ->
            list.sumOf { p ->
                (p.name.length + p.internalName.length + p.url.length + (p.description?.length ?: 0) + 120).toLong()
            }
        }
        return CacheBreakdown(
            httpCacheBytes = httpBytes,
            imageCacheBytes = imageBytes,
            providerIconsBytes = iconsBytes,
            repoCatalogBytes = repoCatalogBytes,
            webCookiesBytes = 0L
        )
    }

    fun clearCacheCategory(context: Context, category: CacheCategory): Long {
        val appCtx = context.applicationContext
        return when (category) {
            CacheCategory.HttpNetwork -> KinomiHttp.clearHttpCache(appCtx)
            CacheCategory.Images -> KinomiHttp.clearImageCache(appCtx)
            CacheCategory.ProviderIcons -> PluginIconCache.clearCache(appCtx)
            CacheCategory.RepositoryLists -> {
                val before = getCacheBreakdown(appCtx).repoCatalogBytes
                cancelRepoPreload()
                _repoPlugins.value = emptyMap()
                before
            }
            CacheCategory.WebCookies -> 0L
            CacheCategory.All -> {
                KinomiHttp.cancelAll()
                clearCacheCategory(appCtx, CacheCategory.HttpNetwork) +
                    clearCacheCategory(appCtx, CacheCategory.Images) +
                    clearCacheCategory(appCtx, CacheCategory.ProviderIcons) +
                    clearCacheCategory(appCtx, CacheCategory.RepositoryLists)
            }
        }
    }

    fun clearHttpCache(context: Context): Long =
        clearCacheCategory(context, CacheCategory.HttpNetwork)

    fun clearMetaItemCache(urls: Collection<String>) {
        urls.forEach { u ->
            if (u.isNotBlank()) KinomiHttp.removeCachedUrl(u)
        }
    }

    fun clearPlayerTempCaches(context: Context) {
        val appCtx = context.applicationContext
        runCatching {
            appCtx.cacheDir.listFiles()?.forEach { f ->
                val name = f.name.lowercase()
                if (name.contains("exo") || name.contains("media3") || name.contains("player_tmp")) {
                    f.deleteRecursively()
                }
            }
        }
    }

    fun autoClearTempCaches(context: Context, maxAgeMs: Long = 1000L * 60L * 60L * 6L): Long {
        val appCtx = context.applicationContext
        val now = System.currentTimeMillis()
        val cutoff = now - maxAgeMs.coerceAtLeast(0L)
        var freedBytes = 0L
        clearPlayerTempCaches(appCtx)

        val tempCacheDirs = listOf(
            File(appCtx.cacheDir, "http_cache"),
            File(appCtx.cacheDir, "image_cache"),
            File(appCtx.cacheDir, "coil3_disk_cache")
        )
        tempCacheDirs.forEach { dir ->
            if (!dir.exists()) return@forEach
            runCatching {
                dir.listFiles()?.forEach { child ->
                    if (child.name == "journal") return@forEach
                    if (maxAgeMs <= 0L || child.lastModified() < cutoff) {
                        val size = if (child.isDirectory) {
                            child.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                        } else {
                            child.length()
                        }
                        if (child.deleteRecursively()) {
                            freedBytes += size
                        }
                    }
                }
            }
        }

        runCatching {
            appCtx.cacheDir.listFiles()?.forEach { f ->
                if (f.name == "plugin_icons" || f.name == "downloaded_posters") return@forEach
                if (f.isFile && f.name.endsWith(".tmp", ignoreCase = true) && (maxAgeMs <= 0L || f.lastModified() < cutoff)) {
                    val sz = f.length()
                    if (f.delete()) freedBytes += sz
                }
            }
        }
        return freedBytes
    }
}
