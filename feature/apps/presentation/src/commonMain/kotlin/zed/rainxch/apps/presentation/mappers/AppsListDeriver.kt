package zed.rainxch.apps.presentation.mappers

import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import zed.rainxch.apps.presentation.AppsState
import zed.rainxch.apps.presentation.model.AppGroup
import zed.rainxch.apps.presentation.model.AppItem
import zed.rainxch.apps.presentation.model.AppSortRule
import zed.rainxch.apps.presentation.model.DeviceAppUi
import zed.rainxch.apps.presentation.model.GithubAssetUi

data class AppsDerivationInput(
    val apps: ImmutableList<AppItem>,
    val searchQuery: String,
    val sortRule: AppSortRule,
    val deviceApps: ImmutableList<DeviceAppUi>,
    val deviceAppSearchQuery: String,
    val linkInstallableAssets: ImmutableList<GithubAssetUi>,
    val linkAssetFilter: String,
    val hiddenRowPackages: ImmutableSet<String>,
)

data class AppsDerivedOutput(
    val filteredApps: ImmutableList<AppItem> = persistentListOf(),
    val filteredDeviceApps: ImmutableList<DeviceAppUi> = persistentListOf(),
    val filteredLinkAssets: ImmutableList<GithubAssetUi> = persistentListOf(),
    val pendingApps: ImmutableList<AppItem> = persistentListOf(),
    val updateApps: ImmutableList<AppItem> = persistentListOf(),
    val idleApps: ImmutableList<AppItem> = persistentListOf(),
    val pendingGroups: ImmutableList<AppGroup> = persistentListOf(),
    val updateGroups: ImmutableList<AppGroup> = persistentListOf(),
    val idleGroups: ImmutableList<AppGroup> = persistentListOf(),
)

data class VersionedAppsDerivedOutput(
    val input: AppsDerivationInput,
    val output: AppsDerivedOutput,
)

fun AppsState.toDerivationInput(): AppsDerivationInput =
    AppsDerivationInput(
        apps = apps,
        searchQuery = searchQuery,
        sortRule = sortRule,
        deviceApps = deviceApps,
        deviceAppSearchQuery = deviceAppSearchQuery,
        linkInstallableAssets = linkInstallableAssets,
        linkAssetFilter = linkAssetFilter,
        hiddenRowPackages = hiddenRowPackages,
    )

@Suppress("TooManyFunctions")
class AppsListDeriver(
    private val onFullDerive: (() -> Unit)? = null,
) {
    fun derive(input: AppsDerivationInput): AppsDerivedOutput {
        onFullDerive?.invoke()

        val distinctApps = input.apps.distinctBy { it.installedApp.packageName }.toImmutableList()
        val filteredApps = computeFilteredApps(distinctApps, input.searchQuery, input.sortRule)
        val sortedDevice = computeFilteredDeviceApps(input.deviceApps, input.deviceAppSearchQuery)
        val linkAssets = computeFilteredLinkAssets(input.linkInstallableAssets, input.linkAssetFilter)

        val visibleApps = filteredApps.filterNot { it.installedApp.packageName in input.hiddenRowPackages }

        val pending = visibleApps.filter(::isPendingBucket).toImmutableList()
        val updates = visibleApps.filter(::isUpdateBucket).toImmutableList()
        val idle = visibleApps.filter(::isIdleBucket).toImmutableList()

        return AppsDerivedOutput(
            filteredApps = filteredApps,
            filteredDeviceApps = sortedDevice,
            filteredLinkAssets = linkAssets,
            pendingApps = pending,
            updateApps = updates,
            idleApps = idle,
            pendingGroups = pending.groupedByRepo(),
            updateGroups = updates.groupedByRepo(),
            idleGroups = idle.groupedByRepo(),
        )
    }

    fun reconcileAndApplyProgress(
        base: AppsState,
        versioned: VersionedAppsDerivedOutput,
        progressByPackage: Map<String, Int>,
    ): AppsState {
        val effectiveDerived =
            if (versioned.input == base.toDerivationInput()) {
                versioned.output
            } else {
                reconcileStaleDerived(base, versioned.output)
            }
        val applied = applyDerivedAndProgress(base, effectiveDerived, progressByPackage)
        val awaitingInitialDerivation = base.apps.isNotEmpty() && versioned.input.apps.isEmpty()
        return if (awaitingInitialDerivation && !applied.isLoading) {
            applied.copy(isLoading = true)
        } else {
            applied
        }
    }

    fun applyDerivedAndProgress(
        base: AppsState,
        derived: AppsDerivedOutput,
        progressByPackage: Map<String, Int>,
    ): AppsState {
        if (progressByPackage.isEmpty()) {
            return base.copy(
                filteredApps = derived.filteredApps,
                filteredDeviceApps = derived.filteredDeviceApps,
                filteredLinkAssets = derived.filteredLinkAssets,
                pendingApps = derived.pendingApps,
                updateApps = derived.updateApps,
                idleApps = derived.idleApps,
                pendingGroups = derived.pendingGroups,
                updateGroups = derived.updateGroups,
                idleGroups = derived.idleGroups,
            )
        }

        return base.copy(
            apps = patchItems(base.apps, progressByPackage),
            filteredApps = patchItems(derived.filteredApps, progressByPackage),
            filteredDeviceApps = derived.filteredDeviceApps,
            filteredLinkAssets = derived.filteredLinkAssets,
            pendingApps = patchItems(derived.pendingApps, progressByPackage),
            updateApps = patchItems(derived.updateApps, progressByPackage),
            idleApps = patchItems(derived.idleApps, progressByPackage),
            pendingGroups = patchGroups(derived.pendingGroups, progressByPackage),
            updateGroups = patchGroups(derived.updateGroups, progressByPackage),
            idleGroups = patchGroups(derived.idleGroups, progressByPackage),
        )
    }

    private fun reconcileStaleDerived(
        base: AppsState,
        stale: AppsDerivedOutput,
    ): AppsDerivedOutput {
        val liveAppsByPackage = base.apps.associateBy { it.installedApp.packageName }
        val hidden = base.hiddenRowPackages
        val liveDevicesByPackage = base.deviceApps.associateBy { it.packageName }
        val liveAssetsByUrl = base.linkInstallableAssets.associateBy { it.downloadUrl }

        val filteredApps = reconcileItems(stale.filteredApps, liveAppsByPackage)
        val pendingApps = reconcileBucketItems(stale.pendingApps, liveAppsByPackage, hidden, ::isPendingBucket)
        val updateApps = reconcileBucketItems(stale.updateApps, liveAppsByPackage, hidden, ::isUpdateBucket)
        val idleApps = reconcileBucketItems(stale.idleApps, liveAppsByPackage, hidden, ::isIdleBucket)

        return AppsDerivedOutput(
            filteredApps = filteredApps,
            filteredDeviceApps =
                stale.filteredDeviceApps
                    .mapNotNull { liveDevicesByPackage[it.packageName] }
                    .toImmutableList(),
            filteredLinkAssets =
                stale.filteredLinkAssets
                    .mapNotNull { liveAssetsByUrl[it.downloadUrl] }
                    .toImmutableList(),
            pendingApps = pendingApps,
            updateApps = updateApps,
            idleApps = idleApps,
            pendingGroups = reconcileGroups(stale.pendingGroups, liveAppsByPackage, hidden, ::isPendingBucket),
            updateGroups = reconcileGroups(stale.updateGroups, liveAppsByPackage, hidden, ::isUpdateBucket),
            idleGroups = reconcileGroups(stale.idleGroups, liveAppsByPackage, hidden, ::isIdleBucket),
        )
    }

    private fun reconcileItems(
        items: ImmutableList<AppItem>,
        liveByPackage: Map<String, AppItem>,
    ): ImmutableList<AppItem> =
        items
            .mapNotNull { item -> liveByPackage[item.installedApp.packageName] }
            .toImmutableList()

    private fun reconcileBucketItems(
        items: ImmutableList<AppItem>,
        liveByPackage: Map<String, AppItem>,
        hiddenPackages: Set<String>,
        predicate: (AppItem) -> Boolean,
    ): ImmutableList<AppItem> =
        items
            .mapNotNull { item ->
                val pkg = item.installedApp.packageName
                if (pkg in hiddenPackages) return@mapNotNull null
                liveByPackage[pkg]?.takeIf(predicate)
            }.toImmutableList()

    private fun reconcileGroups(
        groups: ImmutableList<AppGroup>,
        liveByPackage: Map<String, AppItem>,
        hiddenPackages: Set<String>,
        predicate: (AppItem) -> Boolean,
    ): ImmutableList<AppGroup> =
        groups
            .mapNotNull { group ->
                val kept = reconcileBucketItems(group.items, liveByPackage, hiddenPackages, predicate)
                if (kept.isEmpty()) null else group.copy(items = kept)
            }.toImmutableList()

    private fun isPendingBucket(item: AppItem): Boolean =
        item.installedApp.isPendingInstall && item.installedApp.pendingInstallFilePath != null

    private fun isUpdateBucket(item: AppItem): Boolean = item.installedApp.hasActualUpdate

    private fun isIdleBucket(item: AppItem): Boolean = !item.installedApp.hasActualUpdate && !item.installedApp.isPendingInstall

    private fun computeFilteredApps(
        apps: ImmutableList<AppItem>,
        query: String,
        sortRule: AppSortRule,
    ): ImmutableList<AppItem> {
        val comparator = appComparator(sortRule)
        return if (query.isBlank()) {
            apps.sortedWith(comparator).toImmutableList()
        } else {
            apps
                .filter { appItem ->
                    appItem.installedApp.appName.contains(query, ignoreCase = true) ||
                        appItem.installedApp.repoOwner.contains(query, ignoreCase = true)
                }.sortedWith(comparator)
                .toImmutableList()
        }
    }

    private fun computeFilteredDeviceApps(
        deviceApps: ImmutableList<DeviceAppUi>,
        query: String,
    ): ImmutableList<DeviceAppUi> {
        val searched =
            if (query.isBlank()) {
                deviceApps
            } else {
                deviceApps.filter {
                    it.appName.contains(query, ignoreCase = true) ||
                        it.packageName.contains(query, ignoreCase = true)
                }
            }
        return searched
            .sortedWith(
                compareBy<DeviceAppUi> { it.installerCategory.sortPriority }
                    .thenBy { it.appName.lowercase() }
                    .thenBy { it.packageName },
            ).toImmutableList()
    }

    private fun computeFilteredLinkAssets(
        assets: ImmutableList<GithubAssetUi>,
        filter: String,
    ): ImmutableList<GithubAssetUi> {
        val raw = filter.trim()
        val regex =
            if (raw.isEmpty()) {
                null
            } else {
                try {
                    Regex(raw, RegexOption.IGNORE_CASE)
                } catch (_: IllegalArgumentException) {
                    null
                }
            }
        return if (regex == null) {
            assets
        } else {
            assets.filter { regex.containsMatchIn(it.name) }.toImmutableList()
        }
    }

    private fun appComparator(sortRule: AppSortRule): Comparator<AppItem> {
        val updatesFirst = compareByDescending<AppItem> { it.installedApp.hasActualUpdate }
        return when (sortRule) {
            AppSortRule.UpdatesFirst -> {
                updatesFirst
                    .thenByDescending { it.installedApp.latestReleasePublishedAt ?: "" }
                    .thenBy { it.installedApp.appName.lowercase() }
            }

            AppSortRule.RecentlyUpdated -> {
                compareByDescending<AppItem> { it.installedApp.lastUpdatedAt }
                    .thenByDescending { it.installedApp.hasActualUpdate }
                    .thenBy { it.installedApp.appName.lowercase() }
            }

            AppSortRule.Name -> {
                compareBy<AppItem> { it.installedApp.appName.lowercase() }
                    .thenByDescending { it.installedApp.hasActualUpdate }
            }
        }
    }

    private fun patchItems(
        items: ImmutableList<AppItem>,
        progressByPackage: Map<String, Int>,
    ): ImmutableList<AppItem> {
        var changed = false
        val patched =
            items.map { item ->
                val targetProgress = progressByPackage[item.installedApp.packageName]
                if (targetProgress != null && item.downloadProgress != targetProgress) {
                    changed = true
                    item.copy(downloadProgress = targetProgress)
                } else {
                    item
                }
            }
        return if (changed) patched.toImmutableList() else items
    }

    private fun patchGroups(
        groups: ImmutableList<AppGroup>,
        progressByPackage: Map<String, Int>,
    ): ImmutableList<AppGroup> {
        var changed = false
        val patched =
            groups.map { group ->
                val patchedItems = patchItems(group.items, progressByPackage)
                if (patchedItems !== group.items) {
                    changed = true
                    group.copy(items = patchedItems)
                } else {
                    group
                }
            }
        return if (changed) patched.toImmutableList() else groups
    }
}
