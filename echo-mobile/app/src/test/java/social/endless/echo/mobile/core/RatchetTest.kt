package social.endless.echo.mobile.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class RatchetTest {
    private class Memory : OwnIdentity.Store {
        val files = HashMap<String, String>()
        override fun read(name: String) = files[name]?.let(Js::parseObject)
        override fun write(name: String, value: Map<String, Any?>) { files[name] = Js.stringify(value) }
    }

    private class Person {
        val key = AccountKey.generate()
        val id get() = key.publicKey
        private val memory = Memory()
        val own = OwnIdentity(memory, key)
        private val talks = HashMap<String, Conversation>()

        fun with(other: String) = talks.getOrPut(other) { Conversation(own, id, other, emptyMap()) }

        /** As after closing the app: state goes through its stored form. */
        fun restart() {
            talks.keys.toList().forEach { other ->
                talks[other] = Conversation(OwnIdentity(memory, key), id, other, Js.parseObject(Js.stringify(talks.getValue(other).state)))
            }
        }
    }

    private fun wire(envelope: Envelope) = Envelope.read(Js.parseObject(Js.stringify(envelope.toFields())))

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
    fun hkdfMatchesRfc5869() {
        val okm = hkdf(ByteArray(22) { 0x0b }, ByteArray(0).ifEmptySalt(), "", 42)
        assertEquals("8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8", okm.hex())
    }

    private fun ByteArray.ifEmptySalt(): ByteArray? = if (isEmpty()) null else this

    @Test
    fun keysOffTheCurveAreRefused() {
        val raw = canonicalBase64(P256.generate().public)
        raw[64] = (raw[64].toInt() xor 1).toByte()
        refuses<RejectedMessage> { P256.public(raw.base64()) }
        refuses<RejectedMessage> { P256.public(ByteArray(65).base64()) }
        val a = P256.generate()
        val b = P256.generate()
        assertArrayEquals(P256.agree(a.private, b.public), P256.agree(b.private, a.public))
        val signature = P256.sign(a.private, byteArrayOf(1))
        assertTrue(P256.verify(a.public, byteArrayOf(1), signature))
        assertTrue(!P256.verify(a.public, byteArrayOf(2), signature) && !P256.verify(b.public, byteArrayOf(1), signature))
    }

    @Test
    fun messagesArriveInAnyOrderAndOnlyOnce() {
        val ann = Person()
        val bob = Person()
        val first = ann.with(bob.id).encrypt("one", bob.own.bundle)
        val second = ann.with(bob.id).encrypt("two", null)
        val third = ann.with(bob.id).encrypt("three é 😀", null)
        refuses<RetryMessage> { bob.with(ann.id).decrypt(wire(third)) }
        assertEquals("one", bob.with(ann.id).decrypt(wire(first)))
        assertEquals("three é 😀", bob.with(ann.id).decrypt(wire(third)))
        bob.restart()
        assertEquals("two", bob.with(ann.id).decrypt(wire(second)))
        refuses<DuplicateMessage> { bob.with(ann.id).decrypt(wire(second)) }
        repeat(6) { round ->
            assertEquals("b$round", ann.with(bob.id).decrypt(wire(bob.with(ann.id).encrypt("b$round", null))))
            if (round == 3) { ann.restart(); bob.restart() }
            assertEquals("a$round", bob.with(ann.id).decrypt(wire(ann.with(bob.id).encrypt("a$round", null))))
        }
        assertEquals(ann.with(bob.id).safetyNumber(), bob.with(ann.id).safetyNumber())
    }

    @Test
    fun bothWritingFirstSettlesOnOneSession() {
        val ann = Person()
        val bob = Person()
        val fromAnn = ann.with(bob.id).encrypt("hi bob", bob.own.bundle)
        val fromBob = bob.with(ann.id).encrypt("hi ann", ann.own.bundle)
        assertEquals("hi ann", ann.with(bob.id).decrypt(wire(fromBob)))
        assertEquals("hi bob", bob.with(ann.id).decrypt(wire(fromAnn)))
        repeat(3) {
            assertEquals("x$it", ann.with(bob.id).decrypt(wire(bob.with(ann.id).encrypt("x$it", null))))
            assertEquals("y$it", bob.with(ann.id).decrypt(wire(ann.with(bob.id).encrypt("y$it", null))))
        }
    }

    @Test
    fun changedMessagesAndImpostorsAreRefused() {
        val ann = Person()
        val bob = Person()
        val eve = Person()
        val first = ann.with(bob.id).encrypt("pay 10", bob.own.bundle)
        refuses<RejectedMessage> { bob.with(ann.id).decrypt(first.copy(ct = first.ct.reversed())) }
        refuses<RejectedMessage> { bob.with(eve.id).decrypt(first) }
        // A refused message leaves the conversation usable.
        assertEquals("pay 10", bob.with(ann.id).decrypt(first))
        // Eve cannot pass her own keys off as Ann's.
        refuses<RejectedMessage> { Bundle.verify(eve.own.bundle.fields, ann.id) }
        val mixed = ann.own.bundle.fields + ("spk" to eve.own.bundle.prekey)
        refuses<RejectedMessage> { Bundle.verify(mixed, ann.id) }
    }

    /** Used to end the app, again on every start, because the relay keeps a message until it is taken. */
    @Test
    fun anAnswerWithTheFirstKeyIsRefused() {
        val ann = Person()
        val bob = Person()
        bob.with(ann.id).decrypt(wire(ann.with(bob.id).encrypt("hello", bob.own.bundle)))
        val answer = wire(bob.with(ann.id).encrypt("hi", null))
        for (n in listOf(0L, 3L)) refuses<RejectedMessage> { ann.with(bob.id).decrypt(answer.copy(dh = bob.own.bundle.prekey, n = n)) }
        assertEquals("hi", ann.with(bob.id).decrypt(answer))
    }

    @Test
    fun aNewDeviceNeedsApproval() {
        val ann = Person()
        val bob = Person()
        bob.with(ann.id).decrypt(wire(ann.with(bob.id).encrypt("hello", bob.own.bundle)))
        val newPhone = OwnIdentity(Memory(), ann.key)
        assertNotEquals(ann.own.deviceId, newPhone.deviceId)
        val moved = Conversation(newPhone, ann.id, bob.id, emptyMap())
        val again = wire(moved.encrypt("new phone", bob.own.bundle))
        refuses<ChangedIdentity> { bob.with(ann.id).decrypt(again) }
        bob.with(ann.id).trustAgain()
        assertEquals("new phone", bob.with(ann.id).decrypt(again))
    }

    /** Talks to the web client's real code. Needs Node and the repository's npm packages. */
    @Test
    fun understandsTheWebClient() {
        val script = File("../tools/dm-peer.mjs")
        assumeTrue(System.getenv("ECHO_WEB_PEER") == "1")
        val webKey = AccountKey.generate()
        val process = ProcessBuilder("node", script.path, webKey.privateKey.hex()).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        val output = process.inputStream.bufferedReader()
        val input = process.outputStream.bufferedWriter()
        fun ask(vararg command: Pair<String, Any?>): Map<String, Any?> {
            input.write(Js.stringify(linkedMapOf(*command)) + "\n")
            input.flush()
            return Js.parseObject(output.readLine() ?: error("The web peer stopped"))
        }
        try {
            assertEquals("""{"ready":true}""", output.readLine())
            assertEquals(webKey.publicKey, ask("do" to "account")["account"])
            val web = webKey.publicKey

            // Android starts the conversation.
            val ann = Person()
            fun webBundle() = Bundle.verify(ask("do" to "bundle").obj("bundle")!!, web)
            fun toWeb(person: Person, text: String, peer: Bundle?) {
                val envelope = person.with(web).encrypt(text, peer)
                val reply = ask("do" to "decrypt", "peer" to person.id, "envelope" to envelope.toFields(), "bundle" to person.own.bundle.fields)
                assertEquals(reply.toString(), text, reply["text"])
            }
            fun fromWeb(person: Person, text: String) {
                val reply = ask("do" to "encrypt", "peer" to person.id, "text" to text, "bundle" to person.own.bundle.fields)
                val envelope = reply.obj("envelope") ?: error(reply.toString())
                val read = Envelope.read(envelope)
                assertEquals(text, person.with(web).decrypt(read))
                assertEquals(ask("do" to "digest", "id" to "m1", "sender" to web, "recipient" to person.id, "envelope" to envelope)["digest"],
                    read.digest("m1", web, person.id))
            }
            toWeb(ann, "hello from Android é / 😀", webBundle())
            repeat(3) { fromWeb(ann, "web $it"); toWeb(ann, "android $it", null) }
            assertEquals(ask("do" to "safety", "theirs" to ann.own.bundle.signingKey)["number"], ann.with(web).safetyNumber())

            // The web starts the conversation.
            val bob = Person()
            fromWeb(bob, "hello from the web")
            bob.restart()
            repeat(3) { toWeb(bob, "android $it", null); fromWeb(bob, "web $it") }

            // Both start at once.
            val cat = Person()
            val mine = cat.with(web).encrypt("mine", webBundle())
            fromWeb(cat, "theirs")
            assertEquals("mine", ask("do" to "decrypt", "peer" to cat.id, "envelope" to mine.toFields(), "bundle" to cat.own.bundle.fields)["text"])
            repeat(2) { toWeb(cat, "android $it", null); fromWeb(cat, "web $it") }
        } finally {
            process.destroy()
        }
    }
}
