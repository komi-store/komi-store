package zed.rainxch.core.domain.model.installation

sealed interface UpdateMismatch {
    data class PackageName(
        val found: String,
    ) : UpdateMismatch

    data object SigningKey : UpdateMismatch
}
