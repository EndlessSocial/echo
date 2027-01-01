package social.endless.echo.mobile

import android.app.Application
import android.os.SystemClock
import android.util.AtomicFile
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import social.endless.echo.mobile.core.NAMESPACE
import social.endless.echo.mobile.core.PrivateSpace
import java.io.File
import java.io.IOException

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
    /** From the search index: options, media and results are missing. */
    val partial: Boolean = false,
    val authorId: String = "",
    val optionIds: List<String> = emptyList(),
    /** Counts the poll's settings hide until this person has voted. */
    val resultsAfterVoting: List<PollTally>? = null,
    val voting: Voting = Voting.None,
    /** From a private space. Never stored or cached outside the encrypted places. */
    val sealed: Boolean = false,
)

/** How a poll can be voted in: here, here with extra proof of work, or only on the web. */
internal enum class Voting { None, Open, Work, Web }

internal data class PollTally(val label: String, val votes: Long)

internal data class FeedState(
    val entries: List<FeedEntry> = emptyList(),
    val loading: Boolean = false,
    val failed: Boolean = false,
    val cached: Boolean = false,
    val olderThan: Long? = null,
    /** Index just past each loaded page's last entry. */
    val pageEnds: List<Int> = emptyList(),
    /** Items of a private space that this key does not open or whose author cannot be confirmed. */
    val unreadable: Int = 0,
)

internal data class SearchState(
    val query: String = "",
    val results: List<FeedEntry> = emptyList(),
    val loading: Boolean = false,
    val failed: Boolean = false,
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
    /** End-to-end encrypted, and this account has the key. */
    val sealed: Boolean = false,
)
internal fun PrivateSpace.toSpace() = Space(id, name, description, rules = rules, sealed = true)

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

    private val spacesCache = AtomicFile(File(application.noBackupFilesDir, "public-spaces-v5.json"))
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

    private val services = application.echo
    var privateSpaces by mutableStateOf<List<Space>>(emptyList())
        private set

    init {
        viewModelScope.launch {
            val (cached, savedEntries) = withContext(Dispatchers.IO) {
                readEntries(cache) to readEntries(bookmarks)
            }
            saved = savedEntries
            savedLoaded = true
            state = FeedState(entries = cached, cached = cached.isNotEmpty(), pageEnds = listOf(cached.size))
            load()
            // Cards name the space an item was posted in.
            loadSpaces()
        }
    }

    private var refreshedAt = 0L
    /** When the relay last answered with the counts now on screen. */
    var loadedAt by mutableStateOf(0L)
        private set

    fun refreshIfStale() {
        if (refreshedAt > 0 && SystemClock.elapsedRealtime() - refreshedAt > 10 * 60_000L) load()
    }

    fun load(older: Boolean = false) {
        if (state.loading) return
        val previous = state
        val before = if (older) previous.olderThan ?: return else null
        retryOlder = older
        state = previous.copy(loading = true, failed = false)
        if (!older) refreshedAt = SystemClock.elapsedRealtime()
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
                    loadedAt = System.currentTimeMillis()
                    page.copy(entries = entries, pageEnds = if (older) previous.pageEnds + entries.size else listOf(entries.size))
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

    init {
        viewModelScope.launch {
            services.vault.collectLatest { vault ->
                vault.spaces.collect { spaces ->
                    privateSpaces = spaces.map(PrivateSpace::toSpace)
                    // Also after switching accounts: what the key opened must not stay on screen.
                    if (activeSpace?.sealed == true && privateSpaces.none { it.id == activeSpace?.id }) closeSpace()
                }
            }
        }
    }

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
                val page = withContext(Dispatchers.IO) { fetchFeed(before, space.id, services = services) }
                val entries = if (older) previous.entries + page.entries else page.entries
                spaceFeed = page.copy(entries = entries.distinctBy { it.key }, unreadable = page.unreadable + if (older) previous.unreadable else 0)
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
                    val rows = relayJson("/api/communities?dataVersion=$NAMESPACE").getJSONArray("communities")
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

    val spacesById: Map<String, Space> by derivedStateOf { (spaces.items + privateSpaces).associateBy(Space::id) }

    var search by mutableStateOf(SearchState())
        private set
    private var searchRequest: Job? = null

    fun searchEcho(text: String, immediately: Boolean = false) {
        val query = text.trim().trimStart('#').trim().take(200)
        if (query == search.query && !(immediately && search.failed)) return
        searchRequest?.cancel()
        // The relay refuses queries shorter than two characters.
        if (query.length < 2) {
            search = SearchState(query)
            return
        }
        search = SearchState(query, results = search.results, loading = true)
        searchRequest = viewModelScope.launch {
            if (!immediately) delay(350)
            search = try {
                SearchState(query, withContext(Dispatchers.IO) { searchRelay(query) })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                SearchState(query, failed = true)
            }
        }
    }

    /** Latest copy of the open item, used when it came from search or an old reading list. */
    var opened by mutableStateOf<FeedEntry?>(null)
        private set
    var opening by mutableStateOf(false)
        private set
    /** Key of the open item when the relay answered but no longer lists it. */
    var unlisted by mutableStateOf<String?>(null)
        private set
    private var openRequest: Job? = null

    fun reopen(key: String, space: String, createdAt: Long) {
        if (opened?.key == key || opening) return
        refreshEntry(
            FeedEntry(
                key = key, id = key.substringAfter(':'), kind = key.substringBefore(':'), title = "", body = "",
                author = "", options = emptyList(), communityId = space, createdAt = createdAt, partial = true,
            )
        )
    }

    /** Opens a post or poll from a link, where only its kind and ID are known. */
    fun openLink(kind: String, id: String) {
        openRequest?.cancel()
        opened = null
        unlisted = null
        opening = true
        openRequest = viewModelScope.launch {
            try {
                val found = withContext(Dispatchers.IO) { fetchItem(kind, id, services) }
                opened = found
                if (found == null) unlisted = "$kind:$id"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The screen offers to try again.
            }
            opening = false
        }
    }

    fun refreshEntry(entry: FeedEntry) {
        openRequest?.cancel()
        opened = null
        unlisted = null
        opening = true
        openRequest = viewModelScope.launch {
            try {
                val current = withContext(Dispatchers.IO) { fetchEntry(entry, services) }
                loadedAt = System.currentTimeMillis()
                opened = current
                if (current == null) {
                    unlisted = entry.key
                    search = search.copy(results = search.results.filterNot { it.key == entry.key })
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The copy already on screen stays.
            }
            opening = false
        }
    }

    fun toggleSaved(entry: FeedEntry) {
        if (!savedLoaded || saving || entry.sealed) return
        val next = if (saved.any { it.key == entry.key }) {
            saved.filterNot { it.key == entry.key }
        } else {
            listOf(entry.copy(results = null, resultsStatus = null, resultsAfterVoting = null)) + saved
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
                        authorId = row.optString("authorId"),
                        optionIds = row.optString("optionIds").split(',').filter(String::isNotEmpty),
                        voting = Voting.entries.firstOrNull { it.name == row.optString("voting") } ?: Voting.Web,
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
                    .put("authorId", entry.authorId)
                    .put("optionIds", entry.optionIds.joinToString(","))
                    .put("voting", entry.voting.name)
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
