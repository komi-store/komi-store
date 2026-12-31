# Starred Feature

Locally cached view of the signed-in user's GitHub stars. All code is in `presentation/` (the `domain/` and `data/` modules are empty); it uses `StarredRepository` from `core/domain` directly.

## Structure

```
feature/starred/presentation/
├── StarredReposViewModel / State / Action / Root
├── model/        # StarredRepositoryUi, StarredSortRule
├── mappers/StarredRepoToUiMapper
└── components/StarredRepositoryItem
```

## Deps

- `StarredRepository`, `FavouritesRepository`, `UserSessionRepository` (core/domain)
- `TweaksRepository`: persisted sort rule (`getStarredSortRule`)
- Local Room (`StarredRepoDao` in core/data)

## Navigation

`GithubStoreGraph.StarredReposScreen`.

## Notes

- Signed-out users get a sign-in prompt; nothing loads.
- Room is the read source. On first open the VM syncs only when `needsSync()` (last complete sync older than 24h, an unfinished one older than 1h, a new sign-in, which also clears the stored stars, or an empty table although the last sync found stars); pull-to-refresh and retry force it. It loads page 1, then `startBackgroundFullSync()` loads the rest and removes old stars after the last page. When a page fails, the next visit or "Load more" goes on from there. Other syncs: Details after a star toggle (forced) and the Apps starred picker.
- Every page of `/user/starred` is stored, then `StarredReleaseValidator` looks for a latest stable release with an installer for the current platform. Repos without one are hidden behind "Show all"; repos whose releases could not be read yet (`isReleaseChecked == false`) are counted and marked on their own.
- Starring happens in Details (`setStarred`). This screen does not unstar; the heart on each row toggles favourites.
- Inline search bar when the list is non-empty; filters name / owner / description / language client-side. `OnRefresh` clears the active query so the refreshed list isn't masked behind a stale filter.
- `StarredRepositoryUi.isCurrentUserOwner` set when the signed-in user owns the repo.
