package social.endless.echo.mobile.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job as Task
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/** One-to-one calls with web and Android users: callMachine.ts, callService.ts and signalingService.ts. */

internal enum class CallPhase { Idle, Outgoing, Incoming, Connecting, Active, Ended }
internal enum class CallEnd { Hangup, Declined, Busy, NoAnswer, Cancelled, Failed, Unavailable, Permission, Disconnected }

internal data class Call(
    val phase: CallPhase = CallPhase.Idle, val id: String = "", val peer: String = "", val video: Boolean = false, val outgoing: Boolean = false,
    val end: CallEnd? = null, val startedAt: Long = 0, val muted: Boolean = false, val cameraOff: Boolean = false,
) {
    val live get() = phase != CallPhase.Idle && phase != CallPhase.Ended
}

internal enum class CallEvent { Accepted, Declined, Connected, Failed, Timeout, RemoteEnd, LocalEnd, MediaError, Reset }

/** The next state. Returns the same object when [event] means nothing in this one. */
internal fun Call.after(event: CallEvent, now: Long): Call {
    fun over(reason: CallEnd) = copy(phase = CallPhase.Ended, end = reason)
    return when (phase) {
        CallPhase.Idle -> this
        CallPhase.Outgoing -> when (event) {
            CallEvent.Accepted -> copy(phase = CallPhase.Connecting)
            CallEvent.Declined, CallEvent.RemoteEnd -> over(CallEnd.Declined)
            CallEvent.Timeout -> over(CallEnd.NoAnswer)
            CallEvent.LocalEnd -> over(CallEnd.Cancelled)
            CallEvent.MediaError -> over(CallEnd.Permission)
            else -> this
        }
        CallPhase.Incoming -> when (event) {
            CallEvent.Accepted -> copy(phase = CallPhase.Connecting)
            CallEvent.Timeout, CallEvent.RemoteEnd -> over(CallEnd.NoAnswer)
            CallEvent.LocalEnd -> over(CallEnd.Declined)
            CallEvent.MediaError -> over(CallEnd.Permission)
            else -> this
        }
        CallPhase.Connecting -> when (event) {
            CallEvent.Connected -> copy(phase = CallPhase.Active, startedAt = now)
            CallEvent.Failed, CallEvent.Timeout -> over(CallEnd.Failed)
            CallEvent.LocalEnd, CallEvent.RemoteEnd -> over(CallEnd.Hangup)
            CallEvent.MediaError -> over(CallEnd.Permission)
            else -> this
        }
        CallPhase.Active -> when (event) {
            CallEvent.LocalEnd, CallEvent.RemoteEnd -> over(CallEnd.Hangup)
            CallEvent.Failed -> over(CallEnd.Disconnected)
            else -> this
        }
        CallPhase.Ended -> if (event == CallEvent.Reset) Call() else this
    }
}

internal data class CallSignal(
    val kind: String, val from: String, val callId: String, val sdp: Map<String, Any?>? = null, val candidate: Map<String, Any?>? = null,
    val meta: Map<String, Any?> = emptyMap(),
)

/** The signed envelope every signal travels in. */
internal object CallWire {
    val kinds = setOf("call-invite", "call-accept", "call-decline", "call-end", "call-offer", "call-answer", "call-ice")
    const val LIFETIME = 60_000L
    private val callId = Regex("[0-9a-f]{32}")

    private val signedFields = listOf("kind", "fromPubkey", "fromPeerId", "targetPubkey", "targetPeerId", "ts", "msgId", "sdp", "candidate", "callId", "meta")
    val fields = signedFields + "signature"

    private fun signed(f: Map<String, Any?>) = Js.stringify(signedFields.map(f::get))

    fun seal(key: AccountKey, to: String, kind: String, call: String, now: Long, sdp: Map<String, Any?>? = null, candidate: Map<String, Any?>? = null,
        meta: Map<String, Any?> = emptyMap()): Map<String, Any> {
        val f = linkedMapOf<String, Any>("kind" to kind, "fromPubkey" to key.publicKey, "fromPeerId" to "", "targetPubkey" to to, "targetPeerId" to "",
            "ts" to now, "msgId" to key.publicKey.take(8) + "-" + now + "-" + randomId(6), "sdp" to sdp?.let(Js::stringify).orEmpty(),
            "candidate" to candidate?.let(Js::stringify).orEmpty(), "callId" to call, "meta" to Js.stringify(meta))
        f["signature"] = key.sign(signed(f))
        return f
    }

    /** Null for anything that is not a fresh signal to [me], signed by whom it claims to be from. */
    fun open(f: Map<String, Any?>, me: String, now: Long): CallSignal? {
        val from = f.text("fromPubkey")
        if (f.text("kind") !in kinds || !isAccountId(from) || from == me || f.text("targetPubkey") != me || now - f.long("ts") > LIFETIME ||
            f.text("msgId").isEmpty() || !callId.matches(f.text("callId")) || f.text("meta").length > 512 || f.text("sdp").length > 200_000 ||
            f.text("candidate").length > 4_096 || !verifyText(signed(f), f.text("signature"), from)) return null
        return try {
            CallSignal(f.text("kind"), from, f.text("callId"), f.text("sdp").ifEmpty { null }?.let(Js::parseObject),
                f.text("candidate").ifEmpty { null }?.let(Js::parseObject), Js.parseObject(f.text("meta")))
        } catch (_: Js.ParseException) {
            null
        }
    }
}

internal interface CallSignals {
    /** False when it could not be sent. */
    suspend fun send(to: String, kind: String, call: String, sdp: Map<String, Any?>? = null, candidate: Map<String, Any?>? = null, meta: Map<String, Any?> = emptyMap()): Boolean
}

/** Signals over the graph relay, in an inbox named after the account. Only while the app is open. */
internal class GraphCallSignals(
    private val relays: Relays, private val account: AccountKey, private val scope: CoroutineScope,
    /** Accounts that may call. */
    private val contacts: () -> Set<String>, private val clock: () -> Long = System::currentTimeMillis,
) : CallSignals {
    private val me = account.publicKey
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val graph = GraphSocket(relays, onLost = { wake.trySend(Unit) }) { wake.trySend(Unit) }
    private val arrivals = MutableSharedFlow<CallSignal>(extraBufferCapacity = 64)
    val received: SharedFlow<CallSignal> = arrivals
    private val seen = LinkedHashSet<String>()
    private val sentAt = java.util.concurrent.atomic.AtomicLong()
    private var task: Task? = null

    fun start() {
        if (task?.isActive == true) return
        task = scope.launch(Dispatchers.Default) {
            var wait = 1_000L
            while (isActive) {
                wait = try {
                    collect()
                    30_000L
                } catch (_: IOException) {
                    (wait * 2).coerceIn(1_000, 30_000)
                }
                if (wait < 30_000) delay(wait) else withTimeoutOrNull(wait) { wake.receive() }
            }
        }
    }

    fun stop() {
        task?.cancel()
        task = null
        graph.close()
    }

    private suspend fun collect() {
        val inbox = "$ROOT/$me"
        val now = clock()
        // Relays only report changes of nodes that exist.
        if (graph.node(inbox).isNullOrEmpty()) {
            graph.send(graphOf(inbox, mapOf("open" to now)))
            graph.forget(inbox)
        }
        // Ids carry their time and the start of the sender's key. What strangers leave here is not even fetched, and
        // nothing on the relay shows them that this phone is listening. The signature decides what is believed.
        val known = contacts()
        val prefixes = known.mapTo(HashSet()) { it.take(8) }
        val due = graph.node(inbox).orEmpty().filter { (id, value) ->
            value != null && id !in seen && id.substringBefore('-') in prefixes &&
                now - (id.split('-').getOrNull(1)?.toLongOrNull() ?: 0) < CallWire.LIFETIME
        }.keys.sortedBy { it.split('-')[1].toLong() }
        if (due.size > BATCH) wake.trySend(Unit)
        val found = coroutineScope { due.take(BATCH).map { id -> async { id to withTimeoutOrNull(1_500) { fetch("$inbox/$id") } } }.awaitAll() }
        found.forEach { (id, fields) ->
            seen += id
            if (seen.size > 2_000) seen -= seen.first()
            graph.forget("$inbox/$id")
            val signal = fields?.takeIf { it["msgId"] == id }?.let { CallWire.open(it, me, clock()) }?.takeIf { it.from in known } ?: return@forEach
            arrivals.emit(signal)
            // Signals hold network addresses. Take them off the relay once they have been read.
            graph.send(graphOf(inbox, mapOf(id to Cleared)) + ("$inbox/$id" to blank))
        }
    }

    /** The relay hands out a node in parts, in no particular order, and may announce it before it has any. */
    private suspend fun fetch(soul: String): Map<String, Any?> {
        var wait = 25L
        while (true) {
            val fields = graph.node(soul)
            if (fields != null && fields.keys.containsAll(CallWire.fields)) return fields
            if (fields.isNullOrEmpty()) graph.forget(soul)
            delay(wait)
            wait = (wait * 2).coerceAtMost(200)
        }
    }

    override suspend fun send(to: String, kind: String, call: String, sdp: Map<String, Any?>?, candidate: Map<String, Any?>?, meta: Map<String, Any?>): Boolean = try {
        val envelope = CallWire.seal(account, to, kind, call,
            // The other side reads them in the order of their times, so no two may be the same.
            sentAt.updateAndGet { maxOf(clock(), it + 1) }, sdp, candidate, meta)
        val id = envelope.getValue("msgId") as String
        graph.send(graphOf("$ROOT/$to/$id", envelope))
        // Nobody can use it after that, so it does not have to lie around when the other side never read it.
        if (sdp != null || candidate != null) scope.launch {
            delay(CallWire.LIFETIME)
            try {
                graph.send(mapOf("$ROOT/$to/$id" to blank))
            } catch (_: IOException) {
                // Tried once. The next call does not depend on it.
            }
            if (task?.isActive != true) graph.close()
        }
        true
    } catch (_: IOException) {
        false
    }

    private companion object {
        const val BATCH = 64
        /** Everything except the id, so that nothing tells who called whom. */
        val blank: Map<String, Any> = (CallWire.fields - "msgId").associateWith { Cleared }
        const val ROOT = "$NAMESPACE/server-config/rtc-signal"
    }
}

/** Microphone, camera and the connection to the other phone or browser. */
internal interface CallLine {
    suspend fun connect(servers: List<Map<String, Any?>>)
    suspend fun offer(): String
    suspend fun answer(offer: String): String
    suspend fun answered(answer: String)
    suspend fun ice(candidate: Map<String, Any?>)
    fun mute(muted: Boolean)
    fun camera(off: Boolean)
    fun close()

    interface Events {
        fun candidate(fields: Map<String, Any?>)
        fun connected()
        fun failed()
        fun interrupted()
    }
}

internal data class CallRecord(val peer: String, val kind: String, val at: Long, val seconds: Long, val video: Boolean, val outgoing: Boolean)

@OptIn(ExperimentalCoroutinesApi::class)
internal class Calls(
    private val me: String, private val signals: CallSignals, parent: CoroutineScope,
    private val open: suspend (video: Boolean, events: CallLine.Events) -> CallLine,
    private val servers: suspend () -> List<Map<String, Any?>>,
    /** Strangers do not ring, and get no answer that would tell them this person is here. */
    private val allowed: (String) -> Boolean,
    private val log: (CallRecord) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
) {
    // Everything below runs one step at a time, which is what the web client's rules were written for.
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Task]) + Dispatchers.Default.limitedParallelism(1))
    private val state = MutableStateFlow(Call())
    val call: StateFlow<Call> = state
    private val lineState = MutableStateFlow<CallLine?>(null)
    val line: StateFlow<CallLine?> = lineState
    private var connected = false
    private var described = false
    private var invited = false
    private val waiting = ArrayList<Map<String, Any?>>()
    private val timers = HashMap<String, Task>()
    private val invites = HashMap<String, List<Long>>()
    private val outgoingSignals = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    init {
        // In the order they were made: a hang-up must not overtake the invitation.
        scope.launch { for (send in outgoingSignals) send() }
    }

    fun start(peer: String, video: Boolean) = act {
        if (state.value.phase != CallPhase.Idle) return@act
        val id = randomBytes(16).hex()
        state.value = Call(CallPhase.Outgoing, id, peer, video, outgoing = true)
        if (!media(id)) return@act
        invited = true
        val sent = signals.send(peer, "call-invite", id, meta = mapOf("video" to video))
        if (state.value.id != id || !state.value.live) return@act
        if (!sent) return@act happened(CallEvent.RemoteEnd, CallEnd.Unavailable)
        timer("ring", RING) {
            send("call-end")
            happened(CallEvent.Timeout)
        }
    }

    /** [id] is the call that was on screen: while permissions were asked, another one may have come in. */
    fun accept(id: String) = act {
        val call = state.value
        if (call.id != id || call.phase != CallPhase.Incoming || lineState.value != null) return@act
        timers.remove("ring")?.cancel()
        if (!media(call.id)) return@act send("call-end", call)
        happened(CallEvent.Accepted)
        send("call-accept")
        timer("connect", CONNECT) { fail() }
    }

    fun hangUp() = act {
        val call = state.value
        if (!call.live) return@act
        if (call.phase == CallPhase.Incoming) send("call-decline") else if (invited || !call.outgoing) send("call-end")
        happened(CallEvent.LocalEnd)
    }

    fun mute() = act {
        state.value = state.value.copy(muted = !state.value.muted)
        lineState.value?.mute(state.value.muted)
    }

    fun camera() = act {
        state.value = state.value.copy(cameraOff = !state.value.cameraOff)
        lineState.value?.camera(state.value.cameraOff)
    }

    fun receive(signal: CallSignal) = act {
        if (signal.kind == "call-invite") return@act ring(signal)
        val call = state.value
        if (signal.callId != call.id || signal.from != call.peer) return@act
        when (signal.kind) {
            "call-accept" -> {
                if (call.phase != CallPhase.Outgoing) return@act
                timers.remove("ring")?.cancel()
                happened(CallEvent.Accepted)
                timer("connect", CONNECT) { fail() }
                negotiate(call.id) { send("call-offer", sdp = mapOf("type" to "offer", "sdp" to it.offer())) }
            }
            "call-offer" -> {
                // Once per call: a second offer could only come from somebody replaying or misusing the first.
                if (call.phase != CallPhase.Connecting || call.outgoing || connected) return@act
                val offer = signal.sdp?.get("sdp") as? String ?: return@act
                negotiate(call.id) {
                    val answer = it.answer(offer)
                    flush(it)
                    send("call-answer", sdp = mapOf("type" to "answer", "sdp" to answer))
                }
            }
            "call-answer" -> {
                val line = lineState.value ?: return@act
                val answer = signal.sdp?.get("sdp") as? String ?: return@act
                if (!call.outgoing || !connected || described) return@act
                guarded(call.id) {
                    line.answered(answer)
                    flush(line)
                }
            }
            "call-ice" -> {
                val candidate = signal.candidate ?: return@act
                if (described) lineState.value?.ice(candidate) else if (waiting.size < 128) waiting += candidate
            }
            "call-decline" -> happened(CallEvent.Declined, CallEnd.Busy.takeIf { signal.meta["reason"] == "busy" })
            "call-end" -> happened(CallEvent.RemoteEnd)
        }
    }

    /** Ends everything, for example when the account changes. */
    fun close() {
        scope.launch {
            release()
            state.value = Call()
            scope.cancel()
        }
    }

    private fun ring(signal: CallSignal) {
        if (!allowed(signal.from)) return
        val now = clock()
        val recent = invites[signal.from].orEmpty().filter { now - it < 60_000 }
        if (recent.size >= 3) return
        invites[signal.from] = recent + now
        val call = state.value
        if (call.phase == CallPhase.Outgoing && call.peer == signal.from) {
            // Both called at once. The lower account id keeps its call.
            if (me < signal.from) return
            send("call-end")
            release()
        } else if (call.live) {
            if (signal.callId != call.id) outgoingSignals.trySend { signals.send(signal.from, "call-decline", signal.callId, meta = mapOf("reason" to "busy")) }
            return
        } else release()
        state.value = Call(CallPhase.Incoming, signal.callId, signal.from, signal.meta["video"] == true)
        timer("ring", RING) { happened(CallEvent.Timeout) }
    }

    private suspend fun media(id: String): Boolean {
        val line = try {
            open(state.value.video, Listener(id))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (state.value.id == id) happened(CallEvent.MediaError)
            return false
        }
        // Somebody may have hung up while the microphone was being opened.
        if (state.value.id != id || !state.value.live) {
            line.close()
            return false
        }
        lineState.value = line
        line.mute(state.value.muted)
        return true
    }

    private inner class Listener(private val id: String) : CallLine.Events {
        private fun on(action: suspend () -> Unit) = act { if (state.value.id == id && state.value.live) action() }
        override fun candidate(fields: Map<String, Any?>) { on { send("call-ice", candidate = fields) } }
        override fun connected() { on {
            timers.remove("connect")?.cancel()
            timers.remove("grace")?.cancel()
            happened(CallEvent.Connected)
        } }
        override fun failed() { on { fail() } }
        override fun interrupted() { on { timer("grace", GRACE) {
            send("call-end")
            happened(CallEvent.RemoteEnd, CallEnd.Disconnected)
        } } }
    }

    private suspend fun negotiate(id: String, describe: suspend (CallLine) -> Unit) {
        val line = lineState.value ?: return
        connected = true
        guarded(id) {
            line.connect(servers())
            if (state.value.id == id && state.value.live) describe(line)
        }
    }

    private suspend fun guarded(id: String, action: suspend () -> Unit) = try {
        action()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        if (state.value.id == id && state.value.live) fail() else Unit
    }

    private suspend fun flush(line: CallLine) {
        described = true
        waiting.toList().also { waiting.clear() }.forEach { line.ice(it) }
    }

    private fun fail() {
        send("call-end")
        happened(CallEvent.Failed)
    }

    private fun send(kind: String, call: Call = state.value, sdp: Map<String, Any?>? = null, candidate: Map<String, Any?>? = null) {
        outgoingSignals.trySend { signals.send(call.peer, kind, call.id, sdp, candidate) }
    }

    private fun happened(event: CallEvent, reason: CallEnd? = null) {
        val before = state.value
        var next = before.after(event, clock())
        if (next === before) return
        if (next.phase == CallPhase.Ended) {
            if (reason != null) next = next.copy(end = reason)
            release()
            state.value = next
            timer("reset", RESET) { happened(CallEvent.Reset) }
            log(CallRecord(next.peer, when {
                next.startedAt > 0 -> "completed"
                next.end == CallEnd.NoAnswer || next.end == CallEnd.Cancelled -> "missed"
                next.end == CallEnd.Declined || next.end == CallEnd.Busy -> "declined"
                else -> "failed"
            }, clock(), if (next.startedAt > 0) (clock() - next.startedAt) / 1000 else 0, next.video, next.outgoing))
        } else state.value = next
    }

    private fun release() {
        timers.values.forEach { it.cancel() }
        timers.clear()
        lineState.value?.close()
        lineState.value = null
        waiting.clear()
        connected = false
        described = false
        invited = false
    }

    private fun timer(name: String, millis: Long, action: suspend () -> Unit) {
        timers.remove(name)?.cancel()
        timers[name] = scope.launch {
            delay(millis)
            // No longer this timer's to cancel: what follows would otherwise stop itself halfway.
            timers.remove(name)
            action()
        }
    }

    private fun act(action: suspend () -> Unit) { scope.launch(start = CoroutineStart.DEFAULT) { action() } }

    private companion object {
        const val RING = 30_000L
        const val CONNECT = 15_000L
        const val GRACE = 5_000L
        const val RESET = 3_000L
    }
}

/** Public STUN servers the web client uses, and the relay's own TURN server when it has one. */
internal suspend fun callServers(relays: Relays, account: AccountKey, clock: () -> Long = System::currentTimeMillis): List<Map<String, Any?>> {
    val stun = listOf("stun:stun.l.google.com:19302", "stun:stun.cloudflare.com:3478", "stun:stun.nextcloud.com:443").map { mapOf("urls" to listOf(it)) }
    return try {
        val at = clock()
        val reply = withTimeoutOrNull(4_000) {
            relays.get("/api/turn-credentials?pk=${account.publicKey}&ts=$at&sig=" + account.sign("interpoll-turn:${account.publicKey}:$at"))
        }
        val urls = (reply?.body?.get("urls") as? List<*>).orEmpty().filterIsInstance<String>().filter { Regex("turns?:.+").matches(it) }
        if (reply?.ok != true || urls.isEmpty()) stun
        else stun + mapOf("urls" to urls, "username" to reply.body.text("username"), "credential" to reply.body.text("credential"))
    } catch (_: IOException) {
        stun
    }
}
