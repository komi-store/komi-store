package zed.rainxch.githubstore.convention

import com.skydoves.compose.stability.gradle.StabilityAnalyzerExtension
import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure

internal fun Project.configureStabilityAnalyzer() {
    pluginManager.apply("com.github.skydoves.compose.stability.analyzer")
    val compileInputs =
        tasks.matching { candidate ->
            candidate.name == "compileKotlinJvm" ||
                candidate.name == "compileTestKotlinJvm" ||
                candidate.name == "compileAndroidMain"
        }
    tasks
        .matching { task -> task.name == "stabilityCheck" || task.name == "stabilityDump" }
        .configureEach {
            dependsOn(compileInputs)
        }
    extensions.configure<StabilityAnalyzerExtension> {
        stabilityValidation {
            ignoreNonRegressiveChanges.set(true)
        }
    }
}
