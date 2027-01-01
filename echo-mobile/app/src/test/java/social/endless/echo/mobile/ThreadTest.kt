package social.endless.echo.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import social.endless.echo.mobile.core.AccountKey
import social.endless.echo.mobile.core.Attachment
import social.endless.echo.mobile.core.CommentFields
import social.endless.echo.mobile.core.Job
import social.endless.echo.mobile.core.JobState
import social.endless.echo.mobile.core.JsonFile
import social.endless.echo.mobile.core.LocalCipher
import social.endless.echo.mobile.core.Receipt
import social.endless.echo.mobile.core.RecordSigner

class ThreadTest {
    private fun comment(id: String, at: Long, parent: String? = null, deleted: Boolean = false) =
        Comment(id, parent, "a", "Ann", "text", at, deleted = deleted)

    private fun rows(vararg comments: Comment) = arrangeComments(comments.toList()).map { it.comment.id to it.depth }

    @Test fun repliesFollowTheirParent() {
        assertEquals(listOf("new" to 0, "old" to 0, "r1" to 1, "r2" to 1, "deep" to 2),
            rows(comment("r2", 5, "old"), comment("old", 1), comment("deep", 6, "r2"), comment("new", 3), comment("r1", 4, "old")))
    }

    @Test fun deletedCommentsStayOnlyWhileTheyHoldReplies() {
        assertEquals(listOf("gone" to 0, "reply" to 1),
            rows(comment("gone", 1, deleted = true), comment("reply", 2, "gone"), comment("empty", 3, deleted = true)))
    }

    @Test fun circlesAndMissingParentsDoNotHideAnything() {
        assertEquals(setOf("a", "b", "orphan"), rows(comment("a", 1, "b"), comment("b", 2, "a"), comment("orphan", 3, "never-seen")).map { it.first }.toSet())
    }

    @Test fun commentsOfOtherThreadsAndChangedOnesAreDropped() {
        val fields = mapOf("id" to "c1", "postId" to "post-1", "content" to "Hi", "authorId" to "a", "createdAt" to 5L)
        assertNull(readComment(fields, "post-2"))
        assertNull(readComment(fields + ("isEncrypted" to true), "post-1"))
        val key = "a".repeat(64)
        assertNull(readComment(fields + mapOf("authorId" to key, "authorPubkey" to key, "contentSignature" to "0".repeat(128)), "post-1"))
    }

    @Test fun onlyTheAuthorCanDelete() {
        val key = AccountKey.generate()
        val signer = RecordSigner(key)
        val record = signer.comment("comment_5_a", "post-1", "c-a", "Hi", null, "n", false, 5)
        val original = CommentFields(record.id, "post-1", "c-a", key.publicKey, "n", false, "Hi", null, 5, 1)
        val gone: Map<String, Any?> = signer.deletedComment(original, 9).fields
        assertTrue(readComment(gone, "post-1")!!.deleted)
        assertNull(readComment(record.fields + ("deleted" to true) + ("editSignature" to "0".repeat(128)), "post-1"))
        assertNull(readComment(gone + ("id" to "comment_6_b"), "post-1"))
        assertNull(readComment(gone + ("authorId" to "0".repeat(64)), "post-1"))
        assertNull(readComment(record.fields + ("deleted" to true), "post-1"))
        // An edit is signed the same way but is no deletion.
        assertNull(readComment(signer.editedComment(original, "Ho", 9).fields + ("deleted" to true), "post-1"))
    }

    @Test fun storedFilesAreSealedAndOldOnesConverted() {
        val file = java.io.File.createTempFile("echo", ".json")
        try {
            JsonFile(file).write(mapOf("title" to "secret plan"))
            assertTrue("secret plan" in file.readText())
            val cipher = LocalCipher(ByteArray(32) { 1 })
            assertEquals("secret plan", JsonFile(file, cipher).read()!!["title"])
            assertFalse("secret plan" in file.readText())
            assertEquals("secret plan", JsonFile(file, cipher).read()!!["title"])
            assertNull(JsonFile(file, LocalCipher(ByteArray(32) { 2 })).read())
            assertTrue(java.io.File(file.path + ".damaged").delete())
        } finally {
            file.delete()
        }
    }

    private val poll = FeedEntry("poll:p", "p", "poll", "Q", "", "Ann", listOf("Red", "Blue"), optionIds = listOf("r", "b"),
        resultsAfterVoting = listOf(PollTally("Red", 3), PollTally("Blue", 1)), voting = Voting.Open, expiresAt = 1_000)
    private val receipt = Receipt("p", "Q", "Blue", listOf("b"), "code", 1, at = 500)

    @Test fun votingIsOfferedOnceAndOnlyWhileAPollRuns() {
        assertTrue(canVote(poll, null, now = 900))
        assertFalse(canVote(poll, null, now = 1_000))
        assertFalse(canVote(poll, receipt, now = 900))
        assertFalse(canVote(poll.copy(voting = Voting.Web), null, now = 900))
        assertFalse(canVote(poll.copy(partial = true), null, now = 900))
        assertFalse(canVote(poll.copy(optionIds = listOf("r")), null, now = 900))
    }

    @Test fun ownVoteIsCountedExactlyOnce() {
        fun votes(job: JobState?, loadedAt: Long) = afterVoting(poll, receipt, job?.let { Job("j", "vote", emptyMap(), 400, it) }, loadedAt).results?.map { it.votes }
        assertEquals(listOf(3L, 2L), votes(JobState.Waiting, 900))
        assertEquals(listOf(3L, 2L), votes(JobState.Sent, 450))
        assertEquals(listOf(3L, 1L), votes(JobState.Sent, 900))
        assertNull(afterVoting(poll, null, null, 900).results)
    }

    @Test fun tagsAreCleanedUp() {
        assertEquals(listOf("bikes", "night", "city"), parseTags("#Bikes, night  #city,bikes,,"))
        assertEquals(10, parseTags((1..20).joinToString(",") { "t$it" }).size)
    }

    @Test fun accountsAreFoundInLinks() {
        val id = "79be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798"
        assertEquals(id, accountFrom("https://endless.social/user/$id?x=1"))
        assertEquals(id, accountFrom(" ${id.uppercase()} "))
        assertNull(accountFrom(id + "0"))
        assertNull(accountFrom("nobody"))
    }

    @Test fun previewsNeverShowKeys() {
        val message = """{"_file":true,"_encryptedMedia":1,"media":{"mediaId":"8c8e29f7-01a2","mediaKey":"${"A".repeat(43)}=","mediaIV":"${"A".repeat(16)}","version":1,"context":"c","mediaType":"image/jpeg","mediaSize":5,"mediaName":"a.jpg"}}"""
        assertTrue(Attachment.read(message)!!.isImage)
        assertEquals("Photo", messagePreview(message))
        assertEquals("File: notes.pdf", messagePreview(message.replace("image/jpeg", "application/pdf").replace("a.jpg", "notes.pdf")))
        assertEquals("hello", messagePreview("hello"))
    }
}
