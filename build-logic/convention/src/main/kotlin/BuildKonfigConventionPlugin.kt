import com.codingfeline.buildkonfig.compiler.FieldSpec
import com.codingfeline.buildkonfig.gradle.BuildKonfigExtension
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure
import zed.rainxch.githubstore.convention.libs
import zed.rainxch.githubstore.convention.pathToPackageName
import java.io.StringReader
import java.util.Properties

class BuildKonfigConventionPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        with(target) {
            with(pluginManager) {
                apply("com.codingfeline.buildkonfig")
            }

            extensions.configure<BuildKonfigExtension> {
                packageName.set(target.pathToPackageName())

                defaultConfigs {
                    val localPropsText =
                        providers
                            .fileContents(rootProject.layout.projectDirectory.file("local.properties"))
                            .asText
                            .orNull
                    val localProps =
                        Properties().apply {
                            if (localPropsText != null) {
                                StringReader(localPropsText).use(::load)
                            }
                        }

                    val githubClientId =
                        (
                            localProps.getProperty("GITHUB_CLIENT_ID")
                                ?: "Ov23linTY28VFpFjFiI9"
                        ).trim()

                    val versionName = libs.findVersion("projectVersionName").get().toString()
                    val versionCode = libs.findVersion("projectVersionCode").get().toString()

                    buildConfigField(FieldSpec.Type.STRING, "GITHUB_CLIENT_ID", githubClientId)
                    buildConfigField(FieldSpec.Type.STRING, "VERSION_NAME", versionName)
                    buildConfigField(FieldSpec.Type.INT, "VERSION_CODE", versionCode)
                }
            }
        }
    }
}
