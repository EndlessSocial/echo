package social.endless.echo.mobile

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedParsingTest {
    private fun item(type: String, createdAt: Long, vararg fields: Pair<String, Any?>): JSONObject {
        val data = JSONObject().put("id", "$type-$createdAt").put(if (type == "poll") "question" else "title", "Hello")
        fields.forEach { (key, value) -> data.put(key, value ?: JSONObject.NULL) }
        return JSONObject().put("type", type).put("createdAt", createdAt).put("data", data)
    }

    private fun feed(vararg items: JSONObject, hasMore: Boolean = false) =
        JSONObject().put("items", JSONArray(items.toList())).put("hasMore", hasMore)

    private fun options(vararg votes: Int) = JSONArray(votes.mapIndexed { index, count ->
        JSONObject().put("text", "Option $index").put("votes", count)
    })

    private fun entry(id: String, views: Long = 0, space: String? = null, createdAt: Long = 0) = FeedEntry(
        key = "post:$id", id = id, kind = "post", title = id, body = "", author = "", options = emptyList(),
        views = views, communityId = space, createdAt = createdAt,
    )

    @Test fun pseudonymsMatchTheWebClient() {
        // Expected values come from running src/utils/pseudonym.ts.
        assertEquals("wild-nectar-salmon", generatePseudonym("post-1", "author"))
        assertEquals(
            "peach-prairie-eagle",
            generatePseudonym("poll-1798698320133-seccheck2", "f6e4ab82c38c17f8dd2ed939a21f975dea37f2010987e81fe9594c3ee85a8393"),
        )
        assertEquals("happy-field-sparrow", generatePseudonym("post-ü", "✨"))
    }

    @Test fun realNamesNeedTheAuthorsConsent() {
        val page = parseFeed(feed(
            item("post", 2, "authorId" to "a", "authorName" to "Real Name", "authorShowRealName" to true),
            item("post", 1, "authorId" to "a", "authorName" to "Real Name", "authorShowRealName" to false),
        ))
        assertEquals("Real Name", page.entries[0].author)
        assertEquals(generatePseudonym("post-1", "a"), page.entries[1].author)
    }

    @Test fun hiddenItemsAreDroppedButStillMoveTheCursor() {
        val page = parseFeed(feed(
            item("post", 9),
            item("post", 8, "isPrivate" to true),
            item("post", 7, "isEncrypted" to true),
            item("post", 6, "nsfw" to "explicit"),
            hasMore = true,
        ))
        assertEquals(listOf("post-9"), page.entries.map(FeedEntry::id))
        assertEquals(6L, page.olderThan)
    }

    @Test fun pagingStopsWhenTheCursorDoesNotAdvance() {
        assertNull(parseFeed(feed(item("post", 5), hasMore = true), before = 5).olderThan)
        assertNull(parseFeed(feed(item("post", 5), hasMore = false)).olderThan)
        assertNull(parseFeed(feed(hasMore = true)).olderThan)
    }

    @Test fun pollResultsFollowThePollsOwnRules() {
        fun results(vararg fields: Pair<String, Any?>) =
            parseFeed(feed(item("poll", 1, "options" to options(3, 1), *fields))).entries.single().results
        val open = JSONObject().put("requiredTier", "open")
        assertEquals(listOf(3L, 1L), results("voteTrustPolicy" to open, "locked" to false, "showResultsBeforeVoting" to true)?.map { it.votes })
        assertNull(results("voteTrustPolicy" to open, "locked" to false, "showResultsBeforeVoting" to false))
        assertNull(results("voteTrustPolicy" to open, "locked" to true, "showResultsBeforeVoting" to true))
        // Without a policy the web shows results too: src/utils/resultsVisibility.ts.
        assertEquals(listOf(3L, 1L), results("locked" to false, "showResultsBeforeVoting" to true)?.map { it.votes })
        assertNull(results("voteTrustPolicy" to JSONObject().put("requiredTier", "verified"), "locked" to false, "showResultsBeforeVoting" to true))
    }

    @Test fun imageReferencesAcceptGraphIdsAndCidsOnly() {
        val cid = "QmWsbgYVfQn2duFuBq14mSVrv1pyJdM6PZmCHQGm3rx2qt"
        val data = JSONObject().put("imageIPFS", "img-1797309957590-q1bc261z5").put("imageCids", "$cid,https://evil.example/x,img-../../x")
        assertEquals(listOf("img-1797309957590-q1bc261z5", cid), readImageCids(data))
    }

    @Test fun searchNeverShowsAPossibleRealName() {
        val rows = JSONArray()
            .put(JSONObject().put("type", "post").put("id", "a").put("title", "A").put("author", "golden-yarrow-beaver"))
            .put(JSONObject().put("type", "post").put("id", "b").put("title", "B").put("author", "Jane Doe"))
            .put(JSONObject().put("type", "post").put("id", "c").put("title", "C").put("nsfw", "explicit"))
            .put(JSONObject().put("type", "user").put("id", "d").put("title", "D"))
        val found = parseSearch(JSONObject().put("results", rows))
        assertEquals(listOf("golden-yarrow-beaver", ""), found.map(FeedEntry::author))
        assertTrue(found.all(FeedEntry::partial))
    }

    @Test fun rankingNeverMovesANewPageAboveAnOlderOne() {
        val entries = listOf(entry("a", 1), entry("b", 5), entry("c", 100), entry("d", 2, space = "s"))
        assertEquals(listOf("b", "a", "d", "c"), rankForYou(entries, listOf(2, 4), setOf("s")).map(FeedEntry::id))
        assertEquals(listOf("c", "b", "d", "a"), rankForYou(entries, emptyList(), emptySet()).map(FeedEntry::id))
        assertEquals(4, rankForYou(entries, listOf(9), emptySet()).size)
    }

    @Test fun imageNodesDecodeThumbnailsThenLegacyData() {
        val decode: (String) -> ByteArray = { java.util.Base64.getDecoder().decode(it) }
        fun node(vararg fields: Pair<String, String>) =
            JSONObject().put("data", JSONObject().apply { fields.forEach { (key, value) -> put(key, value) } })
        assertArrayEquals(byteArrayOf(1, 2), decodeImageNode(node("thumbnail" to "data:image/png;base64,AQI="), decode))
        assertArrayEquals(byteArrayOf(1, 2), decodeImageNode(node("data" to "data:image/png;base64,AQI="), decode))
        assertNull(decodeImageNode(node("thumbnail" to "data:text/html;base64,AQI="), decode))
        assertNull(decodeImageNode(node("thumbnail" to "data:image/png;base64,%%%"), decode))
        assertNull(decodeImageNode(JSONObject(), decode))
    }

    @Test fun labelsReadNaturally() {
        assertEquals("1 vote", plural(1, "vote"))
        assertEquals("0 votes", plural(0, "vote"))
        assertEquals("Ended", remainingLabel(0))
        assertEquals("1h 30m left", remainingLabel(90 * 60_000L))
        assertEquals("2d left", remainingLabel(50 * 3_600_000L))
        assertEquals("1d 1h", uptimeLabel(90_000))
    }
}
