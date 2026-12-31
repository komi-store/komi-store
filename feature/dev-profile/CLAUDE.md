# Dev Profile Feature

GitHub user / org profile view: avatar, bio, stats, contribution calendar, and their repos with search / filter / sort.

## Structure

```
feature/dev-profile/
├── domain/   # DeveloperProfileRepository; DeveloperProfile, DeveloperRepository, ContributionCalendar / ContributionDay, RepoFilterType, RepoSortType
├── data/     # impl + dto + mappers + di
└── presentation/
    ├── DeveloperProfileViewModel / State / Action / Root
    └── components/  ProfileInfoCard, ContributionCalendar, FilterSortControls, DeveloperRepoItem
```

## Navigation

`GithubStoreGraph.DeveloperProfileScreen(username: String)`. `username` reaches the VM through `koinViewModel { parametersOf(args.username) }`.

## Notes

- Load order: profile first; on success the contribution calendar starts in its own coroutine while repos load. A profile failure stops there.
- All three calls return `Result<T>`, but profile and repos rethrow `RateLimitException` and `GatewayAccessDeniedException`; the VM catches them and shows an `accessNotice` instead of an error message. A refused release check only leaves its own repo without release details, and `DeveloperRepositories.refusal` reports it: the VM shows the list with the `accessNotice` above it and keeps both until a Retry or the next visit has loaded the missing checks.
- Profile and repo list go backend first (`BackendApiClient.getUser` / `getUserRepos`), GitHub direct on `shouldFallbackToGithubOrRethrow`. Repos are owner-type, archived and forks dropped, then the 100 last updated ones get a release check (latest 10 releases, `batchConcurrencyCap()` at a time) for `hasReleases` / `hasInstallableAssets` / `latestVersion`, the rest count as without releases; `isInstalled` / `isFavorite` come from local Room.
- Contribution calendar comes from third-party `github-contributions-api.jogruber.de` and is skipped when `DeveloperProfile.isOrganization`. Both the backend and the GitHub-direct mapper set `userType` from the response `type`.
- Client-side search (name / description), filter (`RepoFilterType`: `WITH_RELEASES` default, `WITH_INSTALLABLE`, `INSTALLED`, `FAVORITES`) and sort (`RepoSortType`: `UPDATED` default, `STARS`, `NAME`).
