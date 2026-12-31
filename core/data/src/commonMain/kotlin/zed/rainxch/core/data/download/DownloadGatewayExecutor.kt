package zed.rainxch.core.data.download

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import zed.rainxch.core.data.network.GatewayNetworkRunner
import zed.rainxch.core.data.scheduling.AdapterSignal
import zed.rainxch.core.data.scheduling.NetworkAttemptContext
import zed.rainxch.core.data.scheduling.NetworkEgress
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import zed.rainxch.core.domain.model.installation.DownloadProgress
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.scheduling.FailureCode
import java.io.File
import java.io.IOException
import java.io.OutputStream

// Executes resumable downloads through NetworkGateway BulkTransfer leases with explicit
// redirect-hop isolation, immediate lease release on stream close, a stall watchdog,
// and pre-lease zombie file-key locking.
@Suppress("TooManyFunctions", "TooGenericExceptionCaught", "LongParameterList", "ReturnCount", "LargeClass")
class DownloadGatewayExecutor(
    private val gateway: NetworkGateway? = null,
    private val fileKeyLock: DownloadFileKeyLock = DownloadFileKeyLock(),
    private val stallWatchdog: DownloadStallWatchdog? = null,
    private val digestVerifier: DigestVerifier,
    private val activeTransferTracker: ActiveTransferTracker = NoOpActiveTransferTracker,
    private val delayFn: suspend (Long) -> Unit = { durationMs -> delay(durationMs) },
    private val storagePreflight: DownloadStoragePreflight = NoOpDownloadStoragePreflight,
    private val atomicFileFinalizer: AtomicFileFinalizer = AtomicFileFinalizer(),
    private val openOutputStream: (File, Boolean) -> OutputStream = ::openLocalFileOutput,
    private val diagnosticReporter: DiagnosticReporter = NoOpDiagnosticReporter,
) {
    suspend fun executeDownload(
        request: DownloadTransferRequest,
        isCancelled: () -> Boolean,
        registerCall: (DownloadHttpCall) -> Unit,
        callFactory: suspend (DownloadHttpRequest) -> DownloadHttpCall,
        emit: suspend (DownloadProgress) -> Unit,
        evictConnections: () -> Unit = {},
    ) {
        val fileKey = "${request.targetDir.absolutePath}|${request.safeName}"
        val queued = queuedProgress(request, bytesOnDisk = 0L)
        var waited = false
        fileKeyLock.withFileKeyLock(
            fileKey = fileKey,
            operationId = request.downloadId,
            onWait = {
                waited = true
                request.onQueued(queued)
            },
        ) {
            if (waited) emit(queued.copy(isQueued = false))
            runRetryLoop(
                request = request,
                isCancelled = isCancelled,
                registerCall = registerCall,
                callFactory = callFactory,
                emit = emit,
                evictConnections = evictConnections,
            )
        }
    }

    private suspend fun runRetryLoop(
        request: DownloadTransferRequest,
        isCancelled: () -> Boolean,
        registerCall: (DownloadHttpCall) -> Unit,
        callFactory: suspend (DownloadHttpRequest) -> DownloadHttpCall,
        emit: suspend (DownloadProgress) -> Unit,
        evictConnections: () -> Unit,
    ) {
        val state = RetryBudgetState()
        while (true) {
            currentCoroutineContext().ensureActive()
            ensureNotCancelled(isCancelled)
            val attemptError =
                executeSingleAttempt(request, state, isCancelled, registerCall, callFactory, emit)
                    ?: return
            handleRetryOutcome(request, attemptError, state, isCancelled, evictConnections)
        }
    }

    @Suppress("LongParameterList")
    private suspend fun executeSingleAttempt(
        request: DownloadTransferRequest,
        state: RetryBudgetState,
        isCancelled: () -> Boolean,
        registerCall: (DownloadHttpCall) -> Unit,
        callFactory: suspend (DownloadHttpRequest) -> DownloadHttpCall,
        emit: suspend (DownloadProgress) -> Unit,
    ): Exception? =
        try {
            executeAttempt(request, state, isCancelled, registerCall, callFactory, emit)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e
        }

    private suspend fun handleRetryOutcome(
        request: DownloadTransferRequest,
        error: Exception,
        state: RetryBudgetState,
        isCancelled: () -> Boolean,
        evictConnections: () -> Unit,
    ) {
        // Strictly runs after executeSingleHop's finally has closed response so idle sockets are evicted.
        val kind = DownloadDiagnostics.classifyFailure(error, state.lastHttpStatus)
        if (error !is PartialAborted && DownloadDiagnostics.shouldEvictConnections(kind)) {
            evictConnections()
        }
        val fatal: Exception? =
            when (error) {
                is ExemptReconnectSignal -> {
                    null
                }

                is PartialRestart -> {
                    if (state.restartsMade >= MAX_RESTARTS) {
                        IOException("The bytes on disk could not be resumed for ${request.safeName}")
                    } else {
                        state.restartsMade++
                        null
                    }
                }

                is PartialAborted -> {
                    throw (error.cause as? Exception ?: error)
                }

                is AssetSourceGoneException, is DownloadFailureException -> {
                    error
                }

                is DownloadHttpStatusException if PartialDisposal.shouldDiscardPartial(error.statusCode, explicitDiscard = false) -> {
                    error
                }

                is LocalIoFailure -> {
                    if (recoverFromLocalFailure(request, state, error)) {
                        return
                    }
                    val targetDir = request.targetDir
                    val active = request.directoryFallback?.isInternalFallbackActive()
                    DownloadDiagnostics.reportLocalDirectoryUnavailable(diagnosticReporter, request.downloadId, targetDir, error, active)
                    DownloadDiagnostics.localDirectoryFailure(targetDir, error)
                }

                else -> {
                    scheduleControlledRetry(request, error, state, isCancelled)
                }
            }
        if (fatal != null) {
            emitTerminalFailureDiagnostics(request, state, fatal)
            throw fatal
        }
    }

    private fun emitTerminalFailureDiagnostics(
        request: DownloadTransferRequest,
        state: RetryBudgetState,
        fatal: Throwable,
    ) {
        val lastHost = state.lastHopHost.ifBlank { GatewayNetworkRunner.extractHost(request.initialUrl, UNKNOWN_HOST) }
        val snapshot =
            DownloadAttemptSnapshot(
                lastHost = lastHost,
                resumeFrom = state.lastResumeFrom,
                bytesReceived = state.bytesReceivedInAttempt,
                httpStatus = DownloadDiagnostics.extractHttpStatus(fatal, state.lastHttpStatus),
            )
        val sink = request.attemptSink
        if (sink != null) {
            sink.onAttemptFailed(snapshot, fatal)
        } else {
            DownloadDiagnostics.reportTransferFailed(
                reporter = diagnosticReporter,
                downloadId = request.downloadId,
                routeContext = DownloadDiagnostics.defaultRouteContext(request.initialUrl, request.isMirrorAttempt),
                snapshot = snapshot,
                error = fatal,
            )
        }
    }

    private suspend fun scheduleControlledRetry(
        request: DownloadTransferRequest,
        error: Exception,
        state: RetryBudgetState,
        isCancelled: () -> Boolean,
    ): Exception? {
        currentCoroutineContext().ensureActive()
        val maxAttempts = if (request.hasNextRoute && !state.movedForwardInAttempt) 1 else MAX_CONTROLLED_ATTEMPTS
        if (isCancelled() || state.errorAttempts + 1 >= maxAttempts) {
            Logger.e(error) { "Download failed after ${state.errorAttempts + 1} controlled attempt(s)" }
            return error
        }
        state.errorAttempts++
        Logger.w(error) { "Download attempt ${state.errorAttempts} failed; retrying in ${RETRY_BACKOFF_MS}ms" }
        delayFn(RETRY_BACKOFF_MS)
        return null
    }

    @Suppress("ReturnCount")
    private suspend fun executeAttempt(
        request: DownloadTransferRequest,
        state: RetryBudgetState,
        isCancelled: () -> Boolean,
        registerCall: (DownloadHttpCall) -> Unit,
        callFactory: suspend (DownloadHttpRequest) -> DownloadHttpCall,
        emit: suspend (DownloadProgress) -> Unit,
    ) {
        val targetDir = DownloadDiagnostics.resolveAttemptTargetDir(request, diagnosticReporter)
        val files = DownloadTransferSupport.resolveTargetFiles(request, targetDir)
        val stored = DownloadTransferSupport.readIdentity(files.metaFile)
        val resumeFrom = DownloadTransferSupport.preparePartialForAttempt(files, stored, request.identity)
        state.lastResumeFrom = resumeFrom
        state.bytesReceivedInAttempt = 0L
        state.movedForwardInAttempt = false
        state.lastHttpStatus = null
        state.lastHopHost = GatewayNetworkRunner.extractHost(request.initialUrl, UNKNOWN_HOST)
        if (DownloadTransferSupport.tryReuseCompletedFile(files, request.identity, digestVerifier, emit)) return

        val declaredSize = request.identity?.size ?: -1L
        if (declaredSize > 0L) {
            storagePreflight.ensureSpaceForDownload(
                targetDir = files.partFile.parentFile ?: targetDir,
                expectedTotalBytes = declaredSize,
                reusablePartBytes = resumeFrom,
                downloadId = request.downloadId,
            )
        }

        val bodyResult =
            executeRedirectChain(
                request = request,
                files = files,
                stored = stored,
                resumeFrom = resumeFrom,
                state = state,
                isCancelled = isCancelled,
                registerCall = registerCall,
                callFactory = callFactory,
                emit = emit,
            )

        // Gateway lease is already released before final verification and atomic rename.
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
        val total = bodyResult.totalBytes
        if (total != null && total > 0L && finalLength != total) {
            throw IOException("Incomplete download: got $finalLength of $total bytes")
        }

        atomicFileFinalizer.finalizePart(files.partFile, files.destination, files.metaFile, request.downloadId)
        val finalPercent =
            total?.takeIf { it > 0L }?.let { ((finalLength * PERCENT_SCALE) / it).toInt() } ?: FULL_PERCENT
        emit(DownloadProgress(finalLength, total, finalPercent))
    }

    @Suppress("LongParameterList")
    private suspend fun executeRedirectChain(
        request: DownloadTransferRequest,
        files: TransferFiles,
        stored: PartialIdentity?,
        resumeFrom: Long,
        state: RetryBudgetState,
        isCancelled: () -> Boolean,
        registerCall: (DownloadHttpCall) -> Unit,
        callFactory: suspend (DownloadHttpRequest) -> DownloadHttpCall,
        emit: suspend (DownloadProgress) -> Unit,
    ): StreamOutcome {
        var currentUrl = request.initialUrl
        var currentHost = GatewayNetworkRunner.extractHost(currentUrl, UNKNOWN_HOST)
        var includeAuth = true
        var redirectsFollowed = 0

        while (true) {
            currentCoroutineContext().ensureActive()
            ensureNotCancelled(isCancelled)
            state.lastHopHost = currentHost

            val hop =
                HopSpec(
                    url = currentUrl,
                    host = currentHost,
                    includeAuth = includeAuth,
                    resumeFrom = resumeFrom,
                    redirectIndex = redirectsFollowed,
                    isMirrorHop = !request.bypassMirror && redirectsFollowed == 0 && request.isMirrorAttempt,
                )
            when (
                val outcome =
                    executeSingleHop(
                        request = request,
                        hop = hop,
                        files = files,
                        stored = stored,
                        state = state,
                        isCancelled = isCancelled,
                        registerCall = registerCall,
                        callFactory = callFactory,
                        emit = emit,
                    )
            ) {
                is HopOutcome.Completed -> {
                    return outcome.streamOutcome
                }

                is HopOutcome.Redirect -> {
                    if (redirectsFollowed >= MAX_REDIRECTS) {
                        throw IOException("Too many redirects (>$MAX_REDIRECTS) for ${request.safeName}")
                    }
                    val nextUrl = DownloadTransferSupport.resolveRedirectUrl(currentUrl, outcome.location)
                    val nextHost = GatewayNetworkRunner.extractHost(nextUrl, UNKNOWN_HOST)
                    // Strictly strip Authorization whenever a redirect crosses to another host.
                    if (!nextHost.equals(currentHost, ignoreCase = true)) {
                        includeAuth = false
                    }
                    currentUrl = nextUrl
                    currentHost = nextHost
                    redirectsFollowed++
                }
            }
        }
    }

    @Suppress(
        "LongParameterList",
        "LongMethod",
        "CyclomaticComplexMethod",
        "TooGenericExceptionCaught",
        "ThrowsCount",
    )
    private suspend fun executeSingleHop(
        request: DownloadTransferRequest,
        hop: HopSpec,
        files: TransferFiles,
        stored: PartialIdentity?,
        state: RetryBudgetState,
        isCancelled: () -> Boolean,
        registerCall: (DownloadHttpCall) -> Unit,
        callFactory: suspend (DownloadHttpRequest) -> DownloadHttpCall,
        emit: suspend (DownloadProgress) -> Unit,
    ): HopOutcome {
        val egress = DownloadHopPolicy.buildEgress(gateway, hop)
        val context = DownloadHopPolicy.buildAttemptContext(request, hop)
        val activeGateway = gateway
        val queued = queuedProgress(request, hop.resumeFrom)
        var waited = false
        var granted = false
        var activeCall: DownloadHttpCall? = null
        var activeWatchdog: DownloadStallWatchdog.Session? = null

        suspend fun performHop(): Pair<AdapterSignal, HopOutcome> {
            val httpRequest =
                DownloadHttpRequest(
                    url = hop.url,
                    host = hop.host,
                    rangeHeader = RangeRequest.headerValue(hop.resumeFrom),
                    includeAuth = hop.includeAuth,
                    forceCloseConnection = request.forceCloseConnection || state.errorAttempts > 0,
                )
            val call = callFactory(httpRequest)
            activeCall = call
            registerCall(call)
            if (isCancelled()) call.cancel()
            val ttfbTimeoutMs =
                if (request.hasNextRoute) DownloadStallWatchdog.DEFAULT_INTERMEDIATE_TTFB_TIMEOUT_MS else null
            val watchdogSession =
                stallWatchdog?.startSession(
                    watchMirror = !request.bypassMirror,
                    ttfbTimeoutMs = ttfbTimeoutMs,
                    onCancelCall = call::cancel,
                )
            activeWatchdog = watchdogSession
            var hopFinished = false
            return coroutineScope {
                val cancelWatcher =
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            awaitCancellation()
                        } finally {
                            if (!hopFinished) call.cancel()
                        }
                    }
                try {
                    val response = call.execute()
                    try {
                        handleHttpResponse(
                            request = request,
                            hop = hop,
                            response = response,
                            files = files,
                            stored = stored,
                            state = state,
                            watchdogSession = watchdogSession,
                            emit = emit,
                        )
                    } finally {
                        response.close()
                    }
                } finally {
                    if (!currentCoroutineContext().isActive) call.cancel()
                    hopFinished = true
                    cancelWatcher.cancel()
                    watchdogSession?.stop()
                }
            }
        }

        try {
            if (isCancelled()) throw PartialAborted(IOException("Download cancelled"))
            if (activeGateway == null) {
                return performHop().second
            }
            val outcome =
                activeGateway.withLease(
                    egress = egress,
                    context = context,
                    onWait = {
                        waited = true
                        request.onQueued(queued)
                    },
                    onGranted = { granted = true },
                ) {
                    if (isCancelled()) throw PartialAborted(IOException("Download cancelled"))
                    if (waited) emit(queued.copy(isQueued = false))
                    performHop()
                }
            return when (outcome) {
                is NetworkGateway.LeaseOutcome.Refused -> {
                    throw DownloadHopPolicy.refusedAdmissionError(outcome.admission)
                }

                is NetworkGateway.LeaseOutcome.Executed -> {
                    val result = outcome.value
                    activeGateway.reportSignal(egress = egress, signal = result.first, context = context)
                    result.second
                }
            }
        } catch (e: CancellationException) {
            activeWatchdog?.stop()
            if (granted) {
                withContext(NonCancellable) {
                    activeGateway?.reportSignal(
                        egress = egress,
                        signal = AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.CleanCancelled),
                        context = context,
                    )
                }
            }
            throw e
        } catch (e: PartialAborted) {
            activeWatchdog?.stop()
            if (granted) {
                withContext(NonCancellable) {
                    activeGateway?.reportSignal(
                        egress = egress,
                        signal = AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.CleanCancelled),
                        context = context,
                    )
                }
            }
            throw e
        } catch (e: HopClassifiedFailure) {
            activeWatchdog?.stop()
            activeGateway?.reportSignal(egress = egress, signal = e.signal, context = context)
            throw e.error
        } catch (e: LocalIoFailure) {
            activeWatchdog?.stop()
            throw e
        } catch (e: Exception) {
            activeWatchdog?.stop()
            if (!currentCoroutineContext().isActive) {
                if (granted) {
                    withContext(NonCancellable) {
                        activeGateway?.reportSignal(
                            egress = egress,
                            signal = AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.CleanCancelled),
                            context = context,
                        )
                    }
                }
                currentCoroutineContext().ensureActive()
            }
            throw resolveHopException(e, activeWatchdog?.interruptReason(), activeCall?.isCanceled() == true, egress, context, state)
        }
    }

    @Suppress("LongParameterList")
    private suspend fun resolveHopException(
        error: Exception,
        watchdogReason: StallInterruptReason?,
        callCanceled: Boolean,
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        state: RetryBudgetState,
    ): Exception {
        if (error is HopClassifiedFailure) {
            gateway?.reportSignal(egress = egress, signal = error.signal, context = context)
            return error.error
        }
        return classifyAndReportException(error, watchdogReason, callCanceled, egress, context, state)
    }

    @Suppress("LongParameterList", "ReturnCount")
    private suspend fun handleHttpResponse(
        request: DownloadTransferRequest,
        hop: HopSpec,
        response: DownloadHttpResponse,
        files: TransferFiles,
        stored: PartialIdentity?,
        state: RetryBudgetState,
        watchdogSession: DownloadStallWatchdog.Session?,
        emit: suspend (DownloadProgress) -> Unit,
    ): Pair<AdapterSignal, HopOutcome> {
        val code = response.statusCode
        state.lastHttpStatus = code
        if (code in REDIRECT_CODES) {
            val location = DownloadHopPolicy.requireRedirectLocation(response, code)
            return AdapterSignal.Ok to HopOutcome.Redirect(location)
        }
        val header =
            DownloadHopPolicy.validateDownloadHeaders(
                response = response,
                hop = hop,
                files = files,
                stored = stored,
                expectedSize = request.identity?.size,
            )
        state.lastHttpStatus = null
        val append = header.decision == RangeDecision.APPEND
        val reusableBytes = if (append) hop.resumeFrom else 0L
        val total = header.totalBytes
        if (total != null && total > 0L) {
            runSpacePreflightInHop(request, files, total, reusableBytes)
        }

        val identitySnapshot =
            request.identity?.let {
                PartialIdentity(
                    assetId = it.assetId,
                    digest = it.digest,
                    size = if (it.size > 0L) it.size else (total ?: hop.resumeFrom),
                )
            } ?: PartialIdentity(assetId = 0L, digest = null, size = total ?: hop.resumeFrom)
        if (!append) files.partFile.delete()
        val base = if (append) hop.resumeFrom else 0L
        val written =
            DownloadTransferSupport.streamBodyToPart(
                downloadId = request.downloadId,
                response = response,
                files = files,
                append = append,
                base = base,
                total = total,
                identitySnapshot = identitySnapshot,
                watchdogSession = watchdogSession,
                activeTransferTracker = activeTransferTracker,
                emit = emit,
                openOutput = openOutputStream,
                onLocalOpenFailure = { targetFiles, error ->
                    switchToInternalOnOpenFailure(request, targetFiles, error)
                },
                onChunkWritten = { bytesRead ->
                    state.bytesReceivedInAttempt += bytesRead
                    state.onPositionReached(base + state.bytesReceivedInAttempt)
                },
            )
        if (DownloadTransferSupport.isIncompleteDownload(written, total)) {
            throw HopClassifiedFailure(
                state.transferFailureSignal("incomplete_download"),
                IOException("Incomplete download: got $written of $total bytes"),
            )
        }
        return AdapterSignal.Ok to HopOutcome.Completed(StreamOutcome(totalBytes = total))
    }

    private suspend fun runSpacePreflightInHop(
        request: DownloadTransferRequest,
        files: TransferFiles,
        totalBytes: Long,
        reusableBytes: Long,
    ) {
        try {
            storagePreflight.ensureSpaceForDownload(
                targetDir = files.partFile.parentFile ?: request.targetDir,
                expectedTotalBytes = totalBytes,
                reusablePartBytes = reusableBytes,
                downloadId = request.downloadId,
            )
        } catch (e: DownloadFailureException) {
            // Local storage exhaustion must never poison remote host connectivity health.
            throw HopClassifiedFailure(
                AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.CleanCancelled),
                e,
            )
        }
    }

    @Suppress("LongParameterList", "ReturnCount")
    private suspend fun classifyAndReportException(
        error: Exception,
        watchdogReason: StallInterruptReason?,
        callCanceled: Boolean,
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        state: RetryBudgetState,
    ): Exception {
        // Always inspect watchdog interrupt reason first so exempt reconnects and config switches
        // are never misreported as HardFail when OkHttp throws IOException on call.cancel().
        if (watchdogReason != null) {
            return classifyWatchdogInterrupt(watchdogReason, error, egress, context, state)
        }
        if (callCanceled) {
            currentCoroutineContext().ensureActive()
            gateway?.reportSignal(
                egress = egress,
                signal = AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.CleanCancelled),
                context = context,
            )
            return PartialAborted(error)
        }
        val reason = error::class.simpleName.orEmpty().ifEmpty { "downloadIoError" }
        gateway?.reportSignal(
            egress = egress,
            signal = state.transferFailureSignal(reason),
            context = context,
        )
        return error
    }

    private suspend fun classifyWatchdogInterrupt(
        reason: StallInterruptReason,
        error: Exception,
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        state: RetryBudgetState,
    ): Exception =
        when (reason) {
            StallInterruptReason.ProxyOrMirrorChanged -> {
                gateway?.reportSignal(
                    egress = egress,
                    signal = AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.CleanCancelled),
                    context = context,
                )
                if (state.configReconnects < MAX_CONFIG_RECONNECTS) {
                    state.configReconnects++
                    ExemptReconnectSignal()
                } else {
                    DownloadFailureException(
                        failureCode = FailureCode.NetworkUnreachable,
                        message = "Download interrupted repeatedly by proxy or mirror changes",
                        cause = error,
                    )
                }
            }

            StallInterruptReason.NetworkGenerationReconnect -> {
                if (state.exemptNetworkReconnects < DownloadStallWatchdog.MAX_EXEMPT_NETWORK_RECONNECTS) {
                    state.exemptNetworkReconnects++
                    gateway?.reportSignal(
                        egress = egress,
                        signal = AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.CleanCancelled),
                        context = context,
                    )
                    ExemptReconnectSignal()
                } else {
                    gateway?.reportSignal(
                        egress = egress,
                        signal =
                            AdapterSignal.HardFail(
                                "download_network_reconnect_exhausted",
                                isConnectivityError = true,
                            ),
                        context = context,
                    )
                    DownloadFailureException(
                        failureCode = FailureCode.NetworkUnreachable,
                        message = "Network changed repeatedly during download",
                        cause = error,
                    )
                }
            }

            StallInterruptReason.StallTimeout -> {
                gateway?.reportSignal(
                    egress = egress,
                    signal = state.transferFailureSignal(REASON_STALL_TIMEOUT),
                    context = context,
                )
                IOException("Download stalled", error)
            }
        }

    private fun queuedProgress(
        request: DownloadTransferRequest,
        bytesOnDisk: Long,
    ): DownloadProgress = DownloadProgress(bytesOnDisk, request.identity?.size?.takeIf { it > 0L }, percent = null, isQueued = true)

    private fun ensureNotCancelled(isCancelled: () -> Boolean) {
        if (isCancelled()) throw PartialAborted(IOException("Download cancelled"))
    }

    private fun switchToInternalOnOpenFailure(
        request: DownloadTransferRequest,
        files: TransferFiles,
        error: LocalIoFailure,
    ): Boolean {
        val fallback = request.directoryFallback ?: return false
        if (!request.isDefaultTargetDir || fallback.isInternalFallbackActive()) return false
        val fromDir = files.partFile.parentFile ?: request.targetDir
        val internal = fallback.internalDirectory()
        if (fromDir.absolutePath == internal.absolutePath) return false
        fallback.activateInternalFallback()
        DownloadDiagnostics.reportExternalDirectoryFallback(
            diagnosticReporter,
            request.downloadId,
            fromDir,
            internal,
            "stream_open_failed",
            error,
        )
        if (!DownloadDirectorySupport.ensureWritableDirectory(internal)) return false
        files.retarget(internal, request.safeName)
        return true
    }

    private fun recoverFromLocalFailure(
        request: DownloadTransferRequest,
        state: RetryBudgetState,
        error: LocalIoFailure,
    ): Boolean {
        val fallback = request.directoryFallback ?: return false
        if (!request.isDefaultTargetDir || state.localDirFallbacks >= 1 || fallback.isInternalFallbackActive()) return false
        val internal = fallback.internalDirectory()
        fallback.activateInternalFallback()
        DownloadDiagnostics.reportExternalDirectoryFallback(
            diagnosticReporter,
            request.downloadId,
            request.targetDir,
            internal,
            "local_io_failure",
            error,
        )
        state.localDirFallbacks++
        return true
    }

    companion object {
        const val MAX_REDIRECTS = 3
        const val REASON_STALL_TIMEOUT = "download_stall_timeout"
        const val MAX_CONTROLLED_ATTEMPTS = 2
        const val RETRY_BACKOFF_MS = 1_000L

        private const val MAX_RESTARTS = 2
        private const val MAX_CONFIG_RECONNECTS = 5
        private const val PERCENT_SCALE = 100L
        private const val FULL_PERCENT = 100
        private const val UNKNOWN_HOST = "unknown"
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
    }
}
