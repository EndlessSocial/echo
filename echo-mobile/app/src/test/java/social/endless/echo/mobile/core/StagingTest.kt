package social.endless.echo.mobile.core

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/**
 * Real writes against a pair of relays running on this computer. Skipped unless
 * ECHO_STAGE_API and ECHO_STAGE_GRAPH are set. See README.md. Never point these at public relays.
 */
class StagingTest {
    @get:Rule val folder = TemporaryFolder()

    private val api = System.getenv("ECHO_STAGE_API").orEmpty()
    private val graph = System.getenv("ECHO_STAGE_GRAPH").orEmpty()
    private val relays by lazy { Relays(RelayAddresses(api, graph)) }

    @Before
    fun onlyLocal() {
        assumeTrue(api.startsWith("http://127.0.0.1:") && graph.startsWith("http://127.0.0.1:"))
    }

    private inner class Person(name: String, relays: Relays = this@StagingTest.relays, spaceKey: (String) -> ByteArray? = { null }) {
        val dir: File = folder.newFolder(name)
        val key = AccountKey.generate()
        val signer = RecordSigner(key)
        val ledger = Ledger(JsonFile(File(dir, "chain.json")))
        val outbox = Outbox(relays, ledger, JsonFile(File(dir, "outbox.json")), dir, "device-" + randomId(), { signer }, spaceKey = spaceKey)

        suspend fun send(kind: String, input: Map<String, Any?>): Job {
            val id = outbox.add(kind, input).id
            repeat(8) {
                outbox.run()
                // Relays allow a few new items a minute from one address, and these tests need more.
                if (outbox.unfinished) { delay(15_000); outbox.retry(id) }
            }
            return outbox.state.value.first { it.id == id }
        }

        suspend fun sent(kind: String, input: Map<String, Any?>): Job =
            send(kind, input).also { assertEquals(it.error, JobState.Sent, it.state) }

        fun vote(poll: String, space: String, index: Long): Map<String, Any?> {
            val option = "$poll-option-$index"
            ledger.vote(signer, poll, "Q", "Option $index", listOf(option), "d", "code", System.currentTimeMillis())
            return mapOf("target" to poll, "communityId" to space, "optionIndexes" to listOf(index), "optionCount" to 2)
        }
    }

    private suspend fun space(person: Person): String {
        val name = "stage-" + randomId()
        person.sent("space", mapOf("name" to name, "displayName" to "Stage $name", "description" to "Local", "rules" to listOf("Be kind")))
        return "c-$name"
    }

    @Test
    fun callSignalsArriveAndAreTakenOffTheRelay() = runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        try {
            val annKey = AccountKey.generate()
            val bobKey = AccountKey.generate()
            val ann = GraphCallSignals(relays, annKey, scope, { emptySet() })
            val bob = GraphCallSignals(relays, bobKey, scope, { setOf(annKey.publicKey) })
            val heard = java.util.Collections.synchronizedList(ArrayList<CallSignal>())
            scope.launch { bob.received.collect { heard += it } }
            bob.start()
            delay(500)
            val id = randomBytes(16).hex()
            assertTrue(ann.send(bobKey.publicKey, "call-invite", id, meta = mapOf("video" to false)))
            until("invited") { heard.any { it.kind == "call-invite" && it.from == annKey.publicKey } }
            repeat(5) { ann.send(bobKey.publicKey, "call-ice", id, candidate = mapOf("candidate" to "$it")) }
            until("all candidates") { heard.size == 6 }
            assertEquals((0..4).map { "$it" }, heard.drop(1).map { it.candidate!!["candidate"] })
            val inbox = "$NAMESPACE/server-config/rtc-signal/" + bobKey.publicKey
            until("taken off") { runBlocking { relays.node(inbox) }.orEmpty().filterKeys { it != "_" && it != "open" }.values.all { it == null } }
            assertTrue(heard.all { it.from == annKey.publicKey })
            // A stranger is not heard, and sees no sign that anybody is there.
            val eveKey = AccountKey.generate()
            GraphCallSignals(relays, eveKey, scope, { emptySet() }).send(bobKey.publicKey, "call-invite", id)
            delay(1_500)
            assertEquals(6, heard.size)
            assertEquals(1, relays.node(inbox)!!.count { it.key.startsWith(eveKey.publicKey.take(8)) && it.value != null })
            bob.stop()
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
        }
    }

    @Test
    fun privateSpacesStayPrivate() = runBlocking {
        val name = "private-" + randomBytes(8).hex()
        val id = "c-$name"
        val secret = randomBytes(32)
        val ann = Person("ann-den", spaceKey = { if (it == id) secret else null })
        ann.sent("space", mapOf("name" to name, "displayName" to "SECRET den", "description" to "SECRET", "rules" to emptyList<String>(), "private" to true))
        val joined = SpaceCrypto.openSpace(relays.node("$NAMESPACE/communities/$id")!!, secret, false)!!
        assertEquals("SECRET den", joined.name)
        val post = ann.sent("post", mapOf("communityId" to id, "title" to "SECRET title", "content" to "SECRET body", "private" to true)).recordId
        val poll = ann.sent("poll", mapOf("communityId" to id, "question" to "SECRET question", "options" to listOf("SECRET a", "SECRET b"),
            "duration" to 3_600_000L, "private" to true)).recordId
        val reply = ann.sent("comment", mapOf("target" to post, "communityId" to id, "content" to "SECRET reply", "publicName" to "SECRET Ann", "private" to true)).recordId
        ann.sent("vote", ann.vote(poll, id, 1))

        val raw = Js.stringify(relays.get("/api/feed?limit=25&dataVersion=v5&communityIds=$id").body)
        assertTrue(raw.contains(post) && raw.contains(poll))
        val stored = listOf("posts/$post", "polls/$poll", "comments/$reply").map { relays.node("$NAMESPACE/$it")!! }
        assertFalse((raw + stored).contains("SECRET"))

        suspend fun read(key: ByteArray): social.endless.echo.mobile.FeedState {
            val page = org.json.JSONObject(raw)
            val missing = social.endless.echo.mobile.unlockFeed(page, id, key) { relays.node(it) }
            return social.endless.echo.mobile.parseFeed(page, sealed = true).copy(unreadable = missing)
        }
        val mine = read(secret).entries.associateBy { it.id }
        assertEquals("SECRET body", mine.getValue(post).body)
        assertEquals("SECRET question", mine.getValue(poll).title)
        assertEquals(listOf("SECRET a", "SECRET b"), mine.getValue(poll).options)
        assertEquals(listOf(0L, 1L), mine.getValue(poll).resultsAfterVoting!!.map { it.votes })
        val stranger = read(randomBytes(32))
        assertTrue(stranger.entries.isEmpty())
        assertEquals(2, stranger.unreadable)

        val seen = social.endless.echo.mobile.readComment(stored[2], post, id) { if (it == id) secret else null }!!
        assertEquals("SECRET reply", seen.content)
        assertNull(social.endless.echo.mobile.readComment(stored[2], post))
        assertNull("a key for another space", social.endless.echo.mobile.readComment(stored[2], post, "c-other") { secret })
        ann.sent("delete", mapOf("target" to reply))
        val gone = relays.node("$NAMESPACE/comments/$reply")!!
        assertEquals(true, gone["deleted"])
        assertFalse(gone.toString().contains("SECRET"))

        // Without the key nothing may leave in the open, whether the app still knows that the space is private or not.
        val bob = Person("bob-den")
        listOf(true, false).forEach { known ->
            val refused = bob.send("post", mapOf("communityId" to id, "title" to "PLAIN", "content" to "x", "private" to known))
            assertEquals(JobState.Failed, refused.state)
        }
        assertFalse(Js.stringify(relays.get("/api/feed?limit=26&dataVersion=v5&communityIds=$id").body).contains("PLAIN"))
    }

    @Test
    fun postWithPhotoReachesTheFeed() = runBlocking {
        val ann = Person("ann")
        val space = space(ann)
        File(ann.dir, "a.jpg").writeBytes(ByteArray(900) { it.toByte() })
        val job = ann.sent("post", mapOf("communityId" to space, "title" to "Hello / world", "content" to "Text \"q\" é 😀",
            "photos" to listOf("a.jpg"), "tags" to listOf("one")))
        assertFalse("sent photos are cleaned up", File(ann.dir, "a.jpg").exists())
        val stored = relays.node("$NAMESPACE/posts/${job.recordId}")!!
        assertEquals("Hello / world", stored["title"])
        assertNotNull(relays.node("images/" + stored.text("imageIPFS")))
        assertTrue(ids("/api/feed?limit=50&dataVersion=v5&communityIds=$space").contains(job.recordId))
        // Somebody else cannot rewrite it.
        val forged = Person("eve").signer.post(job.recordId, space, "Forged", "x", "n", false, emptyList(), null, System.currentTimeMillis())
        runCatching { relays.put(forged.puts) }
        delay(800)
        assertEquals("Hello / world", relays.node("$NAMESPACE/posts/${job.recordId}")!!["title"])
    }

    @Test
    fun votesAreCountedOncePerPerson() = runBlocking {
        val ann = Person("ann")
        val bob = Person("bob")
        val space = space(ann)
        val poll = ann.sent("poll", mapOf("communityId" to space, "question" to "Which?", "description" to "",
            "options" to listOf("Red", "Blue"), "duration" to 86_400_000L, "multiple" to false, "resultsFirst" to true)).recordId
        ann.sent("vote", ann.vote(poll, space, 0))
        bob.sent("vote", bob.vote(poll, space, 1))
        delay(600)
        val root = "$NAMESPACE/polls/$poll"
        assertEquals(mapOf(ann.key.publicKey to true), relays.node("$root/options/0/voters"))
        assertEquals(mapOf(bob.key.publicKey to true), relays.node("$root/options/1/voters"))
        assertEquals(2L, relays.node(root)!!["totalVotes"])
        assertEquals(1L, relays.node("$NAMESPACE/communities/$space/polls/$poll/options/1")!!["votes"])
        // The same person on a second device that does not know about the first vote.
        ann.ledger.release(poll)
        val second = ann.send("vote", ann.vote(poll, space, 1))
        assertEquals(JobState.Failed, second.state)
        assertNull("a refused vote leaves no receipt", ann.ledger.receipt(poll))
        assertEquals(2L, relays.node(root)!!["totalVotes"])
    }

    @Test
    fun commentsCanBeEditedAndDeletedByTheirAuthorOnly() = runBlocking {
        val ann = Person("ann")
        val bob = Person("bob")
        val space = space(ann)
        val post = ann.sent("post", mapOf("communityId" to space, "title" to "Thread", "content" to "")).recordId
        val comment = bob.sent("comment", mapOf("target" to post, "communityId" to space, "content" to "First")).recordId
        val reply = ann.sent("comment", mapOf("target" to post, "communityId" to space, "content" to "Second", "parentId" to comment)).recordId
        assertEquals(comment, relays.node("$NAMESPACE/comments/$reply")!!["parentId"])
        delay(500)
        assertEquals(2L, relays.node("$NAMESPACE/posts/$post")!!["commentCount"])
        bob.sent("edit", mapOf("target" to comment, "content" to "Changed"))
        val edited = relays.node("$NAMESPACE/comments/$comment")!!
        assertEquals("Changed", edited["content"])
        assertEquals(SignatureState.Verified, commentSignature(edited))
        assertEquals(JobState.Failed, ann.send("edit", mapOf("target" to comment, "content" to "Hijack")).state)
        bob.sent("delete", mapOf("target" to comment))
        assertEquals(true, relays.node("$NAMESPACE/comments/$comment")!!["deleted"])
    }

    @Test
    fun likesAndProfilesAreAccepted() = runBlocking {
        val ann = Person("ann")
        val space = space(ann)
        val post = ann.sent("post", mapOf("communityId" to space, "title" to "Like me", "content" to "")).recordId
        val up = mapOf("target" to post, "targetType" to "post", "value" to "up")
        ann.sent("react", up)
        ann.sent("react", up + ("value" to "none"))
        ann.sent("react", up)
        val tally = relays.get("/api/vote-tally?ids=$post")
        assertTrue(Js.stringify(tally.body), Js.stringify(tally.body).contains("1"))
        ann.sent("profile", mapOf("id" to ann.key.publicKey, "username" to "ann", "displayName" to "Ann", "bio" to "Hi", "showRealName" to false))
        assertEquals("Ann", relays.node("$NAMESPACE/users/${ann.key.publicKey}")!!["displayName"])
    }

    @Test
    fun workSurvivesAnUnreachableRelayAndARestart() = runBlocking {
        val ann = Person("ann")
        val space = space(ann)
        val offline = Relays(RelayAddresses("http://127.0.0.1:9", "http://127.0.0.1:9"))
        val store = JsonFile(File(ann.dir, "later.json"))
        val first = Outbox(offline, ann.ledger, store, ann.dir, "d", { ann.signer })
        first.add("post", mapOf("communityId" to space, "title" to "Written offline", "content" to ""))
        assertFalse(first.run())
        assertEquals(JobState.Waiting, first.state.value.single().state)
        val restarted = Outbox(relays, ann.ledger, store, ann.dir, "d", { ann.signer }, clock = { System.currentTimeMillis() + 60_000 })
        assertTrue(restarted.run())
        assertNotNull(relays.node("$NAMESPACE/posts/" + restarted.state.value.single().recordId))
    }

    @Test
    fun anotherAccountNeverSendsSomebodyElsesWork() = runBlocking {
        val ann = Person("ann")
        val bob = Person("bob")
        val space = space(ann)
        var current = ann.signer
        val outbox = Outbox(relays, ann.ledger, JsonFile(File(ann.dir, "shared.json")), ann.dir, "d", { current })
        outbox.add("post", mapOf("communityId" to space, "title" to "By Ann", "content" to ""))
        current = bob.signer
        assertTrue(outbox.run())
        assertEquals(JobState.Waiting, outbox.state.value.single().state)
        // Nobody can take over an existing space either.
        assertEquals(JobState.Failed, bob.send("space", mapOf("name" to space.removePrefix("c-"), "displayName" to "Mine", "description" to "")).state)
    }

    @Test
    fun attachmentsAreReadableOnlyWithTheirMessage() = runBlocking {
        val ann = RecordSigner(AccountKey.generate())
        val content = ByteArray(5_000) { (it * 7).toByte() }
        val message = Attachment.send(relays, ann, content, "image/jpeg", "a.jpg").toMessage()
        val cache = folder.newFolder("cache")
        val read = Attachment.read(message)!!
        assertTrue(content.contentEquals(read.open(relays, cache)))
        assertTrue(content.contentEquals(read.open(Relays(RelayAddresses("http://127.0.0.1:9", graph)), cache)))
        assertFalse(content.contentEquals(File(cache, read.id).readBytes()))
        val renamed = Attachment.read(message.replace("a.jpg", "b.exe"))!!
        assertTrue(runCatching { renamed.open(relays, cache) }.exceptionOrNull() is IOException)
        val key = Js.parseObject(message).obj("media")!!.text("mediaKey")
        listOf("AAAA", "", "no base64!").forEach { assertNull(Attachment.read(message.replace(key, it))) }
        assertNull(Attachment.read("{\"_file\":true,\"media\":{\"mediaId\":\"../../x\"}}"))
    }

    private fun messenger(key: AccountKey, dir: File, scope: kotlinx.coroutines.CoroutineScope, clock: () -> Long = System::currentTimeMillis) =
        Messenger(relays, key, EncryptedStore(dir, ByteArray(32) { 7 }), scope, clock)

    private suspend fun until(what: String, condition: () -> Boolean) {
        repeat(150) {
            if (condition()) return
            delay(100)
        }
        throw AssertionError("Timed out: $what")
    }

    @Test
    fun roomsWorkWithTheirOwnerOffline() = runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        fun keeper(key: AccountKey, dir: File, relays: Relays = this@StagingTest.relays): RoomKeeper {
            val store = EncryptedStore(dir, ByteArray(32) { 7 })
            return RoomKeeper(relays, OwnIdentity(store, key), store, scope)
        }
        suspend fun eventually(what: String, rooms: List<RoomKeeper>, id: String, condition: () -> Boolean) {
            repeat(25) {
                rooms.forEach { it.sync(id) }
                if (condition()) return
                delay(200)
            }
            throw AssertionError("Timed out: $what")
        }
        try {
            val annKey = AccountKey.generate()
            val annDir = folder.newFolder("ann-room")
            val ann = keeper(annKey, annDir)
            val bob = keeper(AccountKey.generate(), folder.newFolder("bob-room"))
            val cat = keeper(AccountKey.generate(), folder.newFolder("cat-room"))
            val id = ann.create("Riders", "At night")
            assertEquals(id, RoomKeeper.roomFrom("https://endless.social/join/chatroom/" + urlEncode(id) + "#epoch-v1"))
            until("room stored") { runBlocking { relays.node("$NAMESPACE/chatrooms/$id") } != null }
            assertFalse(bob.join(id, "Bob"))
            assertFalse(cat.join(id, "Cat"))
            eventually("two requests", listOf(ann), id) { ann.rooms.value[id]!!.requests.size == 2 }
            ann.rooms.value[id]!!.requests.forEach { ann.answer(id, it, accept = true) }
            eventually("both in", listOf(bob, cat), id) { listOf(bob, cat).all { it.rooms.value[id]!!.member } }
            assertEquals("Riders", bob.rooms.value[id]!!.name)

            // The owner is away, and the others go on.
            bob.send(id, "Who rides?", "Bob")
            eventually("cat reads", listOf(bob, cat), id) { cat.rooms.value[id]!!.items.any { it.text == "Who rides?" } }
            assertEquals(1, cat.unread(cat.rooms.value[id]!!))
            val message = cat.rooms.value[id]!!.items.single().row.id
            cat.send(id, "", "Cat", mapOf("k" to "react", "target" to message, "emoji" to "👍"))
            eventually("bob sees it", listOf(cat, bob), id) { bob.rooms.value[id]!!.items.single().reactions["👍"]?.first == 1 }
            val back = keeper(annKey, annDir)
            eventually("ann catches up", listOf(back), id) { back.rooms.value[id]!!.items.singleOrNull()?.reactions?.isNotEmpty() == true }

            cat.leave(id)
            eventually("cat is out", listOf(back), id) { back.rooms.value[id]!!.state!!.members.size == 2 }
            bob.sync(id)
            bob.send(id, "Just us", "Bob")
            eventually("ann reads", listOf(bob, back), id) { back.rooms.value[id]!!.items.any { it.text == "Just us" } }
            // With the connection open, news arrive without asking.
            bob.start()
            back.start()
            back.send(id, "Live", "Ann")
            until("bob hears at once") { bob.rooms.value[id]!!.items.any { it.text == "Live" } }
            bob.stop()
            back.stop()
            // Closing without a connection must still reach everybody later, even though the room is gone here.
            val offline = keeper(annKey, annDir, Relays(RelayAddresses("http://127.0.0.1:1", "http://127.0.0.1:1")))
            offline.leave(id)
            assertTrue(offline.rooms.value.isEmpty() && offline.unsent)
            val again = keeper(annKey, annDir)
            assertTrue(again.unsent)
            again.poll()
            assertFalse(again.unsent)
            eventually("closed", listOf(bob), id) { !bob.rooms.value[id]!!.member }
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
        }
    }

    /** A modified client can reuse message ids. Every row still needs its own. */
    @Test
    fun repeatedMessageIdsStayApart() = runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        val bobKey = AccountKey.generate()
        val eveKey = AccountKey.generate()
        val bob = messenger(bobKey, folder.newFolder("bob-ids"), scope)
        try {
            bob.start()
            until("bob online") { bob.status.value == Messenger.Status.Online }
            val memory = HashMap<String, Map<String, Any?>>()
            val own = OwnIdentity(object : OwnIdentity.Store {
                override fun read(name: String) = memory[name]
                override fun write(name: String, value: Map<String, Any?>) { memory[name] = value }
            }, eveKey)
            val talk = Conversation(own, eveKey.publicKey, bobKey.publicKey, emptyMap())
            val bundle = Bundle.verify(relays.get("/api/signal-bundle/" + bobKey.publicKey).body, bobKey.publicKey)
            var registered = false
            val socket = relays.openApiSocket(object : okhttp3.WebSocketListener() {
                override fun onMessage(webSocket: okhttp3.WebSocket, text: String) {
                    val frame = Js.parseObject(text)
                    if (frame["type"] == "welcome") webSocket.send(Js.stringify(Relays.registration(RecordSigner(eveKey), "eve-peer", frame.text("regNonce"))))
                    if (frame["type"] == "registered") registered = true
                }
            })
            until("eve online") { registered }
            listOf("first" to bundle, "first" to null, "other" to null).forEach { (text, peer) ->
                socket.send(Js.stringify(mapOf("type" to "chat-message", "recipientId" to bobKey.publicKey, "messageId" to "msg-same",
                    "from" to eveKey.publicKey, "timestamp" to System.currentTimeMillis()) + talk.encrypt(text, peer).toFields()))
            }
            until("bob has them") { bob.chats.value[eveKey.publicKey]?.messages?.any { it.text == "other" } == true }
            socket.send(Js.stringify(mapOf("type" to "chat-message", "recipientId" to bobKey.publicKey, "messageId" to "in-reserved",
                "from" to eveKey.publicKey, "timestamp" to System.currentTimeMillis()) + talk.encrypt("third", null).toFields()))
            until("bob has the third") { bob.chats.value[eveKey.publicKey]!!.messages.any { it.text == "third" } }
            val rows = bob.chats.value[eveKey.publicKey]!!.messages
            assertFalse(rows.any { it.id == "in-reserved" })
            assertEquals(listOf("first", "other", "third"), rows.filter(ChatMessage::visible).map(ChatMessage::text))
            assertEquals(rows.size, rows.map(ChatMessage::id).toSet().size)
            socket.cancel()
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
        }
    }

    @Test
    fun messagesReachOfflinePeopleAndAreConfirmed() = runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        val annKey = AccountKey.generate()
        val bobKey = AccountKey.generate()
        val annDir = folder.newFolder("ann-chat")
        val bobDir = folder.newFolder("bob-chat")
        val ann = messenger(annKey, annDir, scope)
        val bob = messenger(bobKey, bobDir, scope)
        try {
            bob.start()
            until("bob online") { bob.status.value == Messenger.Status.Online }
            bob.stop()
            ann.start()
            ann.open(bobKey.publicKey, "Bob")
            ann.send(bobKey.publicKey, "You are offline é 😀")
            until("relay has it") { ann.chats.value[bobKey.publicKey]!!.messages.single().delivery == Delivery.OnRelay }
            // A new process with the same files.
            val back = messenger(bobKey, bobDir, scope)
            back.start()
            until("bob got it") { back.chats.value[annKey.publicKey]?.messages?.any { it.text == "You are offline é 😀" } == true }
            until("ann knows") { ann.chats.value[bobKey.publicKey]!!.messages.first(ChatMessage::visible).delivery == Delivery.Delivered }
            assertEquals(1, back.chats.value[annKey.publicKey]!!.unread)
            repeat(3) { round ->
                back.send(annKey.publicKey, "b$round")
                until("ann got b$round") { ann.chats.value[bobKey.publicKey]!!.messages.any { it.text == "b$round" } }
                ann.send(bobKey.publicKey, "a$round")
                until("bob got a$round") { back.chats.value[annKey.publicKey]!!.messages.any { it.text == "a$round" } }
            }
            until("all confirmed") { back.chats.value[annKey.publicKey]!!.messages.filter { it.visible && it.outgoing }.all { it.delivery == Delivery.Delivered } }
            assertEquals(ann.chats.value[bobKey.publicKey]!!.safetyNumber, back.chats.value[annKey.publicKey]!!.safetyNumber)
            assertEquals(4, back.chats.value[annKey.publicKey]!!.messages.count { it.visible && !it.outgoing })
            val files = annDir.listFiles()!!.joinToString { String(it.readBytes(), Charsets.ISO_8859_1) + it.name }
            assertFalse(files.contains("offline") || files.contains(bobKey.publicKey))

            // The same account on a second phone does not take over by itself.
            val second = messenger(annKey, folder.newFolder("ann-two"), scope)
            second.start()
            until("second phone waits") { second.status.value == Messenger.Status.OtherDevice }
            ann.stop()
            second.useThisDevice()
            until("second phone online") { second.status.value == Messenger.Status.Online }
            second.send(bobKey.publicKey, "New phone")
            until("bob is asked") { back.chats.value[annKey.publicKey]!!.identityChanged }
            assertFalse(back.chats.value[annKey.publicKey]!!.messages.any { it.text == "New phone" })
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
        }
    }

    private suspend fun ids(path: String): List<String> {
        repeat(8) {
            val items = (relays.get(path).body["items"] as? List<*>).orEmpty().mapNotNull { it.asFields()?.obj("data")?.text("id") }
            if (items.isNotEmpty()) return items
            delay(500)
        }
        throw IOException("Nothing in the feed")
    }
}
