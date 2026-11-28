package zed.rainxch.core.data.update

import zed.rainxch.core.domain.model.update.EvidenceField
import zed.rainxch.core.domain.model.update.EvidenceGap
import zed.rainxch.core.domain.model.update.UpdateAvailability
import zed.rainxch.core.domain.model.update.UpdateCheckOutcome
import zed.rainxch.core.domain.model.update.UpdateReason
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class UpdateMetadataCodecTest {
    @Test
    fun rewriting_preserves_fields_from_a_newer_schema() {
        val previous =
            """{"schemaVersion":1,"availability":"AVAILABLE","reason":"VERSION_ADVANCED","future":"keep"}"""
        val outcome =
            UpdateCheckOutcome(
                availability = UpdateAvailability.UpToDate,
                reason = UpdateReason.UP_TO_DATE,
            )

        val rewritten = UpdateMetadataCodec.encode(outcome, previous)

        assertTrue(rewritten.contains("\"future\":\"keep\""))
        assertEquals(outcome, UpdateMetadataCodec.decode(rewritten))
    }

    @Test
    fun round_trips_an_available_outcome() {
        val outcome =
            UpdateCheckOutcome(
                availability = UpdateAvailability.UpdateAvailable,
                reason = UpdateReason.VERSION_ADVANCED,
            )

        val decoded = UpdateMetadataCodec.decode(UpdateMetadataCodec.encode(outcome))

        assertEquals(outcome, decoded)
    }

    @Test
    fun round_trips_an_unknown_outcome_with_missing_fields() {
        val outcome =
            UpdateCheckOutcome(
                availability =
                    UpdateAvailability.Unknown(
                        listOf(EvidenceGap(EvidenceField.VERSION)),
                    ),
                reason = UpdateReason.INSUFFICIENT_EVIDENCE,
                missing = listOf(EvidenceGap(EvidenceField.VERSION)),
            )

        val encoded = UpdateMetadataCodec.encode(outcome)
        val decoded = assertNotNull(UpdateMetadataCodec.decode(encoded))

        assertEquals(UpdateReason.INSUFFICIENT_EVIDENCE, decoded.reason)
        assertEquals(UpdateAvailability.Unknown(listOf(EvidenceGap(EvidenceField.VERSION))), decoded.availability)
    }

    @Test
    fun rejects_unknown_stored_values() {
        assertEquals(null, UpdateMetadataCodec.decode("""{"schemaVersion":1,"availability":"BROKEN","reason":"UP_TO_DATE"}"""))
    }
}
