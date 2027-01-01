package zed.rainxch.konsist

import kotlin.test.Test
import kotlin.test.assertTrue

class NetworkClientRulesTest {
    private val production = appProduction

    @Test
    fun no_direct_ktor_http_client_outside_factory() {
        val violations =
            production.files
                .filter { it.relativePath.endsWith(".kt") && it.relativePath !in KTOR_CLIENT_ALLOWLIST }
                .mapNotNull { file ->
                    val stripped = stripKotlinComments(file.text)
                    val hit = DIRECT_KTOR_CLIENT.find(stripped) ?: return@mapNotNull null
                    "${file.relativePath}: `${hit.value.trim()}`"
                }
        assertTrue(
            violations.isEmpty(),
            "Direct HttpClient(...) / HttpClient { ... } construction is restricted to HttpClientFactory:\n" +
                violations.joinToString("\n"),
        )
    }

    @Test
    fun no_direct_okhttp_client_outside_downloaders() {
        val violations =
            production.files
                .filter { it.relativePath.endsWith(".kt") && it.relativePath !in OKHTTP_CLIENT_ALLOWLIST }
                .mapNotNull { file ->
                    val stripped = stripKotlinComments(file.text)
                    val hit = DIRECT_OKHTTP_CLIENT.find(stripped) ?: return@mapNotNull null
                    "${file.relativePath}: `${hit.value.trim()}`"
                }
        assertTrue(
            violations.isEmpty(),
            "Direct OkHttpClient() / OkHttpClient.Builder() construction is restricted to Downloaders:\n" +
                violations.joinToString("\n"),
        )
    }

    @Test
    fun no_global_authenticator_set_default_in_production() {
        val violations =
            production.files
                .filter { it.relativePath.endsWith(".kt") }
                .mapNotNull { file ->
                    val stripped = stripKotlinComments(file.text)
                    val hit = GLOBAL_AUTHENTICATOR.find(stripped) ?: return@mapNotNull null
                    "${file.relativePath}: `${hit.value.trim()}`"
                }
        assertTrue(
            violations.isEmpty(),
            "Global Authenticator.setDefault(...) is forbidden in production code:\n" +
                violations.joinToString("\n"),
        )
    }

    @Test
    fun rule_patterns_catch_multiline_chains_and_ignore_comments() {
        val mustMatchOkHttp =
            listOf(
                "val c = OkHttpClient()",
                "val c = OkHttpClient.Builder().build()",
                "val c =\n    OkHttpClient\n        .Builder()\n        .build()",
                "val c = okhttp3.OkHttpClient\n    .Builder()",
                "val c = OkHttpClient .  Builder ()",
            )
        val mustMatchAuthenticator =
            listOf(
                "Authenticator.setDefault(auth)",
                "Authenticator\n    .setDefault(auth)",
                "java.net.Authenticator\n    .setDefault(\n        auth,\n    )",
            )
        val mustMatchKtor =
            listOf(
                "val c = HttpClient(engine)",
                "val c = HttpClient {\n    expectSuccess = true\n}",
                "val c: HttpClient = HttpClient { expectSuccess = true }",
                "val c =\n    HttpClient\n    (engine)",
            )
        val mustIgnore =
            listOf(
                "// OkHttpClient.Builder()\n",
                "/* Authenticator\n.setDefault(auth) */",
                "/* outer /* OkHttpClient() */ still comment HttpClient {} */",
                "val c: OkHttpClient = factory.client",
                "fun create(): HttpClient { return existing }",
                "val c = existing.newBuilder().build()",
                "val c = MyOkHttpClient()",
                "val c = CustomHttpClient(engine)",
                "val a = PasswordAuthenticator.setDefaultPolicy()",
            )

        mustMatchOkHttp.forEach { snippet ->
            assertTrue(DIRECT_OKHTTP_CLIENT.containsMatchIn(stripKotlinComments(snippet)), "OkHttp rule missed: $snippet")
        }
        mustMatchAuthenticator.forEach { snippet ->
            assertTrue(GLOBAL_AUTHENTICATOR.containsMatchIn(stripKotlinComments(snippet)), "Authenticator rule missed: $snippet")
        }
        mustMatchKtor.forEach { snippet ->
            assertTrue(DIRECT_KTOR_CLIENT.containsMatchIn(stripKotlinComments(snippet)), "Ktor rule missed: $snippet")
        }
        mustIgnore.forEach { snippet ->
            val stripped = stripKotlinComments(snippet)
            val hits = listOf(DIRECT_OKHTTP_CLIENT, GLOBAL_AUTHENTICATOR, DIRECT_KTOR_CLIENT).filter { it.containsMatchIn(stripped) }
            assertTrue(hits.isEmpty(), "Rule false positive on: $snippet")
        }
    }

    private companion object {
        val KTOR_CLIENT_ALLOWLIST =
            setOf(
                "core/data/src/androidMain/kotlin/zed/rainxch/core/data/network/HttpClientFactory.android.kt",
                "core/data/src/jvmMain/kotlin/zed/rainxch/core/data/network/HttpClientFactory.jvm.kt",
                "core/data/src/commonMain/kotlin/zed/rainxch/core/data/network/ProxyLoading.kt",
                "core/data/src/commonMain/kotlin/zed/rainxch/core/data/network/TranslationClientProvider.kt",
            )

        val OKHTTP_CLIENT_ALLOWLIST =
            setOf(
                "core/data/src/commonMain/kotlin/zed/rainxch/core/data/services/BaseOkHttpDownloader.kt",
            )

        val DIRECT_KTOR_CLIENT = Regex("""(?<![A-Za-z0-9_])HttpClient\s*\(|(?<!:\s{0,4})(?<![A-Za-z0-9_])HttpClient\s*\{""")
        val DIRECT_OKHTTP_CLIENT = Regex("""(?<![A-Za-z0-9_])OkHttpClient(?:\s*\.\s*Builder)?\s*\(""")
        val GLOBAL_AUTHENTICATOR = Regex("""(?<![A-Za-z0-9_])Authenticator\s*\.\s*setDefault\s*\(""")
    }
}

private enum class LexMode {
    Code,
    LineComment,
    BlockComment,
    StringLiteral,
    RawStringLiteral,
    CharLiteral,
}

@Suppress("CyclomaticComplexMethod")
private fun stripKotlinComments(source: String): String {
    val out = StringBuilder(source.length)
    var i = 0
    var mode = LexMode.Code
    var blockDepth = 0
    while (i < source.length) {
        val c = source[i]
        val next = if (i + 1 < source.length) source[i + 1] else '\u0000'
        when (mode) {
            LexMode.Code -> {
                when {
                    c == '/' && next == '/' -> {
                        mode = LexMode.LineComment
                        i += 2
                    }

                    c == '/' && next == '*' -> {
                        mode = LexMode.BlockComment
                        blockDepth = 1
                        i += 2
                    }

                    c == '"' && i + 2 < source.length && source[i + 1] == '"' && source[i + 2] == '"' -> {
                        mode = LexMode.RawStringLiteral
                        out.append("\"\"\"")
                        i += 3
                    }

                    c == '"' -> {
                        mode = LexMode.StringLiteral
                        out.append(c)
                        i += 1
                    }

                    c == '\'' -> {
                        mode = LexMode.CharLiteral
                        out.append(c)
                        i += 1
                    }

                    else -> {
                        out.append(c)
                        i += 1
                    }
                }
            }

            LexMode.LineComment -> {
                if (c == '\n') {
                    mode = LexMode.Code
                    out.append('\n')
                }
                i += 1
            }

            LexMode.BlockComment -> {
                if (c == '/' && next == '*') {
                    blockDepth += 1
                    i += 2
                } else if (c == '*' && next == '/') {
                    blockDepth -= 1
                    i += 2
                    if (blockDepth == 0) {
                        mode = LexMode.Code
                        out.append(' ')
                    }
                } else {
                    if (c == '\n') out.append('\n')
                    i += 1
                }
            }

            LexMode.StringLiteral -> {
                out.append(c)
                if (c == '\\' && i + 1 < source.length) {
                    out.append(next)
                    i += 2
                } else {
                    if (c == '"') mode = LexMode.Code
                    i += 1
                }
            }

            LexMode.RawStringLiteral -> {
                if (c == '"' && i + 2 < source.length && source[i + 1] == '"' && source[i + 2] == '"') {
                    out.append("\"\"\"")
                    mode = LexMode.Code
                    i += 3
                } else {
                    out.append(c)
                    i += 1
                }
            }

            LexMode.CharLiteral -> {
                out.append(c)
                if (c == '\\' && i + 1 < source.length) {
                    out.append(next)
                    i += 2
                } else {
                    if (c == '\'') mode = LexMode.Code
                    i += 1
                }
            }
        }
    }
    return out.toString()
}
