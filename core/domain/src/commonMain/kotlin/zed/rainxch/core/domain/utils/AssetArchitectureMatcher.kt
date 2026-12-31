package zed.rainxch.core.domain.utils

import zed.rainxch.core.domain.model.system.SystemArchitecture

object AssetArchitectureMatcher {
    sealed interface Match {
        data class Known(
            val arch: SystemArchitecture,
        ) : Match

        data object Universal : Match

        data object Foreign : Match
    }

    // Brave encodes the ABI without separators. Its "Universal" build is still ARM64 only.
    private val braveApkArchitectures =
        mapOf(
            "bravemonox64.apk" to SystemArchitecture.X86_64,
            "bravemonox86.apk" to SystemArchitecture.X86,
            "bravemonoarm.apk" to SystemArchitecture.ARM,
            "bravemonoarm64.apk" to SystemArchitecture.AARCH64,
            "bravearm64universal.apk" to SystemArchitecture.AARCH64,
        )

    private val camelBoundary = Regex("(?<=[a-z0-9])(?=[A-Z])")
    private val zeroXLiteral = Regex("0x[a-z0-9]+")
    private val longHexLiteral = Regex("[0-9a-f]{16,}")
    private val boxRootWord = Regex("(?i)(^|[^a-z0-9])[a-z0-9]*box(?:64|86)[a-z0-9]*(?=[^a-z0-9]|$)")

    private val universalRegex = tokenRegex("universal", "noarch", "fat", "all[-_.\\s()+]+arch")
    private val universal2Regex = tokenRegex("universal2")

    // High-specificity ABI tokens may be attached directly to the tail of a letter word
    // (BraveMonox64, BraveMonoarm64). Generic/ambiguous tokens still require a separator.
    private val x86_64AbiRegex = tailTokenRegex("x86[_-]64", "amd64", "x64")
    private val x86_64PlatformRegex = tokenRegex("win64")
    private val aarch64AbiRegex =
        tailTokenRegex(
            "aarch64",
            "arm64-v8a",
            "arm64v8a",
            "arm64v8",
            "arm64",
            "armv8a",
            "armv8l",
            "armv8",
            "arm-v8",
            "v8a",
        )
    private val x86HighAbiRegex = tailTokenRegex("i386", "i586", "i686")
    private val x86LowAbiRegex = tokenRegex("ia32", "x86")

    // A bare Go 386 tag also matches Mac version numbers such as 1.0.386.
    private val go386Regex = tokenRegex("386")
    private val x86PlatformRegex = tokenRegex("win32")
    private val armHighAbiRegex =
        tailTokenRegex("armv7l", "armv7a", "armv7", "arm-v7", "armv6l", "armv6", "arm32v7", "arm32", "v7a")
    private val armLowAbiRegex = tokenRegex("armeabi-v7a", "armeabi", "armhf", "armel", "arm")
    private val foreignRegex =
        tokenRegex(
            "riscv64",
            "riscv",
            "ppc64le",
            "ppc64",
            "powerpc",
            "ppc",
            "s390x",
            "loong64",
            "loongarch",
            "mips64",
            "mips",
            "sparc64",
            "sparc",
        )

    fun matchArchitecture(assetName: String): Match {
        val lower = assetName.lowercase().replace('_', '-')
        val braveArch = braveApkArchitectures[lower]
        val macInstaller = lower.endsWith(".dmg") || lower.endsWith(".pkg")
        val normalized = normalize(assetName)
        return when {
            braveArch != null -> {
                Match.Known(braveArch)
            }

            macInstaller && isUniversalMacBuild(normalized) -> {
                Match.Universal
            }

            else -> {
                val abiArchs = mutableSetOf<SystemArchitecture>()
                var remaining = normalized
                remaining = collectHighAbi(x86_64AbiRegex, remaining, SystemArchitecture.X86_64, abiArchs)
                remaining = collectHighAbi(aarch64AbiRegex, remaining, SystemArchitecture.AARCH64, abiArchs)
                remaining = collectHighAbi(x86HighAbiRegex, remaining, SystemArchitecture.X86, abiArchs)
                remaining = collectHighAbi(armHighAbiRegex, remaining, SystemArchitecture.ARM, abiArchs)
                if (x86LowAbiRegex.containsMatchIn(remaining) || (!macInstaller && go386Regex.containsMatchIn(remaining))) {
                    abiArchs += SystemArchitecture.X86
                }
                if (armLowAbiRegex.containsMatchIn(remaining)) abiArchs += SystemArchitecture.ARM
                resolveMatch(abiArchs, normalized)
            }
        }
    }

    private fun resolveMatch(
        abiArchs: Set<SystemArchitecture>,
        normalized: String,
    ): Match =
        when {
            universalRegex.containsMatchIn(normalized) -> {
                Match.Universal
            }

            abiArchs.size == 1 -> {
                Match.Known(abiArchs.single())
            }

            abiArchs.size > 1 -> {
                Match.Universal
            }

            else -> {
                val platformArchs =
                    buildSet {
                        if (x86_64PlatformRegex.containsMatchIn(normalized)) add(SystemArchitecture.X86_64)
                        if (x86PlatformRegex.containsMatchIn(normalized)) add(SystemArchitecture.X86)
                    }
                when (platformArchs.size) {
                    1 -> Match.Known(platformArchs.single())
                    0 -> if (foreignRegex.containsMatchIn(normalized)) Match.Foreign else Match.Universal
                    else -> Match.Universal
                }
            }
        }

    private fun isUniversalMacBuild(name: String): Boolean =
        universal2Regex.containsMatchIn(name) ||
            (x86_64AbiRegex.containsMatchIn(name) && aarch64AbiRegex.containsMatchIn(name))

    fun detectArchitecture(assetName: String): SystemArchitecture? = (matchArchitecture(assetName) as? Match.Known)?.arch

    fun isCompatible(
        assetName: String,
        systemArch: SystemArchitecture,
    ): Boolean =
        when (val match = matchArchitecture(assetName)) {
            Match.Universal -> {
                true
            }

            Match.Foreign -> {
                false
            }

            is Match.Known -> {
                when (systemArch) {
                    SystemArchitecture.X86_64 -> match.arch == SystemArchitecture.X86_64 || match.arch == SystemArchitecture.X86
                    SystemArchitecture.AARCH64 -> match.arch == SystemArchitecture.AARCH64 || match.arch == SystemArchitecture.ARM
                    SystemArchitecture.X86 -> match.arch == SystemArchitecture.X86
                    SystemArchitecture.ARM -> match.arch == SystemArchitecture.ARM
                    SystemArchitecture.UNKNOWN -> true
                }
            }
        }

    fun isExactMatch(
        assetName: String,
        systemArch: SystemArchitecture,
    ): Boolean = detectArchitecture(assetName) == systemArch

    private fun normalize(assetName: String): String =
        camelBoundary
            .replace(assetName, "-")
            .lowercase()
            .replace('_', '-')
            .let { name ->
                boxRootWord
                    .replace(name, " ")
                    .let { withoutBox -> zeroXLiteral.replace(withoutBox, " ") }
                    .let { withoutZeroX -> longHexLiteral.replace(withoutZeroX, " ") }
            }

    private fun collectHighAbi(
        regex: Regex,
        remaining: String,
        arch: SystemArchitecture,
        into: MutableSet<SystemArchitecture>,
    ): String {
        if (!regex.containsMatchIn(remaining)) return remaining
        into += arch
        return regex.replace(remaining, " ")
    }

    private fun tokenRegex(vararg tokens: String): Regex = Regex("(^|[^a-z0-9])(?:${tokens.joinToString("|")})(?=[^a-z0-9]|$)")

    private fun tailTokenRegex(vararg tokens: String): Regex = Regex("(^|[^a-z0-9]|[a-z]+)(?:${tokens.joinToString("|")})(?=[^a-z0-9]|$)")
}
