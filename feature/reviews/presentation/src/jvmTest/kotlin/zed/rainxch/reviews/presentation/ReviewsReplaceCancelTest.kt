package zed.rainxch.reviews.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.CreationExtras
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.domain.model.account.SessionSnapshot
import zed.rainxch.core.domain.model.account.UserProfile
import zed.rainxch.core.domain.model.reviews.ModerationDecision
import zed.rainxch.core.domain.model.reviews.ModerationPage
import zed.rainxch.core.domain.model.reviews.ModerationStatus
import zed.rainxch.core.domain.model.reviews.MyReviewState
import zed.rainxch.core.domain.model.reviews.RatingSummary
import zed.rainxch.core.domain.model.reviews.RepoRating
import zed.rainxch.core.domain.model.reviews.ReportReason
import zed.rainxch.core.domain.model.reviews.Review
import zed.rainxch.core.domain.model.reviews.ReviewAuthor
import zed.rainxch.core.domain.model.reviews.ReviewDraft
import zed.rainxch.core.domain.model.reviews.ReviewError
import zed.rainxch.core.domain.model.reviews.ReviewException
import zed.rainxch.core.domain.model.reviews.ReviewReply
import zed.rainxch.core.domain.model.reviews.ReviewSort
import zed.rainxch.core.domain.model.reviews.ReviewTarget
import zed.rainxch.core.domain.model.reviews.ReviewVote
import zed.rainxch.core.domain.model.reviews.ReviewsPage
import zed.rainxch.core.domain.repository.ReviewsRepository
import zed.rainxch.core.domain.repository.UserSessionRepository
import zed.rainxch.core.domain.scheduling.WriteSubmissionRunner
import zed.rainxch.reviews.presentation.moderation.ModerationAction
import zed.rainxch.reviews.presentation.moderation.ModerationViewModel
import java.util.concurrent.atomic.AtomicInteger
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@Suppress("LongMethod")
class ReviewsReplaceCancelTest {
    private class StubReviewsRepository(
        private val onGetReviews: suspend (ReviewSort, Int?, Int) -> Result<ReviewsPage> = { _, _, page ->
            Result.success(ReviewsPage(RatingSummary(null, 0, emptyMap()), emptyList(), page, hasMore = false))
        },
        private val onGetModeration: suspend (ModerationStatus, Int) -> Result<ModerationPage> = { _, page ->
            Result.success(ModerationPage(emptyList(), page, hasMore = false))
        },
        private val onGetMine: suspend () -> Result<MyReviewState> = {
            Result.success(
                MyReviewState(
                    review = null,
                    votes = emptyMap(),
                    canReview = false,
                    cannotReviewReason = null,
                    canReply = false,
                    isModerator = false,
                ),
            )
        },
        private val onSubmit: suspend (ReviewDraft) -> Result<Review> = {
            Result.failure(UnsupportedOperationException())
        },
        private val onReport: suspend (String, ReportReason, String?) -> Result<Unit> = { _, _, _ ->
            Result.success(Unit)
        },
        private val onReply: suspend (String, String) -> Result<ReviewReply> = { _, _ ->
            Result.failure(UnsupportedOperationException())
        },
    ) : ReviewsRepository {
        override val changes: Flow<ReviewTarget> = emptyFlow()

        override suspend fun getReviews(
            target: ReviewTarget,
            sort: ReviewSort,
            rating: Int?,
            page: Int,
        ): Result<ReviewsPage> = onGetReviews(sort, rating, page)

        override suspend fun getSummaries(targets: List<ReviewTarget>): Result<Map<ReviewTarget, RepoRating>> = Result.success(emptyMap())

        override suspend fun getMine(target: ReviewTarget): Result<MyReviewState> = onGetMine()

        override suspend fun submit(
            target: ReviewTarget,
            draft: ReviewDraft,
        ): Result<Review> = onSubmit(draft)

        override suspend fun deleteMine(target: ReviewTarget): Result<Unit> = Result.success(Unit)

        override suspend fun setVote(
            reviewId: String,
            vote: ReviewVote?,
        ): Result<Unit> = Result.success(Unit)

        override suspend fun report(
            reviewId: String,
            reason: ReportReason,
            note: String?,
        ): Result<Unit> = onReport(reviewId, reason, note)

        override suspend fun reply(
            reviewId: String,
            text: String,
        ): Result<ReviewReply> = onReply(reviewId, text)

        override suspend fun deleteReply(reviewId: String): Result<Unit> = Result.success(Unit)

        override suspend fun getModerationQueue(
            status: ModerationStatus,
            page: Int,
        ): Result<ModerationPage> = onGetModeration(status, page)

        override suspend fun moderate(
            reviewId: String,
            decision: ModerationDecision,
        ): Result<Unit> = Result.success(Unit)

        override suspend fun setBanned(
            githubId: Long,
            banned: Boolean,
        ): Result<Unit> = Result.success(Unit)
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
    fun reviewsSortChangeCancelsPreviousLoadCoroutine() =
        runBlocking {
            val topStarted = CompletableDeferred<Unit>()
            val topCancelled = CompletableDeferred<Boolean>()
            val newestDone = CompletableDeferred<Unit>()

            val repo =
                StubReviewsRepository(
                    onGetReviews = { sort, _, page ->
                        if (sort == ReviewSort.TOP) {
                            topStarted.complete(Unit)
                            try {
                                delay(60_000L)
                            } catch (e: CancellationException) {
                                topCancelled.complete(true)
                                throw e
                            }
                            Result.success(ReviewsPage(RatingSummary(null, 0, emptyMap()), emptyList(), page, false))
                        } else {
                            newestDone.complete(Unit)
                            Result.success(ReviewsPage(RatingSummary(4.5, 2, mapOf(5 to 2)), emptyList(), page, false))
                        }
                    },
                )

            val vm =
                ReviewsViewModel(
                    owner = "acme",
                    repo = "app",
                    sourceHost = null,
                    openComposer = false,
                    composerRating = 0,
                    version = "1.0.0",
                    appLabel = "App",
                    repository = repo,
                    userSessionRepository = LoggedOutSession,
                )
            val store = attachToStore(vm)
            try {
                withTimeout(5_000L) { topStarted.await() }
                vm.onAction(ReviewsAction.OnSortChange(ReviewSort.NEWEST))

                assertTrue(withTimeout(5_000L) { topCancelled.await() })
                withTimeout(5_000L) { newestDone.await() }
                withTimeout(5_000L) {
                    while (vm.state.value.isLoading || vm.state.value.sort != ReviewSort.NEWEST) delay(10L)
                }
                assertEquals(ReviewSort.NEWEST, vm.state.value.sort)
            } finally {
                store.clear()
            }
        }

    @Test
    fun moderationStatusSwitchCancelsPreviousQueueFetch() =
        runBlocking {
            val reportedStarted = CompletableDeferred<Unit>()
            val reportedCancelled = CompletableDeferred<Boolean>()
            val hiddenDone = CompletableDeferred<Unit>()

            val repo =
                StubReviewsRepository(
                    onGetModeration = { status, page ->
                        if (status == ModerationStatus.REPORTED) {
                            reportedStarted.complete(Unit)
                            try {
                                delay(60_000L)
                            } catch (e: CancellationException) {
                                reportedCancelled.complete(true)
                                throw e
                            }
                            Result.success(ModerationPage(emptyList(), page, hasMore = false))
                        } else {
                            hiddenDone.complete(Unit)
                            Result.success(ModerationPage(emptyList(), page, hasMore = false))
                        }
                    },
                )

            val vm = ModerationViewModel(repo)
            val store = attachToStore(vm)
            try {
                withTimeout(5_000L) { reportedStarted.await() }
                vm.onAction(ModerationAction.OnStatusChange(ModerationStatus.HIDDEN))

                assertTrue(withTimeout(5_000L) { reportedCancelled.await() })
                withTimeout(5_000L) { hiddenDone.await() }
                withTimeout(5_000L) {
                    while (vm.state.value.isLoading || vm.state.value.status != ModerationStatus.HIDDEN) delay(10L)
                }
                assertEquals(ModerationStatus.HIDDEN, vm.state.value.status)
            } finally {
                store.clear()
            }
        }

    @Test
    fun reviewsWriteSubmissionsSurviveDialogDismissZeroRetryAndPreserveDraftsOnFailure() =
        runBlocking {
            val runnerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val runner = WriteSubmissionRunner(scope = runnerScope, timeoutMs = 150L)

            val submitCalls = AtomicInteger(0)
            val submitEntered = CompletableDeferred<Unit>()
            val releaseSubmit = CompletableDeferred<Unit>()
            val submitFinished = CompletableDeferred<Boolean>()
            val reportCalls = AtomicInteger(0)
            val replyCalls = AtomicInteger(0)

            val existingReview =
                Review(
                    id = "rev-1",
                    rating = 4,
                    text = "Nice app",
                    version = "1.0.0",
                    platform = null,
                    appLabel = "App",
                    author = ReviewAuthor(id = 2L, login = "bob", avatarUrl = null),
                    createdAt = null,
                    updatedAt = null,
                    edited = false,
                    score = 1,
                    hidden = false,
                    reply = null,
                )

            val repo =
                StubReviewsRepository(
                    onGetReviews = { _, _, page ->
                        Result.success(
                            ReviewsPage(
                                summary = RatingSummary(4.0, 1, mapOf(4 to 1)),
                                reviews = listOf(existingReview),
                                page = page,
                                hasMore = false,
                            ),
                        )
                    },
                    onGetMine = {
                        Result.success(
                            MyReviewState(
                                review = null,
                                votes = emptyMap(),
                                canReview = true,
                                cannotReviewReason = null,
                                canReply = true,
                                isModerator = false,
                            ),
                        )
                    },
                    onSubmit = { draft ->
                        when (submitCalls.incrementAndGet()) {
                            1 -> {
                                submitEntered.complete(Unit)
                                releaseSubmit.await()
                                submitFinished.complete(true)
                                Result.success(existingReview.copy(id = "rev-2", rating = draft.rating, text = draft.text))
                            }

                            else -> {
                                Result.failure(IllegalStateException("submit boom"))
                            }
                        }
                    },
                    onReport = { _, _, _ ->
                        reportCalls.incrementAndGet()
                        delay(5_000L)
                        Result.success(Unit)
                    },
                    onReply = { _, _ ->
                        replyCalls.incrementAndGet()
                        Result.failure(IllegalStateException("reply boom"))
                    },
                )

            val signedInSession =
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

            val vm =
                ReviewsViewModel(
                    owner = "acme",
                    repo = "app",
                    sourceHost = null,
                    openComposer = false,
                    composerRating = 0,
                    version = "1.0.0",
                    appLabel = "App",
                    repository = repo,
                    userSessionRepository = signedInSession,
                    writeSubmissionRunner = runner,
                )
            val store = attachToStore(vm)
            try {
                withTimeout(5_000L) {
                    while (!vm.state.value.canReview || vm.state.value.isLoading) delay(10L)
                }

                vm.onAction(ReviewsAction.OnOpenComposer)
                vm.onAction(ReviewsAction.OnComposerRatingChange(5))
                vm.onAction(ReviewsAction.OnComposerTextChange("Great release"))
                vm.onAction(ReviewsAction.OnSubmitReview)
                withTimeout(5_000L) { submitEntered.await() }

                vm.onAction(ReviewsAction.OnDismissComposer)
                releaseSubmit.complete(Unit)
                assertTrue(withTimeout(5_000L) { submitFinished.await() })
                withTimeout(5_000L) {
                    while (vm.state.value.mine
                            ?.id != "rev-2"
                    ) {
                        delay(10L)
                    }
                }
                assertEquals(1, submitCalls.get(), "Dismissing composer must not cancel or retry in-flight submit")

                vm.onAction(ReviewsAction.OnOpenComposer)
                vm.onAction(ReviewsAction.OnComposerRatingChange(3))
                vm.onAction(ReviewsAction.OnComposerTextChange("Draft must stay"))
                vm.onAction(ReviewsAction.OnSubmitReview)
                withTimeout(5_000L) {
                    while (submitCalls.get() < 2 || vm.state.value.composer
                            ?.isSubmitting == true
                    ) {
                        delay(10L)
                    }
                }
                delay(40L)
                assertEquals(2, submitCalls.get(), "Failed review submit must not auto-retry")
                val composerAfterFail = assertNotNull(vm.state.value.composer)
                assertEquals("Draft must stay", composerAfterFail.text)
                assertEquals(3, composerAfterFail.rating)

                vm.onAction(ReviewsAction.OnOpenReport("rev-1"))
                vm.onAction(ReviewsAction.OnReportReasonChange(ReportReason.SPAM))
                vm.onAction(ReviewsAction.OnReportNoteChange("Spam note"))
                vm.onAction(ReviewsAction.OnSendReport)
                withTimeout(5_000L) {
                    while (reportCalls.get() < 1 || vm.state.value.report
                            ?.isSending == true
                    ) {
                        delay(10L)
                    }
                }
                delay(40L)
                assertEquals(1, reportCalls.get(), "Timed-out report must not auto-retry")
                assertEquals("Spam note", assertNotNull(vm.state.value.report).note)

                vm.onAction(ReviewsAction.OnOpenReply("rev-1"))
                vm.onAction(ReviewsAction.OnReplyTextChange("Maintainer draft reply"))
                vm.onAction(ReviewsAction.OnSendReply)
                withTimeout(5_000L) {
                    while (replyCalls.get() < 1 || vm.state.value.reply
                            ?.isSending == true
                    ) {
                        delay(10L)
                    }
                }
                delay(40L)
                assertEquals(1, replyCalls.get(), "Failed reply must not auto-retry")
                assertEquals("Maintainer draft reply", assertNotNull(vm.state.value.reply).text)
            } finally {
                store.clear()
                runnerScope.cancel()
            }
        }

    @Test
    fun aReviewThatIsSentLaterKeepsTheDraftWrittenMeanwhile() =
        runBlocking {
            val submitEntered = CompletableDeferred<Unit>()
            val releaseSubmit = CompletableDeferred<Unit>()
            val repo =
                StubReviewsRepository(
                    onGetMine = {
                        Result.success(
                            MyReviewState(
                                review = null,
                                votes = emptyMap(),
                                canReview = true,
                                cannotReviewReason = null,
                                canReply = false,
                                isModerator = false,
                            ),
                        )
                    },
                    onSubmit = { draft ->
                        submitEntered.complete(Unit)
                        releaseSubmit.await()
                        Result.success(
                            Review(
                                id = "rev-2",
                                rating = draft.rating,
                                text = draft.text,
                                version = null,
                                platform = null,
                                appLabel = null,
                                author = ReviewAuthor(id = 2L, login = "bob", avatarUrl = null),
                                createdAt = null,
                                updatedAt = null,
                                edited = false,
                                score = 1,
                                hidden = false,
                                reply = null,
                            ),
                        )
                    },
                )
            val session =
                object : UserSessionRepository by LoggedOutSession {
                    override fun isUserLoggedIn(): Flow<Boolean> = MutableStateFlow(true)
                }
            val vm = reviewsViewModel(repo, session)
            val store = attachToStore(vm)
            try {
                withTimeout(5_000L) {
                    while (!vm.state.value.canReview || vm.state.value.isLoading) delay(10L)
                }
                vm.onAction(ReviewsAction.OnOpenComposer)
                vm.onAction(ReviewsAction.OnComposerRatingChange(5))
                vm.onAction(ReviewsAction.OnSubmitReview)
                withTimeout(5_000L) { submitEntered.await() }

                vm.onAction(ReviewsAction.OnDismissComposer)
                vm.onAction(ReviewsAction.OnOpenComposer)
                vm.onAction(ReviewsAction.OnComposerTextChange("One more thing"))
                releaseSubmit.complete(Unit)
                withTimeout(5_000L) {
                    while (vm.state.value.mine
                            ?.id != "rev-2"
                    ) {
                        delay(10L)
                    }
                }

                assertEquals("One more thing", assertNotNull(vm.state.value.composer).text)
            } finally {
                store.clear()
            }
        }

    @Test
    fun aSignInWhileThePageIsHiddenLoadsTheViewersReviewOnceItIsBack() =
        runBlocking {
            val loggedIn = MutableStateFlow(false)
            val mineCalls = AtomicInteger(0)
            val repo =
                StubReviewsRepository(
                    onGetMine = {
                        mineCalls.incrementAndGet()
                        Result.success(
                            MyReviewState(
                                review = null,
                                votes = emptyMap(),
                                canReview = true,
                                cannotReviewReason = null,
                                canReply = false,
                                isModerator = false,
                            ),
                        )
                    },
                )
            val session =
                object : UserSessionRepository by LoggedOutSession {
                    override fun isUserLoggedIn(): Flow<Boolean> = loggedIn
                }
            val vm = reviewsViewModel(repo, session)
            val store = attachToStore(vm)
            try {
                withTimeout(5_000L) {
                    while (vm.state.value.isLoading) delay(10L)
                }
                vm.onSceneLeft()
                loggedIn.value = true
                delay(40L)
                assertEquals(0, mineCalls.get(), "a hidden page must not ask for the viewer's review")

                vm.onSceneEntered()
                withTimeout(5_000L) {
                    while (!vm.state.value.canReview) delay(10L)
                }
                assertEquals(1, mineCalls.get())
            } finally {
                store.clear()
            }
        }

    @Test
    fun retryAlsoLoadsTheViewersReviewWhenItFailed() =
        runBlocking {
            val mineCalls = AtomicInteger(0)
            val repo =
                StubReviewsRepository(
                    onGetMine = {
                        if (mineCalls.incrementAndGet() == 1) {
                            Result.failure(ReviewException(ReviewError.NETWORK))
                        } else {
                            Result.success(
                                MyReviewState(
                                    review = null,
                                    votes = emptyMap(),
                                    canReview = true,
                                    cannotReviewReason = null,
                                    canReply = false,
                                    isModerator = false,
                                ),
                            )
                        }
                    },
                )
            val session =
                object : UserSessionRepository by LoggedOutSession {
                    override fun isUserLoggedIn(): Flow<Boolean> = MutableStateFlow(true)
                }
            val vm = reviewsViewModel(repo, session)
            val store = attachToStore(vm)
            try {
                withTimeout(5_000L) {
                    while (mineCalls.get() == 0) delay(10L)
                }
                delay(40L)
                assertFalse(vm.state.value.canReview)

                vm.onAction(ReviewsAction.OnRetry)
                withTimeout(5_000L) {
                    while (!vm.state.value.canReview) delay(10L)
                }
                assertEquals(2, mineCalls.get())
            } finally {
                store.clear()
            }
        }

    private fun reviewsViewModel(
        repository: ReviewsRepository,
        session: UserSessionRepository,
    ): ReviewsViewModel =
        ReviewsViewModel(
            owner = "acme",
            repo = "app",
            sourceHost = null,
            openComposer = false,
            composerRating = 0,
            version = null,
            appLabel = null,
            repository = repository,
            userSessionRepository = session,
        )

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
