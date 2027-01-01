package zed.rainxch.details.presentation.utils

import zed.rainxch.core.domain.model.error.StarUpdateException
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.star_not_allowed
import zed.rainxch.githubstore.core.presentation.res.star_sign_in_required
import zed.rainxch.githubstore.core.presentation.res.star_update_failed
import kotlin.test.Test
import kotlin.test.assertSame

class StarErrorResourceTest {
    @Test
    fun a_rejected_sign_in_asks_to_sign_in() {
        assertSame(Res.string.star_sign_in_required, StarUpdateException(401).starErrorResource())
    }

    @Test
    fun a_forbidden_or_hidden_repository_says_the_sign_in_may_not_star() {
        assertSame(Res.string.star_not_allowed, StarUpdateException(403).starErrorResource())
        assertSame(Res.string.star_not_allowed, StarUpdateException(404).starErrorResource())
    }

    @Test
    fun any_other_failure_says_the_star_was_not_updated() {
        assertSame(Res.string.star_update_failed, StarUpdateException(500).starErrorResource())
        assertSame(Res.string.star_update_failed, IllegalStateException("star write failed").starErrorResource())
    }
}
