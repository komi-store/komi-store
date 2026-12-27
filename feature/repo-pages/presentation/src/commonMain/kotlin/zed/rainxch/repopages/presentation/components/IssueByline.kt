package zed.rainxch.repopages.presentation.components

import androidx.compose.runtime.Composable
import org.jetbrains.compose.resources.stringResource
import zed.rainxch.core.presentation.utils.formatReleasedAgo
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.repo_pages_issue_opened_by

@Composable
internal fun issueByline(
    authorLogin: String,
    createdAt: String,
    issueNumber: Int? = null,
): String {
    val author =
        if (issueNumber == null) {
            authorLogin
        } else {
            "#$issueNumber · " + stringResource(Res.string.repo_pages_issue_opened_by, authorLogin)
        }
    val age = formatReleasedAgo(createdAt) ?: return author
    return "$author · $age"
}
