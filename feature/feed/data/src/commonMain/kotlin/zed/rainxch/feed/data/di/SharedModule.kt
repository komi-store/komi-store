package zed.rainxch.feed.data.di

import org.koin.dsl.module
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.domain.getPlatform
import zed.rainxch.feed.data.mappers.toApiSlug
import zed.rainxch.feed.data.repository.FeedRepositoryImpl
import zed.rainxch.feed.data.source.FeedTasteSource
import zed.rainxch.feed.data.source.PersonalFeedSource
import zed.rainxch.feed.domain.repository.FeedRepository

val feedModule =
    module {
        single {
            FeedTasteSource(
                installedAppsRepository = get(),
                favouritesRepository = get(),
                starredRepository = get(),
                seenReposRepository = get(),
                hiddenReposRepository = get(),
            )
        }

        single {
            val api = get<BackendApiClient>()
            val tasteSource = get<FeedTasteSource>()
            PersonalFeedSource(
                fetchCandidates = { api.getFeedCandidates(it.toApiSlug()) },
                fetchTopics = { api.getFeedTopics(getPlatform().name.lowercase()) },
                loadTaste = tasteSource::load,
                cacheManager = get(),
                logger = get(),
            )
        }

        single<FeedRepository> {
            FeedRepositoryImpl(
                backendApiClient = get(),
                personalFeedSource = get(),
                cacheManager = get(),
                auxClientProvider = get(),
                logger = get(),
                gateway = get(),
            )
        }
    }
