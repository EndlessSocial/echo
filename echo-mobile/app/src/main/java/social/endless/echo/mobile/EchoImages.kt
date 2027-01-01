package social.endless.echo.mobile

import android.content.Context
import android.net.Uri
import android.util.Base64
import coil3.ImageLoader
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.disk.DiskCache
import coil3.disk.directory
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.key.Keyer
import coil3.request.Options
import coil3.request.crossfade
import okio.Buffer
import org.json.JSONObject
import java.io.IOException

/** A photo stored on Echo's public graph. */
internal data class EchoImage(val id: String)

internal fun echoImageLoader(context: Context): ImageLoader = ImageLoader.Builder(context)
    .components {
        add(Keyer<EchoImage> { image, _ -> image.id })
        add(Fetcher.Factory<EchoImage> { image, options, loader -> EchoImageFetcher(image, options, loader.diskCache) })
    }
    .diskCache {
        DiskCache.Builder()
            .directory(context.cacheDir.resolve("images"))
            .maxSizeBytes(64L * 1024 * 1024)
            .build()
    }
    .crossfade(true)
    .build()

private class EchoImageFetcher(
    private val image: EchoImage,
    private val options: Options,
    private val cache: DiskCache?,
) : Fetcher {
    // Coil calls fetch on its IO dispatcher.
    override suspend fun fetch(): FetchResult {
        cache?.openSnapshot(image.id)?.let { snapshot ->
            return SourceFetchResult(
                ImageSource(snapshot.data, cache.fileSystem, image.id, snapshot), null, DataSource.DISK,
            )
        }
        val node = relayJson("/db/soul?soul=" + Uri.encode("images/" + image.id), origin = GRAPH_RELAY)
        val bytes = decodeImageNode(node) { Base64.decode(it, Base64.DEFAULT) }
            ?: throw IOException("No image data for " + image.id)
        cache?.openEditor(image.id)?.let { editor ->
            try {
                cache.fileSystem.write(editor.data) { write(bytes) }
                editor.commit()
            } catch (_: IOException) {
                editor.abort()
            }
        }
        return SourceFetchResult(ImageSource(Buffer().write(bytes), options.fileSystem), null, DataSource.NETWORK)
    }
}

/** Current nodes hold a thumbnail. Older ones held the whole image in `data`. */
internal fun decodeImageNode(node: JSONObject, decode: (String) -> ByteArray): ByteArray? {
    val data = node.optJSONObject("data") ?: return null
    val source = listOf("thumbnail", "data").firstNotNullOfOrNull { key ->
        (data.opt(key) as? String)?.takeIf { it.startsWith("data:image/") }
    } ?: return null
    val marker = ";base64,"
    val start = source.indexOf(marker)
    if (start < 0) return null
    return try {
        decode(source.substring(start + marker.length)).takeIf { it.isNotEmpty() }
    } catch (_: IllegalArgumentException) {
        null
    }
}
