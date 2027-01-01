package zed.rainxch.core.presentation.locals

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composition
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import zed.rainxch.core.domain.scheduling.SceneCancelRegistration
import zed.rainxch.core.domain.scheduling.SceneRegistry
import zed.rainxch.core.domain.scheduling.SceneSlot
import zed.rainxch.core.domain.scheduling.SceneTicket
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals

class ProvideSceneTicketTest {
    @Test
    fun aPageShownBehindABackSwipeGetsItsTicketOnceItHasEntered() =
        runBlocking<Unit> {
            val ticket = SceneTicket(SceneSlot.StackScreen, "details")
            val entered = AtomicBoolean(false)
            val registry = registryThatMarks(entered)
            val isCurrentPage = mutableStateOf(false)
            val seen = mutableListOf<Pair<SceneTicket?, Boolean>>()
            val clock = BroadcastFrameClock()
            val recomposer = Recomposer(coroutineContext + clock)
            val runner = launch(clock) { recomposer.runRecomposeAndApplyChanges() }
            val composition = Composition(NoNodes, recomposer)
            try {
                composition.setContent {
                    CompositionLocalProvider(LocalLifecycleOwner provides ResumedPage) {
                        ProvideSceneTicket(sceneRegistry = registry.takeIf { isCurrentPage.value }, ticket = ticket) {
                            seen += LocalSceneTicket.current to entered.get()
                        }
                    }
                }
                assertEquals(listOf<Pair<SceneTicket?, Boolean>>(null to false), seen.distinct())

                isCurrentPage.value = true
                repeat(10) {
                    Snapshot.sendApplyNotifications()
                    yield()
                    clock.sendFrame(0L)
                    yield()
                }
                assertEquals(listOf(null to false, ticket to true), seen.distinct())
            } finally {
                composition.dispose()
                recomposer.cancel()
                runner.cancel()
            }
        }

    private fun registryThatMarks(entered: AtomicBoolean) =
        Proxy.newProxyInstance(
            SceneRegistry::class.java.classLoader,
            arrayOf(SceneRegistry::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "enterVisible" -> entered.set(true)
                "registerCancellation" -> SceneCancelRegistration {}
                "equals" -> proxy === args[0]
                else -> null
            }
        } as SceneRegistry

    private object ResumedPage : LifecycleOwner {
        override val lifecycle: Lifecycle =
            object : Lifecycle() {
                override val currentState = Lifecycle.State.RESUMED

                override fun addObserver(observer: LifecycleObserver) = Unit

                override fun removeObserver(observer: LifecycleObserver) = Unit
            }
    }

    private object NoNodes : AbstractApplier<Unit>(Unit) {
        override fun insertTopDown(
            index: Int,
            instance: Unit,
        ) = Unit

        override fun insertBottomUp(
            index: Int,
            instance: Unit,
        ) = Unit

        override fun remove(
            index: Int,
            count: Int,
        ) = Unit

        override fun move(
            from: Int,
            to: Int,
            count: Int,
        ) = Unit

        override fun onClear() = Unit
    }
}
