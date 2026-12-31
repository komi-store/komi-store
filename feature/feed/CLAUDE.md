# Feed Feature

Explore screen: apps picked for the person on the device, filtered by platform and category, with installed / update / favourite / starred / seen badges.

## Structure

```
feature/feed/
├── domain/
│   ├── model/       FeedPage, FeedCandidate, FeedInterest, FeedTaste, FeedMatch, ShownRepo
│   ├── repository/  FeedRepository
│   └── util/        FeedTasteReader, FeedMatcher, FeedDealer (pure, unit tested)
├── data/
│   ├── source/      PersonalFeedSource (hand, shown repos), FeedTasteSource (own apps)
│   └── repository/  FeedRepositoryImpl + di (feedModule)
└── presentation/
    ├── FeedViewModel / State / Action / Event / Root
    ├── components/  FeedPlatformBar (unused)
    └── model/       GithubRepoSummary.toDiscoveryRepoUi
```

## Navigation

`GithubStoreGraph.ExploreScreen` (start destination, bottom-nav label "Explore"). `FeedRoot(onNavigateToDetails, onNavigateToSearch, onNavigateToProfile)`.

## How the feed is picked

The feed sends nothing about what a person has, stars, opens or hides. Two backend files, the same for everyone, bring the raw material: `/v1/feed/candidates` (up to 1,500 good apps a day, each with `quality`, `rising` and `fresh`) and `/v1/feed/topics` (repo id to topics for every good app, because own apps are stored without topics). On Desktop both are asked with `windows_packages=true`, which adds Windows apps that ship only as a ZIP or MSIX. Never add a parameter that says something about the person, a list of repo ids included.

1. `FeedTasteReader`: installed, favourite and starred apps are interests, opened ones at half weight. These, hidden repos and Komi Store are never offered; opened ones not even when hide-seen is off, because a feed of new finds has no use for them.
2. `FeedMatcher`: how well a candidate fits, by shared topics and words. A word counts more the fewer candidates use it, so the word lists come from the day's file. Only Latin words count: an app described in Chinese or Cyrillic matches by its topics alone.
3. `FeedDealer`: deals 400 repos from lanes, 4 of 10 places by fit and the rest rising, fresh, little-known and unexpected apps. An own app can't pull in more than a few look-alikes, and owners are spaced out. Without interests, well-known apps take the places of fitting ones.
4. The hand is kept per platform (`feed:hand:<platform>`) and dealt again on the first load of a UTC day and on pull to refresh. When the download takes longer than 10 seconds or the server can't be reached in 3, the next hour uses the last hand or the shared feed without trying again (`feed:slow`), except on pull to refresh.
5. `FeedRoot` reports the cards on the screen twice a second at most (`FeedAction.OnReposVisible`); that is why the grid keys are bare repo ids. A shown repo rests for 7 days, or 30 after the third day it was shown (`feed:shown`).

Clearing the cache forgets the hand and the shown repos. The candidates are too big for a row on disk (`CacheManager.MAX_DISK_CHARS`), so they are kept for 3 hours only while the app runs, and a refresh after a restart downloads them again.

## Notes

- `FeedRepository.getFeed(platform, page, forceRefresh): Result<FeedPage>` answers from the hand: all 400 repos as page 1 with `hasMore = false`, so a category filters the whole hand at once. Only without one (no candidates from the server and no hand from the last two days) it calls the shared `/v1/feed` (`BackendApiClient.getFeed`, 20 per page). `All` sends no platform.
- Shared feed cache: `CacheManager` key `feed:<platform|all>:<page>:<rotation>`, TTL `FEED` (3h). Read with today's UTC date as rotation, written under the response's `rotation`. Pull-to-refresh passes `forceRefresh` and skips the read.
- When the shared feed fails too: stale cache entry for the same key, then (page 1 only) the offline mirror `OFFLINE_MIRROR_BASE/cached-data/feed/<platform>.json` (android / windows / macos / linux merged for `All`), returned with `isOffline = true`, `hasMore = false`; the screen shows an offline banner.
- Platform and category live in the shared `BrowseFilterStore` (`core`, also used by Home, Search on Desktop and the Desktop sidebar). A platform change empties the list and refetches; a category change only re-filters loaded items by `FeedCategory.matches(repo.topicCodes)`.
- The screen body is core's `DiscoveryFeed` (`components/discovery`), shared with Top Charts: the category chips, the grid with its loading / error / empty / offline / load-more / end states, and pull to refresh; `FeedRoot` brings the cards and its empty state with Reset. The only top-bar action is `DiscoveryPlatformButton`, which opens `DiscoveryPlatformPicker`. On Desktop the sidebar holds categories and platform, so the chips and the button are hidden there.
- `DiscoveryPlatformPicker` offers every `DiscoveryPlatform` except iOS: `/v1/feed` rejects `platform=ios` and its items carry no iOS data. The Desktop sidebar leaves iOS out too, so Feed never receives it; iOS discovery is in Search.
- List or grid comes from `TweaksRepository.getRepoGridLayout`, set in Tweaks (Look & feel).
- The offline mirror files keep the repos under `repositories` (`BackendOfflineFeedResponse`), not under `items` like `/v1/feed`.
- `FeedEvent.OnScrollToTop` goes out after the new list is in the state: right after `rebuild()` for a category, after the reload for a platform. Sent earlier, the grid follows its first card (by key) to its place in the new list.
- Long-press opens `DiscoveryRepoCard`'s built-in action sheet (Share / Open on GitHub / seen toggle / Hide), unlike Home's VM-driven `RepositoryActionsSheet`. Hidden repos, and seen ones when hide-seen is on, are filtered in `rebuild()`.
- Search is not a tab: in Manga (no tab card, `LocalTabCardSlot` null) the top bar also has `DiscoverySearchButton`, which sends `FeedAction.OnSearchClick`; `FeedRoot` opens Search.
- Unused: `FeedPlatformBar`, and `FeedAction.OnProfileClick` (handled by `FeedRoot`, never dispatched).
