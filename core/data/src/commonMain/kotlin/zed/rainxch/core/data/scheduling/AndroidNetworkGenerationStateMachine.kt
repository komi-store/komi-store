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

    var physicalNetworks: Set<NetworkId> = emptySet()
        private set

    var primaryPhysicalNetwork: NetworkId? = null
        private set

    private var suppressCapabilitiesFor: NetworkId? = null
    private var lastDefaultAdvanceNetwork: NetworkId? = null
    private var lastPhysicalAdvanceNetwork: NetworkId? = null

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

    fun seedPhysicalNetworks(networks: Set<NetworkId>) {
        synchronized(lock) {
            physicalNetworks = networks
            primaryPhysicalNetwork = networks.firstOrNull()
            lastDefaultAdvanceNetwork = null
            lastPhysicalAdvanceNetwork = null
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
            val shouldAdvance = switched || internetBecameAvailable || validationBecameAvailable
            val duplicateOfPhysical = shouldAdvance && network == lastPhysicalAdvanceNetwork
            if (network == lastPhysicalAdvanceNetwork) lastPhysicalAdvanceNetwork = null
            if (shouldAdvance && !duplicateOfPhysical) {
                lastDefaultAdvanceNetwork = network
                lastPhysicalAdvanceNetwork = null
            }
            advanceIf(shouldAdvance && !duplicateOfPhysical)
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
            val shouldAdvance = switched || internetBecameAvailable || validationBecameAvailable
            val duplicateOfPhysical = shouldAdvance && network == lastPhysicalAdvanceNetwork
            if (network == lastPhysicalAdvanceNetwork) lastPhysicalAdvanceNetwork = null
            if (shouldAdvance && !duplicateOfPhysical) {
                lastDefaultAdvanceNetwork = network
                lastPhysicalAdvanceNetwork = null
            }
            advanceIf(shouldAdvance && !duplicateOfPhysical)
        }

    // Tracks the real physical internet path independently from the default network, which stays
    // on a VPN handle while Wi-Fi/cellular disappears and recovers. Returns true when the gateway
    // generation should advance for a physical restoration or a primary physical handover.
    @Suppress("CyclomaticComplexMethod")
    fun onPhysicalNetworksChanged(networks: Set<NetworkId>): Boolean =
        synchronized(lock) {
            if (networks == physicalNetworks) return@synchronized false
            val previousNetworks = physicalNetworks
            val previousPrimary = primaryPhysicalNetwork
            physicalNetworks = networks
            val newPrimary =
                when {
                    networks.isEmpty() -> null
                    previousPrimary != null && previousPrimary in networks -> previousPrimary
                    else -> networks.first()
                }
            primaryPhysicalNetwork = newPrimary
            val becameNonEmpty = previousNetworks.isEmpty() && networks.isNotEmpty()
            val primarySwitched = previousPrimary != null && newPrimary != null && newPrimary != previousPrimary
            val advancedByPhysical = becameNonEmpty || primarySwitched
            val duplicateOfDefault = becameNonEmpty && newPrimary == lastDefaultAdvanceNetwork
            if (becameNonEmpty && newPrimary == lastDefaultAdvanceNetwork) {
                lastDefaultAdvanceNetwork = null
            }
            if (advancedByPhysical && !duplicateOfDefault) {
                lastPhysicalAdvanceNetwork = newPrimary
                lastDefaultAdvanceNetwork = null
                advanceIf(true)
            } else {
                advanceIf(false)
            }
        }

    fun onLost(network: NetworkId): Boolean =
        synchronized(lock) {
            if (network != currentNetwork) return@synchronized false
            currentNetwork = null
            hasInternet = false
            isValidated = false
            suppressCapabilitiesFor = null
            lastDefaultAdvanceNetwork = null
            if (network == lastPhysicalAdvanceNetwork) lastPhysicalAdvanceNetwork = null
            false
        }

    private fun advanceIf(condition: Boolean): Boolean {
        if (!condition) return false
        generation += 1
        return true
    }
}
