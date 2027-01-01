package zed.rainxch.core.data.local.db.compat

internal const val CURRENT_SCHEMA_VERSION = 27

// What a user calls the library; the other tables only add to it.
internal val LIBRARY_TABLES = setOf("installed_apps", "favorite_repos", "starred_repos")

// Baseline columns that every supported pre-26 database already has. Newer columns are additive and
// are copied by name when present; they are deliberately not required here, otherwise a valid DB21
// or DB25 file would be classified as structurally broken.
internal val DB27_CONTRACT =
    TableContract(
        required =
            mapOf(
                "installed_apps" to
                    setOf(
                        "packageName",
                        "repoId",
                        "repoName",
                        "repoOwner",
                        "repoOwnerAvatarUrl",
                        "repoUrl",
                        "installedVersion",
                        "installedVersionCode",
                        "appName",
                        "installSource",
                        "installedAt",
                        "lastCheckedAt",
                        "lastUpdatedAt",
                        "isUpdateAvailable",
                        "updateCheckEnabled",
                        "sourceHost",
                    ),
                "favorite_repos" to
                    setOf("repoId", "repoName", "repoOwner", "repoOwnerAvatarUrl", "repoUrl", "addedAt"),
                "update_history" to
                    setOf("id", "packageName", "appName", "fromVersion", "toVersion", "updatedAt"),
                "starred_repos" to
                    setOf("repoId", "repoName", "repoOwner", "repoOwnerAvatarUrl", "repoUrl"),
                "seen_repos" to setOf("repoId", "repoName", "repoOwner", "repoOwnerAvatarUrl", "repoUrl"),
                "external_links" to setOf("packageName", "state", "repoOwner", "repoName"),
                "signing_fingerprints" to setOf("fingerprint", "repoOwner", "repoName"),
                "hidden_repos" to setOf("repoId", "repoName", "repoOwner", "repoOwnerAvatarUrl"),
            ),
        optional =
            mapOf(
                "cache_entries" to setOf("key", "jsonData"),
                "search_history" to setOf("query", "searchedAt"),
                // Older databases have no fence; a newer one may. Missing means the conversion
                // creates it empty and the first update check ensures revision zero.
                "update_fences" to setOf("packageName", "revision"),
            ),
    )
