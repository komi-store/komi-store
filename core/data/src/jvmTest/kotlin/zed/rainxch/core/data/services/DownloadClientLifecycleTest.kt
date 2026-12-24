package zed.rainxch.core.data.services

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import zed.rainxch.core.data.network.DesktopDigestVerifier
import zed.rainxch.core.domain.model.settings.ProxyConfig
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DownloadClientLifecycleTest {
    @Test
    fun system_proxy_reuses_one_client_for_the_whole_flow_and_closes_it() =
        runBlocking {
            val dir = Files.createTempDirectory("komi-dl-system-proxy").toFile()
            val clients = CopyOnWriteArrayList<OkHttpClient>()
            try {
                val downloader =
                    DesktopDownloader(
                        files = FakeFileLocations(dir),
                        tokenStore = FakeTokenStore(),
                        digestVerifier = DesktopDigestVerifier(),
                        proxyConfigProvider = { ProxyConfig.System },
                        downloadClientFactory = {
                            failingClient().also(clients::add)
                        },
                    )
                val _ =
                    runCatching {
                        downloader
                            .download(
                                url = "https://objects.githubusercontent.com/app.apk",
                                suggestedFileName = "app.apk",
                                bypassMirror = true,
                                identity = null,
                            ).collect {}
                    }

                assertEquals(1, clients.size, "System proxy must be reused across retries in the same flow")
                assertTrue(
                    clients
                        .single()
                        .dispatcher.executorService.isShutdown,
                    "the System client must be closed when the flow ends",
                )
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun replacing_a_cached_proxy_closes_the_previous_client() =
        runBlocking {
            val dir = Files.createTempDirectory("komi-dl-cached-proxy").toFile()
            val config = AtomicReference<ProxyConfig>(ProxyConfig.None)
            val clients = CopyOnWriteArrayList<OkHttpClient>()
            try {
                val downloader =
                    DesktopDownloader(
                        files = FakeFileLocations(dir),
                        tokenStore = FakeTokenStore(),
                        digestVerifier = DesktopDigestVerifier(),
                        proxyConfigProvider = { config.get() },
                        downloadClientFactory = {
                            failingClient().also(clients::add)
                        },
                    )

                val _ =
                    runCatching {
                        downloader
                            .download(
                                url = "https://objects.githubusercontent.com/app.apk",
                                suggestedFileName = "app.apk",
                                bypassMirror = true,
                                identity = null,
                            ).collect {}
                    }
                config.set(ProxyConfig.Http(host = "127.0.0.1", port = 8080))
                val _ =
                    runCatching {
                        downloader
                            .download(
                                url = "https://objects.githubusercontent.com/app.apk",
                                suggestedFileName = "app.apk",
                                bypassMirror = true,
                                identity = null,
                            ).collect {}
                    }

                assertEquals(2, clients.size)
                assertTrue(
                    clients[0].dispatcher.executorService.isShutdown,
                    "the previous proxy client must be closed after the replacement is swapped in",
                )
                assertFalse(
                    clients[1].dispatcher.executorService.isShutdown,
                    "the current client must remain usable for the next download",
                )
            } finally {
                dir.deleteRecursively()
            }
        }

    private fun failingClient(): OkHttpClient =
        OkHttpClient
            .Builder()
            .addInterceptor {
                throw IOException("test network failure")
            }.build()
}
