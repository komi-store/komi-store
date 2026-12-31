package zed.rainxch.core.presentation.utils

import kotlinx.coroutines.runBlocking
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.error.RateLimitInfo
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.GatewayAccessDeniedException
import zed.rainxch.core.domain.scheduling.GatewayAccessNotice
import zed.rainxch.core.domain.scheduling.GatewayFailure
import zed.rainxch.core.domain.system.InstallFailedException
import zed.rainxch.core.domain.system.InstallFailureReason
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.download_failed
import zed.rainxch.githubstore.core.presentation.res.download_file_damaged
import zed.rainxch.githubstore.core.presentation.res.download_file_gone
import zed.rainxch.githubstore.core.presentation.res.download_file_gone_sign_in
import zed.rainxch.githubstore.core.presentation.res.download_mirror_failed
import zed.rainxch.githubstore.core.presentation.res.error_state_subtitle_offline
import zed.rainxch.githubstore.core.presentation.res.failed_to_load
import zed.rainxch.githubstore.core.presentation.res.gateway_auth_required_message
import zed.rainxch.githubstore.core.presentation.res.gateway_cooldown_active_message_short
import zed.rainxch.githubstore.core.presentation.res.install_failed_permission
import zed.rainxch.githubstore.core.presentation.res.install_failed_storage
import zed.rainxch.githubstore.core.presentation.res.rate_limit_try_again
import zed.rainxch.githubstore.core.presentation.res.reviews_error_network
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

class ErrorMessagesTest {
    @Test
    fun a_rate_limit_shows_the_rate_limit_message() {
        val error = RateLimitException(RateLimitInfo(limit = 60, remaining = 0, resetTimestamp = 0))

        assertSame(Res.string.rate_limit_try_again, error.userMessageResource(Res.string.failed_to_load))
    }

    @Test
    fun an_error_with_a_message_keeps_it() =
        runBlocking {
            val error = Exception("Not Found")

            assertNull(error.userMessageResource(Res.string.failed_to_load))
            assertEquals("Not Found", error.toUserMessage(Res.string.failed_to_load))
        }

    @Test
    fun an_error_without_a_message_falls_back() {
        assertSame(Res.string.failed_to_load, Exception().userMessageResource(Res.string.failed_to_load))
    }

    @Test
    fun gateway_access_denied_maps_to_localized_resources_without_leaking_raw_message() {
        val authError =
            GatewayAccessDeniedException(
                notice = GatewayAccessNotice.AuthRequired,
                failureCode = FailureCode.AuthRequired,
                reason = "internal_raw_token",
            )
        assertSame(
            Res.string.gateway_auth_required_message,
            authError.userMessageResource(Res.string.failed_to_load),
        )

        val cooldownError =
            GatewayAccessDeniedException(
                notice = GatewayAccessNotice.CooldownActive(remainingMs = 0L),
                failureCode = FailureCode.CooldownActive,
                reason = "internal_raw_cooldown",
            )
        assertSame(
            Res.string.gateway_cooldown_active_message_short,
            cooldownError.userMessageResource(Res.string.failed_to_load),
        )
    }

    @Test
    fun a_failed_download_says_what_the_user_can_do_about_it() {
        assertSame(Res.string.download_file_gone_sign_in, FailureCode.AuthRequired.downloadFailureResource())
        assertSame(Res.string.download_file_gone, FailureCode.AssetExpired.downloadFailureResource())
        assertSame(Res.string.download_mirror_failed, FailureCode.MirrorFailed.downloadFailureResource())
        assertSame(Res.string.download_file_damaged, FailureCode.ChecksumMismatch.downloadFailureResource())
        assertSame(Res.string.reviews_error_network, FailureCode.NetworkUnreachable.downloadFailureResource())
        assertSame(Res.string.gateway_cooldown_active_message_short, FailureCode.CooldownActive.downloadFailureResource())
        assertSame(Res.string.install_failed_storage, FailureCode.InsufficientStorage.downloadFailureResource())
        assertSame(Res.string.download_failed, FailureCode.Unexpected.downloadFailureResource())
        assertSame(Res.string.download_failed, null.downloadFailureResource())
    }

    @Test
    fun a_gateway_refusal_never_shows_its_internal_reason() {
        val expected =
            mapOf(
                FailureCode.AuthRequired to Res.string.gateway_auth_required_message,
                FailureCode.CooldownActive to Res.string.gateway_cooldown_active_message_short,
                FailureCode.NetworkUnreachable to Res.string.error_state_subtitle_offline,
            )
        for (code in FailureCode.entries) {
            val refusal = GatewayRefusal(code, "sceneDeactivated")

            assertSame(
                expected[code] ?: Res.string.failed_to_load,
                refusal.userMessageResource(Res.string.failed_to_load),
                "code=$code",
            )
        }
        val offline = GatewayRefusal(FailureCode.NetworkUnreachable, "channelSuspended")
        assertSame(Res.string.reviews_error_network, offline.loadErrorResource(Res.string.failed_to_load))
    }

    private class GatewayRefusal(
        override val failureCode: FailureCode,
        reason: String,
    ) : Exception(reason),
        GatewayFailure

    @Test
    fun a_load_error_never_shows_the_exception_text() {
        val rateLimit = RateLimitException(RateLimitInfo(limit = 60, remaining = 0, resetTimestamp = 0))
        val offline = IOException("unexpected end of stream on https://api.github-store.org/...")
        val server = Exception("HTTP 500: Internal Server Error")
        val auth =
            GatewayAccessDeniedException(
                notice = GatewayAccessNotice.AuthRequired,
                failureCode = FailureCode.AuthRequired,
                reason = "anonDirectRestricted",
            )
        val busy =
            GatewayAccessDeniedException(
                notice = GatewayAccessNotice.CooldownActive(remainingMs = 0L),
                failureCode = FailureCode.CooldownActive,
                reason = "cooldownActive",
            )
        val offlineGateway = Exception("Gateway refused: offlineSuspended")

        assertSame(Res.string.rate_limit_try_again, rateLimit.loadErrorResource(Res.string.failed_to_load))
        assertSame(Res.string.reviews_error_network, offline.loadErrorResource(Res.string.failed_to_load))
        assertSame(Res.string.reviews_error_network, offlineGateway.loadErrorResource(Res.string.failed_to_load))
        assertSame(Res.string.gateway_auth_required_message, auth.loadErrorResource(Res.string.failed_to_load))
        assertSame(Res.string.gateway_cooldown_active_message_short, busy.loadErrorResource(Res.string.failed_to_load))
        assertSame(Res.string.failed_to_load, server.loadErrorResource(Res.string.failed_to_load))
        val noPermission = InstallFailedException(InstallFailureReason.PERMISSION, "Please enable 'Install unknown apps'")
        assertSame(Res.string.install_failed_permission, noPermission.loadErrorResource(Res.string.failed_to_load))
    }
}
