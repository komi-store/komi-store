package zed.rainxch.devprofile.data.di

import org.koin.dsl.module
import zed.rainxch.devprofile.data.repository.DeveloperProfileRepositoryImpl
import zed.rainxch.devprofile.domain.repository.DeveloperProfileRepository

val devProfileModule =
    module {
        single<DeveloperProfileRepository> {
            DeveloperProfileRepositoryImpl(
                logger = get(),
                clientProvider = get(),
                backendApiClient = get(),
                platform = get(),
                installedAppsRepository = get(),
                favouritesRepository = get(),
                gateway = get(),
                tokenStore = get(),
            )
        }
    }
