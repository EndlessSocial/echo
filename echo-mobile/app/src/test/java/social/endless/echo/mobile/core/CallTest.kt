package social.endless.echo.mobile.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job as Task
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class CallTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @After fun end() = scope.cancel()

    /** A line that connects as soon as both descriptions are there. */
    private class FakeLine(val events: CallLine.Events) : CallLine {
        val steps = ArrayList<String>()
        override suspend fun connect(servers: List<Map<String, Any?>>) { delay(20); steps += "connect" }
        override suspend fun offer(): String { events.candidate(mapOf("candidate" to "a")); delay(20); steps += "offer"; return "OFFER" }
        override suspend fun answer(offer: String): String { delay(20); steps += "answer $offer"; events.connected(); return "ANSWER" }
        override suspend fun answered(answer: String) { steps += "answered $answer"; events.connected() }
        override suspend fun ice(candidate: Map<String, Any?>) { steps += "ice " + candidate.text("candidate") }
        override fun mute(muted: Boolean) { steps += "mute $muted" }
        override fun camera(off: Boolean) { steps += "camera $off" }
        override fun close() { steps += "close" }
    }

    private inner class Phone(val me: String, val network: MutableMap<String, Phone>, allowed: Boolean = true, mic: Boolean = true) {
        val lines = ArrayList<FakeLine>()
        val sent = java.util.Collections.synchronizedList(ArrayList<String>())
        val log = ArrayList<CallRecord>()
        var online = true
        val calls: Calls = Calls(me, object : CallSignals {
            override suspend fun send(to: String, kind: String, call: String, sdp: Map<String, Any?>?, candidate: Map<String, Any?>?, meta: Map<String, Any?>): Boolean {
                if (!online) return false
                sent += kind
                delay(5)
                network[to]?.calls?.receive(CallSignal(kind, me, call, sdp, candidate, meta))
                return true
            }
        }, scope, { _, events -> if (!mic) throw java.io.IOException("No microphone"); FakeLine(events).also { lines += it } }, { emptyList() }, { allowed }, { log += it })
        val phase get() = calls.call.value.phase
        init { network[me] = this }
    }

    private suspend fun until(what: String, condition: () -> Boolean) {
        repeat(300) { if (condition()) return else delay(10) }
        throw AssertionError("Timed out: $what")
    }

    @Test fun twoPhonesTalkAndHangUp() = runBlocking {
        val net = HashMap<String, Phone>()
        val ann = Phone("a", net)
        val bob = Phone("b", net)
        ann.calls.start("b", video = true)
        until("bob rings") { bob.phase == CallPhase.Incoming }
        assertTrue(bob.calls.call.value.video)
        assertTrue("no microphone before answering", bob.lines.isEmpty())
        bob.calls.accept(bob.calls.call.value.id)
        until("both talk") { ann.phase == CallPhase.Active && bob.phase == CallPhase.Active }
        until("candidates") { "ice a" in bob.lines.single().steps }
        assertTrue("candidates wait for the description", bob.lines.single().steps.indexOf("ice a") > bob.lines.single().steps.indexOf("answer OFFER"))
        ann.calls.mute()
        until("muted") { ann.calls.call.value.muted && "mute true" in ann.lines.single().steps }
        bob.calls.hangUp()
        until("both done") { ann.phase == CallPhase.Ended && bob.phase == CallPhase.Ended }
        assertEquals(CallEnd.Hangup, ann.calls.call.value.end)
        assertEquals(1, ann.lines.single().steps.count { it == "close" })
        assertEquals("completed", ann.log.single().kind)
        until("ready again") { ann.phase == CallPhase.Idle }
        assertFalse(ann.calls.call.value.muted)
    }

    @Test fun decliningBusyAndCancelling() = runBlocking {
        val net = HashMap<String, Phone>()
        val ann = Phone("a", net)
        val bob = Phone("b", net)
        val cat = Phone("c", net)
        ann.calls.start("b", false)
        until("rings") { bob.phase == CallPhase.Incoming }
        cat.calls.start("b", false)
        until("busy") { cat.calls.call.value.end == CallEnd.Busy }
        assertEquals("a", bob.calls.call.value.peer)
        bob.calls.hangUp()
        until("declined") { ann.calls.call.value.end == CallEnd.Declined }
        until("idle") { ann.phase == CallPhase.Idle && bob.phase == CallPhase.Idle }
        ann.calls.start("b", false)
        until("rings again") { bob.phase == CallPhase.Incoming }
        ann.calls.hangUp()
        until("missed") { bob.calls.call.value.end == CallEnd.NoAnswer }
        assertEquals(listOf("declined", "missed"), bob.log.map { it.kind })
    }

    @Test fun callingEachOtherAtOnceLeavesOneCall() = runBlocking {
        val net = HashMap<String, Phone>()
        val ann = Phone("a", net)
        val bob = Phone("b", net)
        ann.calls.start("b", false)
        bob.calls.start("a", false)
        until("bob yields") { bob.phase == CallPhase.Incoming }
        assertEquals(CallPhase.Outgoing, ann.phase)
        assertEquals(ann.calls.call.value.id, bob.calls.call.value.id)
        bob.calls.accept(bob.calls.call.value.id)
        until("talking") { ann.phase == CallPhase.Active && bob.phase == CallPhase.Active }
    }

    @Test fun strangersNeitherRingNorLearnAnything() = runBlocking {
        val net = HashMap<String, Phone>()
        val eve = Phone("e", net)
        val bob = Phone("b", net, allowed = false)
        eve.calls.start("b", false)
        until("invited") { "call-invite" in eve.sent }
        delay(100)
        assertEquals(CallPhase.Idle, bob.phase)
        assertTrue(bob.sent.isEmpty())
        // Nor can a third person steer a call that is not theirs.
        val cat = Phone("c", net)
        val dan = Phone("d", net)
        cat.calls.start("d", false)
        until("rings") { dan.phase == CallPhase.Incoming }
        dan.calls.accept("a call that is over")
        dan.calls.receive(CallSignal("call-end", "e", dan.calls.call.value.id))
        delay(50)
        assertEquals(CallPhase.Incoming, dan.phase)
    }

    @Test fun missingMicrophoneOrRelayEndsTheCall() = runBlocking {
        val net = HashMap<String, Phone>()
        val ann = Phone("a", net, mic = false)
        ann.calls.start("b", false)
        until("permission") { ann.calls.call.value.end == CallEnd.Permission }
        assertTrue(ann.sent.isEmpty())
        val bob = Phone("b", net).apply { online = false }
        bob.calls.start("a", false)
        until("unavailable") { bob.calls.call.value.end == CallEnd.Unavailable }
        assertEquals("close", bob.lines.single().steps.last())
    }

    @Test fun eventsThatMeanNothingChangeNothing() {
        val idle = Call()
        CallEvent.entries.forEach { assertSame(idle, idle.after(it, 1)) }
        val active = Call(CallPhase.Active, startedAt = 5)
        assertSame(active, active.after(CallEvent.Accepted, 9))
        assertEquals(CallEnd.Disconnected, active.after(CallEvent.Failed, 9).end)
    }

    @Test fun signalsAreSignedFreshAndForOnePerson() {
        val ann = AccountKey.generate()
        val bob = AccountKey.generate()
        val id = "0123456789abcdef0123456789abcdef"
        val sealed = CallWire.seal(ann, bob.publicKey, "call-offer", id, 1_000_000, sdp = mapOf("type" to "offer", "sdp" to "v=0"))
        assertEquals("v=0", CallWire.open(sealed, bob.publicKey, 1_000_500)!!.sdp!!["sdp"])
        assertNull(CallWire.open(sealed, bob.publicKey, 1_000_000 + 60_001))
        assertNull(CallWire.open(sealed, ann.publicKey, 1_000_500))
        assertNull(CallWire.open(sealed + ("sdp" to "{}"), bob.publicKey, 1_000_500))
        assertNull(CallWire.open(sealed + ("fromPubkey" to AccountKey.generate().publicKey), bob.publicKey, 1_000_500))
    }

    @Test fun agreesWithTheWebClient() {
        assumeTrue(System.getenv("ECHO_WEB_PEER") == "1")
        WebPeer().use { web ->
            val ann = AccountKey.generate()
            val id = "0123456789abcdef0123456789abcdef"
            val theirs = web.ask("do" to "account").text("account")
            val candidate = mapOf("candidate" to "candidate:1 1 udp 1 é 9 typ host", "sdpMid" to "0", "sdpMLineIndex" to 0L)
            val sealed = CallWire.seal(ann, theirs, "call-ice", id, System.currentTimeMillis(), candidate = candidate)
            val seen = web.ask("do" to "callOpen", "envelope" to sealed).obj("signal")
            assertNotNull(seen)
            assertEquals(candidate, seen!!.obj("candidate"))
            val made = web.ask("do" to "callSeal", "to" to ann.publicKey, "kind" to "call-invite", "call" to id, "meta" to mapOf("video" to true)).obj("envelope")!!
            val opened = CallWire.open(made, ann.publicKey, System.currentTimeMillis())!!
            assertEquals(theirs, opened.from)
            assertEquals(true, opened.meta["video"])
        }
    }
}
