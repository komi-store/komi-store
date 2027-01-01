package zed.rainxch.details.domain.model

// The release the server found a Windows program in, and its files that hold it.
data class WindowsZip(
    val tag: String,
    val fileNames: List<String>,
)
