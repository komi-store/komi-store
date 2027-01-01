# Codeberg, Forgejo and Gitea

Forge repositories are fetched directly from the forge, with no backend in between.

- **Clients:** one `ForgejoApiClient` per host (60 s request, 30 s connect and socket timeouts, exponential retry on 5xx and `IOException`). `ForgejoClientRegistry.clientFor(host)` caches them behind a Mutex; it is proxy-aware and drops cached clients when the proxy changes.
- **IDs:** `RepoIdCodec` packs a 23-bit host fingerprint and the 40-bit raw id into the existing 64-bit `repoId` slot (sign bit set = foreign source), so the GitHub-shaped schema stays as it is.
- **URLs:** `RepositoryUrlParser` recognises GitHub, Codeberg, gitea.com, git.disroot.org and user-added forge hosts.
- **README:** `/contents/README.md?ref={branch}`; Forgejo has no `/readme` endpoint.
- **License:** the first of `LICENSE`, `LICENSE.md`, `LICENSE.txt` and `COPYING` found under `/contents/`, matched against SPDX headers.
- **Downloads:** the sum of `asset.download_count` across releases.
- **Links out:** `githubstore://repo/...` and `github-store.org/app?repo=...` only reach GitHub. For a forge repo, sharing uses its own address, tapping the owner opens the forge (`RepoIdCodec.forgeOwnerUrlOf`), and the "Ready to install" notification opens the Library.
- **Details:** a non-null `DetailsScreen.sourceHost` routes every `DetailsRepository` call through `ForgejoClientRegistry`.

## Per-host access tokens

`HostTokenRepository` stores `HostToken(host, token, displayName, createdAtEpochMillis)` entries as one JSON list under a single KSafe key (AES-256-GCM). Tweaks, Access Tokens (`HostTokensScreen`) adds, validates and deletes them. `HostTokenInterceptor` (a Ktor plugin on every `ForgejoApiClient` and the GitHub-direct client; never the backend or `test` clients) adds `Authorization: token $pat` to an https request whose host, with its port, matches a saved token, reading it per request so edits apply without a restart. An `Authorization` already set, such as the GitHub account sign-in, wins. `HostNames.apiHostToTokenHost` maps `api.github.com`, `uploads.github.com` and `raw.githubusercontent.com` to the `github.com` token. Ktor drops the header on cross-host redirects, and the mirror rewrite drops it when the host changes.

Downloads don't use that plugin. `AssetDownloadAuth` decides the `Authorization` of every request `BaseOkHttpDownloader` sends, so resumed and retried requests get it too:

- The GitHub account sign-in wins on GitHub hosts. Otherwise a saved token is used, only over https and only on the exact host and port it was saved for; `www.` and `api.` count as other hosts here. The `github.com` token also covers `api.github.com`.
- The first redirect that changes the scheme, the host or the port ends it for the rest of the chain, even if a later one leads back.
- A mirror attempt never carries a token, not even one saved for the mirror's own host.
- The token exists only in the OkHttp request. Keep it out of `DownloadHttpRequest`, logs, diagnostics, the partial's sidecar file and the database.
