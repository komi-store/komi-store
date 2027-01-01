package zed.rainxch.githubstore.convention

import org.gradle.api.Project
import java.util.Locale

fun Project.pathToPackageName(): String {
    val relativePackageName =
        path
            .replace(":", ".")
            .replace("-", "_")
            .lowercase(Locale.ROOT)

    return "zed.rainxch$relativePackageName"
}

fun Project.pathToResourcePrefix(): String =
    path
        .replace(":", "_")
        .replace("-", "_")
        .lowercase(Locale.ROOT)
        .drop(1) + "_"
