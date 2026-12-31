package social.endless.echo.mobile

import android.app.Application
import android.net.Uri
import android.util.AtomicFile
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

internal data class FeedEntry(
    val key: String,
    val id: String,
    val kind: String,
    val title: String,
    val body: String,
    val author: String,
    val options: List<String>,
    val authorIsPublic: Boolean = false,
    val tags: List<String> = emptyList(),
    val category: String? = null,
    val imageCids: List<String> = emptyList(),
    val videoCid: String? = null,
    val replyCount: Long? = null,
    val upvotes: Long? = null,
    val downvotes: Long? = null,
    val expiresAt: Long = 0,
    val multipleChoices: Boolean = false,
    val communityId: String? = null,
    val createdAt: Long = 0,
    val views: Long? = null,
    val videoPosterCid: String? = null,
    val videoDuration: Long = 0,
    val videoSize: Long = 0,
    val results: List<PollTally>? = null,
    val resultsStatus: String? = null,
)

internal data class PollTally(val label: String, val votes: Long)

internal data class FeedState(
    val entries: List<FeedEntry> = emptyList(),
    val loading: Boolean = false,
    val failed: Boolean = false,
    val cached: Boolean = false,
    val olderThan: Long? = null,
)

internal data class Space(
    val id: String,
    val name: String,
    val description: String,
    val category: String? = null,
    val memberCount: Int = 0,
    val postCount: Int = 0,
    val createdAt: Long = 0,
    val rules: List<String> = emptyList(),
)
internal data class SpacesState(
    val items: List<Space> = emptyList(),
    val loading: Boolean = false,
    val failed: Boolean = false,
)

internal class FeedViewModel(application: Application) : AndroidViewModel(application) {
    private val spacePreferences = application.getSharedPreferences("space-following", 0)
    var followedSpaceIds by mutableStateOf(spacePreferences.getStringSet("ids", emptySet()).orEmpty().toSet())
        private set

    fun toggleFollowSpace(space: Space) {
        followedSpaceIds = if (space.id in followedSpaceIds) followedSpaceIds - space.id else followedSpaceIds + space.id
        spacePreferences.edit().putStringSet("ids", followedSpaceIds.toSet()).apply()
    }

    private val spacesCache = AtomicFile(File(application.noBackupFilesDir, "public-spaces-v1.json"))
    private val cache = AtomicFile(File(application.noBackupFilesDir, "public-feed-v1.json"))
    private val bookmarks = AtomicFile(File(application.noBackupFilesDir, "bookmarks-v1.json"))
    var saved by mutableStateOf<List<FeedEntry>>(emptyList())
        private set
    var saving by mutableStateOf(false)
        private set
    var saveError by mutableStateOf(false)
        private set
    var savedLoaded by mutableStateOf(false)
        private set
    var state by mutableStateOf(FeedState(loading = true))
        private set
    var retryOlder by mutableStateOf(false)
        private set
    var spaces by mutableStateOf(SpacesState())
        private set

    init {
        viewModelScope.launch {
            val (cached, savedEntries) = withContext(Dispatchers.IO) {
                readEntries(cache) to readEntries(bookmarks)
            }
            saved = savedEntries
            savedLoaded = true
            state = FeedState(entries = cached, cached = cached.isNotEmpty())
            load()
        }
    }

    fun load(older: Boolean = false) {
        if (state.loading) return
        val previous = state
        val before = if (older) previous.olderThan ?: return else null
        retryOlder = older
        state = previous.copy(loading = true, failed = false)
        viewModelScope.launch {
            try {
                state = withContext(Dispatchers.IO) {
                    val page = fetchFeed(before)
                    val combined = if (older) previous.entries + page.entries else page.entries
                    val entries = combined.distinctBy { it.key }
                    try {
                        writeEntries(cache, entries.take(100))
                    } catch (_: IOException) {
                        // The live feed remains usable when local storage is unavailable.
                    }
                    page.copy(entries = entries)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                state = previous.copy(failed = true)
            }
        }
    }


    var activeSpace by mutableStateOf<Space?>(null)
        private set
    var spaceFeed by mutableStateOf(FeedState())
        private set
    private var spaceRequest: Job? = null
    var retrySpaceOlder by mutableStateOf(false)
        private set

    fun openSpace(space: Space) {
        closeSpace()
        activeSpace = space
        loadSpaceFeed()
    }

    fun closeSpace() {
        spaceRequest?.cancel()
        activeSpace = null
        spaceFeed = FeedState()
    }

    fun loadSpaceFeed(older: Boolean = false) {
        val space = activeSpace ?: return
        val previous = spaceFeed
        if (previous.loading) return
        val before = if (older) previous.olderThan ?: return else null
        retrySpaceOlder = older
        spaceFeed = previous.copy(loading = true, failed = false)
        spaceRequest = viewModelScope.launch {
            try {
                val page = withContext(Dispatchers.IO) { fetchFeed(before, space.id) }
                val entries = if (older) previous.entries + page.entries else page.entries
                spaceFeed = page.copy(entries = entries.distinctBy { it.key })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                spaceFeed = previous.copy(failed = true)
            }
        }
    }


    fun loadSpaces(refresh: Boolean = false) {
        if (spaces.loading || (!refresh && spaces.items.isNotEmpty() && !spaces.failed)) return
        spaces = spaces.copy(loading = true, failed = false)
        viewModelScope.launch {
            if (spaces.items.isEmpty()) {
                val cached = withContext(Dispatchers.IO) {
                    try {
                        parseSpaces(JSONArray(spacesCache.readFully().toString(Charsets.UTF_8)))
                    } catch (_: IOException) {
                        emptyList()
                    } catch (_: org.json.JSONException) {
                        emptyList()
                    }
                }
                spaces = spaces.copy(items = cached)
            }
            try {
                val items = withContext(Dispatchers.IO) {
                    val rows = readRelay("/api/communities?dataVersion=v4").getJSONArray("communities")
                    val publicSpaces = parseSpaces(rows)
                    try {
                        val stream = spacesCache.startWrite()
                        try {
                            val snapshot = JSONArray(publicSpaces.map(::encodeSpace))
                            stream.write(snapshot.toString().toByteArray(Charsets.UTF_8))
                            spacesCache.finishWrite(stream)
                        } catch (error: Exception) {
                            spacesCache.failWrite(stream)
                            throw error
                        }
                    } catch (_: IOException) {
                        // Keep the directory available when local storage cannot be updated.
                    }
                    publicSpaces
                }
                spaces = SpacesState(items)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                spaces = spaces.copy(loading = false, failed = true)
            }
        }
    }

    private fun parseSpaces(rows: JSONArray): List<Space> = buildList {
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            if (row.opt("isPrivate") != false || row.optBoolean("darkMode") || row.optBoolean("isEncrypted")) continue
            val id = row.optString("id")
            val name = row.optString("displayName")
            if (id.isBlank() || name.isBlank() || name == "\uD83D\uDD12 Private Community") continue
            val rules = row.optJSONArray("rules")
            add(
                Space(
                    id = id,
                    name = name,
                    description = row.optString("description"),
                    category = (row.opt("category") as? String)?.takeIf(String::isNotBlank),
                    memberCount = row.optInt("memberCount").coerceAtLeast(0),
                    postCount = row.optInt("postCount").coerceAtLeast(0),
                    createdAt = row.optLong("createdAt"),
                    rules = if (rules == null) emptyList() else List(rules.length()) { rules.opt(it) }
                        .filterIsInstance<String>().filter(String::isNotBlank),
                )
            )
        }
    }.distinctBy(Space::id)

    private fun encodeSpace(space: Space) = JSONObject()
        .put("id", space.id).put("displayName", space.name).put("description", space.description)
        .put("isPrivate", false).put("category", space.category)
        .put("memberCount", space.memberCount).put("postCount", space.postCount)
        .put("createdAt", space.createdAt).put("rules", JSONArray(space.rules))

    fun toggleSaved(entry: FeedEntry) {
        if (!savedLoaded || saving) return
        val next = if (saved.any { it.key == entry.key }) {
            saved.filterNot { it.key == entry.key }
        } else {
            listOf(entry.copy(results = null, resultsStatus = null)) + saved
        }
        saveError = false
        saving = true
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { writeEntries(bookmarks, next) }
                saved = next
            } catch (_: IOException) {
                saveError = true
            } finally {
                saving = false
            }
        }
    }

    private fun readEntries(file: AtomicFile): List<FeedEntry> = try {
        val rows = JSONArray(file.readFully().toString(Charsets.UTF_8))
        buildList {
            for (index in 0 until rows.length()) {
                val row = rows.getJSONObject(index)
                val options = row.getJSONArray("options")
                add(
                    FeedEntry(
                        key = row.getString("key"),
                        id = row.getString("id"),
                        kind = row.getString("kind"),
                        title = row.getString("title"),
                        body = row.getString("body"),
                        author = if (row.opt("authorIsPublic") == true) row.optString("author") else "",
                        authorIsPublic = row.opt("authorIsPublic") == true,
                        options = List(options.length()) { options.getString(it) },
                        tags = readTags(row.opt("tags")),
                        imageCids = readImageCids(row),
                        videoCid = mediaCid(row.opt("videoCID")),
                        replyCount = row.optLong("commentCount", -1).takeIf { it >= 0 },
                        upvotes = row.optLong("upvotes", -1).takeIf { it >= 0 },
                        downvotes = row.optLong("downvotes", -1).takeIf { it >= 0 },
                        expiresAt = row.optLong("expiresAt"),
                        multipleChoices = row.optBoolean("allowMultipleChoices"),
                        communityId = (row.opt("communityId") as? String)?.takeIf(String::isNotBlank),
                        createdAt = row.optLong("createdAt"),
                        views = row.optLong("viewCount", -1).takeIf { it >= 0 },
                        videoPosterCid = mediaCid(row.opt("videoThumbnailCID")),
                        videoDuration = row.optLong("videoDuration").coerceAtLeast(0),
                        videoSize = row.optLong("videoSize").coerceAtLeast(0),
                        category = (row.opt("category") as? String)?.let(::normalizeTag)?.takeIf(String::isNotEmpty),
                    )
                )
            }
        }
    } catch (_: IOException) {
        emptyList()
    } catch (_: org.json.JSONException) {
        emptyList()
    }

    private fun writeEntries(file: AtomicFile, entries: List<FeedEntry>) {
        val rows = JSONArray()
        entries.forEach { entry ->
            rows.put(
                JSONObject().put("key", entry.key).put("id", entry.id).put("kind", entry.kind)
                    .put("title", entry.title).put("body", entry.body).put("author", entry.author)
                    .put("authorIsPublic", entry.authorIsPublic)
                    .put("options", JSONArray(entry.options))
                    .put("tags", JSONArray(entry.tags))
                    .put("category", entry.category)
                    .put("imageCids", entry.imageCids.joinToString(","))
                    .put("videoCID", entry.videoCid)
                    .put("commentCount", entry.replyCount)
                    .put("upvotes", entry.upvotes)
                    .put("downvotes", entry.downvotes)
                    .put("expiresAt", entry.expiresAt)
                    .put("allowMultipleChoices", entry.multipleChoices)
                    .put("communityId", entry.communityId)
                    .put("createdAt", entry.createdAt)
                    .put("viewCount", entry.views)
                    .put("videoThumbnailCID", entry.videoPosterCid)
                    .put("videoDuration", entry.videoDuration)
                    .put("videoSize", entry.videoSize)
            )
        }
        val stream = file.startWrite()
        try {
            stream.write(rows.toString().toByteArray(Charsets.UTF_8))
            file.finishWrite(stream)
        } catch (error: IOException) {
            file.failWrite(stream)
            throw error
        }
    }
}

private fun readRelay(path: String): JSONObject {
    val connection = URL("https://interpoll.endless.social$path").openConnection() as HttpURLConnection
    return try {
        connection.connectTimeout = 8_000
        connection.readTimeout = 8_000
        connection.setRequestProperty("Accept", "application/json")
        check(connection.responseCode == HttpURLConnection.HTTP_OK)
        JSONObject(connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
    } finally {
        connection.disconnect()
    }
}

private fun fetchFeed(before: Long?, communityId: String? = null): FeedState {
    val cursor = before?.let { "&before=$it" }.orEmpty()
    val scope = communityId?.let { "&communityIds=${Uri.encode(it)}" }.orEmpty()
    val response = readRelay("/api/feed?limit=25&dataVersion=v4$cursor$scope")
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
            val trustTier = data.optJSONObject("voteTrustPolicy")?.optString("requiredTier")
            val resultAllowed = isPoll && trustTier in listOf("open", "anonymous") && data.opt("locked") == false &&
                (data.opt("showResultsBeforeVoting") == true || data.opt("isExpired") == true)
            val tallies = if (resultAllowed && options != null) buildList {
                for (index in 0 until options.length()) {
                    val option = options.optJSONObject(index) ?: continue
                    val label = option.optString("text")
                    val votes = option.optLong("votes", -1)
                    if (label.isNotBlank() && votes >= 0) add(PollTally(label, votes))
                }
            }.takeIf { it.size == options.length() && it.isNotEmpty() } else null
            add(
                FeedEntry(
                    key = "$kind:$id",
                    id = id,
                    kind = kind,
                    title = title,
                    body = body,
                    author = if (data.opt("authorShowRealName") == true) data.optString("authorName") else "",
                    authorIsPublic = data.opt("authorShowRealName") == true,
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
                    videoPosterCid = if (isPoll) null else mediaCid(data.opt("videoThumbnailCID")),
                    videoDuration = data.optLong("videoDuration").coerceAtLeast(0),
                    videoSize = data.optLong("videoSize").coerceAtLeast(0),
                    category = (data.opt("category") as? String)?.let(::normalizeTag)?.takeIf(String::isNotEmpty),
                    results = tallies,
                    resultsStatus = when {
                        !isPoll -> null
                        data.opt("locked") == true -> "Results are locked."
                        tallies != null -> null
                        !resultAllowed -> "See when results are available on Echo."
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
        olderThan = oldest.takeIf { response.optBoolean("hasMore") && it > 0 && (before == null || it < before) },
    )
}

internal fun echoUri(vararg segments: String): Uri =
    Uri.Builder().scheme("https").authority("endless.social").apply {
        segments.forEach { appendPath(it) }
    }.build()

internal fun normalizeTag(text: String): String = text.trim().trimStart('#').trim().lowercase(Locale.ROOT)

private fun readTags(value: Any?): List<String> {
    val tags = when (value) {
        is JSONArray -> List(value.length()) { index -> value.opt(index) as? String }
        is String -> value.split(',')
        else -> emptyList()
    }
    return tags.asSequence().filterNotNull().map(::normalizeTag)
        .filter { it.isNotEmpty() && it.length <= 64 }.distinct().take(30).toList()
}

private val ipfsCid = Regex("Qm[1-9A-HJ-NP-Za-km-z]{44}|b[a-z2-7]{20,120}")

private fun mediaCid(raw: Any?): String? = (raw as? String)?.takeIf(ipfsCid::matches)

private fun readImageCids(data: JSONObject): List<String> =
    (listOf(data.opt("imageIPFS")) + data.optString("imageCids").split(','))
        .mapNotNull(::mediaCid).distinct().take(10)

internal fun mediaUrl(cid: String): String = "https://ipfs.filebase.io/ipfs/$cid"
