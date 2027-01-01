# Search Feature

Repo search with source / platform / language / sort filters. Paginated results.

## Structure

```text
feature/search/
  domain/   # package zed.rainxch.domain (not zed.rainxch.search.domain): SearchRepository, SearchHistoryRepository; SearchSource, ProgrammingLanguage, SortBy, SortOrder, ExploreResult
  data/     # SearchRepositoryImpl, SearchHistoryRepositoryImpl, dto/, utils/ (SearchFallbackPolicy, BlockedRepos), di
  presentation/
    SearchViewModel / State / Action / Event / Root
    model/ + mappers/  # UI models (SearchSourceUi, SortByUi, ...) and toDomain()
    components/        # filters, sort and language sheets, search history
```

Platform filter type is `DiscoveryPlatform` (core/domain).

`SearchSource` is `GitHub` or `Forgejo(host)`; Codeberg is `Forgejo("codeberg.org")`.

## Navigation

`GithubStoreGraph.SearchScreen(initialPlatform: String?, initialQuery: String?)`, both passed to the VM via `parametersOf`. `initialPlatform` is parsed to `DiscoveryPlatform`; no caller sets it today. `initialQuery` comes from `market://details` links for apps Komi doesn't track (composeApp's `MarketDetailsLink.kt`): it is in the first state, so the keyboard stays closed, runs at once and isn't added to the search history. On Desktop the VM follows the sidebar's `BrowseFilterStore.platform` instead (`observeBrowseFilter`).

## Notes

- No search while typing: a search runs on IME submit, a history tap or a filter change, and needs at least 2 chars.
- GitHub source order: page cache (`CacheManager`) -> backend search (platform + sort; skipped for `MostForks` and `Ios`) -> direct GitHub `/search/repositories` fallback (`in:name,description archived:false fork:true`, `language:` qualifier, words never quoted). The fallback loads 100 results with one request and checks them in steps of 20, one step per page of the app; steps without a match are skipped, up to one whole GitHub page per call (`firstInstallablePage`). Results are kept only when their latest stable release has an installer for the platform (`verifyBatch`). The backend path does not send the language filter. Signed-in users get matching private repos prepended on page 1.
- **Failed requests throw**, they never become an empty page: the VM shows the no-connection text or `search_failed` with Retry when nothing is on screen, and on a later page keeps the results and ends the list with the message and Retry (core's `DiscoveryLoadMoreError`). The list never asks for a failed page by itself; a gateway notice (`accessNotice`) counts as a failed page too, and once it is gone (signed in, cooldown over) an empty Search runs its search again as soon as it is visible. The GitHub fallback sends private matches before the public search, so they stay when it fails. A pasted forge link that answers 404 is a real "no repositories found".
- **GitHub hits below the index:** page 1 also asks GitHub when the index returned fewer than 20 repos or none of them contains every typed word (`needsGithubHits`). The index page is sent first and stays on top; a second emission carries only the new hits, which the VM appends by id. Later pages come from the backend only.
  - One GitHub search request with a 4 s limit, then at most 10 repos are checked for an installer, 3 s each, through the backend release proxy (`BackendApiClient.getReleases`), so a signed-out search costs no core GitHub quota. The backend-down fallback still checks on api.github.com.
  - On Windows, a repo whose release has a `.zip` but no installer (`mayHoldWindowsApp`) costs one more request: `BackendApiClient.getWindowsPackage` says whether the server found a Windows program inside. The name is never trusted alone, so ZIP-only repos don't show in the backend-down fallback.
  - Private repos, repos the index already returned and repos matching `BLOCKED_TERMS` are dropped before the cap of 10, and a query with a blocked term never asks GitHub. `BLOCKED_TERMS` is a copy of `blockedTerms` in the backend's `GitHubSearchClient.kt`; change both together.
  - The request runs as `BackgroundRequest`, so a used-up limit never opens the rate limit dialog, and it is skipped while the GitHub search limit is used up.
  - The combined page is cached only when GitHub answered and every check finished. Failed checks are not remembered. An answer, "no installer" included, counts for one hour like the page (`CachedReleaseCheck`): publishing a release often leaves `updated_at` as it was, so only the age of an answer says that it may be outdated.
- **One failed check never ends the search:** a refused, failed or slow release check (or Windows check) skips only its repo, and a refused private search counts as no private hits. Such a page is shown but not cached, so the next search asks again. When more than half of a fallback step's checks got no answer (`failureToReport`), the fallback sends the apps it found with the same page as the next one and throws, so Retry asks for the missing answers instead of going past them. A repo that answers 404 counts as answered.
- **Source toggle (`SearchSourceUi`):** UI surfaces `GitHub`, `Codeberg`, and per-user-added `CustomForge(host)` chips (from `TweaksRepository.getCustomForgeHosts()`). `state.selectedSource` -> repository's `source: SearchSource` param. Forgejo branch in `SearchRepositoryImpl` hits `ForgejoClientRegistry.clientFor(host)` (`/repos/search`) with query + page only (platform / language / sort ignored), no backend mediator.
- `computeVisibleRepos` filters `state.repositories` at render time by `hiddenRepoIds` AND (when `isHideSeenEnabled`) `seenRepoIds`. Unhide restores without re-fetch.
- Empty-grid-after-Hide-seen banner offers one-tap reset (issue #574) -> `OnDisableHideSeenForResults`, which turns the Hide seen setting off.
- Long-press card -> `DiscoveryRepoCard`'s own actions sheet (core/presentation): share, open on GitHub, seen toggle, hide.
- `DiscoveryRepositoryUi.isCurrentUserOwner` flipped by `observeCurrentUser` (E20).
- Not a bottom-bar tab (`BottomNavigationUtils.allowedScreens` leaves it out): on a phone it is pushed from the Classic tab card's search field or Manga's search button on Explore and Top Charts, and the Desktop sidebar keeps it as a destination.
- The query field and the filters button are `KomiTopBar`'s `search` and `actions`, one row at the top with a back arrow (none on Desktop).
- A bare `owner/repo` with GitHub as the source only adds the link card (`parseGithubSearchInput`). Enter and the cancel branch still use `isEntirelyGithubUrls`, so `ci/cd` stays a text search.
- Clipboard auto-detect (gated by `TweaksRepository.getAutoDetectClipboardLinks()`) surfaces GitHub URLs from clipboard as a dismissible banner.
