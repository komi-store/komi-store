package zed.rainxch.core.data.repository

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import zed.rainxch.core.data.download.DownloadDirectoryFallbackKeys
import zed.rainxch.core.data.secure.MigrationEntry

internal const val K_DOWNLOAD_DIRECTORY = "custom_download_directory"
internal const val K_DETAILS_SEED_COLORS = "details_seed_colors"
internal const val K_AMOLED = "amoled_theme"
internal const val K_IS_DARK = "is_dark_theme"
internal const val K_FONT = "font_theme"
internal const val K_ACCENT = "app_accent"
internal const val K_DISCOVERY_PLATFORMS = "discovery_platforms"
internal const val K_AUTO_DETECT_CLIPBOARD = "auto_detect_clipboard_links"
internal const val K_INSTALLER_TYPE = "installer_type"
internal const val K_EXTERNAL_INSTALLER = "external_installer_package"
internal const val K_INSTALLER_ATTRIBUTION = "installer_attribution"
internal const val K_AUTO_UPDATE = "auto_update_enabled"
internal const val K_AUTO_UPDATE_DEFAULT_INSTALLER = "auto_update_default_installer_enabled"
internal const val K_AUTO_UPDATE_ALLOW_METERED = "auto_update_allow_metered"
internal const val K_UPDATE_CHECK_ENABLED = "update_check_enabled"
internal const val K_UPDATE_CHECK_INTERVAL = "update_check_interval_hours"
internal const val K_INCLUDE_PRE_RELEASES = "include_pre_releases"
internal const val K_HIDE_SEEN_ENABLED = "hide_seen_enabled"
internal const val K_SCROLLBAR_ENABLED = "scrollbar_enabled"
internal const val K_DISPLAY_MODE_ID = "display_mode_id"
internal const val K_TRANSLATION_PROVIDER = "translation_provider"
internal const val K_YOUDAO_APP_KEY = "youdao_app_key"
internal const val K_YOUDAO_APP_SECRET = "youdao_app_secret"
internal const val K_BAIDU_APP_ID = "baidu_app_id"
internal const val K_BAIDU_APP_SECRET = "baidu_app_secret"
internal const val K_OPENAI_BASE_URL = "openai_compatible_base_url"
internal const val K_OPENAI_MODEL = "openai_compatible_model"
internal const val K_OPENAI_API_KEY = "openai_compatible_api_key"
internal const val K_OPENAI_PROMPT = "openai_compatible_prompt"
internal const val K_LIBRE_BASE_URL = "libre_translate_base_url"
internal const val K_ALLOW_INSECURE_HTTP = "allow_insecure_http"
internal const val K_LIBRE_API_KEY = "libre_translate_api_key"
internal const val K_DEEPL_AUTH_KEY = "deepl_auth_key"
internal const val K_MS_KEY = "microsoft_translator_key"
internal const val K_MS_REGION = "microsoft_translator_region"
internal const val K_APP_LANGUAGE = "app_language"
internal const val K_AUTO_TRANSLATE_ENABLED = "auto_translate_enabled"
internal const val K_AUTO_TRANSLATE_TARGET = "auto_translate_target_lang"
internal const val K_EXTERNAL_IMPORT_ENABLED = "external_import_enabled"
internal const val K_EXTERNAL_MATCH_SEARCH_ENABLED = "external_match_search_enabled"
internal const val K_EXTERNAL_IMPORT_BANNER_DISMISSED_AT = "external_import_banner_dismissed_at"
internal const val K_APK_INSPECT_COACHMARK_SHOWN = "apk_inspect_coachmark_shown"
internal const val K_CHANNEL_CHIP_COACHMARK_SHOWN = "channel_chip_coachmark_shown"
internal const val K_SHOW_ALL_PLATFORMS = "show_all_platforms"
internal const val K_DETAIL_AUTO_LOAD_SECTIONS = "detail_auto_load_sections"
internal const val K_REPO_GRID_LAYOUT = "repo_grid_layout"
internal const val K_BATTERY_OPT_PROMPT_DISMISSED = "battery_opt_prompt_dismissed"
internal const val K_MANGA_PAPER = "manga_paper"
internal const val K_ANNOUNCEMENTS_DISMISSED_IDS = "announcements_dismissed_ids"
internal const val K_ANNOUNCEMENTS_ACKNOWLEDGED_IDS = "announcements_acknowledged_ids"
internal const val K_ANNOUNCEMENTS_MUTED_CATEGORIES = "announcements_muted_categories"
internal const val K_ANNOUNCEMENTS_LAST_FETCHED_AT = "announcements_last_fetched_at"
internal const val K_DIAG_VISIBLE_LEVELS = "diagnostic_visible_levels"
internal const val K_DIAG_CAPACITY_MIB = "diagnostic_capacity_mib"
internal const val K_APPS_SORT_RULE = "apps_sort_rule"
internal const val K_STARRED_SORT_RULE = "starred_sort_rule"
internal const val K_FAVOURITES_SORT_RULE = "favourites_sort_rule"
internal const val K_INTERNAL_DOWNLOAD_FALLBACK =
    DownloadDirectoryFallbackKeys.INTERNAL_FALLBACK_ACTIVE
internal const val K_CUSTOM_DOWNLOAD_DIRECTORY = "live_download_directory"
internal const val K_CONTENT_WIDTH = "content_width"
internal const val K_CUSTOM_FORGE_HOSTS = "custom_forge_hosts"
internal const val K_MAX_CONCURRENT_REQUESTS = "max_concurrent_requests"

internal fun legacyEntries(): List<MigrationEntry> =
    listOf(
        MigrationEntry(stringPreferencesKey("app_theme"), TweaksRepositoryImpl.K_THEME),
        MigrationEntry(booleanPreferencesKey("amoled_theme"), K_AMOLED),
        MigrationEntry(booleanPreferencesKey("is_dark_theme"), K_IS_DARK),
        MigrationEntry(stringPreferencesKey("font_theme"), K_FONT),
        MigrationEntry(stringSetPreferencesKey("discovery_platforms"), K_DISCOVERY_PLATFORMS),
        MigrationEntry(booleanPreferencesKey("auto_detect_clipboard_links"), K_AUTO_DETECT_CLIPBOARD),
        MigrationEntry(stringPreferencesKey("installer_type"), K_INSTALLER_TYPE),
        MigrationEntry(stringPreferencesKey("installer_attribution"), K_INSTALLER_ATTRIBUTION),
        MigrationEntry(booleanPreferencesKey("auto_update_enabled"), K_AUTO_UPDATE),
        MigrationEntry(booleanPreferencesKey("update_check_enabled"), K_UPDATE_CHECK_ENABLED),
        MigrationEntry(longPreferencesKey("update_check_interval_hours"), K_UPDATE_CHECK_INTERVAL),
        MigrationEntry(booleanPreferencesKey("include_pre_releases"), K_INCLUDE_PRE_RELEASES),
        MigrationEntry(booleanPreferencesKey("hide_seen_enabled"), K_HIDE_SEEN_ENABLED),
        MigrationEntry(booleanPreferencesKey("scrollbar_enabled"), K_SCROLLBAR_ENABLED),
        MigrationEntry(stringPreferencesKey("translation_provider"), K_TRANSLATION_PROVIDER),
        MigrationEntry(stringPreferencesKey("youdao_app_key"), K_YOUDAO_APP_KEY),
        MigrationEntry(stringPreferencesKey("youdao_app_secret"), K_YOUDAO_APP_SECRET),
        MigrationEntry(stringPreferencesKey("app_language"), K_APP_LANGUAGE),
        MigrationEntry(booleanPreferencesKey("auto_translate_enabled"), K_AUTO_TRANSLATE_ENABLED),
        MigrationEntry(stringPreferencesKey("auto_translate_target_lang"), K_AUTO_TRANSLATE_TARGET),
        MigrationEntry(booleanPreferencesKey("external_import_enabled"), K_EXTERNAL_IMPORT_ENABLED),
        MigrationEntry(booleanPreferencesKey("external_match_search_enabled"), K_EXTERNAL_MATCH_SEARCH_ENABLED),
        MigrationEntry(intPreferencesKey("external_import_banner_dismissed_at"), K_EXTERNAL_IMPORT_BANNER_DISMISSED_AT),
        MigrationEntry(booleanPreferencesKey("apk_inspect_coachmark_shown"), K_APK_INSPECT_COACHMARK_SHOWN),
        MigrationEntry(booleanPreferencesKey("channel_chip_coachmark_shown"), K_CHANNEL_CHIP_COACHMARK_SHOWN),
        MigrationEntry(booleanPreferencesKey("show_all_platforms"), K_SHOW_ALL_PLATFORMS),
        MigrationEntry(booleanPreferencesKey("battery_opt_prompt_dismissed"), K_BATTERY_OPT_PROMPT_DISMISSED),
        MigrationEntry(intPreferencesKey("last_seen_whats_new_version_code"), TweaksRepositoryImpl.K_LAST_SEEN_WHATS_NEW_VERSION_CODE),
        MigrationEntry(stringSetPreferencesKey("announcements_dismissed_ids"), K_ANNOUNCEMENTS_DISMISSED_IDS),
        MigrationEntry(stringSetPreferencesKey("announcements_acknowledged_ids"), K_ANNOUNCEMENTS_ACKNOWLEDGED_IDS),
        MigrationEntry(stringSetPreferencesKey("announcements_muted_categories"), K_ANNOUNCEMENTS_MUTED_CATEGORIES),
        MigrationEntry(longPreferencesKey("announcements_last_fetched_at"), K_ANNOUNCEMENTS_LAST_FETCHED_AT),
        MigrationEntry(stringPreferencesKey("apps_sort_rule"), K_APPS_SORT_RULE),
        MigrationEntry(stringPreferencesKey("starred_sort_rule"), K_STARRED_SORT_RULE),
        MigrationEntry(stringPreferencesKey("favourites_sort_rule"), K_FAVOURITES_SORT_RULE),
        MigrationEntry(stringSetPreferencesKey("custom_forge_hosts"), K_CUSTOM_FORGE_HOSTS),
    )
