package zed.rainxch.core.presentation.components.markdown

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp
import com.mikepenz.markdown.model.ImageWidth
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MarkdownImageTransformerTest {
    @Test
    fun parseMarkdownImageUrlExtractsDimensionsAndStripsSyntheticFragmentCleanly() {
        val parsed =
            assertNotNull(
                MarkdownImageTransformer.parseMarkdownImageUrl(
                    "https://avatars.githubusercontent.com/u/101?v=4&s=48#ghs-wh=48x48",
                ),
            )
        assertEquals("https://avatars.githubusercontent.com/u/101?v=4&s=48", parsed.cleanUrl)
        assertEquals(48, parsed.widthDp)
        assertEquals(48, parsed.heightDp)
        assertTrue(parsed.isAvatarHost)
        assertFalse(parsed.isBadgeLike)

        val withExistingHash =
            assertNotNull(
                MarkdownImageTransformer.parseMarkdownImageUrl(
                    "https://example.com/icon.png#section&ghs-wh=64x32",
                ),
            )
        assertEquals("https://example.com/icon.png#section", withExistingHash.cleanUrl)
        assertEquals(64, withExistingHash.widthDp)
        assertEquals(32, withExistingHash.heightDp)

        val percentBanner =
            assertNotNull(
                MarkdownImageTransformer.parseMarkdownImageUrl("https://example.com/banner.png"),
            )
        assertNull(percentBanner.widthDp)
        assertNull(percentBanner.heightDp)
    }

    @Test
    fun parseMarkdownImageUrlReadsAvatarSizeParamWhenNoSyntheticFragmentExists() {
        val parsed =
            assertNotNull(
                MarkdownImageTransformer.parseMarkdownImageUrl(
                    "https://avatars.githubusercontent.com/u/42?v=4&s=48",
                ),
            )
        assertEquals("https://avatars.githubusercontent.com/u/42?v=4&s=48", parsed.cleanUrl)
        assertEquals(48, parsed.widthDp)
        assertEquals(48, parsed.heightDp)
        assertTrue(parsed.isAvatarHost)
    }

    @Test
    fun oversizedPictureLeavesTheTextAndKeepsASmallSpotInTables() {
        val density = Density(density = 4f, fontScale = 2f)
        val tallestLineHeightPx = with(density) { 48.sp.toPx() }
        assertTrue(OversizedImagePainter.intrinsicSize.height > tallestLineHeightPx * 1.5f)

        val spot =
            MarkdownImageTransformer().placeholderConfig(
                link = "https://example.com/huge.gif",
                density = density,
                containerSize = Size(1080f, 400f),
                imageWidth = ImageWidth.IMAGE_WIDTH,
                imageSize = OversizedImagePainter.intrinsicSize,
                imageSizeChanged = null,
            )

        assertEquals(Size(120f, 32f), spot.size)
    }

    @Test
    fun twoOrThreeTopBadgesAggregateIntoOneHorizontalImageWall() {
        val markdown =
            """
            [![CI](https://img.shields.io/github/actions/workflow/status/acme/app/ci.yml)](https://github.com/acme/app/actions)
            [![License](https://img.shields.io/badge/license-MIT-blue)](https://github.com/acme/app/blob/main/LICENSE)
            [![Release](https://img.shields.io/github/v/release/acme/app)](https://github.com/acme/app/releases)
            """.trimIndent()

        val blocks = splitMarkdownIntoRenderBlocks(markdown)
        assertEquals(1, blocks.size)
        val wall = assertIs<MarkdownRenderBlock.ImageWall>(blocks.single())
        assertEquals(3, wall.items.size)
        assertTrue(wall.items.all { it.isBadgeLike })
        assertEquals("https://github.com/acme/app/actions", wall.items[0].href)
    }

    @Test
    fun openClaw648AvatarWallSplitsInto21VirtualizedSlicesAndKeepsCodeAndTablesIntact() {
        val avatarLines =
            (1..648).chunked(10).joinToString("\n") { row ->
                row.joinToString(" ") { idx ->
                    "[![u$idx](https://avatars.githubusercontent.com/u/$idx?v=4&s=48#ghs-wh=48x48)](https://github.com/u$idx)"
                }
            }
        val header =
            """
            # OpenClaw

            ```kotlin
            val keep = "code fence must stay intact"
            ```

            | ColA | ColB |
            | --- | --- |
            | v1 | v2 |
            """.trimIndent()
        val markdown = "$header\n\n$avatarLines"

        val blocks = splitMarkdownIntoRenderBlocks(markdown)
        val walls = blocks.filterIsInstance<MarkdownRenderBlock.ImageWall>()
        val texts = blocks.filterIsInstance<MarkdownRenderBlock.MarkdownText>()

        assertEquals(21, walls.size, "648 avatars must split into 21 slices of at most 32 items")
        assertEquals(32, walls.first().items.size)
        assertEquals(8, walls.last().items.size)
        assertEquals(648, walls.sumOf { it.items.size })
        val firstAvatar = walls.first().items.first()
        assertEquals("https://avatars.githubusercontent.com/u/1?v=4&s=48", firstAvatar.imageUrl)
        assertEquals("https://github.com/u1", firstAvatar.href)
        assertEquals(48, firstAvatar.widthDp)
        assertEquals(48, firstAvatar.heightDp)

        assertTrue(texts.any { it.content.contains("code fence must stay intact") })
        assertTrue(texts.any { it.content.contains("| ColA | ColB |") })
    }
}
