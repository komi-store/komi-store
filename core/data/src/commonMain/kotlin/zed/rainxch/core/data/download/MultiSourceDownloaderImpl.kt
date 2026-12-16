package zed.rainxch.core.data.download

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import zed.rainxch.core.data.network.MirrorRewriter
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.domain.model.installation.DownloadProgress
import zed.rainxch.core.domain.model.mirror.TrafficKind
import zed.rainxch.core.domain.network.AssetIdentity
import zed.rainxch.core.domain.network.Downloader
import zed.rainxch.core.domain.system.MultiSourceDownloader

@OptIn(ExperimentalCoroutinesApi::class)
class MultiSourceDownloaderImpl(
    private val downloader: Downloader,
) : MultiSourceDownloader {
    override fun download(
        githubUrl: String,
        suggestedFileName: String?,
        identity: AssetIdentity?,
    ): Flow<DownloadProgress> =
        download(
            githubUrl = githubUrl,
            suggestedFileName = suggestedFileName,
            identity = identity,
            targetDirSnapshot = null,
        )

    override fun download(
        githubUrl: String,
        suggestedFileName: String?,
        identity: AssetIdentity?,
        targetDirSnapshot: String?,
    ): Flow<DownloadProgress> {
        val active = ProxyManager.currentMirror()
        val mirrorUrl =
            if (active != null && TrafficKind.RELEASE_ASSET in active.trafficKinds) {
                MirrorRewriter.applyTemplate(active.template, githubUrl)
            } else {
                null
            }
        return if (mirrorUrl == null) {
            invokeDownloader(githubUrl, suggestedFileName, false, identity, targetDirSnapshot)
        } else {
            mirrorFirstWithFallback(mirrorUrl, githubUrl, suggestedFileName, identity, targetDirSnapshot)
        }
    }

    private fun invokeDownloader(
        url: String,
        suggestedFileName: String?,
        bypassMirror: Boolean,
        identity: AssetIdentity?,
        targetDirSnapshot: String?,
    ): Flow<DownloadProgress> =
        if (targetDirSnapshot == null) {
            downloader.download(url, suggestedFileName, bypassMirror = bypassMirror, identity = identity)
        } else {
            downloader.download(url, suggestedFileName, bypassMirror, identity, targetDirSnapshot)
        }

    private fun mirrorFirstWithFallback(
        mirrorUrl: String,
        directUrl: String,
        suggestedFileName: String?,
        identity: AssetIdentity?,
        targetDirSnapshot: String?,
    ): Flow<DownloadProgress> =
        channelFlow {
            try {
                invokeDownloader(mirrorUrl, suggestedFileName, false, identity, targetDirSnapshot)
                    .collect { send(it) }
                return@channelFlow
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Logger.w(t) { "Mirror download failed, falling back to direct." }
            }
            invokeDownloader(directUrl, suggestedFileName, true, identity, targetDirSnapshot)
                .collect { send(it) }
        }.flowOn(Dispatchers.IO)
}
