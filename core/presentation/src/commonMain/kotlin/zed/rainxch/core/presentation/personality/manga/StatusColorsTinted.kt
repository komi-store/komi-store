package zed.rainxch.core.presentation.personality.manga

import androidx.compose.ui.graphics.Color
import zed.rainxch.core.presentation.status.StatusColors

internal val StatusColorsTinted =
    StatusColors(
        issueOpen = Color(0xFF7EE787),
        issueClosed = Color(0xFFD2B0FF),
        pullOpen = Color(0xFF7EE787),
        pullMerged = Color(0xFFD2B0FF),
        pullClosed = Color(0xFFFFAFA8),
        severityCritical = Color(0xFFFFAFA8),
        severityHigh = Color(0xFFFFAFA8),
        severityMedium = Color(0xFFFFB77C),
        severityLow = Color(0xFFF0C453),
        severityUnknown = Color(0xFFC4CCD6),
        statusReady = Color(0xFF7EE787),
        statusWarning = Color(0xFFF0C453),
        statusError = Color(0xFFFFAFA8),
        protectionSignature = Color(0xFFA5D0FF),
        protectionPrivileged = Color(0xFFFFB77C),
    )
