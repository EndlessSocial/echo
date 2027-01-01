package social.endless.echo.mobile

import android.net.Uri
import org.json.JSONArray
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import social.endless.echo.mobile.core.NAMESPACE
import social.endless.echo.mobile.core.SpaceCrypto
import social.endless.echo.mobile.core.long
import social.endless.echo.mobile.core.text
import org.json.JSONObject
import java.util.Locale

private const val FEED_PAGE_SIZE = 25

/** [services] holds the keys of private spaces. Without it, or outside them, encrypted items are left out. */
internal suspend fun fetchFeed(before: Long?, communityId: String? = null, limit: Int = FEED_PAGE_SIZE, services: EchoServices? = null): FeedState {
    val cursor = before?.let { "&before=$it" }.orEmpty()
    val scope = communityId?.let { "&communityIds=${Uri.encode(it)}" }.orEmpty()
    val response = relayJson("/api/feed?limit=$limit&dataVersion=$NAMESPACE$cursor$scope")
    val key = communityId?.let { services?.vault?.value?.key(it) }
    if (services == null || key == null) return parseFeed(response, before)
    val missing = unlockFeed(response, communityId, key) { services.relays.node(it) }
    return parseFeed(response, before, sealed = true).copy(unreadable = missing)
}

/**
 * Puts the text of a private space's items into [response]. The feed only names them; the ciphertext is in the graph.
 * Whatever does not prove that a member wrote it stays marked as encrypted. Returns how many those are.
 */
internal suspend fun unlockFeed(response: JSONObject, space: String, key: ByteArray, node: suspend (String) -> Map<String, Any?>?): Int = coroutineScope {
    val rows = response.getJSONArray("items")
    val slots = Semaphore(6)
    List(rows.length()) { rows.optJSONObject(it) }.filterNotNull().map { row ->
        async {
            val data = row.optJSONObject("data") ?: return@async 0
            val id = data.optString("id")
            val poll = row.optString("type") == "poll"
            val stored = slots.withPermit { node("$NAMESPACE/" + (if (poll) "polls/" else "posts/") + id) }
            val opened = stored?.takeIf { it.text("id") == id && it.text("communityId") == space && it["isEncrypted"] == true }?.let { fields ->
                if (!poll) SpaceCrypto.openPost(fields, key)?.also { post ->
                    listOf("title", "content", "authorId", "authorName", "authorShowRealName", "imageIPFS", "imageCids").forEach { data.put(it, post[it] ?: "") }
                } else {
                    val options = data.optJSONArray("options") ?: JSONArray()
                    val counted = List(options.length()) { options.getJSONObject(it) }.map { mapOf("id" to it.optString("id"), "votes" to it.opt("votes")) }
                    SpaceCrypto.openPoll(fields, counted, key)?.also { (shown, texts) ->
                        listOf("question", "description", "authorName").forEach { data.put(it, shown.text(it)) }
                        data.put("options", JSONArray(texts.sortedBy { it.text("id").substringAfterLast('-').toIntOrNull() }.map { JSONObject(it) }))
                    }?.first
                }
            }
            if (opened != null) {
                // Only counters may come from the relay. Anything else it could make up, such as a video or an author.
                listOf("videoCID", "videoThumbnailCID", "videoDuration", "videoSize", "tags", "category", "imageThumbnail").forEach(data::remove)
                listOf("authorId", "createdAt", "communityId").forEach { data.put(it, opened[it]) }
                if (poll) {
                    data.put("expiresAt", opened.long("expiresAt"))
                    listOf("allowMultipleChoices", "showResultsBeforeVoting", "authorShowRealName", "requireLogin").forEach { data.put(it, opened[it] == true) }
                    data.put("voteTrustPolicy", (opened["voteTrustPolicy"] as? String)?.let { text -> runCatching { JSONObject(text) }.getOrNull() } ?: JSONObject.NULL)
                }
            }
            data.put("isEncrypted", opened == null)
            if (opened == null) 1 else 0
        }
    }.awaitAll().sum()
}

internal fun parseFeed(response: JSONObject, before: Long? = null, sealed: Boolean = false): FeedState {
    val rows = response.getJSONArray("items")
    val entries = buildList {
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            val kind = row.optString("type")
            if (kind != "poll" && kind != "post") continue
            val data = row.optJSONObject("data") ?: continue
            if (data.optBoolean("isPrivate") || data.optBoolean("isEncrypted")) continue
            if (!data.isNull("nsfw") && data.optString("nsfw") !in listOf("none", "false", "0")) continue
            val id = data.optString("id")
            val isPoll = kind == "poll"
            val title = data.optString(if (isPoll) "question" else "title")
            val body = data.optString(if (isPoll) "description" else "content")
            if (id.isBlank() || (title.isBlank() && body.isBlank())) continue
            val options = data.optJSONArray("options")
            // Most polls carry no policy, which the web treats as open to everybody.
            val trustTier = data.optJSONObject("voteTrustPolicy")?.optString("requiredTier") ?: "open"
            val open = trustTier == "open" || trustTier == "anonymous"
            val locked = data.opt("locked") == true
            val resultAllowed = isPoll && open && !locked &&
                (data.opt("showResultsBeforeVoting") == true || data.opt("isExpired") == true)
            // Counts are kept even when they must stay hidden, so they can be shown right after voting.
            val counted = if (isPoll && open && !locked && options != null) buildList {
                for (position in 0 until options.length()) {
                    val option = options.optJSONObject(position) ?: continue
                    val label = option.optString("text")
                    val votes = option.optLong("votes", -1)
                    if (label.isNotBlank() && votes >= 0) add(PollTally(label, votes))
                }
            }.takeIf { it.size == options.length() && it.isNotEmpty() } else null
            val tallies = counted.takeIf { resultAllowed }
            val optionIds = if (options == null) emptyList() else List(options.length()) {
                options.optJSONObject(it)?.optString("id").orEmpty()
            }
            add(
                FeedEntry(
                    key = "$kind:$id",
                    id = id,
                    kind = kind,
                    title = title,
                    body = body,
                    author = authorLabel(data, id),
                    authorIsPublic = data.opt("authorShowRealName") == true,
                    sealed = sealed,
                    tags = readTags(data.opt("tags")),
                    imageCids = if (isPoll) emptyList() else readImageCids(data),
                    videoCid = if (isPoll) null else mediaCid(data.opt("videoCID")),
                    replyCount = data.optLong("commentCount", -1).takeIf { !isPoll && it >= 0 },
                    upvotes = data.optLong("upvotes", -1).takeIf { it >= 0 },
                    downvotes = data.optLong("downvotes", -1).takeIf { it >= 0 },
                    expiresAt = data.optLong("expiresAt"),
                    multipleChoices = data.optBoolean("allowMultipleChoices"),
                    communityId = (data.opt("communityId") as? String)?.takeIf(String::isNotBlank),
                    createdAt = row.optLong("createdAt"),
                    views = data.optLong("viewCount", -1).takeIf { it >= 0 },
                    authorId = (data.opt("authorId") as? String).orEmpty(),
                    optionIds = optionIds,
                    resultsAfterVoting = counted,
                    voting = when {
                        !isPoll -> Voting.None
                        optionIds.isEmpty() || optionIds.any(String::isBlank) -> Voting.Web
                        data.opt("requireLogin") == true || locked -> Voting.Web
                        open -> Voting.Open
                        trustTier == "pow" -> Voting.Work
                        else -> Voting.Web
                    },
                    videoPosterCid = if (isPoll) null else mediaCid(data.opt("videoThumbnailCID")),
                    videoDuration = data.optLong("videoDuration").coerceAtLeast(0),
                    videoSize = data.optLong("videoSize").coerceAtLeast(0),
                    category = (data.opt("category") as? String)?.let(::normalizeTag)?.takeIf(String::isNotEmpty),
                    results = tallies,
                    resultsStatus = when {
                        !isPoll -> null
                        data.opt("locked") == true -> "Results are locked."
                        tallies != null -> null
                        open && !resultAllowed -> "Results appear after you vote or when the poll ends."
                        !resultAllowed -> "See the verified results on Echo."
                        else -> "Results are currently unavailable."
                    },
                    options = if (options == null) emptyList() else buildList {
                        for (option in 0 until options.length()) {
                            val label = options.optJSONObject(option)?.optString("text").orEmpty()
                            if (label.isNotBlank()) add(label)
                        }
                    },
                )
            )
        }
    }
    // Filtered entries still count toward the relay's pagination cursor.
    val oldest = rows.optJSONObject(rows.length() - 1)?.optLong("createdAt") ?: 0
    return FeedState(
        entries = entries,
        pageEnds = listOf(entries.size),
        olderThan = oldest.takeIf { response.optBoolean("hasMore") && it > 0 && (before == null || it < before) },
    )
}

// The web shows the real name only when the author chose to, and a per-item pseudonym otherwise.
private fun authorLabel(data: JSONObject, itemId: String): String {
    if (data.opt("authorShowRealName") == true) return data.optString("authorName")
    val authorId = (data.opt("authorId") as? String).orEmpty()
    return if (authorId.isBlank()) "" else generatePseudonym(itemId, authorId)
}

private val pseudonym = Regex("[a-z]+-[a-z]+-[a-z]+")

internal fun searchRelay(query: String): List<FeedEntry> =
    parseSearch(relayJson("/api/search?limit=50&q=" + Uri.encode(query)))

/** Index rows carry no options, media or author preference, so open one with [fetchEntry]. */
internal fun parseSearch(response: JSONObject): List<FeedEntry> {
    val rows = response.optJSONArray("results") ?: return emptyList()
    return buildList {
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            val kind = row.optString("type")
            val id = row.optString("id")
            val title = row.textOrEmpty("title")
            if ((kind != "poll" && kind != "post") || id.isBlank() || title.isBlank()) continue
            if (!row.isNull("nsfw") && row.optString("nsfw") !in listOf("none", "false", "0")) continue
            add(
                FeedEntry(
                    key = "$kind:$id",
                    id = id,
                    kind = kind,
                    title = title,
                    body = row.textOrEmpty("content"),
                    // The index cannot say whether a real name is meant to be public.
                    author = row.textOrEmpty("author").takeIf(pseudonym::matches).orEmpty(),
                    options = emptyList(),
                    tags = readTags(row.opt("tags")),
                    category = (row.opt("category") as? String)?.let(::normalizeTag)?.takeIf(String::isNotEmpty),
                    communityId = row.textOrEmpty("community").takeIf(String::isNotBlank),
                    createdAt = row.optLong("created_at"),
                    views = row.optLong("view_count", -1).takeIf { it >= 0 },
                    partial = true,
                )
            )
        }
    }.distinctBy(FeedEntry::key)
}

/** Current public copy of one item, or null when the relay no longer lists it. */
internal suspend fun fetchEntry(entry: FeedEntry, services: EchoServices? = null): FeedEntry? {
    val space = entry.communityId ?: return null
    if (entry.createdAt <= 0) return null
    // The index can lag the item's own timestamp by a millisecond or more.
    return fetchFeed(entry.createdAt + 1_000, space, limit = 10, services).entries.firstOrNull { it.key == entry.key }
}

/** One item by ID, or null when it does not exist, is private, or the relay no longer lists it. */
internal suspend fun fetchItem(kind: String, id: String, services: EchoServices? = null): FeedEntry? {
    val data = try {
        relayJson("/api/$kind/" + Uri.encode(id))
    } catch (_: java.io.FileNotFoundException) {
        return null
    }
    val space = data.optString("communityId")
    if (services?.vault?.value?.key(space) != null) return fetchEntry(FeedEntry(key = "$kind:$id", id = id, kind = kind, title = "", body = "",
        author = "", options = emptyList(), communityId = space, createdAt = data.optLong("createdAt")), services)
    val row = JSONObject().put("type", kind).put("createdAt", data.optLong("createdAt")).put("data", data)
    val found = parseFeed(JSONObject().put("items", JSONArray().put(row))).entries.firstOrNull { it.id == id } ?: return null
    // The feed leaves out what moderators removed, and the single item endpoint may not.
    return fetchEntry(found)
}

private fun JSONObject.textOrEmpty(key: String): String = (opt(key) as? String).orEmpty().trim()

/**
 * Ranks each loaded page on its own. Ranking everything together would move newly loaded
 * items above the reader's position, where they would never be seen.
 */
internal fun rankForYou(entries: List<FeedEntry>, pageEnds: List<Int>, followed: Set<String>): List<FeedEntry> {
    val order = compareByDescending<FeedEntry> { it.communityId in followed }
        .thenByDescending { it.views ?: 0L }
        .thenByDescending { it.createdAt }
    val ends = (pageEnds + entries.size).map { it.coerceIn(0, entries.size) }.distinct().sorted()
    var start = 0
    return ends.flatMap { end -> entries.subList(start, end).sortedWith(order).also { start = end } }
}

internal fun echoUri(vararg segments: String): Uri =
    Uri.Builder().scheme("https").authority("endless.social").apply {
        segments.forEach { appendPath(it) }
    }.build()

internal fun normalizeTag(text: String): String = text.trim().trimStart('#').trim().lowercase(Locale.ROOT)

internal fun readTags(value: Any?): List<String> {
    val tags = when (value) {
        is JSONArray -> List(value.length()) { index -> value.opt(index) as? String }
        is String -> value.split(',')
        else -> emptyList()
    }
    return tags.asSequence().filterNotNull().map(::normalizeTag)
        .filter { it.isNotEmpty() && it.length <= 64 }.distinct().take(30).toList()
}

private val ipfsCid = Regex("Qm[1-9A-HJ-NP-Za-km-z]{44}|b[a-z2-7]{20,120}")

// Photos uploaded through Echo live on the public graph under these IDs, not on IPFS.
internal val echoImageId = Regex("img-[0-9]{10,16}-[a-z0-9]{1,16}")

internal fun mediaCid(raw: Any?): String? = (raw as? String)?.takeIf(ipfsCid::matches)

internal fun readImageCids(data: JSONObject): List<String> =
    (listOf(data.opt("imageIPFS")) + data.optString("imageCids").split(','))
        .mapNotNull { raw -> mediaCid(raw) ?: (raw as? String)?.takeIf(echoImageId::matches) }.distinct().take(10)

internal fun mediaUrl(cid: String): String = "https://ipfs.filebase.io/ipfs/$cid"

