package zed.rainxch.repopages.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.CreationExtras
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jetbrains.compose.resources.getString
import zed.rainxch.core.domain.model.account.SessionSnapshot
import zed.rainxch.core.domain.model.account.UserProfile
import zed.rainxch.core.domain.model.error.ActionNotAllowedException
import zed.rainxch.core.domain.repository.UserSessionRepository
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.GatewayAccessDeniedException
import zed.rainxch.core.domain.scheduling.GatewayAccessNotice
import zed.rainxch.core.domain.scheduling.UserRetry
import zed.rainxch.core.domain.scheduling.WriteSubmissionRunner
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.error_action_not_allowed
import zed.rainxch.githubstore.core.presentation.res.repo_pages_new_issue_failed
import zed.rainxch.repopages.domain.model.IssueComment
import zed.rainxch.repopages.domain.model.IssueState
import zed.rainxch.repopages.domain.model.IssuesPage
import zed.rainxch.repopages.domain.model.PullRequestState
import zed.rainxch.repopages.domain.model.RepoIssue
import zed.rainxch.repopages.domain.model.RepoIssueDetail
import zed.rainxch.repopages.domain.model.RepoPullRequest
import zed.rainxch.repopages.domain.model.SecurityOverview
import zed.rainxch.repopages.domain.repository.RepoPagesRepository
import zed.rainxch.repopages.presentation.issues.IssuesAction
import zed.rainxch.repopages.presentation.issues.IssuesEvent
import zed.rainxch.repopages.presentation.issues.IssuesViewModel
import zed.rainxch.repopages.presentation.pulls.PullsAction
import zed.rainxch.repopages.presentation.pulls.PullsViewModel
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Suppress("LongMethod")
class RepoPagesReplaceCancelTest {
    private open class StubRepoPagesRepository(
        private val onGetIssues: suspend (IssueState, Int) -> Result<IssuesPage> = { _, _ ->
            Result.success(IssuesPage(emptyList(), hasMore = false))
        },
        private val onGetPulls: suspend (IssueState, Int) -> Result<List<RepoPullRequest>> = { _, _ ->
            Result.success(emptyList())
        },
        private val onCreateIssue: suspend (String, String) -> Result<Int> = { _, _ ->
            Result.failure(UnsupportedOperationException())
        },
    ) : RepoPagesRepository {
        override suspend fun getIssues(
            owner: String,
            repo: String,
            state: IssueState,
            page: Int,
        ): Result<IssuesPage> = onGetIssues(state, page)

        override suspend fun getIssueDetail(
            owner: String,
            repo: String,
            number: Int,
        ): Result<RepoIssueDetail> = Result.failure(UnsupportedOperationException())

        override suspend fun getSecurityOverview(
            owner: String,
            repo: String,
        ): Result<SecurityOverview> = Result.failure(UnsupportedOperationException())

        override suspend fun addIssueComment(
            owner: String,
            repo: String,
            number: Int,
            body: String,
        ): Result<IssueComment> = Result.failure(UnsupportedOperationException())

        override suspend fun createIssue(
            owner: String,
            repo: String,
            title: String,
            body: String,
        ): Result<Int> = onCreateIssue(title, body)

        override suspend fun reactToIssue(
            owner: String,
            repo: String,
            number: Int,
        ): Result<Boolean> = Result.failure(UnsupportedOperationException())

        override suspend fun reactToComment(
            owner: String,
            repo: String,
            commentId: Long,
        ): Result<Boolean> = Result.failure(UnsupportedOperationException())

        override suspend fun getPullRequests(
            owner: String,
            repo: String,
            state: IssueState,
            page: Int,
        ): Result<List<RepoPullRequest>> = onGetPulls(state, page)
    }

    private object LoggedOutSession : UserSessionRepository {
        override fun isUserLoggedIn(): Flow<Boolean> = MutableStateFlow(false)

        override fun getUser(): Flow<UserProfile?> = MutableStateFlow(null)

        override suspend fun isCurrentlyUserLoggedIn(): Boolean = false

        override val lastKnownSession: SessionSnapshot? = null

        override suspend fun primeSession() = Unit

        override fun clearLastKnownSession() = Unit

        override val sessionExpiredEvent = MutableSharedFlow<Unit>()

        override suspend fun notifySessionExpired(tokenKey: String?) = Unit

        override suspend fun notifyRequestSucceeded(tokenKey: String?) = Unit

        override suspend fun logout() = Unit
    }

    @Test
    fun issuesFilterSwitchCancelsPreviousInFlightRequest() =
        runBlocking {
            val openStarted = CompletableDeferred<Unit>()
            val openCancelled = CompletableDeferred<Boolean>()
            val closedCompleted = CompletableDeferred<Unit>()

            val repo =
                StubRepoPagesRepository(
                    onGetIssues = { state, _ ->
                        if (state == IssueState.OPEN) {
                            openStarted.complete(Unit)
                            try {
                                delay(60_000L)
                            } catch (e: CancellationException) {
                                openCancelled.complete(true)
                                throw e
                            }
                            Result.success(IssuesPage(emptyList(), hasMore = false))
                        } else {
                            closedCompleted.complete(Unit)
                            Result.success(
                                IssuesPage(
                                    issues =
                                        listOf(
                                            RepoIssue(
                                                issueId = 7,
                                                title = "Closed issue",
                                                state = IssueState.CLOSED,
                                                authorLogin = "alice",
                                                authorAvatarUrl = null,
                                                commentCount = 0,
                                                createdAt = "2026-01-01T00:00:00Z",
                                                labels = emptyList(),
                                            ),
                                        ),
                                    hasMore = false,
                                ),
                            )
                        }
                    },
                )

            val vm = IssuesViewModel("acme", "app", repo, LoggedOutSession)
            val store = attachToStore(vm)
            try {
                withTimeout(5_000L) { openStarted.await() }
                vm.onAction(IssuesAction.OnFilterChange(IssueState.CLOSED))

                assertTrue(withTimeout(5_000L) { openCancelled.await() })
                withTimeout(5_000L) { closedCompleted.await() }
                withTimeout(5_000L) {
                    while (vm.state.value.isLoading || vm.state.value.issues.size != 1) delay(10L)
                }
                assertEquals(IssueState.CLOSED, vm.state.value.filter)
                assertEquals(
                    7,
                    vm.state.value.issues
                        .single()
                        .issueId,
                )
            } finally {
                store.clear()
            }
        }

    @Test
    fun pullsFilterSwitchCancelsPreviousRequestAndPaginationBlocksReentry() =
        runBlocking {
            val openStarted = CompletableDeferred<Unit>()
            val openCancelled = CompletableDeferred<Boolean>()
            val page2Calls = AtomicInteger(0)
            val page2Entered = CompletableDeferred<Unit>()
            val releasePage2 = CompletableDeferred<Unit>()

            val repo =
                StubRepoPagesRepository(
                    onGetPulls = { state, page ->
                        when {
                            state == IssueState.OPEN -> {
                                openStarted.complete(Unit)
                                try {
                                    delay(60_000L)
                                } catch (e: CancellationException) {
                                    openCancelled.complete(true)
                                    throw e
                                }
                                Result.success(emptyList())
                            }

                            page == 1 -> {
                                Result.success(
                                    List(30) { idx ->
                                        RepoPullRequest(
                                            number = idx + 1,
                                            title = "PR ${idx + 1}",
                                            state = PullRequestState.MERGED,
                                            authorLogin = "bob",
                                            authorAvatarUrl = null,
                                            isDraft = false,
                                            commentCount = 0,
                                            createdAt = "2026-01-01T00:00:00Z",
                                            labels = emptyList(),
                                        )
                                    },
                                )
                            }

                            else -> {
                                page2Calls.incrementAndGet()
                                page2Entered.complete(Unit)
                                releasePage2.await()
                                Result.success(emptyList())
                            }
                        }
                    },
                )

            val vm = PullsViewModel("acme", "app", repo)
            val store = attachToStore(vm)
            try {
                withTimeout(5_000L) { openStarted.await() }
                vm.onAction(PullsAction.OnFilterChange(IssueState.CLOSED))
                assertTrue(withTimeout(5_000L) { openCancelled.await() })

                withTimeout(5_000L) {
                    while (vm.state.value.isLoading || vm.state.value.pulls.size != 30) delay(10L)
                }

                vm.onAction(PullsAction.OnLoadMore)
                withTimeout(5_000L) { page2Entered.await() }
                vm.onAction(PullsAction.OnLoadMore)
                vm.onAction(PullsAction.OnLoadMore)
                delay(30L)
                assertEquals(1, page2Calls.get(), "LoadMore must be single-flight while page 2 is active")

                releasePage2.complete(Unit)
                withTimeout(5_000L) {
                    while (vm.state.value.isLoadingMore) delay(10L)
                }
            } finally {
                store.clear()
            }
        }

    @Test
    fun submitNewIssueSurvivesSheetDismissWithZeroRetryAndPreservesDraftOnFailureOrTimeout() =
        runBlocking {
            val runnerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val runner = WriteSubmissionRunner(scope = runnerScope, timeoutMs = 5_000L)
            val createCalls = AtomicInteger(0)
            val firstEntered = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val firstFinished = CompletableDeferred<Boolean>()

            val repo =
                StubRepoPagesRepository(
                    onCreateIssue = { _, _ ->
                        when (createCalls.incrementAndGet()) {
                            1 -> {
                                firstEntered.complete(Unit)
                                releaseFirst.await()
                                firstFinished.complete(true)
                                Result.success(101)
                            }

                            2 -> {
                                Result.failure(IllegalStateException("network boom"))
                            }

                            else -> {
                                delay(5_000L)
                                Result.success(999)
                            }
                        }
                    },
                )

            val loggedInSession =
                object : UserSessionRepository {
                    override fun isUserLoggedIn(): Flow<Boolean> = MutableStateFlow(true)

                    override fun getUser(): Flow<UserProfile?> = MutableStateFlow(null)

                    override suspend fun isCurrentlyUserLoggedIn(): Boolean = true

                    override val lastKnownSession: SessionSnapshot? = null

                    override suspend fun primeSession() = Unit

                    override fun clearLastKnownSession() = Unit

                    override val sessionExpiredEvent = MutableSharedFlow<Unit>()

                    override suspend fun notifySessionExpired(tokenKey: String?) = Unit

                    override suspend fun notifyRequestSucceeded(tokenKey: String?) = Unit

                    override suspend fun logout() = Unit
                }

            val vm = IssuesViewModel("acme", "app", repo, loggedInSession, runner)
            val store = attachToStore(vm)
            try {
                vm.onAction(IssuesAction.OnOpenNewIssue)
                vm.onAction(IssuesAction.OnNewIssueTitleChange("Bug report"))
                vm.onAction(IssuesAction.OnNewIssueBodyChange("Steps to repro"))
                vm.onAction(IssuesAction.OnSubmitNewIssue)
                withTimeout(5_000L) { firstEntered.await() }

                vm.onAction(IssuesAction.OnDismissNewIssue)
                assertFalse(vm.state.value.showNewIssueSheet)
                releaseFirst.complete(Unit)
                assertTrue(withTimeout(5_000L) { firstFinished.await() })
                withTimeout(5_000L) {
                    while (vm.state.value.isCreatingIssue) delay(10L)
                }
                assertEquals(1, createCalls.get(), "In-flight issue submit must finish without retry on dismiss")

                vm.onAction(IssuesAction.OnOpenNewIssue)
                vm.onAction(IssuesAction.OnNewIssueTitleChange("Keep draft title"))
                vm.onAction(IssuesAction.OnNewIssueBodyChange("Keep draft body"))
                vm.onAction(IssuesAction.OnSubmitNewIssue)
                withTimeout(5_000L) {
                    while (createCalls.get() < 2 || vm.state.value.isCreatingIssue) delay(10L)
                }
                delay(40L)
                assertEquals(2, createCalls.get(), "Failed issue submit must not auto-retry")
                assertEquals("Keep draft title", vm.state.value.newIssueTitle)
                assertEquals("Keep draft body", vm.state.value.newIssueBody)

                val shortTimeoutRunner = WriteSubmissionRunner(scope = runnerScope, timeoutMs = 150L)
                val vmTimeout = IssuesViewModel("acme", "app", repo, loggedInSession, shortTimeoutRunner)
                val storeTimeout = attachToStore(vmTimeout)
                try {
                    vmTimeout.onAction(IssuesAction.OnOpenNewIssue)
                    vmTimeout.onAction(IssuesAction.OnNewIssueTitleChange("Keep draft title"))
                    vmTimeout.onAction(IssuesAction.OnNewIssueBodyChange("Keep draft body"))
                    vmTimeout.onAction(IssuesAction.OnSubmitNewIssue)
                    withTimeout(5_000L) {
                        while (createCalls.get() < 3 || vmTimeout.state.value.isCreatingIssue) delay(10L)
                    }
                    delay(40L)
                    assertEquals(3, createCalls.get(), "Timed-out issue submit must not auto-retry")
                    assertEquals("Keep draft title", vmTimeout.state.value.newIssueTitle)
                    assertEquals("Keep draft body", vmTimeout.state.value.newIssueBody)
                } finally {
                    storeTimeout.clear()
                }
            } finally {
                store.clear()
                runnerScope.cancel()
            }
        }

    @Test
    fun aFailedNewIssueNeverShowsTheExceptionText() =
        runBlocking<Unit> {
            val expected =
                mapOf(
                    ActionNotAllowedException() to Res.string.error_action_not_allowed,
                    IllegalStateException("stream was reset: CANCEL") to Res.string.repo_pages_new_issue_failed,
                )
            expected.forEach { (failure, text) ->
                val repo = StubRepoPagesRepository(onCreateIssue = { _, _ -> Result.failure(failure) })
                val vm = IssuesViewModel("acme", "app", repo, LoggedOutSession)
                val store = attachToStore(vm)
                try {
                    val event = async(start = CoroutineStart.UNDISPATCHED) { vm.events.first() }
                    vm.onAction(IssuesAction.OnNewIssueTitleChange("Bug report"))
                    vm.onAction(IssuesAction.OnSubmitNewIssue)

                    assertEquals(IssuesEvent.OnMessage(getString(text)), withTimeout(5_000L) { event.await() })
                } finally {
                    store.clear()
                }
            }
        }

    @Test
    fun aSignInWhileThePageIsHiddenLoadsTheIssuesOnceItIsBack() =
        runBlocking {
            val loggedIn = MutableStateFlow(false)
            val calls = AtomicInteger(0)
            val repo =
                StubRepoPagesRepository(
                    onGetIssues = { _, _ ->
                        calls.incrementAndGet()
                        if (loggedIn.value) Result.success(IssuesPage(emptyList(), hasMore = false)) else Result.failure(signInRefusal())
                    },
                )
            val vm = IssuesViewModel("acme", "app", repo, sessionOf(loggedIn))
            val store = attachToStore(vm)
            try {
                withTimeout(5_000L) {
                    while (!vm.state.value.isAuthRequired) delay(10L)
                }
                vm.onSceneLeft()
                loggedIn.value = true
                withTimeout(5_000L) {
                    while (!vm.state.value.isLoggedIn) delay(10L)
                }
                delay(40L)
                assertEquals(1, calls.get(), "a hidden page must not load")

                vm.onSceneEntered()
                withTimeout(5_000L) {
                    while (vm.state.value.isLoading || vm.state.value.errorMessage != null) delay(10L)
                }
                assertEquals(2, calls.get())
                assertFalse(vm.state.value.isAuthRequired)
            } finally {
                store.clear()
            }
        }

    @Test
    fun comingBackSignedOutKeepsTheSignInPage() =
        runBlocking {
            val calls = AtomicInteger(0)
            val repo =
                StubRepoPagesRepository(
                    onGetIssues = { _, _ ->
                        calls.incrementAndGet()
                        Result.failure(signInRefusal())
                    },
                )
            val vm = IssuesViewModel("acme", "app", repo, LoggedOutSession)
            val store = attachToStore(vm)
            try {
                withTimeout(5_000L) {
                    while (!vm.state.value.isAuthRequired) delay(10L)
                }
                vm.onSceneLeft()
                vm.onSceneEntered()
                delay(40L)
                assertEquals(1, calls.get())
                assertTrue(vm.state.value.isAuthRequired)
            } finally {
                store.clear()
            }
        }

    @Test
    fun retryMarksTheRequestsAsAskedForByTheUser() =
        runBlocking {
            val retries = CopyOnWriteArrayList<Boolean>()
            val repo =
                StubRepoPagesRepository(
                    onGetIssues = { _, _ ->
                        retries += currentCoroutineContext()[UserRetry] != null
                        Result.failure(IllegalStateException("no answer"))
                    },
                )
            val vm = IssuesViewModel("acme", "app", repo, LoggedOutSession)
            val store = attachToStore(vm)
            try {
                withTimeout(5_000L) {
                    while (vm.state.value.errorMessage == null) delay(10L)
                }
                vm.onAction(IssuesAction.OnRetry)
                withTimeout(5_000L) {
                    while (retries.size < 2) delay(10L)
                }
                assertEquals(listOf(false, true), retries.toList())
            } finally {
                store.clear()
            }
        }

    private fun signInRefusal(): Exception =
        GatewayAccessDeniedException(
            notice = GatewayAccessNotice.AuthRequired,
            failureCode = FailureCode.AuthRequired,
        )

    private fun sessionOf(loggedIn: Flow<Boolean>): UserSessionRepository =
        object : UserSessionRepository by LoggedOutSession {
            override fun isUserLoggedIn(): Flow<Boolean> = loggedIn
        }

    private fun attachToStore(vm: ViewModel): ViewModelStore {
        val store = ViewModelStore()
        val factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(
                    modelClass: KClass<T>,
                    extras: CreationExtras,
                ): T = vm as T
            }
        ViewModelProvider.create(store, factory)[vm::class]
        return store
    }
}
