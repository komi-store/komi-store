package zed.rainxch.core.data.dto

import kotlinx.serialization.Serializable

@Serializable
data class BackendWindowsPackageResponse(
    // False while the server is still opening the files; a later request gets the answer.
    val checked: Boolean,
    val windowsPackage: BackendWindowsPackage? = null,
    // The files of that release that hold the program.
    val files: List<String> = emptyList(),
)

// A ZIP or MSIX the server opened and found a Windows program in.
@Serializable
data class BackendWindowsPackage(
    val tag: String? = null,
)
