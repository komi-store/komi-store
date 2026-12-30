package zed.rainxch.core.domain.helpers

interface ShareManager {
    val canPickDirectory: Boolean

    fun shareText(text: String)

    fun shareFile(
        fileName: String,
        content: String,
        mimeType: String = "application/json",
    )

    fun pickFile(
        mimeType: String = "application/json",
        onResult: (String?) -> Unit,
    )

    fun pickDirectory(
        title: String,
        onResult: (String?) -> Unit,
    )
}
