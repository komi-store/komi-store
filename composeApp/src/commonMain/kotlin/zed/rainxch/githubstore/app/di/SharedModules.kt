package zed.rainxch.githubstore.app.di

import org.koin.core.module.Module
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.module
import zed.rainxch.apps.presentation.AppsAutoUpdateCheckController
import zed.rainxch.githubstore.MainViewModel

val mainModule: Module =
    module {
        viewModel {
            MainViewModel(
                tweaksRepository = get(),
                rateLimitRepository = get(),
                userSessionRepository = get(),
                logger = get(),
                localizationManager = get(),
                databaseRecoverySource = get(),
            )
        }

        single {
            AppsAutoUpdateCheckController(
                appScope = get(),
                syncInstalledAppsUseCase = { get() },
                installedAppsRepository = { get() },
                tweaksRepository = get(),
                updateTasks = { get() },
                logger = get(),
            )
        }
    }
