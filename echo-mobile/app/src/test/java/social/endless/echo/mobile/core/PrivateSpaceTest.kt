package social.endless.echo.mobile.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class PrivateSpaceTest {
    private val signer = RecordSigner(AccountKey.generate())
    private val key = ByteArray(32) { it.toByte() }
    private val other = ByteArray(32) { 7 }
    private val draft = PollDraft("c-den", "SECRETQ", "SECRETD", listOf("SECRETA", "SECRETB"), 3_600_000, false, true)

    private fun post() = signer.post("post-1", "c-den", "SECRETTITLE", "SECRETBODY", "SECRETNAME", true, emptyList(), null, 1_800_000_000_000)
    private fun comment() = signer.comment("comment_1", "post-1", "c-den", "SECRETREPLY", null, "SECRETNAME", true, 1_800_000_000_000)
    private fun sealedPoll() = SpaceCrypto.sealPoll(signer.poll("poll-1", draft, "SECRETNAME", true, 1_800_000_000_000), draft, "SECRETNAME", key)

    @Suppress("UNCHECKED_CAST")
    private fun options(record: SignedRecord) = (0..1).map { record.puts[0].getValue("$NAMESPACE/polls/poll-1/options/$it") as Map<String, Any?> }

    @Test
    fun ownKeyDerivationMatchesThePlatform() {
        val spec = javax.crypto.spec.PBEKeySpec("correct horse é".toCharArray(), "c-ainterpoll-v2".toByteArray(), 1_000, 256)
        val expected = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        org.junit.Assert.assertArrayEquals(expected, SpaceCrypto.pbkdf2("correct horse é".toByteArray(), "c-ainterpoll-v2".toByteArray(), 1_000))
    }

    @Test fun nothingReadableIsPublished() {
        val space = signer.privateSpace("den", "SECRETSPACE", "SECRETD", listOf("SECRETRULE"), null, key, false, 1_800_000_000_000)
        listOf(space, SpaceCrypto.sealPost(post(), key), sealedPoll(), SpaceCrypto.sealComment(comment(), key)).forEach {
            val published = it.puts.toString() + it.fields + it.expected
            assertFalse(published, published.contains("SECRET"))
        }
    }

    @Test fun readsBackOnlyWithTheRightKeyAndUnchangedBytes() {
        val post = SpaceCrypto.sealPost(post(), key)
        assertEquals("SECRETBODY", SpaceCrypto.openPost(post.fields, key)?.get("content"))
        assertNull(SpaceCrypto.openPost(post.fields, other))
        val sealed = post.fields["encryptedContent"] as String
        val changed = sealed.take(20) + (if (sealed[20] == 'A') 'B' else 'A') + sealed.drop(21)
        assertNull(SpaceCrypto.openPost(post.fields + ("encryptedContent" to changed), key))
        assertNull(SpaceCrypto.openPost(post.fields + ("createdAt" to 1L), key))
        val reply = SpaceCrypto.sealComment(comment(), key)
        assertEquals("SECRETREPLY", SpaceCrypto.openComment(reply.fields, key)?.get("content"))
        assertNull(SpaceCrypto.openComment(reply.fields, other))
        val poll = sealedPoll()
        val opened = SpaceCrypto.openPoll(poll.fields, options(poll), key)
        assertNotNull(opened)
        assertEquals(listOf("SECRETA", "SECRETB"), opened!!.second.map { it["text"] })
        assertNull(SpaceCrypto.openPoll(poll.fields, options(poll), other))
    }

    @Test fun aRetryIsTheSameRecord() {
        assertEquals(SpaceCrypto.sealPost(post(), key).fields, SpaceCrypto.sealPost(post(), key).fields)
        assertEquals(sealedPoll().puts, sealedPoll().puts)
        val prefix = ProofOfWork.contentPrefix("post", "post-9", 1, "a")
        assertEquals(1, (1..25).map { ProofOfWork.solve(prefix, 10, workers = 1 + it % 4) }.toSet().size)
    }

    @Test fun inviteLinksRoundTrip() {
        val link = SpaceCrypto.inviteLink("c-den", key)
        val (space, parsed) = SpaceCrypto.parseInvite(link)!!
        assertEquals("c-den", space)
        assertTrue(parsed.contentEquals(key))
        assertNull(SpaceCrypto.parseInvite(link.substringBefore('#')))
    }

    @Test fun theVaultKeepsKeysAndNeverOverwritesWhatItCannotRead() {
        var file: ByteArray? = null
        fun open() = SpaceVault({ file }) { file = it }
        open().add(PrivateSpace("c-den", key.base64(), "Den", "d", listOf("r"), true))
        assertTrue(open().key("c-den")!!.contentEquals(key))
        open().remove("c-den")
        assertNull(open().key("c-den"))
        assertTrue("a draft for a space that was left must not go out in the open", open().isPrivate("c-den"))
        file = "broken".toByteArray()
        try {
            open().add(PrivateSpace("c-x", key.base64(), "X", "", emptyList(), false))
            org.junit.Assert.fail("Overwrote a vault")
        } catch (_: java.security.GeneralSecurityException) {
        }
        assertEquals("broken", String(file!!))
    }

    @Test fun spaceLinksAreRecognised() {
        assertEquals("c-den", SpaceCrypto.spaceFrom(SpaceCrypto.inviteLink("c-den", key)))
        assertEquals("c-den", SpaceCrypto.spaceFrom("https://endless.social/community/c-den?x=1"))
        assertEquals("c-den", SpaceCrypto.spaceFrom(" c-den "))
        assertNull(SpaceCrypto.spaceFrom("https://endless.social/post/post-1"))
        assertNull(SpaceCrypto.spaceFrom("c-den/../../users/x"))
    }

    @Test fun agreesWithTheWebClient() {
        assumeTrue(System.getenv("ECHO_WEB_PEER") == "1")
        WebPeer().use { web ->
            assertEquals(SpaceCrypto.passwordKey("  correct horse battery  ", "c-den").base64(),
                web.ask("do" to "spacePassword", "password" to "correct horse battery", "id" to "c-den")["key"])
            val post = SpaceCrypto.sealPost(post(), key)
            val read = web.ask("do" to "spaceOpen", "key" to key.base64(), "sealed" to post.fields["encryptedContent"],
                "tag" to post.fields["authTag"], "fields" to listOf("post-1", "1800000000000", signer.accountId))
            assertEquals(true, read["valid"])
            assertEquals("SECRETBODY", Js.parseObject(read["text"] as String)["content"])
            // Written by the web's own code, read here.
            val secret = Js.stringify(post().fields.filterKeys {
                it in listOf("title", "content", "authorId", "authorName", "authorShowRealName", "authorPubkey", "contentSignature")
            })
            val made = web.ask("do" to "spaceSeal", "key" to key.base64(), "text" to secret,
                "fields" to listOf("post-1", "1800000000000", signer.accountId))
            val record = post.fields + ("encryptedContent" to made["sealed"] as String) + ("authTag" to made["tag"] as String)
            assertEquals("SECRETTITLE", SpaceCrypto.openPost(record, key)?.get("title"))
        }
    }
}
