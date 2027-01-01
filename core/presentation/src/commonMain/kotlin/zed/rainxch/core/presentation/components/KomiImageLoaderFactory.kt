package zed.rainxch.core.presentation.components

import coil3.ImageLoader
import coil3.PlatformContext
import coil3.network.NetworkFetcher
import coil3.request.maxBitmapSize
import coil3.size.Size
import coil3.svg.SvgDecoder
import kotlinx.coroutines.Dispatchers

private const val MAX_COIL_DECODE_PARALLELISM = 6
private const val MAX_COIL_BITMAP_SIDE_PX = 2048

fun createKomiImageLoader(
    context: PlatformContext,
    networkFetcher: NetworkFetcher.Factory,
): ImageLoader =
    ImageLoader
        .Builder(context)
        .components {
            add(networkFetcher)
            add(SvgDecoder.Factory())
            addPlatformCoilComponents()
        }.decoderCoroutineContext(Dispatchers.IO.limitedParallelism(MAX_COIL_DECODE_PARALLELISM))
        .maxBitmapSize(Size(MAX_COIL_BITMAP_SIDE_PX, MAX_COIL_BITMAP_SIDE_PX))
        .build()
