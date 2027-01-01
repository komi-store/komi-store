package zed.rainxch.core.presentation.components.adaptive

import android.annotation.SuppressLint
import androidx.activity.compose.BackHandler
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.runtime.Composable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

@Composable
actual fun PlatformBackHandler(
    enabled: Boolean,
    onBack: () -> Unit,
) {
    BackHandler(enabled = enabled, onBack = onBack)
}

@SuppressLint("NoCollectCallFound")
@Composable
actual fun PlatformPredictiveBackHandler(
    enabled: Boolean,
    onProgress: suspend (Flow<Float>) -> Unit,
) {
    PredictiveBackHandler(enabled = enabled) { backEvents ->
        onProgress(backEvents.map { it.progress })
    }
}
