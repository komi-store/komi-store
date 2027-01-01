import org.gradle.api.tasks.PathSensitivity

plugins {
    alias(libs.plugins.kotlin.jvm)
}

dependencies {
    testImplementation(libs.konsist)
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
    inputs
        .files(
            fileTree(rootDir) {
                include(
                    "core/**/src/**/*.kt",
                    "feature/**/src/**/*.kt",
                    "composeApp/src/**/*.kt",
                    "androidApp/src/**/*.kt",
                    "**/*.md",
                )
                exclude(".git/**", ".gradle/**", "**/build/**", ".claude/**")
            },
        ).withPathSensitivity(PathSensitivity.RELATIVE)
}
