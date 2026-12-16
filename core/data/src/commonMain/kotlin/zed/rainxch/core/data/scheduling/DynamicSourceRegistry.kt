package zed.rainxch.core.data.scheduling

import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.scheduling.DynamicSourceProfile
import zed.rainxch.core.domain.scheduling.DynamicSourceRegistrationResult
import kotlin.concurrent.Volatile

// Validates and tracks runtime-registered JS dynamic sources under strict host-enforced bounds.
internal class DynamicSourceRegistry {
    private val profilesBySourceKey = LinkedHashMap<String, DynamicSourceProfile>()

    @Volatile
    private var profilesSnapshot: Map<String, DynamicSourceProfile> = emptyMap()

    fun register(
        profile: DynamicSourceProfile,
        reporter: DiagnosticReporter,
    ): DynamicSourceRegistrationResult {
        val error = profile.validationError()
        if (error != null) {
            NetworkGatewayDiagnostics.reportFallback(
                reporter = reporter,
                fallbackKind = "DynamicSourceRejected",
                severity = DiagnosticSeverity.WARN,
                outcome = "rejected",
                detailCode = error,
                stage = "dynamic-source-registry",
                extraData =
                    mapOf(
                        "sourceId" to profile.sourceId,
                        "maxConcurrent" to profile.maxConcurrent.toString(),
                        "requestsPerWindow" to profile.requestsPerWindow.toString(),
                        "requestWindowMs" to profile.requestWindowMs.toString(),
                        "stepTimeoutMs" to profile.stepTimeoutMs.toString(),
                    ),
            )
            return DynamicSourceRegistrationResult.Rejected(error)
        }
        val key = normalizeSourceKey(profile.sourceKey, ensurePrefix = true)
        profilesBySourceKey[key] = profile
        profilesSnapshot = profilesBySourceKey.toMap()
        return DynamicSourceRegistrationResult.Registered(key)
    }

    fun unregister(sourceId: String): Boolean {
        val normalizedKey = normalizeSourceKey(sourceId, ensurePrefix = true)
        val removed = profilesBySourceKey.remove(normalizedKey) != null
        if (removed) {
            profilesSnapshot = profilesBySourceKey.toMap()
        }
        return removed
    }

    fun profileForSourceKey(sourceKey: String): DynamicSourceProfile? =
        profilesSnapshot[normalizeSourceKey(sourceKey, ensurePrefix = false)]

    fun registeredSourceKeys(): Set<String> = profilesSnapshot.keys

    private fun normalizeSourceKey(
        raw: String,
        ensurePrefix: Boolean,
    ): String {
        val normalized = raw.trim().lowercase()
        return if (!ensurePrefix || normalized.startsWith(DynamicSourceProfile.SOURCE_PREFIX)) {
            normalized
        } else {
            "${DynamicSourceProfile.SOURCE_PREFIX}$normalized"
        }
    }
}
