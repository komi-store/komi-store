package zed.rainxch.core.presentation.locals

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import zed.rainxch.core.domain.scheduling.BACKGROUND_RESIDENT_HEADER_VALUE
import zed.rainxch.core.domain.scheduling.SCENE_TICKET_HEADER
import zed.rainxch.core.domain.scheduling.SceneCancelRegistration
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
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // Without a registry the page is only shown behind a back swipe, and its closed ticket would refuse every image.
    // It gets the ticket once it has entered, which starts the missing images again.
    var usableTicket by remember(ticket) { mutableStateOf(ticket.takeIf { sceneRegistry != null }) }
    DisposableEffect(sceneRegistry, ticket, lifecycle) {
        var registration: SceneCancelRegistration? = null

        fun enter() {
            sceneRegistry?.enterVisible(ticket)
            registration = sceneRegistry?.registerCancellation(ticket) { currentOnCancel() }
            if (sceneRegistry != null) usableTicket = ticket
            currentOnEnter()
        }

        // A back swipe shows the previous page, which takes over the slot. After a cancelled swipe this page is only resumed.
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME && sceneRegistry?.isVisible(ticket) == false) enter()
            }
        enter()
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            if (closeOnDispose) {
                sceneRegistry?.close(ticket)
            } else {
                sceneRegistry?.markInvisibleBackable(ticket)
            }
            registration?.unregister()
        }
    }
    CompositionLocalProvider(LocalSceneTicket provides usableTicket) {
        content()
    }
}
