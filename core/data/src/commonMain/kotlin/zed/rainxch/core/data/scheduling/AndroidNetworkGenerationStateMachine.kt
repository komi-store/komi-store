package zed.rainxch.core.data.scheduling

// Pure default-network generation state machine shared by the Android callback bridge and JVM
// tests. A generation advance happens once for a real default-network switch, once when
// internet capability turns on, and once when validated capability turns on. The first network
// and the capabilities that immediately follow a switch do not double-advance.
class AndroidNetworkGenerationStateMachine<NetworkId : Any>(
    initialNetwork: NetworkId? = null,
    initialHasInternet: Boolean = false,
    initialIsValidated: Boolean = false,
) {
    private val lock = Any()

    var currentNetwork: NetworkId? = null
        private set

    var hasInternet: Boolean = false
        private set

    var isValidated: Boolean = false
        private set

    var generation: Long = 0L
        private set

    private var suppressCapabilitiesFor: NetworkId? = null

    init {
        seed(initialNetwork, initialHasInternet, initialIsValidated)
    }

    fun seed(
        network: NetworkId?,
        hasInternet: Boolean,
        isValidated: Boolean,
    ) {
        synchronized(lock) {
            currentNetwork = network
            this.hasInternet = hasInternet
            this.isValidated = isValidated
            suppressCapabilitiesFor = null
        }
    }

    // Android delivers onAvailable before its first onCapabilitiesChanged. Pass the queried
    // capabilities when available; null keeps the first capabilities callback from counting as a
    // second generation advance for the same network switch.
    @Suppress("CyclomaticComplexMethod")
    fun onAvailable(
        network: NetworkId,
        hasInternet: Boolean? = null,
        isValidated: Boolean? = null,
    ): Boolean =
        synchronized(lock) {
            val switched = currentNetwork != null && currentNetwork != network
            val hadNetwork = currentNetwork
            val previousInternet = this.hasInternet
            val previousValidated = this.isValidated
            currentNetwork = network
            if (hasInternet != null) {
                this.hasInternet = hasInternet
            } else if (switched || hadNetwork == null) {
                this.hasInternet = false
            }
            if (isValidated != null) {
                this.isValidated = isValidated
            } else if (switched || hadNetwork == null) {
                this.isValidated = false
            }
            val capabilitiesUnknown = hasInternet == null || isValidated == null
            suppressCapabilitiesFor = if (switched && capabilitiesUnknown) network else null
            val internetBecameAvailable = hasInternet != null && hasInternet && !previousInternet
            val validationBecameAvailable = isValidated != null && isValidated && !previousValidated
            advanceIf(switched || internetBecameAvailable || validationBecameAvailable)
        }

    fun onCapabilitiesChanged(
        network: NetworkId,
        hasInternet: Boolean,
        isValidated: Boolean,
    ): Boolean =
        synchronized(lock) {
            val switched = currentNetwork != null && currentNetwork != network
            val previousInternet = this.hasInternet
            val previousValidated = this.isValidated
            currentNetwork = network
            this.hasInternet = hasInternet
            this.isValidated = isValidated
            val suppressTransitions = suppressCapabilitiesFor == network
            suppressCapabilitiesFor = null
            val internetBecameAvailable =
                !suppressTransitions && hasInternet && !previousInternet
            val validationBecameAvailable =
                !suppressTransitions && isValidated && !previousValidated
            advanceIf(switched || internetBecameAvailable || validationBecameAvailable)
        }

    fun onLost(network: NetworkId): Boolean =
        synchronized(lock) {
            if (network != currentNetwork) return@synchronized false
            currentNetwork = null
            hasInternet = false
            isValidated = false
            suppressCapabilitiesFor = null
            false
        }

    private fun advanceIf(condition: Boolean): Boolean {
        if (!condition) return false
        generation += 1
        return true
    }
}
