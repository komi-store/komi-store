package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals

class DesktopConnectivityJudgeTest {
    @Test
    fun loopback_only_interfaces_are_offline() =
        runBlocking {
            val judge =
                DesktopConnectivityJudge {
                    listOf(
                        snapshot(up = true, loopback = false, addresses = listOf(ipv4(127, 0, 0, 1))),
                        snapshot(up = true, loopback = false, addresses = listOf(ipv6Loopback())),
                        snapshot(up = true, loopback = true, addresses = listOf(ipv4(8, 8, 8, 8))),
                    )
                }

            assertEquals(ConnectivityJudge.Verdict.Offline, judge.judge())
        }

    @Test
    fun link_local_only_interfaces_are_offline() =
        runBlocking {
            val judge =
                DesktopConnectivityJudge {
                    listOf(
                        snapshot(up = true, loopback = false, addresses = listOf(ipv4(169, 254, 1, 1))),
                        snapshot(up = true, loopback = false, addresses = listOf(ipv6LinkLocal())),
                    )
                }

            assertEquals(ConnectivityJudge.Verdict.Offline, judge.judge())
        }

    @Test
    fun down_or_loopback_interfaces_do_not_make_the_desktop_online() =
        runBlocking {
            val judge =
                DesktopConnectivityJudge {
                    listOf(
                        snapshot(up = false, loopback = false, addresses = listOf(ipv4(8, 8, 8, 8))),
                        snapshot(up = true, loopback = true, addresses = listOf(ipv4(8, 8, 8, 8))),
                    )
                }

            assertEquals(ConnectivityJudge.Verdict.Offline, judge.judge())
        }

    @Test
    fun a_global_address_or_global_plus_link_local_is_online() =
        runBlocking {
            val globalOnly =
                DesktopConnectivityJudge {
                    listOf(snapshot(up = true, loopback = false, addresses = listOf(ipv4(8, 8, 8, 8))))
                }
            val mixed =
                DesktopConnectivityJudge {
                    listOf(
                        snapshot(
                            up = true,
                            loopback = false,
                            addresses = listOf(ipv6LinkLocal(), ipv4(1, 1, 1, 1)),
                        ),
                    )
                }

            assertEquals(ConnectivityJudge.Verdict.Online, globalOnly.judge())
            assertEquals(ConnectivityJudge.Verdict.Online, mixed.judge())
        }

    @Test
    fun no_interfaces_is_offline_and_interface_query_failure_keeps_the_neutral_verdict() =
        runBlocking {
            val empty = DesktopConnectivityJudge { emptyList() }
            val failing = DesktopConnectivityJudge { throw IOException("interface query failed") }

            assertEquals(ConnectivityJudge.Verdict.Offline, empty.judge())
            assertEquals(ConnectivityJudge.Verdict.Online, failing.judge())
        }

    private fun snapshot(
        up: Boolean,
        loopback: Boolean,
        addresses: List<InetAddress>,
    ) = DesktopInterfaceSnapshot(isUp = up, isLoopback = loopback, addresses = addresses)

    private fun ipv4(vararg bytes: Int): InetAddress = InetAddress.getByAddress(bytes.map { it.toByte() }.toByteArray())

    private fun ipv6Loopback(): InetAddress = InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1))

    private fun ipv6LinkLocal(): InetAddress =
        InetAddress.getByAddress(
            byteArrayOf(0xfe.toByte(), 0x80.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1),
        )
}
