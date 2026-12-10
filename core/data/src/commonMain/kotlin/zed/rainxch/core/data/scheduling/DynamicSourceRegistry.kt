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
        val key = profile.sourceKey
        profilesBySourceKey[key] = profile
        profilesSnapshot = profilesBySourceKey.toMap()
        return DynamicSourceRegistrationResult.Registered(key)
    }

    fun unregister(sourceId: String): Boolean {
        val normalizedKey =
            if (sourceId.startsWith(DynamicSourceProfile.SOURCE_PREFIX)) {
                sourceId.trim().lowercase()
            } else {
                "${DynamicSourceProfile.SOURCE_PREFIX}${sourceId.trim().lowercase()}"
            }
        val removed = profilesBySourceKey.remove(normalizedKey) != null
        if (removed) {
            profilesSnapshot = profilesBySourceKey.toMap()
        }
        return removed
    }

    fun profileForSourceKey(sourceKey: String): DynamicSourceProfile? = profilesSnapshot[sourceKey.trim().lowercase()]

    fun registeredSourceKeys(): Set<String> = profilesSnapshot.keys
}
