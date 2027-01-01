package zed.rainxch.core.data.scheduling

import zed.rainxch.core.data.network.GatewayNetworkRunner
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiagnosticHostSanitizationTest {
    @Test
    fun extract_host_requires_a_scheme_and_strips_userinfo_ports_queries_and_fragments() {
        assertEquals(
            "mirror.example",
            GatewayNetworkRunner.extractHost(
                "https://user:hunter2@mirror.example:8443/path?token=secret#frag",
                "fallback",
            ),
        )
        assertEquals("fallback", GatewayNetworkRunner.extractHost("mirror.example:8443", "fallback"))
        assertEquals("fallback", GatewayNetworkRunner.extractHost("mirror.example?x=1", "fallback"))
        assertEquals("fallback", GatewayNetworkRunner.extractHost("js:dynamic", "fallback"))
        assertEquals("fallback", GatewayNetworkRunner.extractHost("github", "fallback"))
        assertEquals("fallback", GatewayNetworkRunner.extractHost("", "fallback"))
    }

    @Test
    fun sanitize_diagnostic_host_keeps_bare_domains_and_source_keys() {
        assertEquals(
            "mirror.example",
            GatewayNetworkRunner.sanitizeDiagnosticHost(
                "https://user:hunter2@mirror.example:8443/path?token=secret#frag",
            ),
        )
        assertEquals("mirror.example", GatewayNetworkRunner.sanitizeDiagnosticHost("mirror.example:8443"))
        assertEquals("mirror.example", GatewayNetworkRunner.sanitizeDiagnosticHost("mirror.example?x=1"))
        assertEquals("mirror.example", GatewayNetworkRunner.sanitizeDiagnosticHost("user:pass@mirror.example:8443"))
        assertEquals("js:dynamic", GatewayNetworkRunner.sanitizeDiagnosticHost("js:dynamic"))
        assertEquals("js:123", GatewayNetworkRunner.sanitizeDiagnosticHost("js:123"))
        assertEquals("github", GatewayNetworkRunner.sanitizeDiagnosticHost("github"))
        assertEquals("", GatewayNetworkRunner.sanitizeDiagnosticHost("https:///path"))
    }

    @Test
    fun diagnostic_host_fields_are_sanitized_without_leaking_userinfo_or_query() {
        val reporter = RecordingDiagnosticReporter()

        NetworkGatewayDiagnostics.reportFallback(
            reporter = reporter,
            fallbackKind = "SanitizedHostTest",
            severity = DiagnosticSeverity.WARN,
            host = "https://user:hunter2@mirror.example:8443/path?token=secret",
        )

        val event = reporter.events.filterIsInstance<SchedulingFallbackEvent>().single()
        assertEquals("mirror.example", event.host)
        assertFalse(event.data.values.any { it.contains("hunter2") || it.contains("secret") })
        assertTrue(event.data["host"] == "mirror.example")
    }
}
