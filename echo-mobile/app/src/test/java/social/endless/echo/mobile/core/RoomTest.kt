package social.endless.echo.mobile.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test

class RoomTest {
    private class Person {
        val key = AccountKey.generate()
        private val files = HashMap<String, String>()
        val own = OwnIdentity(object : OwnIdentity.Store {
            override fun read(name: String) = files[name]?.let(Js::parseObject)
            override fun write(name: String, value: Map<String, Any?>) { files[name] = Js.stringify(value) }
        }, key)
        val security = RoomSecurity(own)
    }

    private fun wire(fields: Fields) = parseRecord(Js.stringify(fields))
    private fun RoomState.stored() = RoomState.from(wire(toFields()))
    private fun RoomSecurity.say(state: RoomState, text: String, extra: Fields? = null) = write(state, text, "N", extra, System.currentTimeMillis())

    private inline fun <reified T : ChatException> refuses(action: () -> Unit) {
        try {
            action()
        } catch (expected: ChatException) {
            assertTrue(expected.toString(), expected is T)
            return
        }
        fail("Accepted")
    }

    @Test
    fun membersReadEachOtherAndRemovedPeopleDoNot() {
        val ann = Person()
        val bob = Person()
        val eve = Person()
        var a = ann.security.create("Riders", "At night")
        val first = a.epoch
        a = ann.security.add(a, bob.security.binding)
        var b = bob.security.adopt(null, wire(a.epoch), a.id)
        assertEquals("Riders", b.name)
        assertNull(eve.security.adopt(null, wire(a.epoch), a.id).key)

        a = ann.security.say(a, "hello 😀").stored()
        b = bob.security.receive(b, wire(a.outbox.last())).stored()
        assertEquals("hello 😀", b.rows.last().text)
        refuses<DuplicateMessage> { bob.security.receive(b, wire(a.outbox.last())) }
        refuses<RejectedMessage> { bob.security.receive(b.copy(rows = emptyList()), wire(a.outbox.last())) }

        // Changing the text, the sender or the room's rules is noticed.
        b = bob.security.say(b, "from bob")
        val envelope = wire(b.outbox.last())
        val header = envelope.obj("header")!!
        refuses<RejectedMessage> { ann.security.receive(a, envelope + ("header" to header + ("senderAccount" to ann.key.publicKey) + ("senderDevice" to ann.own.deviceId))) }
        refuses<RejectedMessage> { ann.security.receive(a, envelope + ("extra" to 1L)) }
        refuses<RejectedMessage> { verifyEpoch(wire(a.epoch + ("members" to a.members.take(1))), a.id) }
        refuses<RejectedMessage> { bob.security.adopt(b, wire(first), a.id) }
        refuses<RejectedMessage> { bob.security.remove(b, memberOf(ann.security.binding)) }

        val closedOut = ann.security.remove(a, memberOf(bob.security.binding))
        val secret = ann.security.say(closedOut, "without bob")
        val outside = bob.security.adopt(b, wire(closedOut.epoch), a.id)
        assertNull(outside.key)
        refuses<RejectedMessage> { bob.security.receive(outside, wire(secret.outbox.last())) }
        // Bob wrote this before, but is not a member any more.
        refuses<RejectedMessage> { ann.security.receive(closedOut, envelope) }
    }

    @Test
    fun messagesSurviveAChangeOfMembers() {
        val ann = Person()
        val bob = Person()
        var a = ann.security.create("Riders", "")
        a = ann.security.add(a, bob.security.binding)
        val b = bob.security.say(bob.security.adopt(null, wire(a.epoch), a.id), "on my way")
        a = ann.security.add(a, Person().security.binding).stored()
        a = ann.security.receive(a, wire(b.outbox.last()))
        assertEquals("on my way", a.rows.last().text)
        assertEquals(3, a.members.size)
        refuses<DuplicateMessage> { ann.security.receive(a, wire(b.outbox.last())) }
        a = ann.security.add(a, Person().security.binding)
        refuses<RejectedMessage> { ann.security.receive(a, wire(bob.security.say(b, "much too late").outbox.last())) }
    }

    @Test
    fun comingBackNeedsTheNewestKnownMemberList() {
        val ann = Person()
        val bob = Person()
        val a = ann.security.add(ann.security.create("Riders", ""), bob.security.binding)
        val b = bob.security.adopt(null, wire(a.epoch), a.id)
        val newer = ann.security.add(a, Person().security.binding)
        val left = bob.security.adopt(b, wire(newer.epoch), a.id).copy(rows = emptyList(), outbox = emptyList(), key = null).stored()
        refuses<RejectedMessage> { bob.security.adopt(left, wire(a.epoch), a.id) }
        // The owner has not taken bob off the list yet, so the same list opens again.
        val back = bob.security.adopt(left, wire(newer.epoch), a.id)
        assertEquals("hi", bob.security.receive(back, wire(ann.security.say(newer, "hi").outbox.last())).rows.last().text)
    }

    @Test
    fun theFutureIsNow() {
        val ann = Person()
        val bob = Person()
        val a = ann.security.add(ann.security.create("Riders", ""), bob.security.binding)
        val b = bob.security.adopt(null, wire(a.epoch), a.id)
        val sent = ann.security.write(a, "from tomorrow", "N", null, System.currentTimeMillis() + 86_400_000)
        val row = bob.security.receive(b, wire(sent.outbox.last())).rows.last()
        assertTrue(row.at <= System.currentTimeMillis())
        val early = RoomRow("r", "bob", "bob", "", row.at - 5_000, 1, mapOf("k" to "react", "target" to row.id, "emoji" to "👍"))
        assertEquals(1, foldRoom(listOf(early, row), "ann").single().reactions.size)
    }

    @Test
    fun actionsFoldIntoTheTimeline() {
        fun row(id: String, sender: String, at: Long, text: String = "", vararg x: Pair<String, Any?>) = RoomRow(id, sender, sender, text, at, at, if (x.isEmpty()) null else mapOf(*x))
        val items = foldRoom(listOf(
            row("m1", "ann", 1, "helo"), row("m2", "bob", 2, "yes", "k" to "msg", "replyTo" to "m1"),
            row("e1", "ann", 3, "hello", "k" to "edit", "target" to "m1"), row("e2", "bob", 4, "hacked", "k" to "edit", "target" to "m1"),
            row("d1", "ann", 5, "", "k" to "delete", "target" to "m2"),
            row("r1", "bob", 6, "", "k" to "react", "target" to "m1", "emoji" to "👍"), row("r2", "ann", 7, "", "k" to "react", "target" to "m1", "emoji" to "👍"),
            row("p1", "ann", 8, "", "k" to "poll", "question" to "When?", "options" to listOf("Fri", "Sat"), "multi" to false),
            row("v1", "bob", 9, "", "k" to "vote", "target" to "p1", "choices" to listOf(0L, 1L)), row("v2", "ann", 10, "", "k" to "vote", "target" to "p1", "choices" to listOf(0L)),
            row("v3", "ann", 11, "", "k" to "vote", "target" to "p1", "choices" to listOf(1L)),
        ).shuffled(), "ann")
        assertEquals(listOf("m1", "m2", "p1"), items.map { it.row.id })
        assertEquals("hello", items[0].text)
        assertEquals(mapOf("👍" to (2 to true)), items[0].reactions)
        assertTrue(!items[1].deleted && items[1].replyTo!!.text == "hello")
        assertEquals(listOf(1, 1), items[2].poll!!.votes)
        assertEquals(listOf(1), items[2].poll!!.mine)
    }

    @Test
    fun understandsTheWebClient() {
        assumeTrue(System.getenv("ECHO_WEB_PEER") == "1")
        WebPeer().use { web ->
            val ann = Person()
            val target = mapOf("k" to "react", "emoji" to "🎉")
            fun read(state: RoomState, envelope: Fields) = ann.security.receive(state, wire(envelope))

            // A room made on the web.
            val webRoom = web.ask("do" to "roomCreate", "name" to "Web é room", "description" to "d").obj("epoch")!!
            val room = webRoom.text("roomId")
            val sealed = sealTo(webRoom.obj("owner")!!, "let me in", joinContext(room, "x"))
            assertEquals("let me in", web.ask("do" to "openJoin", "sealed" to sealed, "room" to room, "id" to "x")["text"])
            val joined = web.ask("do" to "roomAdd", "room" to room, "member" to ann.security.binding)
            var mine = ann.security.adopt(null, joined.obj("epoch") ?: error(joined.toString()), room)
            assertEquals("Web é room", mine.name)
            mine = ann.security.say(mine, "hi web 😀")
            val seen = web.ask("do" to "roomRead", "room" to room, "envelope" to mine.outbox.last())
            assertEquals(seen.toString(), "hi web 😀", seen["text"])
            mine = ann.security.say(mine, "", target + ("target" to mine.rows.last().id))
            assertEquals("🎉", web.ask("do" to "roomRead", "room" to room, "envelope" to mine.outbox.last()).obj("ext")?.get("emoji"))
            mine = read(mine, web.ask("do" to "roomWrite", "room" to room, "text" to "hi phone", "x" to mapOf("k" to "msg", "replyTo" to mine.rows.first().id)).obj("envelope")!!)
            assertEquals("hi phone", mine.rows.last().text)
            val removed = web.ask("do" to "roomRemove", "room" to room, "member" to memberOf(ann.security.binding)).obj("epoch")!!
            assertNull(ann.security.adopt(mine, removed, room).key)

            // A room made on Android.
            var own = ann.security.create("Phone room", "")
            val webBinding = web.ask("do" to "bundle").obj("bundle")!!.obj("binding")!!
            own = ann.security.add(own, webBinding)
            val adopted = web.ask("do" to "roomAdopt", "epoch" to own.epoch)
            assertEquals(adopted.toString(), "Phone room", adopted["name"])
            val webJoin = web.ask("do" to "sealJoin", "to" to ann.security.binding, "room" to own.id, "id" to "y", "text" to "web asks").obj("sealed")!!
            assertEquals("web asks", ann.security.open(webJoin, joinContext(own.id, "y")))
            own = read(own, web.ask("do" to "roomWrite", "room" to own.id, "text" to "web here").obj("envelope")!!)
            own = ann.security.say(own, "welcome")
            assertEquals("welcome", web.ask("do" to "roomRead", "room" to own.id, "envelope" to own.outbox.last())["text"])
        }
    }
}

/** tools/dm-peer.mjs as a running process. */
internal class WebPeer : AutoCloseable {
    private val process = ProcessBuilder("node", "../tools/dm-peer.mjs", AccountKey.generate().privateKey.hex()).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    private val output = process.inputStream.bufferedReader()
    private val input = process.outputStream.bufferedWriter()

    init { assertEquals("""{"ready":true}""", output.readLine()) }

    fun ask(vararg command: Pair<String, Any?>): Map<String, Any?> {
        input.write(Js.stringify(linkedMapOf(*command)) + "\n")
        input.flush()
        return Js.parseObject(output.readLine() ?: error("The web peer stopped"))
    }

    override fun close() { process.destroy() }
}
