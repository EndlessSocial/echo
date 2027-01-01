package social.endless.echo.mobile.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

internal class RelayAddresses(val api: String, val graph: String)

/** The relay understood the request and will not accept it, so sending it again cannot help. */
internal class RefusedException(message: String) : IOException(message)

/** The relay takes only so many new items a minute from one network. */
internal class BusyException : IOException("The relay is limiting new items")

internal class RelayReply(val status: Int, val body: Map<String, Any?>) {
    val ok get() = status in 200..299
    val error get() = body.text("error").ifBlank { body.text("reason") }.ifBlank { "Relay answered $status" }
}

internal fun urlEncode(text: String): String = URLEncoder.encode(text, "UTF-8").replace("+", "%20")

private fun socketUrl(origin: String, path: String): String =
    origin.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://") + path

/** Reads and writes on Echo's two relays: the API relay and the graph (Gun) relay. */
internal class Relays(private val addresses: RelayAddresses) {
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).writeTimeout(30, TimeUnit.SECONDS)
        .followRedirects(false).build()

    val apiOrigin get() = addresses.api

    private suspend fun call(request: Request): RelayReply = withContext(Dispatchers.IO) {
        client.newCall(request).execute().use { response ->
            val text = response.body.source().let { source ->
                source.request(MAX_REPLY + 1)
                if (source.buffer.size > MAX_REPLY) throw IOException("Relay response is too large")
                source.readUtf8()
            }
            val parsed = runCatching { Js.parse(text) }.getOrNull()
            @Suppress("UNCHECKED_CAST")
            RelayReply(response.code, parsed as? Map<String, Any?> ?: mapOf("value" to parsed))
        }
    }

    suspend fun get(path: String): RelayReply = call(Request.Builder().url(addresses.api + path).build())

    suspend fun post(path: String, body: Map<String, Any?>): RelayReply = call(
        Request.Builder().url(addresses.api + path)
            .post(Js.stringify(body).toRequestBody("application/json".toMediaType())).build(),
    )

    /** One stored graph node, or null when the relay does not hold it. */
    suspend fun node(soul: String): Map<String, Any?>? {
        val reply = call(Request.Builder().url(addresses.graph + "/db/soul?soul=" + urlEncode(soul)).build())
        if (reply.status == 404) return null
        if (!reply.ok) throw IOException(reply.error)
        return reply.body.obj("data")
    }

    suspend fun nodes(prefix: String, limit: Int = 500): RelayReply =
        call(Request.Builder().url(addresses.graph + "/db/search?prefix=${urlEncode(prefix)}&limit=$limit").build())

    /**
     * Sends each graph in its own message and waits until the relay answers. A relay also stays
     * silent for some writes it does store, so silence is not a failure: callers check with [holds].
     */
    suspend fun put(graphs: List<Graph>) {
        val frames = Channel<String>(Channel.UNLIMITED)
        val opened = CompletableDeferred<Unit>()
        val socket = open(socketUrl(addresses.graph, "/gun"), frames, opened)
        try {
            withTimeoutOrNull(10_000) { opened.await() } ?: throw IOException("The relay did not answer")
            graphs.forEach { graph ->
                val id = randomId()
                if (!socket.send(Js.stringify(putMessage(id, graph, System.currentTimeMillis())))) throw IOException("Connection lost")
                withTimeoutOrNull(5_000) {
                    while (true) {
                        val error = acknowledgement(frames.receive(), id) ?: continue
                        if (error.contains("rate-limited")) throw BusyException()
                        if (error.isNotEmpty()) throw RefusedException(error)
                        break
                    }
                }
            }
        } finally {
            socket.close(1000, null)
        }
    }

    /** True once the graph relay has stored every node with these values. It writes with a short delay. */
    suspend fun holds(expected: Map<String, Map<String, Any>>, attempts: Int = 6): Boolean {
        expected.forEach { (soul, fields) ->
            var found = false
            for (attempt in 0 until attempts) {
                if (attempt > 0) delay(400L * attempt)
                val stored = node(soul)
                if (stored != null && fields.all { (key, value) -> stored[key] == value }) {
                    found = true
                    break
                }
            }
            if (!found) return false
        }
        return true
    }

    /** Announces signed events to connected peers and to the relay's index. */
    suspend fun broadcast(signer: RecordSigner, type: String, data: Map<String, Any?>) {
        val frames = Channel<String>(Channel.UNLIMITED)
        val opened = CompletableDeferred<Unit>()
        val socket = open(socketUrl(addresses.api, "/"), frames, opened)
        try {
            withTimeoutOrNull(10_000) { opened.await() } ?: throw IOException("The relay did not answer")
            val peer = "echo-android-" + randomId(12)
            register(socket, frames, signer, peer) || throw IOException("The relay did not register this device")
            val now = System.currentTimeMillis()
            val inner = signer.seal(linkedMapOf("type" to type, "data" to data, "timestamp" to now), 16, now)
            val frame = signer.seal(linkedMapOf("type" to "broadcast", "data" to inner), 12, now)
            if (!socket.send(Js.stringify(frame))) throw IOException("Connection lost")
            // The relay answers a broadcast only when it drops it.
            withTimeoutOrNull(1_500) {
                while (true) {
                    val reply = parseFrame(frames.receive()) ?: continue
                    when (reply.text("type")) {
                        "pow-required" -> throw RefusedException("The relay asked for more proof of work")
                        "error" -> throw IOException(reply.text("code"))
                    }
                }
            }
        } finally {
            socket.close(1000, null)
        }
    }

    private suspend fun register(socket: WebSocket, frames: Channel<String>, signer: RecordSigner, peer: String): Boolean =
        withTimeoutOrNull(8_000) {
            while (true) {
                val frame = parseFrame(frames.receive()) ?: continue
                when (frame.text("type")) {
                    "welcome" -> socket.send(Js.stringify(registration(signer, peer, frame.text("regNonce"))))
                    "registered" -> return@withTimeoutOrNull true
                }
            }
            @Suppress("UNREACHABLE_CODE") false
        } ?: false

    private fun open(url: String, frames: Channel<String>, opened: CompletableDeferred<Unit>): WebSocket =
        client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                opened.complete(Unit)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                frames.trySend(text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val cause = t as? IOException ?: IOException(t)
                opened.completeExceptionally(cause)
                frames.close(cause)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                frames.close(IOException("Connection closed"))
            }
        })

    /** A socket the caller keeps open, for messages. */
    fun openApiSocket(listener: WebSocketListener): WebSocket =
        client.newBuilder().pingInterval(30, TimeUnit.SECONDS).build()
            .newWebSocket(Request.Builder().url(socketUrl(addresses.api, "/")).build(), listener)

    fun openGraphSocket(listener: WebSocketListener): WebSocket =
        client.newBuilder().pingInterval(30, TimeUnit.SECONDS).build()
            .newWebSocket(Request.Builder().url(socketUrl(addresses.graph, "/gun")).build(), listener)

    companion object {
        // Keep receive() outside: catching its cancellation here would turn the loops above into busy loops.
        private fun parseFrame(text: String): Map<String, Any?>? = try {
            Js.parseObject(text)
        } catch (_: Js.ParseException) {
            null
        }

        private const val MAX_REPLY = 4L * 1024 * 1024

        fun registration(signer: RecordSigner, peer: String, nonce: String): Map<String, Any?> = linkedMapOf(
            "type" to "register", "peerId" to peer, "userId" to signer.accountId, "proof" to signer.socketProof(nonce, peer),
        )

        internal fun putMessage(id: String, graph: Graph, now: Long): Map<String, Any?> {
            val nodes = graph.mapValues { (soul, fields) ->
                val meta = linkedMapOf("#" to soul, ">" to fields.mapValues { now })
                linkedMapOf<String, Any?>("_" to meta).apply {
                    fields.forEach { (key, value) -> put(key, wire(value)) }
                }
            }
            return linkedMapOf("#" to id, "put" to nodes)
        }

        private fun wire(value: Any): Any? = when (value) {
            is Link -> mapOf("#" to value.soul)
            Cleared -> null
            else -> value
        }

        /** Null when [frame] does not answer [id], an empty string for success, else the error. */
        internal fun acknowledgement(frame: String, id: String): String? {
            val parsed = runCatching { Js.parse(frame) }.getOrNull()
            val messages = parsed as? List<*> ?: listOf(parsed)
            messages.forEach { item ->
                val message = when (item) {
                    is Map<*, *> -> item
                    is String -> runCatching { Js.parseObject(item) }.getOrNull()
                    else -> null
                } ?: return@forEach
                if (message["@"] != id) return@forEach
                val error = message["err"]
                return if (error == null || error == 0L || error == false) "" else error.toString()
            }
            return null
        }
    }
}

/** Writes null, which removes a field from the graph. */
internal object Cleared
