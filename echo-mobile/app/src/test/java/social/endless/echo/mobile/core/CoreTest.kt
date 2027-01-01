package social.endless.echo.mobile.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CoreTest {
    private val key = AccountKey("01".repeat(32).unhex())
    private val signer = RecordSigner(key)
    private val words = File("src/main/assets/bip39-english.txt").readText().trim().split("\n")

    @Test
    fun jsonMatchesJavaScript() {
        assertEquals(
            """{"a":"x/y \"q\" \\ \n\u0001é😀","b":[1,null,true],"c":{"z":1,"y":0.5}}""",
            Js.stringify(linkedMapOf(
                "a" to "x/y \"q\" \\ \n\u0001é😀", "skip" to Js.Undefined, "b" to listOf(1, null, true),
                "c" to linkedMapOf("z" to 1L, "y" to 0.5),
            )),
        )
        assertEquals("\"\\ud83d\"", Js.stringify("\uD83D"))
        assertEquals("""{"a":{"b":1,"c":2},"z":3}""",
            Js.canonical(mapOf("z" to 3, "a" to mapOf("c" to 2, "b" to 1), "_sig" to "x", "_hash" to "y")))
    }

    @Test
    fun jsonSurvivesARoundTrip() {
        val text = """{"a":[1,-2.5,"\u00e9\\\/"],"b":{},"c":[],"d":false,"e":null}"""
        assertEquals("""{"a":[1,-2.5,"é\\/"],"b":{},"c":[],"d":false,"e":null}""", Js.stringify(Js.parse(text)))
    }

    @Test
    fun brokenJsonIsRefused() {
        listOf("", "{", "[1,]", "{\"a\"}", "nul", "1 2", "\"\\x\"", "\"abc", "[".repeat(100)).forEach { text ->
            assertTrue(text, runCatching { Js.parse(text) }.exceptionOrNull() is Js.ParseException)
        }
    }

    @Test
    fun recoveryPhraseMatchesBip39() {
        val book = PhraseBook(words)
        // Official BIP-39 vectors.
        assertEquals("abandon ".repeat(23) + "art", book.encode(ByteArray(32)))
        assertEquals("zoo ".repeat(23) + "vote", book.encode(ByteArray(32) { -1 }))
        assertEquals("legal winner thank year wave sausage worth useful legal winner thank yellow", book.encode(ByteArray(16) { 0x7f }))
        assertArrayEquals(key.privateKey, book.decode("  " + book.encode(key.privateKey).uppercase().replace(" ", "\n ") + " "))
        assertNull(book.decode("abandon ".repeat(24)))
        assertNull(book.decode("echo echo echo"))
    }

    @Test
    fun signaturesVerifyOnlyForTheirText() {
        val signature = key.sign("hello")
        assertEquals("1b84c5567b126440995d3ed5aaba0565d71e1834604819ff9c17f5e9d5dd078f", key.publicKey)
        assertTrue(verifyText("hello", signature, key.publicKey))
        assertFalse(verifyText("hello!", signature, key.publicKey))
        assertFalse(verifyText("hello", "zz", key.publicKey))
    }

    @Test
    fun proofOfWorkAgreesWithSha256() {
        for (length in listOf(0, 1, 40, 54, 55, 56, 63, 64, 65, 119, 128)) {
            val prefix = "p".repeat(length)
            for (counter in listOf(0L, 7L, 99_999L)) {
                val digest = sha256((prefix + counter).toByteArray())
                val first = digest.take(4).fold(0) { value, byte -> (value shl 8) or (byte.toInt() and 255) }
                assertEquals(Integer.numberOfLeadingZeros(first), ProofOfWork.zeroBits(prefix, counter))
            }
        }
        val found = ProofOfWork.solve("echo:", 14, radix = 16)
        assertTrue(sha256Hex("echo:" + found.toString(16)).startsWith("000"))
    }

    @Test
    fun voteHistoryDetectsChanges() {
        val first = signer.block(Block.genesis, mapOf("pollId" to "p", "choice" to "a"), "a", 1)
        val second = signer.block(first, mapOf("pollId" to "q", "choice" to "b"), "b", 2)
        assertTrue(first.follows(Block.genesis))
        assertTrue(second.follows(first))
        assertFalse(second.copy(voteHash = first.voteHash).follows(first))
        assertFalse(second.follows(Block.genesis))
        assertNotEquals(first.hash, first.copy(actionLabel = "b").hash)
    }

    @Test
    fun commentSignaturesAreChecked() {
        val fields = signer.comment("comment_1_a", "post-1-a", "c-x", "Hi", null, "n", false, 5).fields
        assertEquals(SignatureState.Verified, commentSignature(fields))
        assertEquals(SignatureState.Invalid, commentSignature(fields + ("content" to "Changed")))
        assertEquals(SignatureState.Invalid, commentSignature(fields + ("authorId" to "0".repeat(64))))
        // A valid signature proves nothing about an author who is not named by a key.
        assertEquals(SignatureState.Unsigned, commentSignature(fields + ("authorId" to "admin")))
        assertEquals(SignatureState.Unsigned, commentSignature(fields - "contentSignature"))
    }

    @Test
    fun profilesMustBeSignedByTheirAccount() {
        val id = key.publicKey
        val fields = signer.profile(mapOf("id" to id, "publicKey" to id, "displayName" to "Ann")).fields
        assertEquals("Ann", verifiedProfile(fields + ("_" to "gun"), id)!!["displayName"])
        assertNull(verifiedProfile(fields + ("displayName" to "Eve"), id))
        assertNull(verifiedProfile(fields, "0".repeat(64)))
        assertNull(verifiedProfile(fields - "_sig", id))
    }

    /** Written for `tools/check-records.mjs`, which runs the relay's own validators over them. */
    @Test
    fun exportRecordsForRelayValidators() {
        val now = System.currentTimeMillis()
        val text = "Line one\n\"quoted\" / slash \\ é 😀"
        val post = signer.post("post-$now-aaaaaaaaa", "c-test", "Title & more", text, "quiet-blue-fox", false,
            listOf("img-$now-abc", "img-$now-def"), "data:image/jpeg;base64,AA==", now, listOf("one", "two"))
        val draft = PollDraft("c-test", "Which /one?", text, List(11) { "Option $it" }, 86_400_000, true, true)
        val poll = signer.poll("poll-$now-aaaaaaaaa", draft, "n", true, now)
        val comment = signer.comment("comment_${now}_aaaaaaaaa", post.id, "c-test", text, "comment_1_b", "n", true, now)
        val original = CommentFields(comment.id, post.id, "c-test", key.publicKey, "n", true, text, "comment_1_b", now,
            comment.fields["powNonce"] as Long)
        fun plain(fields: Map<String, Any?>) = fields.filterValues { it !is Link }
        val out = linkedMapOf(
            "post" to plain(post.fields), "poll" to plain(poll.fields),
            "pollOptions" to draft.options.mapIndexed { index, label -> mapOf("id" to "${poll.id}-option-$index", "text" to label) },
            "comment" to plain(comment.fields),
            "edit" to plain(signer.editedComment(original, "Edited $text", now + 1).fields),
            "delete" to plain(signer.deletedComment(original, now + 2).fields),
            "space" to signer.space("test", "Test", text, listOf("Be kind"), "music", now).fields,
            "profile" to signer.profile(mapOf("id" to key.publicKey, "username" to "a", "displayName" to text, "karma" to 0L, "showRealName" to false)).fields,
            "like" to signer.engagement("reaction", "post", post.id, "up", now),
            "view" to signer.engagement("view", "poll", poll.id, "view", now),
            "authorize" to signer.seal(mapOf("type" to "vote-authorize", "pollId" to poll.id, "deviceId" to "d/é"), 18, now),
            "voteEvent" to signer.voteEvent(poll.id, text, "${poll.id}-option-0", "device", true, now),
            "authorization" to signer.requestAuthorization("chat-media", now),
            "socketProof" to signer.socketProof("nonce", "peer"),
            "block" to signer.block(Block.genesis, mapOf("pollId" to poll.id, "choice" to text, "timestamp" to now, "deviceId" to "d"), text, now).toFields(),
            "blockVote" to mapOf("pollId" to poll.id, "choice" to text, "timestamp" to now, "deviceId" to "d"),
        )
        File("build/records").mkdirs()
        File("build/records/records.json").writeText(Js.stringify(out))
    }
}
