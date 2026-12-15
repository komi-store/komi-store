package zed.rainxch.core.data.scheduling

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AndroidNetworkGenerationStateMachineTest {
    @Test
    fun seeded_initial_network_ignores_repeated_available_and_capability_callbacks() {
        val state = AndroidNetworkGenerationStateMachine<String>()
        state.seed(network = "A", hasInternet = true, isValidated = true)

        assertFalse(state.onAvailable("A", hasInternet = true, isValidated = true))
        assertFalse(state.onCapabilitiesChanged("A", hasInternet = true, isValidated = true))

        assertEquals(0L, state.generation)
        assertEquals("A", state.currentNetwork)
    }

    @Test
    fun first_available_then_capabilities_advances_once_per_capability_transition() {
        val state = AndroidNetworkGenerationStateMachine<String>()

        assertFalse(state.onAvailable("A"))
        assertTrue(state.onCapabilitiesChanged("A", hasInternet = true, isValidated = false))
        assertEquals(1L, state.generation)

        assertFalse(state.onCapabilitiesChanged("A", hasInternet = true, isValidated = false))
        assertTrue(state.onCapabilitiesChanged("A", hasInternet = true, isValidated = true))
        assertFalse(state.onCapabilitiesChanged("A", hasInternet = true, isValidated = true))
        assertEquals(2L, state.generation)
    }

    @Test
    fun internet_and_validation_recovery_each_advance_once() {
        val state = AndroidNetworkGenerationStateMachine<String>()
        state.seed(network = "A", hasInternet = false, isValidated = false)

        assertTrue(state.onCapabilitiesChanged("A", hasInternet = true, isValidated = false))
        assertFalse(state.onCapabilitiesChanged("A", hasInternet = true, isValidated = false))
        assertTrue(state.onCapabilitiesChanged("A", hasInternet = true, isValidated = true))
        assertFalse(state.onCapabilitiesChanged("A", hasInternet = true, isValidated = true))

        assertEquals(2L, state.generation)
        assertTrue(state.hasInternet)
        assertTrue(state.isValidated)
    }

    @Test
    fun switching_online_network_advances_once_and_first_capabilities_do_not_double() {
        val state = AndroidNetworkGenerationStateMachine<String>()
        state.seed(network = "A", hasInternet = true, isValidated = true)

        assertTrue(state.onAvailable("B"))
        assertEquals("B", state.currentNetwork)
        assertFalse(state.onCapabilitiesChanged("B", hasInternet = true, isValidated = true))

        assertEquals(1L, state.generation)
        assertTrue(state.hasInternet)
        assertTrue(state.isValidated)
    }

    @Test
    fun online_switch_a_available_then_b_available_then_a_lost_keeps_b_state() {
        val state = AndroidNetworkGenerationStateMachine<String>()

        assertFalse(state.onAvailable("A"))
        assertTrue(state.onAvailable("B"))
        assertEquals("B", state.currentNetwork)
        assertEquals(1L, state.generation)

        assertFalse(state.onLost("A"))
        assertEquals("B", state.currentNetwork)
        assertEquals(1L, state.generation)
        assertFalse(state.onCapabilitiesChanged("B", hasInternet = true, isValidated = true))
        assertEquals(1L, state.generation)
        assertTrue(state.hasInternet)
    }

    @Test
    fun current_network_loss_clears_state_and_reconnect_advances_once() {
        val state = AndroidNetworkGenerationStateMachine<String>()
        state.seed(network = "A", hasInternet = true, isValidated = true)

        assertFalse(state.onLost("A"))
        assertNull(state.currentNetwork)
        assertFalse(state.hasInternet)
        assertFalse(state.isValidated)
        assertEquals(0L, state.generation)

        assertTrue(state.onCapabilitiesChanged("A", hasInternet = true, isValidated = true))
        assertEquals("A", state.currentNetwork)
        assertEquals(1L, state.generation)
    }

    @Test
    fun vpn_default_network_unchanged_physical_recovery_advances_once() {
        val state = AndroidNetworkGenerationStateMachine<String>()
        state.seed(network = "vpn", hasInternet = true, isValidated = true)
        state.seedPhysicalNetworks(emptySet())

        assertTrue(state.onPhysicalNetworksChanged(setOf("wifi")))
        assertEquals(1L, state.generation)
        assertEquals("wifi", state.primaryPhysicalNetwork)
        assertFalse(state.onAvailable("vpn", hasInternet = true, isValidated = true))
        assertFalse(state.onPhysicalNetworksChanged(setOf("wifi")))
        assertEquals(1L, state.generation)
    }

    @Test
    fun default_and_physical_callbacks_for_the_same_recovered_network_advance_once() {
        for (physicalFirst in listOf(false, true)) {
            val state = AndroidNetworkGenerationStateMachine<String>()
            state.seed(network = "wifi", hasInternet = true, isValidated = true)
            state.seedPhysicalNetworks(setOf("wifi"))
            assertFalse(state.onLost("wifi"))
            assertFalse(state.onPhysicalNetworksChanged(emptySet()))

            if (physicalFirst) {
                assertTrue(state.onPhysicalNetworksChanged(setOf("wifi")))
                assertFalse(state.onAvailable("wifi", hasInternet = true, isValidated = true))
            } else {
                assertTrue(state.onAvailable("wifi", hasInternet = true, isValidated = true))
                assertFalse(state.onPhysicalNetworksChanged(setOf("wifi")))
            }
            assertEquals(1L, state.generation, "physicalFirst=$physicalFirst")
        }
    }
}
