package zed.rainxch.reviews.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.CreationExtras
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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
import zed.rainxch.core.domain.model.reviews.ReviewDraft
import zed.rainxch.core.domain.model.reviews.ReviewReply
import zed.rainxch.core.domain.model.reviews.ReviewSort
import zed.rainxch.core.domain.model.reviews.ReviewTarget
import zed.rainxch.core.domain.model.reviews.ReviewVote
import zed.rainxch.core.domain.model.reviews.ReviewsPage
import zed.rainxch.core.domain.repository.ReviewsRepository
import zed.rainxch.core.domain.repository.UserSessionRepository
import zed.rainxch.reviews.presentation.moderation.ModerationAction
import zed.rainxch.reviews.presentation.moderation.ModerationViewModel
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ReviewsReplaceCancelTest {
    private class StubReviewsRepository(
        private val onGetReviews: suspend (ReviewSort, Int?, Int) -> Result<ReviewsPage> = { _, _, page ->
            Result.success(ReviewsPage(RatingSummary(null, 0, emptyMap()), emptyList(), page, hasMore = false))
        },
        private val onGetModeration: suspend (ModerationStatus, Int) -> Result<ModerationPage> = { _, page ->
            Result.success(ModerationPage(emptyList(), page, hasMore = false))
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

        override suspend fun getMine(target: ReviewTarget): Result<MyReviewState> =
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

        override suspend fun submit(
            target: ReviewTarget,
            draft: ReviewDraft,
        ): Result<Review> = Result.failure(UnsupportedOperationException())

        override suspend fun deleteMine(target: ReviewTarget): Result<Unit> = Result.success(Unit)

        override suspend fun setVote(
            reviewId: String,
            vote: ReviewVote?,
        ): Result<Unit> = Result.success(Unit)

        override suspend fun report(
            reviewId: String,
            reason: ReportReason,
            note: String?,
        ): Result<Unit> = Result.success(Unit)

        override suspend fun reply(
            reviewId: String,
            text: String,
        ): Result<ReviewReply> = Result.failure(UnsupportedOperationException())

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
