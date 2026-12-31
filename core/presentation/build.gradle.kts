plugins {
    alias(libs.plugins.convention.cmp.library)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    sourceSets {
        commonMain {
            dependencies {
                implementation(libs.kotlinx.datetime)
                implementation(libs.kotlinx.collections.immutable)
                implementation(libs.kotlinx.serialization.json)
                implementation(libs.jetbrains.compose.navigation)
                implementation(libs.jetbrains.compose.material3.adaptive)
                implementation(libs.jetbrains.compose.material3.adaptive.layout)
                implementation(libs.jetbrains.compose.material3.adaptive.navigation)
                implementation(libs.koin.compose.viewmodel.navigation)

                implementation(projects.core.domain)

                implementation(libs.coil3.compose)
                implementation(libs.coil3.network.ktor)
                implementation(libs.coil3.svg)
                implementation(libs.ktor.client.core)

                implementation(libs.jetbrains.compose.viewmodel)
                implementation(libs.jetbrains.lifecycle.compose)

                implementation(libs.jetbrains.compose.components.resources)
                implementation(libs.androidx.compose.ui.tooling.preview)

                implementation(libs.markdown.renderer)
                implementation(libs.markdown.renderer.code)
                implementation(libs.highlights)
                implementation(libs.material.kolor)
            }
        }

        androidMain {
            dependencies {
                implementation(libs.androidx.core.ktx)
                implementation(libs.androidx.activity.compose)
            }
        }

        jvmTest {
            dependencies {
                implementation(kotlin("test"))
                implementation(libs.kotlinx.coroutines.core)
                implementation(libs.ktor.client.mock)
            }
        }
    }
}

compose.resources {
    publicResClass = true
    packageOfResClass = "zed.rainxch.githubstore.core.presentation.res"
    generateResClass = auto
}
