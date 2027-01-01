package social.endless.echo.mobile

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

internal const val NETWORK_RELAY = BuildConfig.API_RELAY
internal const val GRAPH_RELAY = BuildConfig.GRAPH_RELAY

private const val MAX_RESPONSE_CHARS = 4 * 1024 * 1024

/**
 * Public, unauthenticated read. Blocks, so call it from an IO dispatcher.
 * The size limit keeps a misbehaving relay from exhausting memory.
 */
@Throws(IOException::class, JSONException::class)
internal fun relayJson(
    path: String,
    origin: String = NETWORK_RELAY,
    timeoutMillis: Int = 8_000,
    maxChars: Int = MAX_RESPONSE_CHARS,
): JSONObject {
    val connection = URL(origin + path).openConnection() as HttpURLConnection
    var reusable = false
    try {
        connection.connectTimeout = timeoutMillis
        connection.readTimeout = timeoutMillis
        connection.instanceFollowRedirects = false
        connection.setRequestProperty("Accept", "application/json")
        val status = connection.responseCode
        if (status == HttpURLConnection.HTTP_NOT_FOUND) throw java.io.FileNotFoundException(path)
        if (status != HttpURLConnection.HTTP_OK) throw IOException("Relay answered $status")
        val text = StringBuilder()
        connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
            val buffer = CharArray(8 * 1024)
            while (true) {
                val count = reader.read(buffer)
                if (count < 0) break
                if (text.length + count > maxChars) throw IOException("Relay response is too large")
                text.append(buffer, 0, count)
            }
        }
        reusable = true
        return JSONObject(text.toString())
    } finally {
        // A fully read response leaves its connection open for the next request.
        if (!reusable) connection.disconnect()
    }
}
