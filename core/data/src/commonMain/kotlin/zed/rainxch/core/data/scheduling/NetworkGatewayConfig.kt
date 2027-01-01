package zed.rainxch.core.data.scheduling

// Whole-document concurrency caps; invalid values cause the entire update to be rejected.
data class NetworkGatewayConfig(
    val controlPoolMaxConcurrent: Int = DEFAULT_CONTROL_POOL_MAX,
    val globalMaxConcurrent: Int = DEFAULT_GLOBAL_MAX,
    val hostMaxConcurrent: Int = DEFAULT_HOST_MAX,
    val credentialGroupMaxConcurrent: Int = DEFAULT_CREDENTIAL_GROUP_MAX,
    val sourceMaxConcurrent: Int = DEFAULT_SOURCE_MAX,
    val mediaHostMaxConcurrent: Int = DEFAULT_MEDIA_HOST_MAX,
    val staticMediaPoolMaxConcurrent: Int = DEFAULT_STATIC_MEDIA_POOL_MAX,
    val hostOverrides: Map<String, Int> = emptyMap(),
    val credentialGroupOverrides: Map<String, Int> = emptyMap(),
    val trafficClassOverrides: Map<NetworkTrafficClass, Int> = emptyMap(),
    val sourceOverrides: Map<NetworkSource, Int> = emptyMap(),
    val sourceKeyOverrides: Map<String, Int> = emptyMap(),
    val poolBudgets: Map<DataPoolKind, PoolBudget> = emptyMap(),
    val maxQueueCapacity: Int = DEFAULT_MAX_QUEUE_CAPACITY,
    val spareShedWatermark: Double = DEFAULT_SPARE_SHED_WATERMARK,
    val requestsPerWindow: Int = DEFAULT_REQUESTS_PER_WINDOW,
    val requestWindowMs: Long = DEFAULT_REQUEST_WINDOW_MS,
    val authFreezeDefaultTimeoutMs: Long = DEFAULT_AUTH_FREEZE_TIMEOUT_MS,
    val version: Int = 1,
) {
    fun hostCap(host: String): Int = hostOverrides[host] ?: hostMaxConcurrent

    fun credentialGroupCap(group: String): Int = credentialGroupOverrides[group] ?: credentialGroupMaxConcurrent

    fun sourceKeyCap(sourceKey: String): Int = sourceKeyOverrides[sourceKey] ?: sourceMaxConcurrent

    // Update and release checks share the window of a server with the pages, so a big library or a long list of
    // stars leaves a quarter of it free.
    fun requestsPerWindowFor(egress: NetworkEgress): Int {
        val limit = if (egress.credentialGroup == UpdateEgress.BACKEND_GROUP) BACKEND_REQUESTS_PER_WINDOW else requestsPerWindow
        val isScan = egress.source == NetworkSource.UpdateCheck || egress.trafficClass == NetworkTrafficClass.BatchScan
        return if (isScan) limit - limit / PAGE_SHARE_DIVISOR else limit
    }

    fun validated(): NetworkGatewayConfig? {
        val perSourceCaps =
            listOf(
                hostMaxConcurrent,
                credentialGroupMaxConcurrent,
                sourceMaxConcurrent,
                mediaHostMaxConcurrent,
                staticMediaPoolMaxConcurrent,
            )
        val validControl = controlPoolMaxConcurrent in 1..MAX_CONTROL_POOL_CAP
        val validGlobal = globalMaxConcurrent in 1..MAX_GLOBAL_CONCURRENCY_CAP
        val validPerSource = perSourceCaps.all { it in 1..MAX_GLOBAL_CONCURRENCY_CAP }
        val validPools = GatewayPoolLedger.validateCustomBudgets(globalMaxConcurrent, poolBudgets)
        val validCaps = validControl && validGlobal && validPerSource && areOverridesValid() && validPools
        return if (validCaps && isMetadataValid()) this else null
    }

    private fun areOverridesValid(): Boolean =
        listOf(
            hostOverrides.values,
            credentialGroupOverrides.values,
            trafficClassOverrides.values,
            sourceOverrides.values,
            sourceKeyOverrides.values,
        ).all { values -> values.all { it in 1..MAX_GLOBAL_CONCURRENCY_CAP } }

    private fun isMetadataValid(): Boolean {
        val validQueue =
            maxQueueCapacity in MIN_QUEUE_CAPACITY..MAX_QUEUE_CAPACITY &&
                spareShedWatermark in MIN_SPARE_WATERMARK..MAX_SPARE_WATERMARK
        val validWindow =
            requestsPerWindow in 1..MAX_REQUESTS_PER_WINDOW &&
                requestWindowMs in 1L..MAX_REQUEST_WINDOW_MS
        val validFreeze = authFreezeDefaultTimeoutMs in 1L..MAX_AUTH_FREEZE_TIMEOUT_MS
        return validQueue && validWindow && validFreeze && version >= 1
    }

    companion object {
        const val DEFAULT_CONTROL_POOL_MAX = 2
        const val DEFAULT_GLOBAL_MAX = 12
        const val DEFAULT_HOST_MAX = 3
        const val DEFAULT_CREDENTIAL_GROUP_MAX = 4
        const val DEFAULT_SOURCE_MAX = 4
        const val DEFAULT_MEDIA_HOST_MAX = 16
        const val DEFAULT_STATIC_MEDIA_POOL_MAX = 24
        const val DEFAULT_MAX_QUEUE_CAPACITY = 128
        const val DEFAULT_SPARE_SHED_WATERMARK = 0.75
        const val DEFAULT_REQUESTS_PER_WINDOW = 60
        const val DEFAULT_REQUEST_WINDOW_MS = 60_000L
        const val DEFAULT_AUTH_FREEZE_TIMEOUT_MS = 60_000L

        const val MAX_GLOBAL_CONCURRENCY_CAP = 32

        // The backend allows 240 a minute per account or address. The rest is left for other devices behind the same one.
        private const val BACKEND_REQUESTS_PER_WINDOW = 180
        private const val PAGE_SHARE_DIVISOR = 4
        private const val MAX_CONTROL_POOL_CAP = 32
        private const val MIN_QUEUE_CAPACITY = 1
        private const val MAX_QUEUE_CAPACITY = 2_048
        private const val MIN_SPARE_WATERMARK = 0.1
        private const val MAX_SPARE_WATERMARK = 1.0
        private const val MAX_REQUESTS_PER_WINDOW = 10_000
        private const val MAX_REQUEST_WINDOW_MS = 86_400_000L
        private const val MAX_AUTH_FREEZE_TIMEOUT_MS = 600_000L
    }
}
