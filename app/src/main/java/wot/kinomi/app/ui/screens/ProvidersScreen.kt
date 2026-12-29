package wot.kinomi.app.ui.screens

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import wot.kinomi.app.ui.components.AppIcons
import wot.kinomi.app.ui.components.AppToastManager
import wot.kinomi.app.ui.components.JoinedPillClusterSelector
import wot.kinomi.app.ui.components.M3InlineSpinner
import wot.kinomi.app.ui.theme.AppColors
import wot.kinomi.app.ui.theme.LocalAppFontFamily
import wot.kinomi.provider.controller.ProviderController
import wot.kinomi.provider.data.AddSourceOutcome
import wot.kinomi.provider.data.RepoInfo
import wot.kinomi.provider.data.SitePluginInfo
import kotlinx.coroutines.launch

private data class UniversalPluginMatch(
    val repo: RepoInfo,
    val plugin: SitePluginInfo
)

@Composable
fun ProvidersScreen(
    onBack: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val scope = rememberCoroutineScope()

    val repositories by ProviderController.repositories.collectAsState()
    val repoPlugins by ProviderController.repoPlugins.collectAsState()
    val loadingRepos by ProviderController.loadingRepos.collectAsState()
    val isPreloadingRepos by ProviderController.isPreloadingRepos.collectAsState()
    val installedPlugins by ProviderController.installedPlugins.collectAsState()
    val activeProvider by ProviderController.activeProvider.collectAsState()
    val installingKeys by ProviderController.installingKeys.collectAsState()

    // Animated universal title-bar search state
    var isUniversalSearchOpen by remember { mutableStateOf(false) }
    var universalSearchQuery by remember { mutableStateOf("") }
    val searchFocusRequester = remember { FocusRequester() }

    // CloudStream state
    var csSourceInput by remember { mutableStateOf("") }
    var isAddingCs by remember { mutableStateOf(false) }
    var csActiveTab by remember { mutableIntStateOf(if (installedPlugins.isNotEmpty()) 0 else 1) } // 0 = Installed, 1 = Manage
    var expandedRepoUrl by remember { mutableStateOf<String?>(null) }
    var pluginFilterQuery by remember { mutableStateOf("") }
    var repoPendingDelete by remember { mutableStateOf<RepoInfo?>(null) }

    // Automatically expand official repo when no extensions are installed yet
    LaunchedEffect(repositories, installedPlugins.size) {
        if (installedPlugins.isEmpty() && expandedRepoUrl == null && repositories.isNotEmpty()) {
            expandedRepoUrl = repositories.first().url
        }
    }

    // Cancel any active background repo preloading if user leaves Providers screen
    DisposableEffect(Unit) {
        onDispose {
            ProviderController.cancelRepoPreload()
        }
    }

    LaunchedEffect(isUniversalSearchOpen) {
        if (isUniversalSearchOpen) {
            runCatching { searchFocusRequester.requestFocus() }
        } else {
            ProviderController.cancelRepoPreload()
        }
    }

    // Only index all repositories when user explicitly types a universal search query
    LaunchedEffect(isUniversalSearchOpen, universalSearchQuery) {
        if (isUniversalSearchOpen &&
            universalSearchQuery.isNotBlank() &&
            repositories.isNotEmpty()
        ) {
            ProviderController.preloadAllRepositories(force = false)
        }
    }

    val universalCsMatches = remember(universalSearchQuery, repositories, repoPlugins) {
        val q = universalSearchQuery.trim()
        if (q.isBlank()) return@remember emptyList<UniversalPluginMatch>()
        val repoByUrl = repositories.associateBy { it.url }
        buildList {
            repoPlugins.forEach { (repoUrl, plugins) ->
                val repo = repoByUrl[repoUrl] ?: return@forEach
                plugins.forEach { p ->
                    val matched = p.name.contains(q, ignoreCase = true) ||
                        p.internalName.contains(q, ignoreCase = true) ||
                        (p.language?.contains(q, ignoreCase = true) == true) ||
                        (p.description?.contains(q, ignoreCase = true) == true) ||
                        p.tvTypes.any { it.contains(q, ignoreCase = true) }
                    if (matched) add(UniversalPluginMatch(repo, p))
                }
            }
        }.sortedWith(
            compareByDescending<UniversalPluginMatch> {
                it.plugin.name.startsWith(q, ignoreCase = true) || it.plugin.internalName.startsWith(q, ignoreCase = true)
            }.thenBy { it.plugin.name.lowercase() }
        )
    }

    fun submitCsSource() {
        val raw = csSourceInput.trim()
        if (raw.isBlank() || isAddingCs) return
        focusManager.clearFocus()
        isAddingCs = true
        scope.launch {
            val result = ProviderController.addSourceFromInput(context, raw)
            isAddingCs = false
            result.onSuccess { res ->
                csSourceInput = ""
                when (res) {
                    is AddSourceOutcome.RepositoryAdded -> {
                        csActiveTab = 1
                        expandedRepoUrl = if (res.isMetaRepoSynced && res.addedChildRepos > 0) null else res.repository.url
                        pluginFilterQuery = ""
                        val message = when {
                            res.isMetaRepoSynced && res.addedChildRepos > 0 ->
                                "Synced ${res.repository.name}: added ${res.addedChildRepos} repositories"
                            res.addedChildRepos > 0 && res.plugins.isNotEmpty() ->
                                "Added ${res.repository.name} (${res.plugins.size} extensions + ${res.addedChildRepos} repos)"
                            res.addedChildRepos > 0 ->
                                "Added ${res.repository.name} (+${res.addedChildRepos} repositories)"
                            else ->
                                "Added \"${res.repository.name}\" (${res.plugins.size} extensions)"
                        }
                        AppToastManager.showSuccess(message)
                    }

                    is AddSourceOutcome.DirectPluginInstalled -> {
                        csActiveTab = if (res.addedRepos > 0) 1 else 0
                        val verb = if (res.wasUpdate) "Updated" else "Installed"
                        val detail = when {
                            res.addedRepos > 0 -> "$verb ${res.pluginName} & added ${res.addedRepos} repositories"
                            res.addedApis.isNotEmpty() -> "$verb ${res.pluginName} (${res.addedApis.joinToString()})"
                            else -> "$verb ${res.pluginName}"
                        }
                        AppToastManager.showSuccess(detail)
                    }
                }
            }.onFailure { err ->
                AppToastManager.showError(err.message ?: "Failed to load \"$raw\"")
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(AppColors.Background)
            .statusBarsPadding()
    ) {
        AnimatedContent(
            targetState = isUniversalSearchOpen,
            transitionSpec = {
                if (targetState) {
                    (fadeIn(tween(220)) + slideInHorizontally(tween(240)) { it / 3 } + scaleIn(tween(220), initialScale = 0.96f))
                        .togetherWith(fadeOut(tween(150)) + slideOutHorizontally(tween(180)) { -it / 4 })
                } else {
                    (fadeIn(tween(200)) + slideInHorizontally(tween(220)) { -it / 4 })
                        .togetherWith(fadeOut(tween(150)) + slideOutHorizontally(tween(180)) { it / 3 })
                }
            },
            label = "providers_header_search"
        ) { searching ->
            if (!searching) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(60.dp)
                        .padding(start = if (onBack != null) 8.dp else 16.dp, end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (onBack != null) {
                        IconButton(onClick = onBack) {
                            Icon(AppIcons.ChevronBack, "Back", tint = AppColors.Primary, modifier = Modifier.size(22.dp))
                        }
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Providers",
                            color = AppColors.TextPrimary,
                            fontSize = 21.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "${repositories.size} repositories • ${installedPlugins.size} installed",
                            color = AppColors.TextMuted,
                            fontSize = 12.sp
                        )
                    }
                    IconButton(
                        onClick = { isUniversalSearchOpen = true },
                        modifier = Modifier.testTag("providers_search_toggle")
                    ) {
                        Icon(
                            imageVector = AppIcons.Search,
                            contentDescription = "Search extensions",
                            tint = AppColors.TextPrimary,
                            modifier = Modifier.size(21.dp)
                        )
                    }
                }
            } else {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(60.dp)
                        .padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = {
                            universalSearchQuery = ""
                            isUniversalSearchOpen = false
                            focusManager.clearFocus()
                        }
                    ) {
                        Icon(AppIcons.ChevronBack, "Close Search", tint = AppColors.Primary, modifier = Modifier.size(22.dp))
                    }
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .height(42.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(AppColors.Surface)
                            .padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = AppIcons.Search,
                            contentDescription = null,
                            tint = AppColors.TextMuted,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        BasicTextField(
                            value = universalSearchQuery,
                            onValueChange = { universalSearchQuery = it },
                            singleLine = true,
                            textStyle = TextStyle(
                                fontFamily = LocalAppFontFamily.current,
                                color = AppColors.TextPrimary,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium
                            ),
                            cursorBrush = SolidColor(AppColors.Accent),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
                            modifier = Modifier
                                .weight(1f)
                                .focusRequester(searchFocusRequester)
                                .testTag("providers_universal_search_input"),
                            decorationBox = { inner ->
                                if (universalSearchQuery.isEmpty()) {
                                    Text(
                                        text = "Search across all repositories...",
                                        color = AppColors.TextMuted,
                                        fontSize = 13.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                inner()
                            }
                        )
                        if (universalSearchQuery.isNotEmpty()) {
                            IconButton(
                                onClick = { universalSearchQuery = "" }
                            ) {
                                Icon(
                                    imageVector = AppIcons.Close,
                                    contentDescription = "Clear",
                                    tint = AppColors.TextMuted,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                }
            }
        }

        if (isUniversalSearchOpen && universalSearchQuery.isNotBlank()) {
            Spacer(modifier = Modifier.height(4.dp))

            if (isPreloadingRepos || loadingRepos.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(AppColors.Surface)
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    M3InlineSpinner(size = 15.dp)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Indexing repositories (${repoPlugins.size}/${repositories.size})...",
                        color = AppColors.TextSecondary,
                        fontSize = 12.sp
                    )
                }
            }

            if (universalCsMatches.isEmpty() && !isPreloadingRepos && loadingRepos.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(AppIcons.Search, null, tint = AppColors.TextMuted, modifier = Modifier.size(40.dp))
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = "No matching extensions for \"${universalSearchQuery.trim()}\"",
                            color = AppColors.TextSecondary,
                            fontSize = 14.sp,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 104.dp)
                ) {
                    item(key = "uni_count") {
                        Text(
                            text = "${universalCsMatches.size} matching extension${if (universalCsMatches.size == 1) "" else "s"}",
                            color = AppColors.TextMuted,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                        )
                    }
                    itemsIndexed(
                        items = universalCsMatches,
                        key = { idx, it -> "${idx}_${it.repo.url}::${it.plugin.internalName}::${it.plugin.url}" }
                    ) { _, match ->
                        val installKey = "${match.repo.url}::${match.plugin.internalName}"
                        val isInstalling = installKey in installingKeys
                        val installedVer = ProviderController.installedVersion(match.repo.url, match.plugin.internalName, match.plugin.url)
                        val isInstalled = ProviderController.isPluginInstalled(match.repo.url, match.plugin.internalName, match.plugin.url)
                        val hasUpdate = isInstalled && installedVer != null && match.plugin.version > installedVer

                        SitePluginFlatRow(
                            plugin = match.plugin,
                            repoNameBadge = match.repo.name,
                            isInstalled = isInstalled,
                            hasUpdate = hasUpdate,
                            isInstalling = isInstalling,
                            onInstall = {
                                scope.launch {
                                    val res = ProviderController.installPlugin(context, match.plugin)
                                    res.onSuccess { msg -> AppToastManager.showSuccess(msg) }
                                        .onFailure { err -> AppToastManager.showError(err.message ?: "Failed installing ${match.plugin.name}") }
                                }
                            },
                            onUninstall = {
                                scope.launch {
                                    val res = ProviderController.uninstallPlugin(context, match.repo.url, match.plugin.internalName)
                                    res.onSuccess { AppToastManager.showSuccess("Uninstalled ${match.plugin.name}") }
                                        .onFailure { err -> AppToastManager.showError(err.message ?: "Uninstall failed") }
                                }
                            }
                        )
                    }
                }
            }
            return
        }

        SourceAddInputBar(
            value = csSourceInput,
            onValueChange = { csSourceInput = it },
            placeholder = "Shortname, repo JSON URL, or .cs3 link",
            isAdding = isAddingCs,
            onSubmit = ::submitCsSource
        )

        JoinedPillClusterSelector(
            labels = listOf(
                "Installed (${installedPlugins.size})",
                "Manage (${repositories.size})"
            ),
            selectedIndex = csActiveTab,
            onSelect = { csActiveTab = it },
            height = 38.dp,
            modifier = Modifier
                .padding(horizontal = 16.dp)
                .padding(bottom = 8.dp)
                .testTag("providers_tab_selector")
        )

        if (csActiveTab == 0) {
            if (installedPlugins.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(AppIcons.Extension, null, tint = AppColors.TextMuted, modifier = Modifier.size(44.dp))
                        Spacer(modifier = Modifier.height(14.dp))
                        Text(
                            text = "No Extensions Installed",
                            color = AppColors.TextPrimary,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "Install extensions from Manage repositories or paste a direct .cs3 URL above.",
                            color = AppColors.TextSecondary,
                            fontSize = 13.sp,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(top = 8.dp, bottom = 104.dp)
                ) {
                    itemsIndexed(installedPlugins, key = { idx, it -> "${idx}_${it.filePath}" }) { _, info ->
                        InstalledExtensionFlatRow(
                            info = info,
                            activeProviderKey = activeProvider?.key,
                            onSelectEntry = { entry ->
                                ProviderController.selectProvider(entry.key)
                                AppToastManager.showSuccess("Active provider: ${entry.displayName}")
                            },
                            onOpenSettings = if (info.hasSettings) {
                                {
                                    ProviderController.openPluginSettings(context, info.filePath)
                                        .onFailure { err ->
                                            AppToastManager.showError(err.message ?: "Could not open extension settings")
                                        }
                                }
                            } else null,
                            onUninstall = {
                                scope.launch {
                                    val res = ProviderController.uninstallPlugin(info.filePath)
                                    res.onSuccess { AppToastManager.showSuccess("Uninstalled ${info.internalName}") }
                                        .onFailure { err -> AppToastManager.showError(err.message ?: "Failed to uninstall") }
                                }
                            }
                        )
                    }
                }
            }
        } else {
            if (repositories.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(AppIcons.FolderOpen, null, tint = AppColors.TextMuted, modifier = Modifier.size(44.dp))
                        Spacer(modifier = Modifier.height(14.dp))
                        Text(
                            text = "No Repositories Added",
                            color = AppColors.TextPrimary,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "Enter a CloudStream repo shortname, repo JSON URL, or direct .cs3 URL above.",
                            color = AppColors.TextSecondary,
                            fontSize = 13.sp,
                            lineHeight = 19.sp,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(top = 8.dp, bottom = 104.dp)
                ) {
                    items(repositories, key = { it.url }) { repo ->
                        val isExpanded = expandedRepoUrl == repo.url
                        val isLoading = repo.url in loadingRepos
                        val plugins = repoPlugins[repo.url].orEmpty()

                        LaunchedEffect(isExpanded, repo.url) {
                            if (isExpanded && !repoPlugins.containsKey(repo.url)) {
                                ProviderController.loadRepositoryPlugins(repo.url)
                            }
                        }

                        RepositoryFlatItem(
                            repo = repo,
                            isExpanded = isExpanded,
                            isLoading = isLoading,
                            plugins = plugins,
                            filterQuery = if (isExpanded) pluginFilterQuery else "",
                            onFilterChange = { pluginFilterQuery = it },
                            installingKeys = installingKeys,
                            onToggleExpand = {
                                if (isExpanded) {
                                    expandedRepoUrl = null
                                } else {
                                    expandedRepoUrl = repo.url
                                    pluginFilterQuery = ""
                                }
                            },
                            onRefresh = {
                                scope.launch {
                                    val res = ProviderController.loadRepositoryPlugins(repo.url, force = true)
                                    res.onSuccess { list ->
                                        AppToastManager.showSuccess("Loaded ${list.size} extensions from ${repo.name}")
                                    }.onFailure { err ->
                                        AppToastManager.showError(err.message ?: "Refresh failed")
                                    }
                                }
                            },
                            onDelete = { repoPendingDelete = repo },
                            onInstallAll = {
                                scope.launch {
                                    val res = ProviderController.installAllPluginsInRepo(context, repo.url)
                                    res.onSuccess { batch ->
                                        when {
                                            batch.totalTargeted == 0 ->
                                                AppToastManager.showSuccess("All extensions in ${repo.name} are already installed")
                                            batch.addedRepos > 0 ->
                                                AppToastManager.showSuccess("Synced ${batch.addedRepos} repositories")
                                            batch.failedCount > 0 ->
                                                AppToastManager.showSuccess("Installed ${batch.installedCount}/${batch.totalTargeted} extensions (${batch.failedCount} failed)")
                                            else ->
                                                AppToastManager.showSuccess("Installed ${batch.installedCount} extensions from ${repo.name}")
                                        }
                                    }.onFailure { err ->
                                        AppToastManager.showError(err.message ?: "Batch install failed")
                                    }
                                }
                            },
                            onInstall = { plugin ->
                                scope.launch {
                                    val res = ProviderController.installPlugin(context, plugin)
                                    res.onSuccess { msg -> AppToastManager.showSuccess(msg) }
                                        .onFailure { err -> AppToastManager.showError(err.message ?: "Failed installing ${plugin.name}") }
                                }
                            },
                            onUninstall = { plugin ->
                                scope.launch {
                                    val res = ProviderController.uninstallPlugin(context, repo.url, plugin.internalName)
                                    res.onSuccess { AppToastManager.showSuccess("Uninstalled ${plugin.name}") }
                                        .onFailure { err -> AppToastManager.showError(err.message ?: "Uninstall failed") }
                                }
                            }
                        )
                    }
                }
            }
        }
    }

    repoPendingDelete?.let { repo ->
        AlertDialog(
            onDismissRequest = { repoPendingDelete = null },
            containerColor = AppColors.Surface,
            titleContentColor = AppColors.TextPrimary,
            textContentColor = AppColors.TextSecondary,
            title = { Text("Remove Repository?", fontWeight = FontWeight.Bold) },
            text = { Text("Remove \"${repo.name}\" and delete extensions downloaded from it?") },
            confirmButton = {
                TextButton(
                    onClick = {
                        val target = repo
                        repoPendingDelete = null
                        if (expandedRepoUrl == target.url) expandedRepoUrl = null
                        scope.launch {
                            ProviderController.removeRepository(context, target.url)
                            AppToastManager.showSuccess("Removed \"${target.name}\"")
                        }
                    }
                ) {
                    Text("Remove", color = AppColors.Danger, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { repoPendingDelete = null }) {
                    Text("Cancel", color = AppColors.TextSecondary)
                }
            }
        )
    }
}
