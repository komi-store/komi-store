# Tweaks Feature

Single home for app-level settings: appearance, language, proxy, GitHub mirror, custom forges, translation, installer choice (Default / Shizuku / Dhizuku / Root / Third-party), update checks, seen / hidden / skipped lists, access tokens, feedback, plus the About and Licenses screens. Presentation-only module.

## Structure

```
feature/tweaks/presentation/
├── TweaksViewModel / State / Action / Event / Root, RestartApp (expect/actual)
├── components/
│   ├── sections/    # TweaksSections.kt groups the per-section content files into the sections below
│   ├── shell/       # SettingsGroup / SettingsRow / SettingsDrillRow kit, also used by the sub-screens
│   ├── desktop/     # TweaksDesktopContent: sidebar (DesktopSection) over the same section composables
│   └── appearance/  # personality + accent pickers
├── appinfo/       # AppInfoRoot (About)
├── licenses/      # LicensesRoot, reads core/presentation composeResources files/licenses.json
├── feedback/      # FeedbackViewModel + bottom sheet
├── hidden/        # HiddenRepositoriesRoot
├── skipped/       # SkippedUpdatesRoot
├── hosttokens/    # HostTokensRoot (per-host PATs)
├── mirror/        # MirrorPickerRoot
├── connection/    # paste-a-proxy-URL sheet
├── model/         # ProxyScopeFormState, ProxyType, LanguagePickerOption
└── utils/         # TweaksDeepLinkBus: desktop Help > Feedback opens the feedback sheet
```

## Sections

Android: one scrolling column of Look & feel, Connectivity, Installs & updates, Privacy & data, App, Developer & diagnostics. Desktop: the same minus Installs & updates and Developer & diagnostics, one section at a time from a sidebar. Drill-ins: Mirror picker + custom forges (Connectivity), Skipped updates (Installs & updates), Hidden repos + Access tokens (Privacy & data), Feedback (App).

## Sub-screen VMs (registered in `composeApp/.../app/di/ViewModelsModule.kt`)

`SkippedUpdatesViewModel` (unskip = `setSkippedReleaseTag(pkg, null)` then `checkForUpdates`), `HiddenRepositoriesViewModel` (`HiddenReposRepository.unhide` / `clearAll`), `HostTokensViewModel` (`HostTokenRepository`), `FeedbackViewModel`, `MirrorPickerViewModel` (explicit `viewModel {}`; opening it measures nothing: "Test all mirrors" and "Pick fastest" call `MirrorRepository.measureLatencies()`, which times every mirror in every mode, Direct included (`MirrorRepositoryImpl` adds the bundled `direct` entry to a catalog that lacks it); `OnPickFastest` pins the fastest one and says which, or that none answered; choosing Pinned without an earlier mirror only sets `isChoosingPinnedMirror` until one is tapped; the notice about a removed mirror stays saved until its toast was shown; `DiscoveryAuxClientProvider` only backs the 5 s "Test connection"), `AppInfoViewModel`, `LicensesViewModel`.

## Navigation

`TweaksScreen`, `SkippedUpdatesScreen`, `HiddenRepositoriesScreen`, `HostTokensScreen`, `MirrorPickerScreen`, `AboutScreen` (opened from Profile and the desktop menu), `LicensesScreen` (from About).

## Notes

- `include_pre_releases` is only a default: new `InstalledApp` rows (install in `InstallationManagerImpl`, link in `AppsRepositoryImpl.linkAppToRepo`) copy it into `includePreReleases`. Existing rows keep their per-app value.
- **Proxy:** a master config plus one config per `ProxyScope` (`DISCOVERY` / `DOWNLOAD` / `TRANSLATION`). Only the per-scope configs reach `ProxyManager`; `TweaksViewModel` copies the master into every scope flagged use-master when it is saved. `ProxyRepository.setMasterProxyConfig` alone changes no traffic. At startup `ProxyManager.configFlow` is null until the saved config loads, and requests and downloads wait for it for up to 5 seconds before going out as `System` (`ProxyLoading.kt`).
- **Look on the first start (Look & feel):** `AppearanceHeadline` is also the content of `ThemeOnboardingSheet` (composeApp), which asks a new install for its personality and accent. `prepareThemeOnboarding` (core/data) decides once, before the settings migration, whether an install is new, and then stores Classic as its look, so Skip keeps Classic. Installs that were used before keep their look (Manga when none was saved) and are never asked.
- **Repository layout (Look & feel):** `OnRepoLayoutSelected` writes `TweaksRepository.setRepoGridLayout`, the list or grid that Explore, Top Charts, Search and the category list read. Those screens have no toggle of their own.
- **Content width (desktop only, Look & feel):** `OnContentWidthSelected` persists `ContentWidth` (`COMPACT` / `WIDE` / `EXTRA_WIDE`). `MainViewModel` feeds it to `LocalContentWidth` (provided in `AppNavigation`); screens read it through `contentWidthCap()` / `Modifier.constrainedContentWidth()` (core/presentation).
- **Colors from the app icon (Classic only, Look & feel):** `OnDetailsSeedColorsToggled` writes `details_seed_colors`, on by default. Details reads it into its state and skips the icon seed when it is off.
- **Folder for saved archives (desktop only, Privacy & data):** `OnPickDownloadDirectory` opens `ShareManager.pickDirectory` and stores the path as `custom_download_directory`. Only archives saved from Details end up there, and Clear never touches them. A folder that is missing, read-only or inside the app's own folders falls back to Downloads, and the row says so (`CacheRepository.canSaveArchivesTo`). `ShareManager.canPickDirectory` is false on Android and inside Flatpak, which hides the row. The folder for all downloads is a separate row with its own key, `live_download_directory`; each row has its own reset (`OnResetArchiveDirectory`, `OnResetDownloadDirectory`).
- **Clear downloads (Privacy & data):** `CacheRepositoryImpl` builds one list for both the shown size and the deletion: the downloads in the app's own folders (`FileLocationsProvider.clearableFiles`; on desktop only files named like a Komi download, and nothing in subfolders) plus the files Komi finished in a folder the user picked (`CustomFolderDownloads`). Files that are downloading or waiting to be installed are left out: download entries, library rows, and `FilesInUse` for what neither knows (an update the background worker checks, the waiting file of an app that is not in the library yet, a file handed to another installer). A file that cannot be deleted does not stop the others.
- **Refresh rate (Android only, Look & feel):** the row lists `rememberDisplayModeOptions()` (core/presentation; empty on desktop, which hides the row) plus Automatic. `OnDisplayModeSelected` persists the mode id (`SYSTEM_DEFAULT_DISPLAY_MODE_ID` = Automatic); `MainActivity` applies it to `preferredDisplayModeId` and falls back to the system default for an id the display no longer reports. Some devices (HyperOS) accept the request but keep the panel at its peak rate.
- **Custom forges (Connectivity):** `CustomForgesDialog` adds / removes hosts in `TweaksRepository`; the host rows under the entry can also remove. Hosts become `SearchSourceUi.CustomForge` chips in Search and are passed to `RepositoryUrlParser.parse` by the Apps link sheet and external import.
- **Access Tokens (`HostTokensScreen`):** lists / adds / edits / deletes / validates per-host PATs in `HostTokenRepository`. Saved tokens are sent to their host by `HostTokenInterceptor` (`docs/agents/forges.md`).
- **Translation provider:** Index-Translate, Google and LibreTranslate switch immediately. OpenAI-compatible, Baidu, Youdao, DeepL and Microsoft with a required field blank only set `draftTranslationProvider` (form shown, persisted provider unchanged). Tapping the OpenAI-compatible or Baidu chip with the required fields filled saves the form before switching; Youdao, DeepL and Microsoft switch without saving what was typed. Changing an OpenAI-compatible base URL, key or http switch clears the fetched model list and its error and cancels an in-flight list request. The OpenAI form has an "Allow insecure HTTP" switch, off by default, for `http://` servers on the user's own network (`docs/agents/translation.md`).
- **Third-party installer:** the picked package is stored as `external_installer_package` in `TweaksRepository`. `ExternalInstallerDiscovery` lists apps with an APK `ACTION_VIEW` / `INSTALL_PACKAGE` filter, minus Komi and system apps. `SilentInstallerDispatcher` hands the APK over with `setPackage`, skipping Komi's own "Install unknown apps" check while an app is picked, and falls back to the Default install when nothing is picked or the app cannot be opened.
- **Language:** `OnAppLanguageSelected` persists the tag. Android applies it from `MainActivity` (collects `getAppLanguage()`, then `recreate()`). Desktop gets `OnAppLanguageChangeRequiresRestart`; the toast action calls `restartAppAfterLanguageChange()` (relaunch + `exitProcess`). The Android actual is empty and never called.
- **Diagnostic logs (Developer & diagnostics):** the shared `DiagnosticRecorder` writes typed JSONL records to `filesDir/diagnostics/v2/log.txt` on Android and the app-data `diagnostics/v2` directory on Desktop. All four severities are always queued separately and retained in one shared severity-aware bounded file (default and minimum 4 MiB, evicting lowest severity and oldest first at 75%). The Tweaks `DiagnosticsViewModel` manages the capacity, display-level filter (view only), paged history, clear and export-current/all actions; a warning is confirmed before every share. Export-all shares the bundle from `DiagnosticSessionController`: the same redacted history with capacity, level counts, dropped and failed writes, and on Android also the app log (`DiagnosticSession`, `filesDir/diagnostics/app.log`) and the latest crash report (`CrashLogs`, `filesDir/crashes`). Clear removes all three. Nothing is uploaded.
