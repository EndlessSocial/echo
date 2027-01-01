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
import okio.BufferedSink
import okio.source
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** A photo reference from a post: an ID on Echo's public graph, or an IPFS CID. */
internal data class EchoImage(val id: String)

private const val MAX_IMAGE_BYTES = 30L * 1024 * 1024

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
        val editor = cache?.openEditor(image.id)
        if (editor == null) {
            // No disk space or a parallel write of the same image: keep this one in memory.
            val bytes = Buffer().also(::download)
            return SourceFetchResult(ImageSource(bytes, options.fileSystem), null, DataSource.NETWORK)
        }
        val snapshot = try {
            cache.fileSystem.write(editor.data) { download(this) }
            editor.commitAndOpenSnapshot()
        } catch (error: Exception) {
            editor.abort()
            throw error
        } ?: throw IOException("Image cache is unavailable")
        return SourceFetchResult(
            ImageSource(snapshot.data, cache.fileSystem, image.id, snapshot), null, DataSource.NETWORK,
        )
    }

    private fun download(sink: BufferedSink) {
        if (echoImageId.matches(image.id)) {
            val node = relayJson("/db/soul?soul=" + Uri.encode("images/" + image.id), origin = GRAPH_RELAY)
            sink.write(decodeImageNode(node) { Base64.decode(it, Base64.DEFAULT) }
                ?: throw IOException("No image data for " + image.id))
            return
        }
        val connection = URL(mediaUrl(image.id)).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 10_000
            connection.readTimeout = 15_000
            if (connection.responseCode != HttpURLConnection.HTTP_OK) throw IOException("Gateway answered ${connection.responseCode}")
            connection.inputStream.source().use { source ->
                var total = 0L
                while (true) {
                    val count = source.read(sink.buffer, 64L * 1024)
                    if (count < 0) break
                    total += count
                    if (total > MAX_IMAGE_BYTES) throw IOException("Image is too large")
                    sink.emitCompleteSegments()
                }
            }
        } finally {
            connection.disconnect()
        }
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
