package zed.rainxch.core.presentation.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import coil3.compose.LocalPlatformContext
import coil3.compose.SubcomposeAsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import zed.rainxch.core.domain.system.InstalledAppIconGeneration
import zed.rainxch.core.presentation.locals.LocalPersonality

@Composable
actual fun InstalledAppIcon(
    packageName: String,
    appName: String,
    modifier: Modifier,
    apkFilePath: String?,
    avatarFallbackUrl: String?,
) {
    val context = LocalPlatformContext.current
    val placeholderColor = LocalPersonality.current.colors.surfaceContainerHigh
    val iconGeneration by remember(packageName) {
        InstalledAppIconGeneration.versions
            .map { it[packageName] ?: 0L }
            .distinctUntilChanged()
    }.collectAsState(initial = InstalledAppIconGeneration.current(packageName))
    val request =
        remember(context, packageName, apkFilePath, iconGeneration) {
            ImageRequest
                .Builder(context)
                .data(
                    InstalledAppIconRequest(
                        packageName = packageName,
                        apkFilePath = apkFilePath,
                        versionStamp = iconGeneration,
                    ),
                ).crossfade(true)
                .build()
        }

    SubcomposeAsyncImage(
        model = request,
        contentDescription = appName,
        modifier = modifier,
        loading = {
            Box(modifier = Modifier.matchParentSize().background(placeholderColor))
        },
        error = {
            FallbackAppIcon(
                appName = appName,
                avatarFallbackUrl = avatarFallbackUrl,
                modifier = Modifier.matchParentSize(),
            )
        },
    )
}
