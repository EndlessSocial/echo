package social.endless.echo.mobile.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job as Task
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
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
import java.io.IOException
import java.util.UUID

internal data class JoinRequest(val id: String, val name: String, val at: Long, val binding: Map<String, Any?>)

internal data class Room(
    val id: String,
    /** Null while the owner has not let this person in. */
    val state: RoomState?,
    val readAt: Long = 0,
    val requests: List<JoinRequest> = emptyList(),
    val declined: Map<String, Long> = emptyMap(),
    /** Messages that can never be read here, such as those from before this person joined. */
    val skipped: Set<String> = emptySet(),
    val owner: Boolean = false,
    val member: Boolean = false,
    /** The newest member list has not reached the relay yet, so others still use the old one. */
    val unpublished: Boolean = false,
    val items: List<RoomItem> = emptyList(),
) {
    val name get() = state?.name?.ifBlank { null } ?: "Room"
}

/** Keeps group rooms up to date over the graph relay: src/services/groupRoomTransport.ts. */
internal class RoomKeeper(
    private val relays: Relays, private val own: OwnIdentity, private val store: OwnIdentity.Store, private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val security = RoomSecurity(own, clock)
    private val me = security.binding.text("accountId")
    private val self = memberOf(security.binding)
    private val lock = Mutex()
    private val syncing = Mutex()
    private val publishing = Mutex()
    /**
     * Member lists this phone signed and the relay has not confirmed, by room. Until one arrives, somebody who was
     * removed still gets everything, so it is kept here even when the room itself is gone from this phone.
     */
    @Volatile private var epochs: Map<String, Fields> = store.read("room-epochs").orEmpty().mapNotNull { (id, epoch) -> epoch.asFields()?.let { id to it } }.toMap()
    private val roomState = MutableStateFlow(load())
    val rooms: StateFlow<Map<String, Room>> = roomState
    private val arrivals = MutableSharedFlow<Pair<Room, RoomRow>>(extraBufferCapacity = 32)
    val received: SharedFlow<Pair<Room, RoomRow>> = arrivals
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val changed = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val graph = GraphSocket(relays) { soul ->
        soul.split('/').getOrNull(2)?.let(changed::add)
        wake.trySend(Unit)
    }
    private var task: Task? = null
    private fun soul(room: String, vararg rest: String) = (listOf(NAMESPACE, "chatrooms", room) + rest).joinToString("/")

    private fun load(): Map<String, Room> = (store.read("rooms")?.get("ids") as? List<*>).orEmpty().filterIsInstance<String>().mapNotNull { id ->
        stored(id)?.let { id to view(it) }
    }.toMap()

    private fun stored(id: String): Room? {
        val f = store.read("room-$id") ?: return null
        @Suppress("UNCHECKED_CAST")
        return Room(id, f.obj("state")?.let(RoomState::from), f.long("readAt"), declined = f.obj("declined").orEmpty() as Map<String, Long>,
            skipped = (f["skipped"] as? List<*>).orEmpty().filterIsInstance<String>().toSet())
    }

    private fun view(room: Room) = room.copy(unpublished = room.id in epochs, owner = room.state?.let(security::isOwner) == true, member = room.state?.let(security::isMember) == true,
        items = room.state?.let { foldRoom(it.rows, me) }.orEmpty())

    private fun save(room: Room): Room {
        val next = view(room)
        store.write("room-${room.id}", mapOf("state" to room.state?.toFields(), "readAt" to room.readAt, "declined" to room.declined, "skipped" to room.skipped.toList().takeLast(5_000)))
        if (room.id !in roomState.value) store.write("rooms", mapOf("ids" to (roomState.value.keys + room.id).toList()))
        roomState.value = roomState.value + (room.id to next)
        return next
    }

    private suspend fun change(id: String, action: (Room) -> Room): Room = withContext(Dispatchers.Default) {
        // A room that was left keeps its last member list, so that an older one is refused when coming back.
        lock.withLock { save(action(roomState.value[id] ?: stored(id) ?: Room(id, null))) }
    }

    fun start() {
        if (task?.isActive == true) return
        task = scope.launch(Dispatchers.Default) {
            while (isActive) {
                changed += roomState.value.keys
                publishEpochs()
                // The relay announces changes. Looking at everything once a minute covers what got lost.
                withTimeoutOrNull(60_000) {
                    while (true) {
                        changed.toList().forEach { id ->
                            changed -= id
                            syncQuietly(id)
                        }
                        wake.receive()
                    }
                }
            }
        }
    }

    fun stop() {
        task?.cancel()
        task = null
        graph.close()
    }

    suspend fun poll() {
        if (task?.isActive == true) return
        publishEpochs()
        roomState.value.keys.forEach { syncQuietly(it) }
        if (task?.isActive != true) graph.close()
    }

    private suspend fun syncQuietly(id: String) {
        try {
            sync(id)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IOException) {
            // Tried again with the next round.
        } catch (_: ChatException) {
            // A relay returned something that does not belong to this room.
        }
    }

    suspend fun sync(id: String): Unit = syncing.withLock {
        // With the member list this phone knows first: messages can only be read with the one they were written for.
        if (roomState.value[id]?.member == true) messages(id)
        if (roomState.value[id]?.owner != true) {
            val epoch = graph.node(soul(id))?.get("epoch") as? String ?: throw IOException("The relay does not have this room")
            val parsed = parseRecord(epoch)
            val before = roomState.value[id]?.state
            if (before == null || epochHash(before.epoch) != epochHash(parsed)) {
                val after = change(id) { it.copy(state = security.adopt(it.state, parsed, id)) }
                if (after.member) messages(id)
            }
        } else {
            // Everybody can write to the relay, so an old member list may have been put back.
            val state = roomState.value[id]?.state
            if (state != null && id !in epochs && graph.node(soul(id))?.get("epoch") != Js.stringify(state.epoch)) queueEpoch(state)
            publishEpochs()
            requests(id)
        }
        // Messages are written for the newest member list, which nobody knows before it has arrived.
        if (id !in epochs) flush(id)
    }

    private suspend fun children(node: String): Set<String> = graph.node(node)?.keys.orEmpty() - "_"

    private suspend fun messages(id: String) {
        val room = roomState.value[id] ?: return
        val known = room.state?.rows.orEmpty().mapTo(HashSet(), RoomRow::id) + room.skipped
        (children(soul(id, "messages")) - known).chunked(24).forEach { part ->
            val found = coroutineScope { part.map { async {
                val node = soul(id, "messages", it)
                (it to graph.node(node)?.get("envelope") as? String).also { graph.forget(node) }
            } }.awaitAll() }
            val fresh = ArrayList<RoomRow>()
            val after = change(id) { before ->
                var state = before.state ?: return@change before
                val skipped = HashSet(before.skipped)
                // In the order of writing, so that the window against replays does not drop anything.
                found.mapNotNull { (key, text) -> text?.let { key to it } }.map { (key, text) -> key to runCatching { parseRecord(text) }.getOrNull() }
                    .sortedBy { it.second?.obj("header")?.long("sequence") ?: 0 }.forEach { (key, envelope) ->
                        try {
                            if (envelope?.obj("header")?.get("messageId") != key) throw RejectedMessage("Filed under another id")
                            state = security.receive(state, envelope)
                            fresh += state.rows.last()
                        } catch (_: DuplicateMessage) {
                        } catch (_: RetryMessage) {
                            // Its member list arrives with the next round.
                        } catch (_: ChatException) {
                            skipped += key
                        }
                    }
                before.copy(state = state, skipped = skipped)
            }
            fresh.filter { it.sender != me && (it.extra == null || it.extra["k"] in setOf("msg", "poll")) }.forEach { arrivals.tryEmit(after to it) }
        }
    }

    private suspend fun setEpochs(change: (Map<String, Fields>) -> Map<String, Fields>) = lock.withLock {
        val next = change(epochs)
        store.write("room-epochs", next)
        epochs = next
        roomState.value = roomState.value.mapValues { (id, room) -> room.copy(unpublished = id in next) }
    }

    private suspend fun queueEpoch(state: RoomState) = setEpochs { now ->
        if ((now[state.id]?.long("membershipEpoch") ?: 0) > state.epoch.long("membershipEpoch")) now else now + (state.id to state.epoch)
    }

    /** Sends the member lists that are waiting. What does not arrive now is tried again later. */
    private suspend fun publishEpochs() = publishing.withLock {
        epochs.forEach { (id, epoch) ->
            val fields = mapOf("epoch" to Js.stringify(epoch))
            try {
                relays.put(listOf(graphOf(soul(id), fields)))
                if (relays.holds(mapOf(soul(id) to fields))) setEpochs { now -> if (now[id]?.let(::epochHash) == epochHash(epoch)) now - id else now }
            } catch (_: IOException) {
                // Stays in the queue.
            }
        }
    }

    private suspend fun publishEpoch(state: RoomState) {
        queueEpoch(state)
        publishEpochs()
    }

    private suspend fun flush(id: String) {
        val state = roomState.value[id]?.state ?: return
        if (state.outbox.isEmpty()) return
        state.outbox.forEach { envelope ->
            val message = envelope.obj("header").orEmpty().text("messageId")
            val text = Js.stringify(envelope)
            val node = soul(id, "messages", message)
            relays.put(listOf(graphOf(node, mapOf("envelope" to text))))
            if (relays.holds(mapOf(node to mapOf("envelope" to text)))) change(id) { room ->
                val now = room.state ?: return@change room
                room.copy(state = now.copy(outbox = now.outbox.filterNot { it.obj("header")?.get("messageId") == message },
                    rows = now.rows.map { if (it.id == message) it.copy(sent = true) else it }))
            }
        }
    }

    /** For the owner: people who want in, and people who leave. */
    private suspend fun requests(id: String) {
        val room = roomState.value[id] ?: return
        val state = room.state ?: return
        if (state.members.isEmpty()) return
        val waiting = children(soul(id, "joins")).filter(Regex("[0-9a-f]{64}")::matches).take(64).mapNotNull { key ->
            val sealed = graph.node(soul(id, "joins", key))?.get("sealed") as? String ?: return@mapNotNull null
            if (sealed.length > 16_384) return@mapNotNull null
            try {
                val f = parseRecord(security.open(parseRecord(sealed), joinContext(id, key)))
                val binding = f.obj("binding") ?: return@mapNotNull null
                // The id names the device, so a relay cannot put one person's request under another's.
                if (f["version"] != 1L || f["room"] != id || f["id"] != key || sha256Hex(memberOf(binding)) != key || f.text("name").length > 256) null
                else JoinRequest(key, f.text("name"), f.long("ts"), binding)
            } catch (_: ChatException) {
                null
            }
        }
        val members = state.members.mapTo(HashSet(), ::memberOf)
        change(id) { now -> now.copy(requests = waiting.filter { memberOf(it.binding) !in members && (now.declined[it.id] ?: 0) < it.at }.sortedBy(JoinRequest::at)) }
        children(soul(id, "requests")).filter { it !in room.skipped }.take(64).forEach { key ->
            val sealed = graph.node(soul(id, "requests", key))?.get("sealed") as? String
            var changed: RoomState? = null
            change(id) { now ->
                val current = now.state ?: return@change now
                val next = try {
                    leaving(current, key, parseRecord(security.open(parseRecord(sealed.orEmpty()), proposalContext(id, key))))
                } catch (_: ChatException) {
                    null
                }
                changed = next
                now.copy(state = next ?: current, skipped = now.skipped + key)
            }
            changed?.let {
                publishEpoch(it)
                relays.put(listOf(graphOf(soul(id, "responses", key), mapOf("response" to Js.stringify(mapOf("epoch" to it.epoch))))))
            }
        }
    }

    private fun requestText(f: Map<String, Any?>) = Js.stringify(listOf("interpoll/group/request", 1, f["id"], f["room"], f["epoch"], f["kind"], f["binding"], f["candidate"]))

    private fun leaving(state: RoomState, key: String, f: Map<String, Any?>): RoomState? {
        val binding = f.obj("binding") ?: return null
        val member = state.members.firstOrNull { memberOf(it) == memberOf(binding) } ?: return null
        if (f["version"] != 1L || f["kind"] != "leave" || f["candidate"] != null || f["id"] != key || f["room"] != state.id || f["epoch"] != epochHash(state.epoch) ||
            Js.stringify(member) != Js.stringify(binding) || !P256.verify(member.text("ikSignPub"), requestText(f).toByteArray(), f.text("signature"))) return null
        return security.remove(state, memberOf(member))
    }

    // What the person does.

    suspend fun create(name: String, description: String): String {
        val state = withContext(Dispatchers.Default) { security.create(name.trim(), description.trim()) }
        change(state.id) { it.copy(state = state) }
        changed += state.id
        wake.trySend(Unit)
        publishEpoch(state)
        return state.id
    }

    /** True when this person is already a member, false when the owner has to let them in. */
    suspend fun join(id: String, name: String, password: String = ""): Boolean {
        sync(id)
        val room = roomState.value[id] ?: return false
        if (room.member) return true
        val state = room.state ?: return false
        if (state.members.isEmpty()) throw RejectedMessage("This room was closed")
        val key = sha256Hex(self)
        val request = linkedMapOf<String, Any?>("version" to 1L, "room" to id, "id" to key, "binding" to security.binding, "name" to name.take(256), "ts" to clock())
        if (password.isNotEmpty()) request["password"] = password.take(256)
        val sealed = Js.stringify(sealTo(state.owner, Js.stringify(request), joinContext(id, key)))
        relays.put(listOf(graphOf(soul(id, "joins", key), mapOf("sealed" to sealed))))
        return false
    }

    suspend fun wantsPassword(id: String): Boolean = graph.node(soul(id))?.get("access") == "password"

    suspend fun answer(id: String, request: JoinRequest, accept: Boolean) {
        val room = change(id) { room ->
            val state = checkNotNull(room.state)
            if (accept) room.copy(state = security.add(state, request.binding), requests = room.requests - request)
            else room.copy(declined = room.declined + (request.id to request.at), requests = room.requests - request)
        }
        if (accept) publishEpoch(checkNotNull(room.state))
    }

    suspend fun remove(id: String, member: String) = publishEpoch(checkNotNull(change(id) { it.copy(state = security.remove(checkNotNull(it.state), member)) }.state))

    /** Closes the room for everybody when its owner leaves. */
    suspend fun leave(id: String) {
        val room = roomState.value[id] ?: return
        var state = room.state
        if (state != null && room.owner && state.members.isNotEmpty()) {
            state = checkNotNull(change(id) { it.copy(state = security.close(checkNotNull(it.state))) }.state)
            publishEpoch(state)
        }
        else if (state != null && room.member) {
            val key = UUID.randomUUID().toString()
            val request = linkedMapOf<String, Any?>("version" to 1L, "id" to key, "room" to id, "epoch" to epochHash(state.epoch), "kind" to "leave",
                "binding" to security.binding, "candidate" to null)
            request["signature"] = security.sign(requestText(request))
            val sealed = Js.stringify(sealTo(state.owner, Js.stringify(request), proposalContext(id, key)))
            relays.put(listOf(graphOf(soul(id, "requests", key), mapOf("sealed" to sealed))))
        }
        lock.withLock {
            // The last member list stays, so that an old one cannot be passed off as new later.
            store.write("room-$id", mapOf("state" to state?.copy(rows = emptyList(), outbox = emptyList(), key = null)?.toFields()))
            store.write("rooms", mapOf("ids" to (roomState.value.keys - id).toList()))
            roomState.value = roomState.value - id
        }
    }

    suspend fun send(id: String, text: String, name: String, extra: Map<String, Any?>? = null) {
        change(id) { it.copy(state = security.write(checkNotNull(it.state), text, name, extra, clock())) }
        changed += id
        wake.trySend(Unit)
    }

    val unsent: Boolean get() = epochs.isNotEmpty() || roomState.value.values.any { it.member && it.state?.outbox?.isNotEmpty() == true }

    suspend fun markRead(id: String) {
        val room = roomState.value[id] ?: return
        val latest = room.items.maxOfOrNull { it.row.at } ?: 0
        if (latest > room.readAt) change(id) { it.copy(readAt = latest) }
    }

    fun unread(room: Room): Int = room.items.count { it.row.sender != me && it.row.at > room.readAt && !it.deleted }

    companion object {
        /** The room in an invite link, or a bare room id. */
        fun roomFrom(text: String): String? = Regex("g1(?::|%3A)[0-9a-f]{64}(?::|%3A)[0-9a-f-]{36}(?::|%3A)[0-9a-f-]{36}", RegexOption.IGNORE_CASE)
            .find(text)?.value?.replace("%3A", ":", ignoreCase = true)?.takeIf(::isRoomId)
    }
}
