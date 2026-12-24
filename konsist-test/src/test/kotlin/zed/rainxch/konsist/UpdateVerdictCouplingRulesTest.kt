package zed.rainxch.konsist

import com.lemonappdev.konsist.api.declaration.KoFileDeclaration
import kotlin.test.Test
import kotlin.test.assertTrue

class UpdateVerdictCouplingRulesTest {
    private val production = appProduction

    private val kernelFiles: List<KoFileDeclaration> by lazy {
        production.files.filter { it.packagee?.name == KERNEL_PACKAGE }
    }

    @Test
    fun verdict_kernel_is_pure_and_free_of_io_coroutines_and_wall_clock() {
        assertTrue(kernelFiles.isNotEmpty(), "Expected files in $KERNEL_PACKAGE")

        val violations = mutableListOf<String>()
        for (file in kernelFiles) {
            val isDedicatedPortFile = file.nameWithExtension.endsWith("Port.kt")
            if (!isDedicatedPortFile) {
                file.imports
                    .filter { imp -> FORBIDDEN_KERNEL_IMPORTS.any { imp.name.startsWith(it) } }
                    .forEach { imp -> violations += "${file.relativePath}: forbidden import ${imp.name}" }
            }

            val portInterfaceNames =
                file
                    .interfaces(includeNested = true)
                    .filter { it.name.endsWith("Port") }
                    .map { it.name }
                    .toSet()

            file
                .functions(includeNested = true)
                .filter { fn -> fn.hasSuspendModifier }
                .filterNot { fn ->
                    isDedicatedPortFile ||
                        fn.containingDeclaration?.let { parent ->
                            portInterfaceNames.any { portName -> parent.toString().contains(portName) }
                        } == true
                }.forEach { fn ->
                    violations += "${file.relativePath}: suspend function '${fn.name}' outside *Port interface"
                }

            val stripped = stripCommentsAndStrings(file.text)
            FORBIDDEN_WALL_CLOCK_TOKENS
                .filter { token -> stripped.contains(token) }
                .forEach { token ->
                    violations += "${file.relativePath}: wall-clock call '$token' is forbidden in pure verdict kernel"
                }
        }

        assertTrue(
            violations.isEmpty(),
            "Pure update-verdict kernel purity violations:\n${violations.joinToString("\n")}",
        )
    }

    @Test
    fun verdict_kernel_enforces_unidirectional_dag() {
        val unranked = kernelFiles.filterNot { it.nameWithExtension in DAG_RANKS }
        assertTrue(
            unranked.isEmpty(),
            "Assign a DAG rank in UpdateVerdictCouplingRulesTest for new $KERNEL_PACKAGE files: " +
                unranked.joinToString { it.nameWithExtension },
        )

        val declarationsByRank: Map<Int, Set<String>> =
            kernelFiles
                .groupBy { DAG_RANKS.getValue(it.nameWithExtension) }
                .mapValues { (_, filesAtRank) ->
                    buildSet {
                        filesAtRank.forEach { file ->
                            file.classes(includeNested = false).forEach { add(it.name) }
                            file.objects(includeNested = false).forEach { add(it.name) }
                            file.interfaces(includeNested = false).forEach { add(it.name) }
                        }
                    }
                }

        val violations = mutableListOf<String>()
        for (file in kernelFiles) {
            val rank = DAG_RANKS.getValue(file.nameWithExtension)
            val stripped = stripCommentsAndStrings(file.text)
            for ((higherRank, higherSymbols) in declarationsByRank) {
                if (higherRank <= rank) continue
                for (symbol in higherSymbols) {
                    val pattern = Regex("""\b${Regex.escape(symbol)}\b""")
                    if (pattern.containsMatchIn(stripped)) {
                        violations +=
                            "${file.relativePath} (L$rank) references higher-layer symbol '$symbol' (L$higherRank)"
                    }
                }
            }
        }

        assertTrue(
            violations.isEmpty(),
            "Update-verdict DAG upward reference violations:\n${violations.joinToString("\n")}",
        )
    }

    @Test
    fun cloud_verdict_never_compares_local_system_install_time() {
        val atomicJudges =
            kernelFiles.singleOrNull { it.nameWithExtension == "AtomicJudges.kt" }
                ?: error("AtomicJudges.kt not found in $KERNEL_PACKAGE")
        val updateArbiter =
            kernelFiles.singleOrNull { it.nameWithExtension == "UpdateArbiter.kt" }
                ?: error("UpdateArbiter.kt not found in $KERNEL_PACKAGE")

        val violations = mutableListOf<String>()
        if (stripCommentsAndStrings(atomicJudges.text).contains("systemLastUpdateTimeMs")) {
            violations += "${atomicJudges.relativePath}: must contain 0 references to systemLastUpdateTimeMs"
        }

        val localAheadDetector =
            updateArbiter
                .objects(includeNested = true)
                .singleOrNull { it.name == "LocalAheadDetector" }
                ?: error("LocalAheadDetector object not found in UpdateArbiter.kt")
        if (stripCommentsAndStrings(localAheadDetector.text).contains("systemLastUpdateTimeMs")) {
            violations += "${updateArbiter.relativePath} (LocalAheadDetector): must contain 0 references to systemLastUpdateTimeMs"
        }

        assertTrue(
            violations.isEmpty(),
            "Local system install time leaked into remote verdict comparison:\n${violations.joinToString("\n")}",
        )
    }

    @Test
    fun update_store_owns_persistence_mutations_and_feature_layers_never_bypass() {
        val violations = mutableListOf<String>()

        production.files
            .filter { it.relativePath.startsWith("feature/") || it.relativePath.startsWith("composeApp/") }
            .forEach { file ->
                file.imports
                    .filter { imp ->
                        imp.name.startsWith("zed.rainxch.core.data.update.") ||
                            imp.name.endsWith(".InstalledAppDao") ||
                            imp.name.endsWith(".UpdateFenceDao")
                    }.forEach { imp ->
                        violations += "${file.relativePath}: forbidden persistence bypass import '${imp.name}'"
                    }
            }

        production.files
            .filter { it.relativePath.startsWith("core/data/") }
            .filterNot { it.nameWithExtension in UPDATE_STORE_AND_DAO_FILES }
            .forEach { file ->
                val stripped = stripCommentsAndStrings(file.text)
                DIRECT_DAO_MUTATION_PATTERNS
                    .filter { (_, regex) -> regex.containsMatchIn(stripped) }
                    .forEach { (label, _) ->
                        violations += "${file.relativePath}: direct persistence mutation '$label' must go through UpdateStore"
                    }
            }

        assertTrue(
            violations.isEmpty(),
            "UpdateStore persistence ownership violations:\n${violations.joinToString("\n")}",
        )
    }

    private fun stripCommentsAndStrings(source: String): String =
        source
            .replace(BLOCK_COMMENT_REGEX, " ")
            .replace(LINE_COMMENT_REGEX, " ")
            .replace(TRIPLE_QUOTED_STRING_REGEX, "\"\"")
            .replace(DOUBLE_QUOTED_STRING_REGEX, "\"\"")

    private companion object {
        const val KERNEL_PACKAGE = "zed.rainxch.core.domain.update"

        val DAG_RANKS =
            mapOf(
                "ObservationModels.kt" to 0,
                "VersionCoordinate.kt" to 0,
                "IngressGate.kt" to 1,
                "ScopeNarrower.kt" to 2,
                "AtomicJudges.kt" to 3,
                "UpdateArbiter.kt" to 4,
            )

        val FORBIDDEN_KERNEL_IMPORTS =
            listOf(
                "kotlinx.coroutines.",
                "io.ktor.",
                "okhttp3.",
                "okio.",
                "androidx.room.",
                "androidx.sqlite.",
                "androidx.compose.",
                "androidx.lifecycle.",
                "android.",
                "org.koin.",
                "java.io.",
                "java.nio.",
                "java.net.",
            )

        val FORBIDDEN_WALL_CLOCK_TOKENS =
            listOf(
                "System.currentTimeMillis",
                "System.nanoTime",
                "Clock.System.now",
            )

        val UPDATE_STORE_AND_DAO_FILES =
            setOf(
                "UpdateStore.kt",
                "InstalledAppDao.kt",
                "UpdateFenceDao.kt",
            )

        val DIRECT_DAO_MUTATION_PATTERNS =
            listOf(
                ".updateVersionInfo(" to Regex("""\.updateVersionInfo\s*\("""),
                ".clearLatestObservationSnapshot(" to Regex("""\.clearLatestObservationSnapshot\s*\("""),
                "dao.setSkippedReleaseTag(" to Regex("""(?<!updateStore)\.setSkippedReleaseTag\s*\("""),
                "fenceDao.advance*" to Regex("""\b(?:fenceDao|updateFenceDao)\.advance\w*\s*\("""),
                ".updateCheckMetadata(" to Regex("""\.updateCheckMetadata\s*\("""),
                ".clearUpdateFlagKeepBaseline(" to Regex("""\.clearUpdateFlagKeepBaseline\s*\("""),
                ".clearUpdateCheckMetadata(" to Regex("""\.clearUpdateCheckMetadata\s*\("""),
                ".adoptMatchedTag(" to Regex("""(?<!InstalledAppDao)\.adoptMatchedTag\s*\("""),
                ".setLocalInstalledDigest(" to Regex("""\.setLocalInstalledDigest\s*\("""),
                ".updateVariantStaleness(" to Regex("""\.updateVariantStaleness\s*\("""),
            )

        val BLOCK_COMMENT_REGEX = Regex("""/\*[\s\S]*?\*/""")
        val LINE_COMMENT_REGEX = Regex("""//[^\r\n]*""")
        val TRIPLE_QUOTED_STRING_REGEX = Regex("""""\"[\s\S]*?""\"""")
        val DOUBLE_QUOTED_STRING_REGEX = Regex(""""(?:\\.|[^"\\\r\n])*"""")
    }
}
