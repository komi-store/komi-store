package zed.rainxch.core.data.download

import co.touchlab.kermit.Logger
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import zed.rainxch.core.data.network.GatewayNetworkRunner
import zed.rainxch.core.data.network.GithubAssetAuth
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.data.network.isBackgroundRequestActive
import zed.rainxch.core.data.scheduling.AdapterSignal
import zed.rainxch.core.data.scheduling.NetworkAttemptContext
import zed.rainxch.core.data.scheduling.NetworkEgress
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkSource
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.domain.model.installation.DownloadProgress
import zed.rainxch.core.domain.network.AssetIdentity
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.RequestResidency
import zed.rainxch.core.domain.scheduling.TaskDemand
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

data class DownloadHttpRequest(
    val url: String,
    val host: String,
    val rangeHeader: String?,
    val includeAuth: Boolean,
    val forceCloseConnection: Boolean = false,
)

interface DownloadHttpResponse : AutoCloseable {
    val statusCode: Int
    val contentLength: Long

    fun header(name: String): String?

    fun openBodyStream(): InputStream
}

interface DownloadHttpCall {
    fun execute(): DownloadHttpResponse

    fun cancel()

    fun isCanceled(): Boolean
}

data class DownloadTransferRequest(
    val downloadId: String,
    val initialUrl: String,
    val safeName: String,
    val targetDir: File,
    val bypassMirror: Boolean,
    val identity: AssetIdentity?,
    val isMirrorAttempt: Boolean = false,
    val isDefaultTargetDir: Boolean = false,
    val directoryFallback: DownloadDirectoryFallback? = null,
    val forceCloseConnection: Boolean = false,
    val attemptSink: DownloadAttemptSink? = null,
    val hasNextRoute: Boolean = false,
    val onQueued: (DownloadProgress) -> Unit = {},
)

internal interface RoutedAssetDownloader {
    @Suppress("LongParameterList")
    fun downloadRouted(
        url: String,
        suggestedFileName: String? = null,
        bypassMirror: Boolean = false,
        identity: AssetIdentity? = null,
        targetDirSnapshot: String? = null,
        isMirrorAttempt: Boolean = false,
        forceCloseConnection: Boolean = false,
        attemptSink: DownloadAttemptSink? = null,
        hasNextRoute: Boolean = false,
    ): Flow<DownloadProgress>
}

interface ActiveTransferTracker {
    fun onStreamOpened(
        downloadId: String,
        flushAction: () -> Unit,
    )

    fun onStreamClosed(downloadId: String)
}

object NoOpActiveTransferTracker : ActiveTransferTracker {
    override fun onStreamOpened(
        downloadId: String,
        flushAction: () -> Unit,
    ) = Unit

    override fun onStreamClosed(downloadId: String) = Unit
}

internal data class TransferFiles(
    var destination: File,
    var partFile: File,
    var metaFile: File,
) {
    fun retarget(
        dir: File,
        safeName: String,
    ) {
        destination = File(dir, safeName)
        partFile = File(dir, PartialNaming.part(safeName))
        metaFile = File(dir, PartialNaming.meta(safeName))
    }
}

internal class HopClassifiedFailure(
    val signal: AdapterSignal,
    val error: Exception,
) : Exception(error)

internal data class HopSpec(
    val url: String,
    val host: String,
    val includeAuth: Boolean,
    val resumeFrom: Long,
    val redirectIndex: Int,
    val isMirrorHop: Boolean,
)

internal data class ValidatedHeaders(
    val decision: RangeDecision,
    val totalBytes: Long?,
)

internal data class StreamOutcome(
    val totalBytes: Long?,
)

internal sealed interface HopOutcome {
    data class Completed(
        val streamOutcome: StreamOutcome,
    ) : HopOutcome

    data class Redirect(
        val location: String,
    ) : HopOutcome
}

internal class RetryBudgetState {
    var errorAttempts: Int = 0
    var restartsMade: Int = 0
    var exemptNetworkReconnects: Int = 0
    var configReconnects: Int = 0
    var localDirFallbacks: Int = 0
    var lastHopHost: String = ""
    var lastResumeFrom: Long = 0L
    var bytesReceivedInAttempt: Long = 0L
    var movedForwardInAttempt: Boolean = false
    var lastHttpStatus: Int? = null
    private var furthestPosition: Long = 0L

    // Only bytes past the furthest point count: a server that starts over every time still runs out of attempts.
    fun onChunkWritten(
        base: Long,
        bytes: Int,
    ) {
        bytesReceivedInAttempt += bytes
        val position = base + bytesReceivedInAttempt
        if (position <= furthestPosition) return
        furthestPosition = position
        movedForwardInAttempt = true
        errorAttempts = 0
        exemptNetworkReconnects = 0
        configReconnects = 0
    }

    // A host that delivered new bytes is alive, so a drop in the middle does not count towards its suspension.
    fun transferFailureSignal(reason: String): AdapterSignal =
        if (movedForwardInAttempt) {
            AdapterSignal.SoftGlitch(reason)
        } else {
            AdapterSignal.HardFail(reason, isConnectivityError = true)
        }
}

internal class PartialRestart : Exception()

internal class ExemptReconnectSignal : Exception()

internal class PartialAborted(
    cause: Throwable,
) : Exception(cause)

// Local disk/permission failures must never be attributed to remote host connectivity.
internal class LocalIoFailure(
    message: String,
    cause: Throwable,
) : IOException(message, cause)

internal fun openLocalFileOutput(
    file: File,
    append: Boolean,
): OutputStream =
    try {
        FileOutputStream(file, append)
    } catch (e: IOException) {
        throw LocalIoFailure("Cannot open ${file.name} for writing", e)
    }

private class LocalGuardedOutputStream(
    private val delegate: OutputStream,
) : OutputStream() {
    override fun write(b: Int) {
        guard { delegate.write(b) }
    }

    override fun write(
        b: ByteArray,
        off: Int,
        len: Int,
    ) {
        guard { delegate.write(b, off, len) }
    }

    override fun flush() {
        guard { delegate.flush() }
    }

    override fun close() {
        guard { delegate.close() }
    }

    private inline fun guard(block: () -> Unit) {
        try {
            block()
        } catch (e: LocalIoFailure) {
            throw e
        } catch (e: IOException) {
            throw LocalIoFailure("Local download write failed", e)
        }
    }
}

@Suppress("TooGenericExceptionCaught", "TooManyFunctions")
internal object DownloadTransferSupport {
    private const val BUFFER_SIZE = 64 * 1024
    private const val PERCENT_SCALE = 100L
    private const val FULL_PERCENT = 100
    private const val HTTP_PARTIAL_CONTENT = 206
    private const val HTTP_UNAUTHORIZED = 401
    private const val HTTP_FORBIDDEN = 403
    private const val HTTP_TOO_MANY_REQUESTS = 429
    private const val HTTP_SERVER_MIN = 500
    private const val HTTP_SERVER_MAX = 599

    fun resolveTargetFiles(
        request: DownloadTransferRequest,
        targetDir: File = request.targetDir,
    ): TransferFiles =
        TransferFiles(
            destination = File(targetDir, request.safeName),
            partFile = File(targetDir, PartialNaming.part(request.safeName)),
            metaFile = File(targetDir, PartialNaming.meta(request.safeName)),
        )

    fun deletePartialFiles(files: TransferFiles) {
        files.partFile.delete()
        files.metaFile.delete()
    }

    fun preparePartialForAttempt(
        files: TransferFiles,
        stored: PartialIdentity?,
        identity: AssetIdentity?,
    ): Long {
        DownloadDirectorySupport.ensureWritableDirectoryOrThrow(
            DownloadDirectorySupport.requireParentDirectory(files.partFile),
        )
        val reusable =
            PartialOwnership.decideReuse(
                partExists = files.partFile.exists(),
                partLength = if (files.partFile.exists()) files.partFile.length() else 0L,
                meta = stored,
                incoming = identity,
            ) == PartialReuse.REUSE
        if (!reusable) {
            deletePartialFiles(files)
            if (files.partFile.exists()) {
                val truncated =
                    try {
                        FileOutputStream(files.partFile, false).close()
                        files.partFile.length() == 0L
                    } catch (e: IOException) {
                        throw LocalIoFailure(
                            "Cannot truncate partial ${files.partFile.name}",
                            e,
                        )
                    }
                if (!truncated) {
                    throw IOException(
                        "Cannot discard a partial that failed its ownership check: ${files.partFile.absolutePath}",
                    )
                }
            }
        }
        return if (files.partFile.exists()) files.partFile.length() else 0L
    }

    suspend fun tryReuseCompletedFile(
        files: TransferFiles,
        identity: AssetIdentity?,
        digestVerifier: DigestVerifier,
        emit: suspend (DownloadProgress) -> Unit,
    ): Boolean {
        val expectedDigest =
            FinishedFileReuse.digestToVerify(
                destinationExists = files.destination.exists(),
                destinationLength = files.destination.length(),
                expectedDigest = identity?.digest,
                expectedSize = identity?.size ?: -1L,
            )
        val reused =
            expectedDigest != null &&
                digestVerifier.verify(files.destination.absolutePath, expectedDigest) == null
        if (reused) {
            deletePartialFiles(files)
            val length = files.destination.length()
            Logger.d { "Reusing completed file: ${files.destination.absolutePath} ($length bytes)" }
            emit(DownloadProgress(length, length, FULL_PERCENT))
        }
        return reused
    }

    @Suppress("ThrowsCount")
    fun requireFinishedPart(
        files: TransferFiles,
        targetDir: File,
        total: Long?,
        releaseSize: Long?,
    ): Long {
        val parentDir = files.partFile.parentFile ?: targetDir
        if (!files.partFile.exists() || !DownloadDirectorySupport.ensureWritableDirectory(parentDir)) {
            throw LocalIoFailure(
                "Download target directory disappeared during transfer: ${parentDir.absolutePath}",
                IOException("Part file missing or directory unwritable: ${files.partFile.absolutePath}"),
            )
        }
        val finalLength = files.partFile.length()
        if (finalLength <= 0L) {
            error("Download produced empty file: ${files.partFile.absolutePath}")
        }
        if (total != null && total > 0L && finalLength != total) {
            throw IOException("Incomplete download: got $finalLength of $total bytes")
        }
        DownloadHopPolicy.otherFileError(finalLength, releaseSize)?.let { error ->
            deletePartialFiles(files)
            throw error
        }
        return finalLength
    }

    fun isAppendSizeMismatch(
        decision: RangeDecision,
        resumeFrom: Long,
        stored: PartialIdentity?,
        total: Long?,
    ): Boolean =
        decision == RangeDecision.APPEND &&
            resumeFrom > 0L &&
            (stored?.size ?: 0L).let { storedSize -> storedSize > 0L && total != null && storedSize != total }

    fun isIncompleteDownload(
        written: Long,
        total: Long?,
    ): Boolean = written <= 0L || (total != null && total > 0L && written != total)

    fun classifyUnexpectedStatus(
        code: Int,
        isMirrorHop: Boolean,
        files: TransferFiles,
    ): HopClassifiedFailure =
        when {
            PartialDisposal.shouldDiscardPartial(code, explicitDiscard = false) && isMirrorHop -> {
                HopClassifiedFailure(
                    AdapterSignal.SoftGlitch("mirrorAssetMiss"),
                    DownloadHttpStatusException(code, "Mirror HTTP $code"),
                )
            }

            PartialDisposal.shouldDiscardPartial(code, explicitDiscard = false) -> {
                deletePartialFiles(files)
                HopClassifiedFailure(
                    AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.AssetLinkExpired),
                    AssetSourceGoneException(code),
                )
            }

            code == HTTP_UNAUTHORIZED -> {
                HopClassifiedFailure(
                    AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.Unauthorized),
                    DownloadFailureException(FailureCode.AuthRequired, message = "HTTP $code"),
                )
            }

            code == HTTP_FORBIDDEN -> {
                HopClassifiedFailure(
                    AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.Forbidden),
                    DownloadFailureException(FailureCode.AuthRequired, message = "HTTP $code"),
                )
            }

            code in HTTP_SERVER_MIN..HTTP_SERVER_MAX -> {
                HopClassifiedFailure(
                    AdapterSignal.HardFail("http$code", isConnectivityError = false),
                    DownloadHttpStatusException(code, "Unexpected code $code"),
                )
            }

            else -> {
                HopClassifiedFailure(
                    AdapterSignal.SoftGlitch("http$code"),
                    DownloadHttpStatusException(code, "Unexpected code $code"),
                )
            }
        }

    @Suppress("LongParameterList", "LongMethod", "NestedBlockDepth", "InstanceOfCheckForException")
    suspend fun streamBodyToPart(
        downloadId: String,
        response: DownloadHttpResponse,
        files: TransferFiles,
        append: Boolean,
        base: Long,
        total: Long?,
        identitySnapshot: PartialIdentity,
        watchdogSession: DownloadStallWatchdog.Session?,
        activeTransferTracker: ActiveTransferTracker,
        emit: suspend (DownloadProgress) -> Unit,
        openOutput: (File, Boolean) -> OutputStream = ::openLocalFileOutput,
        onLocalOpenFailure: ((TransferFiles, LocalIoFailure) -> Boolean)? = null,
        onChunkWritten: ((Int) -> Unit)? = null,
    ): Long {
        val flushLock = Any()
        var downloaded = base
        val rawOutput: OutputStream =
            run {
                while (true) {
                    var opened: OutputStream? = null
                    try {
                        DownloadDirectorySupport.ensureWritableDirectoryOrThrow(
                            DownloadDirectorySupport.requireParentDirectory(files.partFile),
                        )
                        opened = openOutput(files.partFile, append)
                        writeIdentity(files.metaFile, identitySnapshot.copy(offset = base))
                        return@run opened
                    } catch (e: IOException) {
                        val _ = runCatching { opened?.close() }
                        val local =
                            if (e is LocalIoFailure) {
                                e
                            } else {
                                LocalIoFailure("Cannot open ${files.partFile.name} for writing", e)
                            }
                        if (base == 0L && onLocalOpenFailure?.invoke(files, local) == true) {
                            continue
                        }
                        throw local
                    }
                }
                @Suppress("UNREACHABLE_CODE")
                error("unreachable")
            }
        val output = BufferedOutputStream(LocalGuardedOutputStream(rawOutput), BUFFER_SIZE)
        val input =
            try {
                response.openBodyStream()
            } catch (e: Throwable) {
                val _ = runCatching { output.close() }
                throw e
            }
        input.use { stream ->
            output.use { buffered ->
                activeTransferTracker.onStreamOpened(downloadId) {
                    synchronized(flushLock) {
                        buffered.flush()
                        writeIdentity(files.metaFile, identitySnapshot.copy(offset = downloaded))
                    }
                }
                try {
                    downloaded =
                        copyLoop(
                            input = stream,
                            output = buffered,
                            flushLock = flushLock,
                            base = base,
                            total = total,
                            watchdogSession = watchdogSession,
                            emit = emit,
                            onChunkWritten = onChunkWritten,
                        )
                    synchronized(flushLock) { buffered.flush() }
                } finally {
                    activeTransferTracker.onStreamClosed(downloadId)
                }
            }
        }
        return downloaded
    }

    @Suppress("LongParameterList")
    private suspend fun copyLoop(
        input: InputStream,
        output: BufferedOutputStream,
        flushLock: Any,
        base: Long,
        total: Long?,
        watchdogSession: DownloadStallWatchdog.Session?,
        emit: suspend (DownloadProgress) -> Unit,
        onChunkWritten: ((Int) -> Unit)? = null,
    ): Long {
        val buffer = ByteArray(BUFFER_SIZE)
        val throttle = ProgressThrottle()
        var downloaded = base
        var bytesRead: Int
        while (input.read(buffer).also { bytesRead = it } != -1) {
            watchdogSession?.onBytesReceived(bytesRead)
            synchronized(flushLock) {
                output.write(buffer, 0, bytesRead)
                downloaded += bytesRead
            }
            onChunkWritten?.invoke(bytesRead)
            val percent = total?.takeIf { it > 0L }?.let { ((downloaded * PERCENT_SCALE) / it).toInt() }
            val progress = DownloadProgress(downloaded, total, percent)
            if (throttle.shouldEmit(progress)) emit(progress)
        }
        return downloaded
    }

    fun resolveTotalBytes(
        response: DownloadHttpResponse,
        resumeFrom: Long,
        contentRange: ContentRange?,
    ): Long? {
        val declared = contentRange?.total
        if (declared != null && declared > 0L) return declared
        val contentLength = response.contentLength
        return when {
            contentLength <= 0L -> null
            response.statusCode == HTTP_PARTIAL_CONTENT -> resumeFrom + contentLength
            else -> contentLength
        }
    }

    fun isRateLimited(response: DownloadHttpResponse): Boolean {
        val code = response.statusCode
        val remaining = response.header("X-RateLimit-Remaining")?.toIntOrNull()
        val retryAfter = response.header("Retry-After")
        return code == HTTP_TOO_MANY_REQUESTS ||
            (code == HTTP_FORBIDDEN && (remaining == 0 || retryAfter != null))
    }

    fun resolveRedirectUrl(
        baseUrl: String,
        location: String,
    ): String = URI(baseUrl).resolve(location).toString()

    fun readIdentity(metaFile: File): PartialIdentity? =
        try {
            if (metaFile.exists()) PartialIdentity.parse(metaFile.readText()) else null
        } catch (e: Exception) {
            Logger.w(e) { "Unreadable sidecar ${metaFile.name}; treating the partial as unattributable" }
            null
        }

    fun writeIdentity(
        metaFile: File,
        identity: PartialIdentity,
    ) {
        try {
            DownloadDirectorySupport.ensureWritableDirectoryOrThrow(
                DownloadDirectorySupport.requireParentDirectory(metaFile),
            )
            metaFile.writeText(identity.serialize())
        } catch (e: LocalIoFailure) {
            Logger.w(e) { "Failed to persist sidecar ${metaFile.name}" }
            throw e
        } catch (e: IOException) {
            Logger.w(e) { "Failed to persist sidecar ${metaFile.name}" }
            throw LocalIoFailure("Failed to persist sidecar ${metaFile.name}", e)
        }
    }

    fun moveAtomicDefault(
        source: File,
        target: File,
    ) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

internal object DownloadHopPolicy {
    private const val HTTP_OK = 200

    // Another size means another file: the error page of a mirror, or a file the developer replaced.
    fun otherFileError(
        size: Long?,
        releaseSize: Long?,
    ): AssetSourceGoneException? {
        val expected = releaseSize?.takeIf { it > 0L && it != size } ?: return null
        return size?.let { AssetSourceGoneException(HTTP_OK, "Got a file of $it bytes, the release lists $expected") }
    }

    fun requireRedirectLocation(
        response: DownloadHttpResponse,
        code: Int,
    ): String =
        response.header("Location")?.takeIf { it.isNotBlank() }
            ?: throw HopClassifiedFailure(
                AdapterSignal.HardFail("redirectMissingLocation", isConnectivityError = false),
                IOException("Redirect $code missing Location header"),
            )

    fun validateDownloadHeaders(
        response: DownloadHttpResponse,
        hop: HopSpec,
        files: TransferFiles,
        stored: PartialIdentity?,
        expectedSize: Long? = null,
    ): ValidatedHeaders {
        val resolvedExpected = expectedSize?.takeIf { it > 0L } ?: stored?.size?.takeIf { it > 0L }
        val failure = checkHeaderFailure(response, hop, files, stored, resolvedExpected)
        if (failure != null) throw failure
        val contentRange = ContentRange.parse(response.header("Content-Range"), resolvedExpected)
        val decision = RangeRequest.decide(response.statusCode, hop.resumeFrom, contentRange)
        val total = DownloadTransferSupport.resolveTotalBytes(response, hop.resumeFrom, contentRange)
        if (response.statusCode == HTTP_OK) {
            otherFileError(total, expectedSize)?.let { error ->
                throw HopClassifiedFailure(AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.AssetLinkExpired), error)
            }
        }
        return ValidatedHeaders(decision = decision, totalBytes = total)
    }

    @Suppress("ReturnCount")
    private fun checkHeaderFailure(
        response: DownloadHttpResponse,
        hop: HopSpec,
        files: TransferFiles,
        stored: PartialIdentity?,
        expectedSize: Long?,
    ): HopClassifiedFailure? {
        if (DownloadTransferSupport.isRateLimited(response)) {
            val signal =
                AdapterSignal.RateLimited(
                    retryAfterHeader = response.header("Retry-After"),
                    resetEpochSeconds = response.header("X-RateLimit-Reset")?.toLongOrNull(),
                    httpDateHeader = response.header("Date"),
                )
            return HopClassifiedFailure(
                signal,
                DownloadFailureException(FailureCode.CooldownActive, message = "HTTP ${response.statusCode} from ${hop.host}"),
            )
        }
        val contentRange = ContentRange.parse(response.header("Content-Range"), expectedSize)
        val decision = RangeRequest.decide(response.statusCode, hop.resumeFrom, contentRange)
        if (decision == RangeDecision.RESTART) {
            DownloadTransferSupport.deletePartialFiles(files)
            return HopClassifiedFailure(AdapterSignal.SoftGlitch("rangeRestart"), PartialRestart())
        }
        if (decision == RangeDecision.UNEXPECTED) {
            return DownloadTransferSupport.classifyUnexpectedStatus(response.statusCode, hop.isMirrorHop, files)
        }
        val total = DownloadTransferSupport.resolveTotalBytes(response, hop.resumeFrom, contentRange)
        if (DownloadTransferSupport.isAppendSizeMismatch(decision, hop.resumeFrom, stored, total)) {
            DownloadTransferSupport.deletePartialFiles(files)
            return HopClassifiedFailure(AdapterSignal.SoftGlitch("rangeSizeMismatch"), PartialRestart())
        }
        return null
    }

    fun refusedAdmissionError(admission: NetworkGateway.Admission): DownloadFailureException =
        when (admission) {
            is NetworkGateway.Admission.FailFast -> DownloadFailureException(admission.code, message = admission.reason)
            is NetworkGateway.Admission.SwitchHop -> DownloadFailureException(admission.code, message = admission.reason)
            is NetworkGateway.Admission.DeferUntil -> DownloadFailureException(FailureCode.CooldownActive, message = admission.reason)
            is NetworkGateway.Admission.WaitSignal -> DownloadFailureException(FailureCode.ResourceStuck, message = admission.reason)
            is NetworkGateway.Admission.Grant -> DownloadFailureException(FailureCode.ResourceStuck, message = "grantWithoutLease")
        }

    suspend fun buildAttemptContext(
        request: DownloadTransferRequest,
        hop: HopSpec,
    ): NetworkAttemptContext {
        val isBackground = currentCoroutineContext().isBackgroundRequestActive()
        val demand = if (isBackground) TaskDemand.SpareCapacityOnly else TaskDemand.NormalProgress
        return NetworkAttemptContext(
            operationId = "dl:${request.downloadId}",
            owner = if (isBackground) "auto-update" else "download",
            attemptId = "hop-${hop.redirectIndex}-${hop.host}",
            demand = demand,
            userInitiated = !isBackground,
            hasNextHop = hop.isMirrorHop,
            residency = RequestResidency.BackgroundResident,
        )
    }

    suspend fun buildEgress(
        gateway: NetworkGateway?,
        hop: HopSpec,
    ): NetworkEgress {
        val isBackground = currentCoroutineContext().isBackgroundRequestActive()
        val credentialGroup =
            if (hop.includeAuth && GithubAssetAuth.isGithubHost(hop.url)) {
                gateway?.githubCredentialGroup() ?: "download:${hop.host}"
            } else {
                "download:${hop.host}"
            }
        return NetworkEgress(
            host = hop.host,
            credentialGroup = credentialGroup,
            trafficClass = NetworkTrafficClass.BulkTransfer,
            source = if (isBackground) NetworkSource.UpdateCheck else NetworkSource.Details,
            sourceKey = hop.host,
        )
    }
}
