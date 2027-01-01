package social.endless.echo.mobile.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Reads graph nodes over one open socket. Asking for a node also subscribes to it: the relay then
 * sends every later change, which [onChange] hears about.
 */
internal class GraphSocket(private val relays: Relays, private val onLost: () -> Unit = {}, private val onChange: (soul: String) -> Unit) {
    private class Field(val value: Any?, val at: Long)

    private val nodes = ConcurrentHashMap<String, ConcurrentHashMap<String, Field>>()
    private val answers = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private val opening = Mutex()
    @Volatile private var socket: WebSocket? = null

    private suspend fun connected(): WebSocket = opening.withLock {
        socket?.let { return it }
        val opened = CompletableDeferred<WebSocket>()
        val next = relays.openGraphSocket(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { opened.complete(webSocket) }
            override fun onMessage(webSocket: WebSocket, text: String) = read(text)
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null); lost(webSocket) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                opened.completeExceptionally(t as? IOException ?: IOException(t))
                lost(webSocket)
            }
        })
        withTimeoutOrNull(10_000) { opened.await() } ?: run {
            next.cancel()
            throw IOException("The relay did not answer")
        }
        next.also { socket = it }
    }

    private fun lost(which: WebSocket) {
        if (socket !== which) return
        close()
        onLost()
    }

    /** Forgets everything, because changes during the gap were missed. */
    fun close() {
        socket?.cancel()
        socket = null
        nodes.clear()
        answers.values.forEach { it.complete(Unit) }
    }

    private fun read(text: String) {
        val parsed = try {
            Js.parse(text)
        } catch (_: Js.ParseException) {
            return
        }
        (parsed as? List<*> ?: listOf(parsed)).forEach { entry ->
            val frame = entry.asFields() ?: return@forEach
            val answer = (frame["@"] as? String)?.let(answers::get)
            frame.obj("put").orEmpty().forEach { (soul, value) ->
                val fields = value.asFields() ?: return@forEach
                val times = fields.obj("_")?.obj(">").orEmpty()
                // Only nodes that were asked for, or a relay could fill the memory.
                val node = nodes[soul] ?: return@forEach
                var changed = false
                (fields - "_").forEach { (key, next) ->
                    val at = (times[key] as? Number)?.toLong() ?: 0
                    val before = node[key]
                    if ((before == null || at > before.at) && node.size < 20_000) {
                        node[key] = Field(next, at)
                        changed = true
                    }
                }
                if (changed && answer == null) onChange(soul)
            }
            answer?.complete(Unit)
        }
    }

    suspend fun node(soul: String): Map<String, Any?>? {
        val live = connected()
        val known = nodes[soul]
        if (known == null || known.isEmpty()) {
            val id = randomId()
            val answer = CompletableDeferred<Unit>()
            answers[id] = answer
            nodes.putIfAbsent(soul, ConcurrentHashMap())
            try {
                if (!live.send(Js.stringify(mapOf("#" to id, "get" to mapOf("#" to soul))))) throw IOException("Connection lost")
                withTimeoutOrNull(3_000) { answer.await() }
                // Long nodes come in several parts.
                var size = -1
                while (size != (nodes[soul]?.size ?: 0)) {
                    size = nodes[soul]?.size ?: 0
                    if (size > 50) delay(150)
                }
            } finally {
                answers.remove(id)
            }
        }
        val fields = nodes[soul]?.takeIf { it.isNotEmpty() } ?: return relays.node(soul)
        return fields.mapValues { it.value.value }
    }

    /** Writes without waiting for the relay to store it. For things that are only worth something right now. */
    suspend fun send(graph: Graph) {
        if (!connected().send(Js.stringify(Relays.putMessage(randomId(), graph, System.currentTimeMillis())))) throw IOException("Connection lost")
    }

    /** For nodes that are read once and never change. */
    fun forget(soul: String) { nodes.remove(soul) }
}
