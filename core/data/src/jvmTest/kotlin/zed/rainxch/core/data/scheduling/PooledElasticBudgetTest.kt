package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.runBlocking
import zed.rainxch.core.domain.scheduling.TaskDemand
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class PooledElasticBudgetTest {
    private fun pooledGateway(): DefaultNetworkGateway {
        val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
        val credentials = CredentialGenerationTracker(FakeTokenStore(), FakeHostTokenRepository())
        return DefaultNetworkGateway(
            cooldownSource = DefaultEgressCooldownSource(FakeRateLimitRepository(), credentials, clock),
            monotonicClock = clock,
            initialConfig =
                NetworkGatewayConfig(
                    globalMaxConcurrent = 12,
                    hostMaxConcurrent = 3,
                    credentialGroupMaxConcurrent = 12,
                    trafficClassMaxConcurrent = 12,
                    sourceMaxConcurrent = 12,
                    requestsPerWindow = 500,
                    poolBudgets =
                        mapOf(
                            DataPoolKind.InteractiveUi to PoolBudget(minGuaranteed = 3, maxTotal = 8),
                            DataPoolKind.BatchScan to PoolBudget(minGuaranteed = 2, maxTotal = 9),
                            DataPoolKind.MediaProbe to PoolBudget(minGuaranteed = 1, maxTotal = 6),
                            DataPoolKind.BulkTransfer to PoolBudget(minGuaranteed = 1, maxTotal = 3),
                        ),
                ),
        )
    }

    @Test
    fun test_c_interactive_ui_gets_zero_wait_grant_when_other_pools_saturate_shared_region_and_host() =
        runBlocking {
            val gateway = pooledGateway()
            val held = mutableListOf<NetworkGateway.Lease>()

            // Warm shared host into Normal state so its effectiveHostCap = 3 (reserving 1 slot for UI).
            val sharedHost = "api.github.com"
            repeat(ChannelGate.CLEAN_SUCCESSES_FOR_NORMAL) {
                gateway.reportSignal(egress(sharedHost, NetworkTrafficClass.BatchScan, "warm"), AdapterSignal.Ok)
            }
            held += grant(gateway, sharedHost, NetworkTrafficClass.BatchScan, TaskDemand.NormalProgress, "batch-1")
            held += grant(gateway, sharedHost, NetworkTrafficClass.BatchScan, TaskDemand.NormalProgress, "batch-2")

            // Third non-UI request on the same shared host must be blocked by the 1-slot same-host UI floor.
            val blockedSameHostNonUi =
                gateway.admit(
                    egress(sharedHost, NetworkTrafficClass.BatchScan, "batch-3"),
                    ctx("batch-3", TaskDemand.NormalProgress),
                )
            val hostWait = assertIs<NetworkGateway.Admission.WaitSignal>(blockedSameHostNonUi)
            assertEquals("host:$sharedHost", hostWait.bucketId)

            // Saturate remaining 7 non-UI slots across distinct hosts (total non-UI = 9 = 12 - uiFloor(3)).
            held += grant(gateway, "media-1.test", NetworkTrafficClass.MediaProbe, TaskDemand.NormalProgress, "media-1")
            held += grant(gateway, "bulk-1.test", NetworkTrafficClass.BulkTransfer, TaskDemand.NormalProgress, "bulk-1")
            repeat(5) { i ->
                held +=
                    grant(
                        gateway,
                        "shared-bg-$i.test",
                        NetworkTrafficClass.BatchScan,
                        TaskDemand.NormalProgress,
                        "bg-shared-$i",
                    )
            }

            // Additional non-UI request must now wait because SharedElasticRegion is exhausted and UI floor is protected.
            val blockedBg =
                gateway.admit(
                    egress("extra-bg.test", NetworkTrafficClass.BatchScan, "bg-extra"),
                    ctx("bg-extra", TaskDemand.NormalProgress),
                )
            assertIs<NetworkGateway.Admission.WaitSignal>(blockedBg)

            // InteractiveUi must get immediate 0-wait Grant for all 3 minGuaranteed slots, including the shared host.
            val uiSameHost =
                grant(gateway, sharedHost, NetworkTrafficClass.InteractiveUi, TaskDemand.ForegroundNeeded, "ui-1")
            val uiOther1 =
                grant(gateway, "ui-host-1.test", NetworkTrafficClass.InteractiveUi, TaskDemand.ForegroundNeeded, "ui-2")
            val uiOther2 =
                grant(gateway, "ui-host-2.test", NetworkTrafficClass.InteractiveUi, TaskDemand.ForegroundNeeded, "ui-3")

            (held + listOf(uiSameHost, uiOther1, uiOther2)).forEach { gateway.release(it) }
        }

    @Test
    fun test_c_other_pools_consume_full_shared_region_when_ui_is_idle() =
        runBlocking {
            val gateway = pooledGateway()
            val leases = mutableListOf<NetworkGateway.Lease>()

            // UI is idle (0 active). BatchScan (floor 2) + MediaProbe (floor 1) + BulkTransfer (floor 1) + Shared (5) = 9 slots.
            repeat(9) { i ->
                val traffic =
                    when (i) {
                        0 -> NetworkTrafficClass.MediaProbe
                        1 -> NetworkTrafficClass.BulkTransfer
                        else -> NetworkTrafficClass.BatchScan
                    }
                leases += grant(gateway, "idle-ui-host-$i.test", traffic, TaskDemand.NormalProgress, "slot-$i")
            }
            assertEquals(9, leases.size)

            // 10th non-UI slot must stop to protect InteractiveUi minGuaranteed = 3.
            val tenth =
                gateway.admit(
                    egress("idle-ui-host-9.test", NetworkTrafficClass.BatchScan, "slot-9"),
                    ctx("slot-9", TaskDemand.NormalProgress),
                )
            assertIs<NetworkGateway.Admission.WaitSignal>(tenth)

            leases.forEach { gateway.release(it) }
        }

    @Test
    fun test_c_ui_burst_borrows_from_shared_region_and_releases_shared_slots_first() =
        runBlocking {
            val gateway = pooledGateway()

            // UI bursts to 5 concurrent requests (minGuaranteed = 3 + 2 borrowed from SharedElasticRegion).
            val uiLeases =
                (1..5).map { i ->
                    grant(gateway, "ui-burst-$i.test", NetworkTrafficClass.InteractiveUi, TaskDemand.ForegroundNeeded, "ui-burst-$i")
                }

            // Fill remaining non-UI floors (4) + remaining shared capacity (5 - 2 = 3) = 7 non-UI slots.
            val bgLeases = mutableListOf<NetworkGateway.Lease>()
            bgLeases += grant(gateway, "m1.test", NetworkTrafficClass.MediaProbe, TaskDemand.NormalProgress, "m1")
            bgLeases += grant(gateway, "b1.test", NetworkTrafficClass.BulkTransfer, TaskDemand.NormalProgress, "b1")
            repeat(5) { i ->
                bgLeases += grant(gateway, "s$i.test", NetworkTrafficClass.BatchScan, TaskDemand.NormalProgress, "s$i")
            }

            // Shared region is now full (2 from UI + 3 from BatchScan = 5). Next BatchScan must wait.
            val blockedBeforeRelease =
                gateway.admit(
                    egress("s-wait.test", NetworkTrafficClass.BatchScan, "s-wait"),
                    ctx("s-wait", TaskDemand.NormalProgress),
                )
            assertIs<NetworkGateway.Admission.WaitSignal>(blockedBeforeRelease)

            // Releasing 1 UI lease must return a SharedElasticRegion slot first (UI goes 5 -> 4, still above floor 3),
            // immediately allowing a waiting BatchScan to borrow that freed shared slot.
            gateway.release(uiLeases[0])
            val borrowedByBg =
                grant(gateway, "s-reclaimed.test", NetworkTrafficClass.BatchScan, TaskDemand.NormalProgress, "s-reclaimed")

            // Releasing remaining 2 UI leases drops UI from 4 -> 3 (returns last shared slot) and 3 -> 2 (protected floor).
            gateway.release(uiLeases[1])
            val borrowedSecond =
                grant(gateway, "s-reclaimed-2.test", NetworkTrafficClass.BatchScan, TaskDemand.NormalProgress, "s-reclaimed-2")

            gateway.release(uiLeases[2])
            // Now UI active = 2 (< floor 3); that freed floor slot must stay reserved for UI, NOT given to BatchScan.
            val blockedAfterFloorRelease =
                gateway.admit(
                    egress("s-blocked-floor.test", NetworkTrafficClass.BatchScan, "s-blocked-floor"),
                    ctx("s-blocked-floor", TaskDemand.NormalProgress),
                )
            assertIs<NetworkGateway.Admission.WaitSignal>(blockedAfterFloorRelease)

            (uiLeases.drop(3) + bgLeases + listOf(borrowedByBg, borrowedSecond)).forEach { gateway.release(it) }
        }

    private suspend fun grant(
        gateway: DefaultNetworkGateway,
        host: String,
        trafficClass: NetworkTrafficClass,
        demand: TaskDemand,
        id: String,
    ): NetworkGateway.Lease {
        val admission = gateway.admit(egress(host, trafficClass, id), ctx(id, demand))
        return assertIs<NetworkGateway.Admission.Grant>(admission).lease
    }

    private fun egress(
        host: String,
        trafficClass: NetworkTrafficClass,
        sourceKey: String,
    ): NetworkEgress =
        NetworkEgress(
            host = host,
            credentialGroup = "cg:$host",
            trafficClass = trafficClass,
            source = NetworkSource.Browse,
            sourceKey = sourceKey,
        )

    private fun ctx(
        id: String,
        demand: TaskDemand,
    ): NetworkAttemptContext =
        NetworkAttemptContext(
            operationId = id,
            owner = "PooledElasticBudgetTest",
            demand = demand,
        )
}
