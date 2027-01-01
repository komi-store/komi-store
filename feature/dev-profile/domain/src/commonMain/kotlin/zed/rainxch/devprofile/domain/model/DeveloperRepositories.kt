package zed.rainxch.devprofile.domain.model

// Repositories whose release check was refused are in the list as if they had no releases; the refusal says that there are some.
data class DeveloperRepositories(
    val repositories: List<DeveloperRepository>,
    val refusal: Exception? = null,
)
