package social.endless.echo.mobile.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job as Task
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException

internal enum class Delivery { Waiting, OnRelay, Delivered, Failed }

internal data class ChatMessage(
    val id: String,
    val text: String,
    val at: Long,
    val outgoing: Boolean,
    val delivery: Delivery = Delivery.Waiting,
    val attempts: Int = 0,
    val triedAt: Long = 0,
    val error: String = "",
    /** Encrypted once. Every later attempt sends the same bytes, or the other side would see two messages. */
    val envelope: Map<String, Any?>? = null,
)

internal data class Chat(
    val peer: String,
    val name: String,
    val messages: List<ChatMessage> = emptyList(),
    val draft: String = "",
    val readAt: Long = 0,
    /** How far the other person was told that their messages were read. */
    val readTold: Long = 0,
    /** The other person's device changed, and nothing is sent until this person accepts it. */
    val identityChanged: Boolean = false,
    val safetyNumber: String? = null,
    val removed: Boolean = false,
) {
    val unread get() = messages.count { !it.outgoing && it.at > readAt }
}

/**
 * Direct messages over the API relay. The relay passes on and stores only encrypted envelopes, and a
 * message counts as delivered only when the other person's own device has confirmed it.
 */
internal class Messenger(
    private val relays: Relays,
    private val account: AccountKey,
    private val store: OwnIdentity.Store,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    enum class Status { Off, Connecting, Online, Offline, OtherDevice }

    private val me = account.publicKey
    private val signer = RecordSigner(account)
    private val lock = Mutex()
    private val own by lazy { OwnIdentity(store, account) }
    /** Group rooms use the same device identity. */
    val identity: OwnIdentity get() = own
    private val sessions = HashMap<String, Conversation>()
    private val early = ArrayList<Pair<Map<String, Any?>, Long>>()
    private val chatState = MutableStateFlow(load())
    val chats: StateFlow<Map<String, Chat>> = chatState
    private val statusState = MutableStateFlow(Status.Off)
    val status: StateFlow<Status> = statusState
    private val typingState = MutableStateFlow(emptySet<String>())
    val typing: StateFlow<Set<String>> = typingState
    private val arrivals = MutableSharedFlow<Pair<Chat, ChatMessage>>(extraBufferCapacity = 32)
    val received: SharedFlow<Pair<Chat, ChatMessage>> = arrivals

    private var connection: Task? = null
    private var socket: WebSocket? = null
    private val wake = Channel<Unit>(Channel.CONFLATED)

    private fun load(): Map<String, Chat> {
        val peers = (store.read("chats")?.get("peers") as? List<*>).orEmpty().filterIsInstance<String>()
        return peers.mapNotNull { peer -> store.read("chat-$peer")?.let { peer to readChat(peer, it) } }.toMap()
    }

    private fun readChat(peer: String, fields: Map<String, Any?>): Chat {
        sessions[peer] = Conversation(own, me, peer, fields.obj("session").orEmpty())
        return Chat(peer, fields.text("name"), (fields["messages"] as? List<*>).orEmpty().mapNotNull { row ->
            val f = row.asFields() ?: return@mapNotNull null
            ChatMessage(f.text("id"), f.text("text"), f.long("at"), f["outgoing"] == true,
                Delivery.entries.firstOrNull { it.name == f.text("delivery") } ?: Delivery.Waiting,
                f.long("attempts").toInt(), f.long("triedAt"), f.text("error"), f.obj("envelope"))
        }.distinctBy(ChatMessage::id), fields.text("draft"), fields.long("readAt"), fields.long("readTold"), fields["identityChanged"] == true, fields["safety"] as? String,
            fields["removed"] == true)
    }

    /** Stores the conversation and its keys in one file, so that they can never disagree. */
    private fun save(chat: Chat) {
        val known = chatState.value
        store.write("chat-${chat.peer}", mapOf(
            "name" to chat.name, "draft" to chat.draft, "readAt" to chat.readAt, "readTold" to chat.readTold, "identityChanged" to chat.identityChanged,
            "safety" to chat.safetyNumber, "removed" to chat.removed, "session" to session(chat.peer).state,
            "messages" to chat.messages.takeLast(MAX_MESSAGES).map { m ->
                mapOf("id" to m.id, "text" to m.text, "at" to m.at, "outgoing" to m.outgoing, "delivery" to m.delivery.name,
                    "attempts" to m.attempts, "triedAt" to m.triedAt, "error" to m.error, "envelope" to m.envelope)
            },
        ))
        if (chat.peer !in known) store.write("chats", mapOf("peers" to (known.keys + chat.peer).toList()))
        chatState.value = known + (chat.peer to chat)
    }

    private fun session(peer: String) = sessions.getOrPut(peer) { Conversation(own, me, peer, emptyMap()) }
    private fun chat(peer: String) = chatState.value[peer] ?: Chat(peer, "")

    /** Keeps a connection while [scope] lives, until [stop]. */
    fun start() {
        if (connection?.isActive == true) return
        connection = scope.launch(Dispatchers.Default) {
            var wait = 1_000L
            while (isActive) {
                statusState.value = Status.Connecting
                try {
                    if (!claimDevice()) {
                        statusState.value = Status.OtherDevice
                        return@launch
                    }
                    session { wait = 1_000L }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: IOException) {
                    // Reconnects below.
                }
                statusState.value = Status.Offline
                withTimeoutOrNull(wait) { wake.receive() }
                wait = (wait * 2).coerceAtMost(60_000)
            }
        }
    }

    fun stop() {
        connection?.cancel()
        connection = null
        socket?.close(1000, null)
        socket = null
        if (statusState.value != Status.OtherDevice) statusState.value = Status.Off
    }

    private var published: Any? = null

    /**
     * One account has one messaging device. Publishing this phone's keys would cut off a browser that
     * uses the same account, so that only happens when the person asks for it.
     */
    private suspend fun claimDevice(force: Boolean = false): Boolean {
        val bundle = lock.withLock { own.bundle }
        if (published === bundle) return true
        val current = relays.get("/api/signal-bundle/$me")
        if (current.status != 404 && !current.ok) throw IOException(current.error)
        val device = current.body.obj("binding")?.text("deviceId")
        if (current.ok && device != own.deviceId && !force) return false
        publish(bundle)
        return true
    }

    private suspend fun publish(bundle: Bundle) {
        val reply = relays.post("/api/signal-bundle", mapOf("userId" to me) + bundle.fields)
        if (!reply.ok) throw IOException(reply.error)
        published = bundle
    }

    /** Moves this account's messages from another device to this phone. */
    suspend fun useThisDevice() {
        claimDevice(force = true)
        statusState.value = Status.Off
        connection = null
        start()
    }

    private suspend fun session(onReady: () -> Unit) {
        val frames = Channel<String>(Channel.UNLIMITED)
        val peerId = "echo-android-" + randomId(12)
        val ws = relays.openApiSocket(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) { frames.trySend(text) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { frames.close(IOException(t)) }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { frames.close(IOException("Closed")) }
        })
        val outbox = scope.launch(Dispatchers.Default, start = kotlinx.coroutines.CoroutineStart.LAZY) {
            while (isActive) {
                flush(ws)
                withTimeoutOrNull(15_000) { wake.receive() }
            }
        }
        try {
            for (text in frames) {
                val frame = try {
                    Js.parseObject(text)
                } catch (_: Js.ParseException) {
                    continue
                }
                when (frame.text("type")) {
                    "welcome" -> ws.send(Js.stringify(Relays.registration(signer, peerId, frame.text("regNonce"))))
                    "registered" -> {
                        if (frame.text("userId") != me) throw IOException("The relay did not accept this account")
                        socket = ws
                        statusState.value = Status.Online
                        onReady()
                        outbox.start()
                    }
                    "chat-message" -> receive(frame)
                    "chat-delivered" -> update(frame.text("messageId")) { if (it.delivery == Delivery.Waiting) it.copy(delivery = Delivery.OnRelay) else it }
                    "chat-typing" -> showTyping(frame.text("from"), frame["isTyping"] == true)
                }
            }
        } finally {
            outbox.cancel()
            socket = null
            ws.cancel()
        }
    }

    private fun showTyping(peer: String, active: Boolean) {
        if (peer !in chatState.value) return
        typingState.value = if (active) typingState.value + peer else typingState.value - peer
        if (active) scope.launch {
            delay(6_000)
            typingState.value = typingState.value - peer
        }
    }

    private suspend fun update(id: String, change: (ChatMessage) -> ChatMessage) = lock.withLock {
        val chat = chatState.value.values.firstOrNull { c -> c.messages.any { it.id == id && it.outgoing } } ?: return@withLock
        save(chat.copy(messages = chat.messages.map { if (it.id == id && it.outgoing) change(it) else it }
            // Confirmations have done their job once the relay has them.
            .filter { it.visible || it.delivery == Delivery.Waiting }))
    }

    private suspend fun receive(frame: Map<String, Any?>) {
        val from = frame.text("from")
        val id = frame.text("messageId")
        if (!isAccountId(from) || from == me || id.isEmpty() || id.length > 256) return
        val arrived = withContext(Dispatchers.Default) { lock.withLock { accept(from, id, frame) } } ?: return
        if (arrived.isNotEmpty()) wake.trySend(Unit)
        arrived.forEach { arrivals.tryEmit(it) }
        if (published !== own.bundle) try {
            publish(own.bundle)
        } catch (_: IOException) {
            // Published again with the next connection.
        }
    }

    /** Null when the message was not taken. Call with [lock]. */
    private fun accept(from: String, id: String, frame: Map<String, Any?>): List<Pair<Chat, ChatMessage>>? {
        val talk = session(from)
        val before = talk.state
        try {
            val envelope = Envelope.read(frame)
            val text = talk.decrypt(envelope)
            val added = take(from, id, frame.long("timestamp"), envelope, text)
            envelope.opkId?.let(own::consume)
            return added + retryEarly(from)
        } catch (_: DuplicateMessage) {
            // Sent again because the confirmation got lost, so confirm it again.
            val envelope = Envelope.read(frame)
            confirm(from, id, envelope)
            return emptyList()
        } catch (_: RetryMessage) {
            early.removeAll { clock() - it.second > 24 * 3_600_000L }
            if (early.size < 64 && early.none { it.first["messageId"] == id }) early += frame to clock()
            return null
        } catch (_: ChangedIdentity) {
            val chat = chat(from)
            if (!chat.identityChanged && from in chatState.value) save(chat.copy(identityChanged = true))
            return null
        } catch (_: ChatException) {
            return null
        } catch (error: IOException) {
            // Not stored, so the keys must not move on either.
            talk.state = before
            throw error
        } catch (_: RuntimeException) {
            // The relay delivers a message until it is taken, so one that breaks the app would do so on every start.
            talk.state = before
            return null
        }
    }

    private fun retryEarly(from: String): List<Pair<Chat, ChatMessage>> {
        val waiting = early.filter { it.first["from"] == from }
        early.removeAll(waiting)
        return waiting.flatMap { (frame, _) -> accept(from, frame.text("messageId"), frame).orEmpty() }
    }

    private fun take(from: String, id: String, sentAt: Long, envelope: Envelope, text: String): List<Pair<Chat, ChatMessage>> {
        val chat = chat(from).copy(safetyNumber = session(from).safetyNumber())
        if (text.startsWith(RECEIPT)) {
            val receipt = try {
                Js.parseObject(text.removePrefix(RECEIPT))
            } catch (_: Js.ParseException) {
                emptyMap()
            }
            save(chat.copy(messages = chat.messages.map { m ->
                val confirmed = m.outgoing && m.id == receipt["id"] && m.envelope != null &&
                    Envelope.read(m.envelope).digest(m.id, me, from) == receipt["digest"]
                if (confirmed) m.copy(delivery = Delivery.Delivered, envelope = null, error = "") else m
            }))
            return emptyList()
        }
        // A wrong clock on the other phone must not put a message years into the past or future.
        val now = clock()
        // The sender chooses the id. A list with the same id twice could not be shown.
        val existing = chat.messages.firstOrNull { it.id == id }
        if (existing != null && !existing.outgoing && existing.text == text) {
            save(chat)
            confirm(from, id, envelope)
            return emptyList()
        }
        // "dm-receipt-v1:" and "in-" are ids this phone gives out itself, so nobody else may use them.
        val reserved = id.startsWith("dm-receipt-v1:") || id.startsWith("in-")
        val rowId = if (existing == null && !reserved) id else "in-" + envelope.digest(id, from, me)
        val message = ChatMessage(rowId, text, if (sentAt in now - 30 * 86_400_000L..now) sentAt else now, false, Delivery.Delivered)
        val next = chat.copy(messages = (chat.messages + message).sortedBy(ChatMessage::at), removed = false)
        save(next)
        confirm(from, id, envelope)
        return listOf(next to message)
    }

    private fun confirm(peer: String, id: String, envelope: Envelope) {
        val digest = envelope.digest(id, peer, me)
        val chat = chat(peer)
        val receiptId = "dm-receipt-v1:$digest"
        if (chat.messages.any { it.id == receiptId }) {
            save(chat.copy(messages = chat.messages.map { if (it.id == receiptId) it.copy(delivery = Delivery.Waiting, triedAt = 0) else it }))
            return
        }
        val text = RECEIPT + Js.stringify(linkedMapOf("id" to id, "digest" to digest))
        save(chat.copy(messages = chat.messages + ChatMessage(receiptId, text, clock(), true)))
    }

    /** Sent only for messages somebody has looked at, not for those fetched in the background. */
    private suspend fun tellRead(ws: WebSocket) = lock.withLock {
        chatState.value.values.filter { it.readAt > it.readTold && !it.identityChanged }.forEach { chat ->
            if (ws.send(Js.stringify(mapOf("type" to "chat-read", "recipientId" to chat.peer, "at" to chat.readAt)))) save(chat.copy(readTold = chat.readAt))
        }
    }

    private suspend fun flush(ws: WebSocket) {
        tellRead(ws)
        val now = clock()
        chatState.value.values.forEach { chat ->
            if (chat.identityChanged) return@forEach
            chat.messages.filter { it.outgoing && due(it, now) }.forEach { message -> if (!deliver(ws, chat.peer, message.id)) return@forEach }
        }
    }

    private fun due(message: ChatMessage, now: Long): Boolean = when (message.delivery) {
        Delivery.Waiting -> true
        // Receipts are not confirmed themselves. Everything else is repeated until the other device answers.
        Delivery.OnRelay -> !message.text.startsWith(RECEIPT) && message.envelope != null &&
            now - message.triedAt > minOf(6 * 3_600_000L, 60_000L shl message.attempts.coerceAtMost(9))
        else -> false
    } && now - message.triedAt > 4_000

    private suspend fun deliver(ws: WebSocket, peer: String, id: String): Boolean {
        val needsKeys = lock.withLock { session(peer).needsBundle }
        var problem = ""
        val bundle = if (!needsKeys) null else {
            val reply = relays.get("/api/signal-bundle/$peer")
            if (reply.status == 404) problem = "This person has not opened messages on Echo yet."
            else if (!reply.ok) throw IOException(reply.error)
            if (reply.ok) try {
                Bundle.verify(reply.body, peer)
            } catch (_: ChatException) {
                problem = "This person’s keys could not be verified."
                null
            } else null
        }
        val frame = lock.withLock {
            val chat = chat(peer)
            val message = chat.messages.firstOrNull { it.id == id } ?: return true
            fun store(next: ChatMessage) = save(chat(peer).copy(messages = chat(peer).messages.map { if (it.id == id) next else it }, safetyNumber = session(peer).safetyNumber()))
            if (problem.isNotEmpty()) {
                store(message.copy(error = problem, triedAt = clock(), attempts = message.attempts + 1))
                return false
            }
            val talk = session(peer)
            val before = talk.state
            val envelope = message.envelope?.let(Envelope::read) ?: try {
                talk.encrypt(message.text, bundle)
            } catch (_: ChangedIdentity) {
                save(chat.copy(identityChanged = true))
                return false
            } catch (error: ChatException) {
                store(message.copy(error = error.message.orEmpty(), triedAt = clock(), attempts = message.attempts + 1))
                return false
            }
            try {
                store(message.copy(envelope = envelope.toFields().filterValues { it !== Js.Undefined }, triedAt = clock(), attempts = message.attempts + 1, error = ""))
            } catch (error: IOException) {
                talk.state = before
                throw error
            }
            linkedMapOf<String, Any?>("type" to "chat-message", "recipientId" to peer, "messageId" to id, "from" to me) +
                envelope.toFields() + ("timestamp" to message.at)
        }
        return ws.send(Js.stringify(frame))
    }

    // What the person does.

    suspend fun open(peer: String, name: String) = lock.withLock {
        val existing = chatState.value[peer]
        if (existing == null || existing.removed || (name.isNotBlank() && existing.name.isBlank())) {
            save(chat(peer).copy(name = name.trim().ifEmpty { existing?.name.orEmpty() }, removed = false))
        }
    }

    suspend fun rename(peer: String, name: String) = lock.withLock { save(chat(peer).copy(name = name.trim())) }

    suspend fun saveDraft(peer: String, draft: String) = lock.withLock { if (chat(peer).draft != draft) save(chat(peer).copy(draft = draft)) }

    suspend fun markRead(peer: String) = lock.withLock {
        val chat = chat(peer)
        val latest = chat.messages.filterNot(ChatMessage::outgoing).maxOfOrNull(ChatMessage::at) ?: 0
        if (latest > chat.readAt) save(chat.copy(readAt = latest))
        wake.trySend(Unit)
    }

    suspend fun send(peer: String, text: String) {
        val clean = text.trim().take(MAX_TEXT)
        if (clean.isEmpty() || !isAccountId(peer) || peer == me) return
        lock.withLock {
            val now = clock()
            save(chat(peer).copy(messages = chat(peer).messages + ChatMessage("msg-$now-" + randomId(), clean, now, true), draft = "", removed = false))
        }
        wake.trySend(Unit)
    }

    suspend fun retry(peer: String, id: String) {
        lock.withLock { save(chat(peer).copy(messages = chat(peer).messages.map { if (it.id == id) it.copy(triedAt = 0, error = "") else it })) }
        wake.trySend(Unit)
    }

    suspend fun acceptNewIdentity(peer: String) {
        lock.withLock {
            session(peer).trustAgain()
            // Messages the old device never confirmed have to be encrypted for the new one.
            save(chat(peer).copy(identityChanged = false, safetyNumber = null, messages = chat(peer).messages
                .filterNot { it.outgoing && it.text.startsWith(RECEIPT) }
                .map { if (it.outgoing && it.delivery != Delivery.Delivered) it.copy(envelope = null, delivery = Delivery.Waiting, triedAt = 0) else it }))
        }
        wake.trySend(Unit)
    }

    /** Removes the messages. Keys stay, because without them the other side could no longer write. */
    suspend fun delete(peer: String) = lock.withLock {
        save(chat(peer).copy(messages = emptyList(), draft = "", removed = true))
    }

    val unsent: Boolean get() = chatState.value.values.any { chat ->
        !chat.identityChanged && chat.messages.any { it.outgoing && it.delivery == Delivery.Waiting && it.error.isEmpty() }
    }

    fun sendTyping(peer: String) {
        socket?.send(Js.stringify(mapOf("type" to "chat-typing", "recipientId" to peer, "isTyping" to true)))
    }

    /** One short connection for background checks. Returns once the relay has passed on what it kept. */
    suspend fun poll() {
        if (connection?.isActive == true) return
        start()
        withTimeoutOrNull(25_000) {
            while (statusState.value == Status.Connecting || statusState.value == Status.Off) delay(200)
            delay(6_000)
        }
        stop()
    }

    companion object {
        const val RECEIPT = "\u0000DM-DELIVERED-1:"
        const val MAX_TEXT = 8_000
        private const val MAX_MESSAGES = 2_000
    }
}

/** True for messages people wrote, as opposed to delivery receipts. */
internal val ChatMessage.visible: Boolean get() = !text.startsWith(Messenger.RECEIPT)

/** Files encrypted with one key. Their names say nothing about who the conversations are with. */
internal class EncryptedStore(private val folder: java.io.File, key: ByteArray) : OwnIdentity.Store {
    private val key = javax.crypto.spec.SecretKeySpec(key, "AES")

    private fun file(name: String) = java.io.File(folder, sha256Hex("echo-chat:$name").take(40))

    /** Null only when nothing was stored. Unreadable data is an error, or new keys would replace the old. */
    override fun read(name: String): Map<String, Any?>? {
        val file = file(name)
        if (!file.exists()) return null
        val bytes = file.readBytes()
        try {
            val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE, key, javax.crypto.spec.GCMParameterSpec(128, bytes, 0, 12))
            cipher.updateAAD(name.toByteArray())
            return Js.parseObject(String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8))
        } catch (error: java.security.GeneralSecurityException) {
            throw IOException("Messages on this phone could not be opened", error)
        } catch (error: IllegalArgumentException) {
            throw IOException("Messages on this phone could not be opened", error)
        }
    }

    override fun write(name: String, value: Map<String, Any?>) {
        folder.mkdirs()
        val iv = randomBytes(12)
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, key, javax.crypto.spec.GCMParameterSpec(128, iv))
        cipher.updateAAD(name.toByteArray())
        val sealed = iv + cipher.doFinal(Js.stringify(value).toByteArray(Charsets.UTF_8))
        val next = java.io.File(folder, file(name).name + ".new")
        java.io.FileOutputStream(next).use { out ->
            out.write(sealed)
            out.fd.sync()
        }
        java.nio.file.Files.move(next.toPath(), file(name).toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            java.nio.file.StandardCopyOption.ATOMIC_MOVE)
    }
}
