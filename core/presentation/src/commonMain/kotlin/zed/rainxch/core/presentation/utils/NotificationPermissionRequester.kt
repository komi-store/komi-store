package zed.rainxch.core.presentation.utils

import androidx.compose.runtime.Composable

@Composable
expect fun rememberNotificationPermissionRequester(): () -> Unit
