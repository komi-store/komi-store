package zed.rainxch.core.data.update

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import zed.rainxch.core.domain.model.update.EvidenceField
import zed.rainxch.core.domain.model.update.EvidenceGap
import zed.rainxch.core.domain.model.update.UpdateAvailability
import zed.rainxch.core.domain.model.update.UpdateCheckResult
import zed.rainxch.core.domain.model.update.UpdateReason

private const val UPDATE_CHECK_METADATA_SCHEMA_VERSION = 1
private val PERSISTED_KEYS = setOf("schemaVersion", "availability", "reason", "missing")

@Serializable
private data class PersistedUpdateResult(
    val schemaVersion: Int = UPDATE_CHECK_METADATA_SCHEMA_VERSION,
    val availability: String,
    val reason: String,
    val missing: List<String> = emptyList(),
)

internal object UpdateCheckMetadataCodec {
    private val json = Json { ignoreUnknownKeys = true }

    fun encode(
        outcome: UpdateCheckResult,
        previous: String? = null,
    ): String {
        val encoded =
            json
                .encodeToJsonElement(
                    PersistedUpdateResult(
                        availability =
                            when (outcome.availability) {
                                UpdateAvailability.UpToDate -> "UP_TO_DATE"
                                UpdateAvailability.UpdateAvailable -> "AVAILABLE"
                                is UpdateAvailability.Unknown -> "UNKNOWN"
                            },
                        reason = outcome.reason.name,
                        missing = outcome.missing.map { gap -> gap.field.name },
                    ),
                ).jsonObject
        val previousFields = previous?.let(::unknownFields) ?: emptyMap()
        return JsonObject(encoded + previousFields).toString()
    }

    private fun unknownFields(value: String): Map<String, kotlinx.serialization.json.JsonElement> =
        runCatching {
            json
                .parseToJsonElement(value)
                .jsonObject
                .filterKeys { it !in PERSISTED_KEYS }
        }.getOrDefault(emptyMap())

    fun decode(value: String): UpdateCheckResult? {
        val stored =
            runCatching {
                json.decodeFromString<PersistedUpdateResult>(value)
            }.getOrNull()
        if (stored == null || stored.schemaVersion < 1) return null
        return availabilityOf(stored)?.let { availability ->
            reasonOf(stored)?.let { reason ->
                UpdateCheckResult(availability = availability, reason = reason)
            }
        }
    }

    private fun availabilityOf(stored: PersistedUpdateResult): UpdateAvailability? =
        when (stored.availability) {
            "AVAILABLE" -> {
                UpdateAvailability.UpdateAvailable
            }

            "UP_TO_DATE" -> {
                UpdateAvailability.UpToDate
            }

            "UNKNOWN" -> {
                UpdateAvailability.Unknown(
                    stored.missing.mapNotNull { name ->
                        EvidenceField.entries
                            .firstOrNull { it.name == name }
                            ?.let(::EvidenceGap)
                    },
                )
            }

            else -> {
                null
            }
        }

    private fun reasonOf(stored: PersistedUpdateResult): UpdateReason? = UpdateReason.entries.firstOrNull { it.name == stored.reason }
}
