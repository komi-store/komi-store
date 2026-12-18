package zed.rainxch.core.presentation.locals

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import zed.rainxch.core.domain.scheduling.BACKGROUND_RESIDENT_HEADER_VALUE
import zed.rainxch.core.domain.scheduling.SCENE_TICKET_HEADER
import zed.rainxch.core.domain.scheduling.SceneRegistry
import zed.rainxch.core.domain.scheduling.SceneTicket

val LocalSceneTicket = compositionLocalOf<SceneTicket?> { null }

fun ImageRequest.Builder.applySceneTicket(ticket: SceneTicket?): ImageRequest.Builder =
    if (ticket != null) {
        httpHeaders(
            NetworkHeaders
                .Builder()
                .set(SCENE_TICKET_HEADER, ticket.toHeaderValue())
                .build(),
        )
    } else {
        this
    }

fun ImageRequest.Builder.applyBackgroundResidentMedia(): ImageRequest.Builder =
    httpHeaders(
        NetworkHeaders
            .Builder()
            .set(SCENE_TICKET_HEADER, BACKGROUND_RESIDENT_HEADER_VALUE)
            .build(),
    )

@Composable
fun ProvideSceneTicket(
    sceneRegistry: SceneRegistry?,
    ticket: SceneTicket,
    onEnter: () -> Unit = {},
    onCancel: () -> Unit = {},
    closeOnDispose: Boolean = false,
    content: @Composable () -> Unit,
) {
    val currentOnEnter by rememberUpdatedState(onEnter)
    val currentOnCancel by rememberUpdatedState(onCancel)
    DisposableEffect(sceneRegistry, ticket) {
        sceneRegistry?.enterVisible(ticket)
        val registration = sceneRegistry?.registerCancellation(ticket) { currentOnCancel() }
        currentOnEnter()
        onDispose {
            if (closeOnDispose) {
                sceneRegistry?.close(ticket)
            } else {
                sceneRegistry?.markInvisibleBackable(ticket)
            }
            registration?.unregister()
        }
    }
    CompositionLocalProvider(LocalSceneTicket provides ticket) {
        content()
    }
}
