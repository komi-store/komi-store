package zed.rainxch.core.data.update

import zed.rainxch.core.domain.model.update.EvidenceField
import zed.rainxch.core.domain.model.update.EvidenceGap
import zed.rainxch.core.domain.model.update.UpdateAvailability
import zed.rainxch.core.domain.model.update.UpdateCheckResult
import zed.rainxch.core.domain.model.update.UpdateReason
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class UpdateCheckMetadataCodecTest {
    @Test
    fun rewriting_preserves_fields_from_a_newer_schema() {
        val previous =
            """{"schemaVersion":1,"availability":"AVAILABLE","reason":"VERSION_ADVANCED","future":"keep"}"""
        val outcome =
            UpdateCheckResult(
                availability = UpdateAvailability.UpToDate,
                reason = UpdateReason.UP_TO_DATE,
            )

        val rewritten = UpdateCheckMetadataCodec.encode(outcome, previous)

        assertTrue(rewritten.contains("\"future\":\"keep\""))
        assertEquals(outcome, UpdateCheckMetadataCodec.decode(rewritten))
    }

    @Test
    fun round_trips_an_available_outcome() {
        val outcome =
            UpdateCheckResult(
                availability = UpdateAvailability.UpdateAvailable,
                reason = UpdateReason.VERSION_ADVANCED,
            )

        val decoded = UpdateCheckMetadataCodec.decode(UpdateCheckMetadataCodec.encode(outcome))

        assertEquals(outcome, decoded)
    }

    @Test
    fun round_trips_an_unknown_outcome_with_missing_fields() {
        val outcome =
            UpdateCheckResult(
                availability =
                    UpdateAvailability.Unknown(
                        listOf(EvidenceGap(EvidenceField.VERSION)),
                    ),
                reason = UpdateReason.INSUFFICIENT_EVIDENCE,
            )

        val encoded = UpdateCheckMetadataCodec.encode(outcome)
        val decoded = assertNotNull(UpdateCheckMetadataCodec.decode(encoded))

        assertEquals(outcome, decoded)
        assertEquals(listOf(EvidenceGap(EvidenceField.VERSION)), decoded.missing)
    }

    @Test
    fun rejects_unknown_stored_values() {
        assertEquals(null, UpdateCheckMetadataCodec.decode("""{"schemaVersion":1,"availability":"BROKEN","reason":"UP_TO_DATE"}"""))
    }
}
