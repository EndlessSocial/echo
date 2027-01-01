package social.endless.echo.mobile

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.content.Context
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.withLink
import androidx.lifecycle.compose.LifecycleResumeEffect
import coil3.SingletonImageLoader
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import social.endless.echo.mobile.core.RoomKeeper
import social.endless.echo.mobile.core.JobState

class MainActivity : ComponentActivity() {
    private val feed: FeedViewModel by viewModels()
    private val account: MobileAccountViewModel by viewModels()
    private val thread: ThreadViewModel by viewModels()
    private var pendingDraft by mutableStateOf<IncomingPollDraft?>(null)
    private var pendingPhotos by mutableStateOf<List<Uri>>(emptyList())
    private var pendingLink by mutableStateOf<Uri?>(null)

    override fun onStart() {
        super.onStart()
        // Switching apps for a moment, such as to pick a photo, should not ask again.
        if (echo.leftAt > 0 && android.os.SystemClock.elapsedRealtime() - echo.leftAt > 60_000) echo.unlocked = false
        echo.onVisible(true)
    }

    override fun onStop() {
        super.onStop()
        echo.onVisible(false)
        echo.leftAt = android.os.SystemClock.elapsedRealtime()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SingletonImageLoader.setSafe { echoImageLoader(it) }
        if (savedInstanceState == null) receiveIntent(intent)
        enableEdgeToEdge()
        setContent {
            val appearance = rememberMobileAppearance()
            val dark = appearance.dark
            // Follow Echo's own theme, which can differ from the device's.
            DisposableEffect(dark) {
                val clear = android.graphics.Color.TRANSPARENT
                val bars = if (dark) SystemBarStyle.dark(clear) else SystemBarStyle.light(clear, clear)
                enableEdgeToEdge(bars, bars)
                onDispose {}
            }
            MaterialTheme(
                colorScheme = if (dark) darkColorScheme(
                    primary = Color(0xFF3DFF7A),
                    onPrimary = Color.Black,
                    background = Color.Black,
                    onBackground = Color.White,
                    surface = Color.Black,
                    surfaceContainerLowest = Color.Black,
                    surfaceContainerLow = Color(0xFF0B0D0B),
                    surfaceContainer = Color(0xFF181D18),
                    surfaceContainerHigh = Color(0xFF141814),
                    surfaceContainerHighest = Color(0xFF1A1F1A),
                    surfaceVariant = Color(0xFF111214),
                    secondaryContainer = Color(0xFF3DFF7A),
                    onSecondaryContainer = Color(0xFF092013),
                    onSurface = Color.White,
                    onSurfaceVariant = Color(0xFFB4BBB4),
                    outline = Color(0xFF2A312A),
                    outlineVariant = Color(0xFF161A16),
                ) else lightColorScheme(
                    primary = Color(0xFF006D31),
                    onPrimary = Color.White,
                    background = Color(0xFFF5FAF6),
                    onBackground = Color(0xFF162019),
                    surface = Color(0xFFF0F6F0),
                    surfaceContainerLowest = Color.White,
                    surfaceContainerLow = Color(0xFFF2F8F3),
                    surfaceContainer = Color(0xFFEBF3EC),
                    surfaceContainerHigh = Color(0xFFE6EFE8),
                    surfaceContainerHighest = Color(0xFFDFEBE1),
                    surfaceVariant = Color(0xFFDFEBE1),
                    secondaryContainer = Color(0xFFB8F0C6),
                    onSecondaryContainer = Color(0xFF0B2A15),
                    onSurface = Color(0xFF162019),
                    onSurfaceVariant = Color(0xFF46564C),
                    outline = Color(0xFFB2BFB7),
                    outlineVariant = Color(0xFFD4DDD7),
                ),
            ) {
                CompositionLocalProvider(LocalAutomaticMedia provides appearance.automaticMedia) {
                    androidx.compose.runtime.LaunchedEffect(appearance.appLock) {
                        // Whoever turns the lock on has just proven who they are.
                        if (!appearance.appLock) echo.unlocked = true
                        if (android.os.Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(!appearance.appLock)
                    }
                    if (appearance.appLock && !echo.unlocked) LockScreen { echo.unlocked = true }
                    else EchoFeed(feed, thread, account, appearance, pendingDraft, { pendingDraft = null },
                        pendingPhotos, { pendingPhotos = emptyList() }, pendingLink) { pendingLink = null }
                    if (!appearance.appLock || echo.unlocked) {
                        val calls by echo.calls.collectAsState()
                        calls?.let { current ->
                            val call by current.call.collectAsState()
                            val messenger by echo.messenger.collectAsState()
                            val chats = messenger?.chats?.collectAsState()?.value.orEmpty()
                            if (call.peer.isNotEmpty()) CallScreen(current, call, chats[call.peer]?.title() ?: "Account " + call.peer.take(8))
                        }
                    }
                }
            }
        }
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receiveIntent(intent)
    }

    private fun receiveIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_VIEW && intent.data?.let(account::receiveCallback) == true) return
        if (intent?.action == Intent.ACTION_VIEW && intent.data != null) {
            pendingLink = intent.data
            return
        }
        if (intent?.type?.startsWith("image/") == true) {
            @Suppress("DEPRECATION")
            pendingPhotos = when (intent.action) {
                Intent.ACTION_SEND -> listOfNotNull(intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
                Intent.ACTION_SEND_MULTIPLE -> intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
                else -> emptyList()
            }.filter { it.scheme == "content" }
            return
        }
        if (intent?.action != Intent.ACTION_SEND || intent.type != "text/plain") return
        val title = intent.getStringExtra(Intent.EXTRA_SUBJECT).orEmpty().trim().take(200)
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty().trim().take(500)
        if (title.isNotBlank() || text.isNotBlank()) pendingDraft = IncomingPollDraft(title, text)
    }
}

private data class IncomingPollDraft(val title: String, val text: String)

private enum class EchoTab { Feed, Orbit, Spaces, Messages, Saved, More, Search }
private enum class EchoScreen(val title: String) {
    Drafts("Create"), Account("Account"), Activity("Sent items"), Receipts("Vote receipts"), CreateSpace("New space"), Settings("App settings"), Network("Network"), Resilience("Resilience"),
}
private val echoWordmark = FontFamily(Font(R.font.grand_hotel))

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun EchoFeed(
    feed: FeedViewModel, thread: ThreadViewModel, account: MobileAccountViewModel, appearance: MobileAppearance,
    incoming: IncomingPollDraft?, consumeShare: () -> Unit, incomingPhotos: List<Uri>, consumePhotos: () -> Unit,
    incomingLink: Uri?, consumeLink: () -> Unit,
) {
    val state = feed.state
    val context = LocalContext.current
    val services = context.echo
    val me = services.account.collectAsState().value?.publicKey
    val jobs by services.outbox.state.collectAsState()
    val receipts by services.receipts.collectAsState()
    val reactions by services.reactions.collectAsState()
    val profile by services.profile.collectAsState()
    var replyText by rememberSaveable { mutableStateOf("") }
    var replyMode by remember { mutableStateOf<ReplyMode>(ReplyMode.New) }
    var deleting by remember { mutableStateOf<Comment?>(null) }
    var chatWith by rememberSaveable { mutableStateOf<String?>(null) }
    val draftStore = remember(context) { context.getSharedPreferences("poll-draft", 0) }
    val navigationOrder = rememberEchoNavigation()
    val startDestination = navigationOrder.items.firstOrNull {
        it in setOf(EchoDestination.Feed, EchoDestination.Orbit, EchoDestination.Messages, EchoDestination.Publish)
    }
    var networkRefresh by remember { mutableIntStateOf(0) }
    var editingSlot by rememberSaveable { mutableStateOf<Int?>(null) }
    var screenStack by rememberSaveable {
        mutableStateOf<ArrayList<String>>(if (startDestination == EchoDestination.Publish) arrayListOf(EchoScreen.Drafts.name) else arrayListOf())
    }
    val screen = screenStack.lastOrNull()?.let(EchoScreen::valueOf)
    val directoryState = rememberSaveableStateHolder()
    var draftRevision by rememberSaveable { mutableIntStateOf(0) }

    fun openScreen(destination: EchoScreen) {
        val existing = screenStack.indexOf(destination.name)
        screenStack = ArrayList(if (existing >= 0) screenStack.take(existing + 1) else screenStack + destination.name)
    }

    fun closeScreen() {
        screenStack = ArrayList(screenStack.dropLast(1))
    }
    var sharedTitle by rememberSaveable { mutableStateOf<String?>(null) }
    var sharedText by rememberSaveable { mutableStateOf("") }


    LaunchedEffect(incoming) {
        if (incoming != null) {
            sharedTitle = incoming.title
            sharedText = incoming.text
            consumeShare()
        }
    }
    sharedTitle?.let { title ->
        AlertDialog(
            onDismissRequest = { sharedTitle = null; sharedText = "" },
            title = { Text("Draft a poll from shared text?") },
            text = { Text("This replaces the current poll draft on this device.") },
            confirmButton = {
                TextButton(onClick = {
                    val heading = title.ifBlank { sharedText.take(200) }
                    val body = sharedText.takeIf { it != heading }.orEmpty()
                    draftStore.edit().putString("question", services.local.seal(heading)).putString("description", services.local.seal(body))
                        .remove("options").apply()
                    draftRevision++
                    sharedTitle = null
                    sharedText = ""
                    openScreen(EchoScreen.Drafts)
                }) { Text("Use shared text") }
            },
            dismissButton = {
                TextButton(onClick = { sharedTitle = null; sharedText = "" }) { Text("Cancel") }
            },
        )
    }
    var tab by rememberSaveable {
        mutableStateOf(when (startDestination) {
            EchoDestination.Orbit -> EchoTab.Orbit
            EchoDestination.Messages -> EchoTab.Messages
            else -> EchoTab.Feed
        })
    }
    var searchReturn by rememberSaveable { mutableStateOf(EchoTab.Feed) }
    var relaySheet by remember { mutableStateOf(false) }
    var accountMenu by remember { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var selectedKey by rememberSaveable { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf<FeedEntry?>(null) }
    // Enough to fetch the open item again if Android ends the process: key, space and time.
    var selectedOrigin by rememberSaveable { mutableStateOf<String?>(null) }
    val liveDetail = (state.entries.asSequence() + feed.spaceFeed.entries.asSequence())
        .firstOrNull { it.key == selectedKey }
    val detail = feed.opened?.takeIf { it.key == selectedKey } ?: liveDetail
        ?: selected?.copy(results = null) ?: feed.saved.firstOrNull { it.key == selectedKey }
    val scope = rememberCoroutineScope()
    val searchScroll = rememberLazyListState()
    val savedScroll = rememberLazyListState()
    val spaceScroll = rememberSaveable(feed.activeSpace?.id, saver = LazyListState.Saver) { LazyListState() }
    val feedScroll = rememberLazyListState()
    var mineOnly by rememberSaveable { mutableStateOf(false) }
    val forYou = appearance.forYou
    val showIntro = appearance.showFeedIntro
    val detailScroll = rememberSaveable(selectedKey, saver = LazyListState.Saver) { LazyListState() }
    val detailKeyboard = LocalSoftwareKeyboardController.current
    var savedQuery by rememberSaveable { mutableStateOf("") }
    var savedKind by rememberSaveable { mutableStateOf("all") }
    var localThreadOpen by remember { mutableStateOf(false) }

    var selectedTags by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var kindFilter by rememberSaveable { mutableStateOf<String?>(null) }
    var categoryFilter by rememberSaveable { mutableStateOf<String?>(null) }
    var showFilters by rememberSaveable { mutableStateOf(false) }
    val filterCount = selectedTags.size + listOfNotNull(kindFilter, categoryFilter).size

    fun toggleTag(tag: String) {
        selectedTags = ArrayList(if (tag in selectedTags) selectedTags - tag else selectedTags + tag)
    }

    fun clearFilters() {
        selectedTags = arrayListOf()
        categoryFilter = null
        kindFilter = null
    }

    fun matchesFilters(entry: FeedEntry): Boolean =
        (kindFilter == null || entry.kind == kindFilter) &&
            (categoryFilter == null || entry.category == categoryFilter) &&
            (selectedTags.isEmpty() || entry.tags.any { it in selectedTags }) && entry.authorId !in appearance.hidden

    val feedItems = remember(state.entries, state.pageEnds, forYou, mineOnly, feed.followedSpaceIds, selectedTags, kindFilter, categoryFilter, appearance.hidden) {
        (if (forYou) rankForYou(state.entries, state.pageEnds, feed.followedSpaceIds) else state.entries)
            .filter { matchesFilters(it) && (!mineOnly || it.communityId in feed.followedSpaceIds) }
    }

    fun browseTag(tag: String) {
        if (tag !in selectedTags) toggleTag(tag)
        selectedKey = null
        selected = null
        if (feed.activeSpace == null) tab = EchoTab.Feed
    }


    fun openWeb(uri: Uri) {
        try {
            CustomTabsIntent.Builder().setShowTitle(true).build().launchUrl(context, uri)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, "No browser is available to open Echo.", Toast.LENGTH_SHORT).show()
        }
    }

    fun closeDetail() {
        selectedKey = null
        selected = null
        replyText = ""
        replyMode = ReplyMode.New
        thread.close()
    }

    /** Runs something that signs, and says so when the phone cannot open the account. */
    fun act(action: () -> Unit) {
        try {
            action()
        } catch (_: java.security.GeneralSecurityException) {
            Toast.makeText(context, "This phone can’t open your account. Restore it first.", Toast.LENGTH_LONG).show()
            openScreen(EchoScreen.Account)
        } catch (_: java.io.IOException) {
            Toast.makeText(context, "There is no room to save this on the phone.", Toast.LENGTH_LONG).show()
        }
    }

    var joining by remember { mutableStateOf<String?>(null) }
    joining?.let { start ->
        JoinPrivateSpace(start, onJoined = { id ->
            joining = null
            // The list on screen hears about the new space a moment later.
            services.vault.value.spaces.value.firstOrNull { it.id == id }?.let { feed.openSpace(it.toSpace()) }
        }, onClose = { joining = null })
    }

    fun openItem(kind: String, id: String) {
        screenStack = arrayListOf()
        selected = null
        selectedKey = "$kind:$id"
        selectedOrigin = null
        feed.openLink(kind, id)
    }

    LaunchedEffect(incomingPhotos) { if (incomingPhotos.isNotEmpty()) openScreen(EchoScreen.Drafts) }
    LaunchedEffect(incomingLink, feed.spaces.items.isEmpty()) {
        val link = incomingLink ?: return@LaunchedEffect
        val path = link.pathSegments
        val id = path.getOrNull(1).orEmpty()
        when {
            path.firstOrNull() == "app" -> {
                screenStack = arrayListOf()
                closeDetail()
                when (id) {
                    "create" -> openScreen(EchoScreen.Drafts)
                    "search" -> { searchReturn = EchoTab.Feed; tab = EchoTab.Search }
                    "saved" -> tab = EchoTab.Saved
                    "messages" -> { tab = EchoTab.Messages; chatWith = path.getOrNull(2)?.let { RoomKeeper.roomFrom(it) ?: accountFrom(it) } }
                    "feed" -> tab = EchoTab.Feed
                }
            }
            path.firstOrNull() == "post" && id.startsWith("post-") -> openItem("post", id)
            path.firstOrNull() == "join" && id == "chatroom" && RoomKeeper.roomFrom(path.getOrNull(2).orEmpty()) != null -> {
                screenStack = arrayListOf()
                closeDetail()
                tab = EchoTab.Messages
                chatWith = RoomKeeper.roomFrom(path[2])
            }
            path.firstOrNull() == "join" && id == "community" -> {
                screenStack = arrayListOf()
                closeDetail()
                tab = EchoTab.Spaces
                joining = link.toString()
            }
            path.firstOrNull() in listOf("user", "chat") && accountFrom(id) != null -> {
                screenStack = arrayListOf()
                closeDetail()
                tab = EchoTab.Messages
                chatWith = accountFrom(id)
            }
            (path.firstOrNull() == "poll" || path.firstOrNull() == "vote") && id.startsWith("poll-") -> openItem("poll", id)
            path.firstOrNull() == "community" && path.getOrNull(2) == "poll" -> openItem("poll", path.getOrNull(3).orEmpty())
            path.firstOrNull() == "community" -> {
                // The directory may still be loading when the app was opened by the link.
                val space = feed.spacesById[id] ?: if (feed.spaces.items.isEmpty()) return@LaunchedEffect else null
                if (space != null) { screenStack = arrayListOf(); closeDetail(); feed.openSpace(space) } else openWeb(link)
            }
            else -> openWeb(link)
        }
        consumeLink()
    }
    /** The entry with this person's own vote in it. */
    fun seen(entry: FeedEntry): FeedEntry {
        val receipt = receipts.firstOrNull { it.pollId == entry.id } ?: return entry
        return afterVoting(entry, receipt, jobs.lastOrNull { it.kind == "vote" && it.target == entry.id }, feed.loadedAt)
    }
    deleting?.let { comment ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete this reply?") },
            text = { Text("Relays replace it with a deleted note. Copies that other people already have may remain.") },
            confirmButton = { TextButton(onClick = { deleting = null; act { services.deleteComment(comment.id) } }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
        )
    }
    val selectedId = selectedKey?.substringAfter(':')
    val selectedSpace = detail?.communityId.orEmpty()
    LaunchedEffect(selectedId, selectedSpace) { if (selectedId != null) thread.open(selectedId, selectedSpace) }

    fun select(entry: FeedEntry) {
        selected = entry
        selectedKey = entry.key
        selectedOrigin = entry.communityId?.let { entry.createdAt.toString() + " " + it }
        // Search results and old saved items lack current options, media and results.
        val current = state.entries.any { it.key == entry.key } || feed.spaceFeed.entries.any { it.key == entry.key }
        if (!current || state.cached) feed.refreshEntry(entry)
    }

    fun navigateBack() {
        when {
            screen != null -> closeScreen()
            selectedKey != null -> closeDetail()
            feed.activeSpace != null -> feed.closeSpace()
            tab == EchoTab.Search -> tab = searchReturn
            else -> tab = EchoTab.Feed
        }
    }
    val canGoBack = screen != null || selectedKey != null || feed.activeSpace != null ||
        tab == EchoTab.Search || tab == EchoTab.Saved || tab == EchoTab.More
    // Publish and Network can be bottom tabs of their own, where a back arrow would be misleading.
    val atRootTab = selectedKey == null && feed.activeSpace == null &&
        (tab == EchoTab.Feed || tab == EchoTab.Orbit || tab == EchoTab.Spaces || tab == EchoTab.Messages) &&
        when (screenStack.singleOrNull()) {
            EchoScreen.Drafts.name -> EchoDestination.Publish in navigationOrder.items
            EchoScreen.Network.name -> EchoDestination.Network in navigationOrder.items
            else -> false
        }
    BackHandler(enabled = canGoBack || tab != EchoTab.Feed, onBack = ::navigateBack)
    LaunchedEffect(Unit) {
        val key = selectedKey
        val origin = selectedOrigin?.split(' ', limit = 2)
        if (key != null && selected == null && origin?.size == 2) feed.reopen(key, origin[1], origin[0].toLongOrNull() ?: 0)
    }
    LifecycleResumeEffect(Unit) {
        // Only when the reader is at the top: a refresh replaces the list they are looking at.
        if (feedScroll.firstVisibleItemIndex == 0 && selectedKey == null) feed.refreshIfStale()
        onPauseOrDispose { }
    }
    LaunchedEffect(screen) { if (screen == EchoScreen.Drafts) feed.loadSpaces() }
    LaunchedEffect(tab) {
        if (tab == EchoTab.Spaces || tab == EchoTab.Orbit) feed.loadSpaces()
    }


    if (showFilters) {
        val page = if (feed.activeSpace != null) feed.spaceFeed else state
        val tags = selectedTags + page.entries.flatMap(FeedEntry::tags)
            .groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.map { it.key }
        val categories = (listOfNotNull(categoryFilter) + page.entries.mapNotNull(FeedEntry::category))
            .distinct().sorted()
        AlertDialog(
            onDismissRequest = { showFilters = false },
            title = { Text("Filter loaded items") },
            text = {
                LazyColumn(
                    Modifier.heightIn(max = 390.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    item {
                        Text("Content type", style = MaterialTheme.typography.titleSmall)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(null to "All", "post" to "Posts", "poll" to "Polls").forEach { (kind, label) ->
                                EchoFilterChip(selected = kindFilter == kind, onClick = { kindFilter = kind },
                                    label = { Text(label) })
                            }
                        }
                    }
                    if (categories.isNotEmpty()) item {
                        Text("Category", style = MaterialTheme.typography.titleSmall)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            categories.forEach { category ->
                                EchoFilterChip(selected = categoryFilter == category,
                                    onClick = { categoryFilter = category.takeUnless { it == categoryFilter } },
                                    label = { Text(category.replace('-', ' ')) })
                            }
                        }
                    }
                    if (tags.isNotEmpty()) item {
                        Text("Tags", style = MaterialTheme.typography.titleSmall)
                        Text("Items can match any selected tag.")
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            tags.distinct().take(60).forEach { tag ->
                                EchoFilterChip(selected = tag in selectedTags, onClick = { toggleTag(tag) },
                                    label = { Text("#$tag", maxLines = 1, overflow = TextOverflow.Ellipsis) })
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showFilters = false }) { Text("Done") } },
            dismissButton = { TextButton(onClick = ::clearFilters) { Text("Clear filters") } },
        )
    }


    val showHeaderShortcuts = !localThreadOpen && screen == null && selectedKey == null && feed.activeSpace == null &&
        (tab == EchoTab.Feed || tab == EchoTab.Orbit || tab == EchoTab.Spaces || tab == EchoTab.Messages)
    if (relaySheet) {
        RelayQuickSheet(
            onClose = { relaySheet = false },
            onOpenNetwork = {
                relaySheet = false
                openScreen(EchoScreen.Network)
            },
            onOpenWeb = { uri ->
                relaySheet = false
                openWeb(uri)
            },
        )
    }

    editingSlot?.let { slot ->
        EditEchoNavigation(navigationOrder, slot) { editingSlot = null }
    }

    Scaffold(

        bottomBar = {
            if (!localThreadOpen && selectedKey == null && tab != EchoTab.Search && screen != EchoScreen.Settings && screen != EchoScreen.Resilience && screen != EchoScreen.Account && screen != EchoScreen.Receipts && screen != EchoScreen.CreateSpace) {
                val current = when {
                    screen == EchoScreen.Network -> EchoDestination.Network
                    screen == EchoScreen.Drafts -> EchoDestination.Publish
                    tab == EchoTab.Orbit || tab == EchoTab.Spaces -> EchoDestination.Orbit
                    tab == EchoTab.Feed -> EchoDestination.Feed
                    tab == EchoTab.Messages -> EchoDestination.Messages
                    tab == EchoTab.Search -> EchoDestination.Search
                    else -> null
                }
                EchoBottomBar(navigationOrder, current, onEdit = { editingSlot = it }) { destination ->
                    closeDetail()
                    feed.closeSpace()
                    screenStack = arrayListOf()
                    when (destination) {
                        EchoDestination.Feed -> {
                            if (current == EchoDestination.Feed) scope.launch { feedScroll.animateScrollToItem(0) }
                            tab = EchoTab.Feed
                        }
                        EchoDestination.Orbit -> tab = EchoTab.Orbit
                        EchoDestination.Publish -> screenStack = arrayListOf(EchoScreen.Drafts.name)
                        EchoDestination.Network -> screenStack = arrayListOf(EchoScreen.Network.name)
                        EchoDestination.Messages -> tab = EchoTab.Messages
                        EchoDestination.Search -> { searchReturn = tab; tab = EchoTab.Search }
                        EchoDestination.Profile -> openScreen(EchoScreen.Account)
                        EchoDestination.Settings -> openScreen(EchoScreen.Settings)
                        EchoDestination.Rooms -> openWeb(echoUri("chatrooms"))
                        EchoDestination.Chain -> openWeb(echoUri("chain-explorer"))
                    }
                }
            }
        },

        topBar = {
        if (!localThreadOpen) Column {
            TopAppBar(
                title = {
                    val title = when {
                        screen != null -> screen.title
                        selectedKey != null -> if (selectedKey.orEmpty().startsWith("poll:")) "Poll" else "Post"
                        feed.activeSpace != null -> feed.activeSpace?.name
                        tab == EchoTab.Search -> "Search"
                        tab == EchoTab.Saved -> "Saved"
                        tab == EchoTab.More -> "More"
                        else -> null
                    }
                    if (title != null) Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.semantics { heading() })
                    else Text("Echo", fontFamily = echoWordmark, fontSize = 32.sp)
                },
                expandedHeight = 56.dp,
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                navigationIcon = {
                    if (canGoBack && !atRootTab) IconButton(onClick = ::navigateBack,
                        modifier = Modifier.semantics { contentDescription = "Back" }) {
                        EchoLineIcon("M20 12H4 M10 6l-6 6 6 6", MaterialTheme.colorScheme.onSurface)
                    }
                },
                actions = {
                    if (screen == EchoScreen.Network) {
                        IconButton(onClick = { networkRefresh++ },
                            modifier = Modifier.semantics { contentDescription = "Refresh network" }) {
                            EchoLineIcon("M20 4v6h-6 M20 10a8 8 0 1 0 0 5", MaterialTheme.colorScheme.onSurface)
                        }
                    }
                    if (screen == null && selectedKey == null && feed.activeSpace != null) {
                        TextButton(onClick = { showFilters = true }) {
                            Text(if (filterCount == 0) "Filter" else "Filter ($filterCount)")
                        }
                    }

                    if (showHeaderShortcuts) {
                        EchoHeaderButton(EchoShortcut.Search) {
                            searchReturn = tab
                            tab = EchoTab.Search
                        }
                        Box {
                            EchoHeaderButton(EchoShortcut.Account) { accountMenu = true }
                            DropdownMenu(expanded = accountMenu, onDismissRequest = { accountMenu = false }) {
                                DropdownMenuItem(text = { Text("Your profile") }, onClick = {
                                    accountMenu = false
                                    openScreen(EchoScreen.Account)
                                })
                                DropdownMenuItem(text = { Text("Saved") }, onClick = {
                                    accountMenu = false
                                    tab = EchoTab.Saved
                                })
                                DropdownMenuItem(text = { Text("App settings") }, onClick = {
                                    accountMenu = false
                                    openScreen(EchoScreen.Settings)
                                })
                                DropdownMenuItem(text = { Text("More") }, onClick = {
                                    accountMenu = false
                                    tab = EchoTab.More
                                })
                            }
                        }
                        EchoHeaderButton(EchoShortcut.Resilience) { openScreen(EchoScreen.Resilience) }
                        EchoHeaderButton(EchoShortcut.Relay) { relaySheet = true }
                    }

                },
            )
            if (showHeaderShortcuts && (tab == EchoTab.Orbit || tab == EchoTab.Spaces)) {
                PrimaryTabRow(selectedTabIndex = if (tab == EchoTab.Orbit) 0 else 1) {
                    Tab(selected = tab == EchoTab.Orbit, onClick = { tab = EchoTab.Orbit }, text = { Text("Map") })
                    Tab(selected = tab == EchoTab.Spaces, onClick = { tab = EchoTab.Spaces }, text = { Text("Spaces") })
                }
            }
        }
        },
    ) { insets ->
        val colors = MaterialTheme.colorScheme
        val stripes = if (colors.background.luminance() < .20f) colors.primary.copy(alpha = .035f) else Color.Transparent
        val content = Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets).echoLines(stripes)
            // Keep lines readable on tablets and in landscape.
            .wrapContentWidth().widthIn(max = 640.dp).fillMaxWidth()
        val padding = PaddingValues(18.dp)
        val spacing = Arrangement.spacedBy(14.dp)
        when {
            screen == EchoScreen.Network -> MobileNetwork(
                refresh = networkRefresh,
                onOpenWeb = { uri ->
                    if (uri == echoUri("resilience")) openScreen(EchoScreen.Resilience) else openWeb(uri)
                },
                modifier = content,
            )
            screen == EchoScreen.Resilience -> MobileResilience(feed = feed, onOpenNetwork = { openScreen(EchoScreen.Network) }, onOpenWeb = ::openWeb, modifier = content)
            screen == EchoScreen.Account -> PersonScreen(account, onOpenWeb = ::openWeb,
                onOpenActivity = { openScreen(EchoScreen.Activity) }, onOpenReceipts = { openScreen(EchoScreen.Receipts) }, modifier = content)
            screen == EchoScreen.Receipts -> ReceiptsScreen(content)
            screen == EchoScreen.CreateSpace -> CreateSpace(onCreated = { closeScreen(); openScreen(EchoScreen.Activity) }, modifier = content)
            screen == EchoScreen.Activity -> ActivityScreen(onOpen = { job ->
                val id = if (job.kind == "post" || job.kind == "poll") job.recordId else job.target
                openItem(if (id.startsWith("poll-")) "poll" else "post", id)
            }, modifier = content)
            screen == EchoScreen.Settings -> MobileSettings(appearance = appearance, onEditTabs = { editingSlot = 0 }, onOpenWebSettings = { openWeb(echoUri("settings")) }, modifier = content)
            screen == EchoScreen.Drafts -> key(draftRevision) {
                Composer(
                    modifier = content,
                    spaces = feed.privateSpaces + feed.spaces.items,
                    onLoadSpaces = { feed.loadSpaces(refresh = true) },
                    onOpenWeb = ::openWeb,
                    onCreateSpace = { openScreen(EchoScreen.CreateSpace) },
                    onPublished = { openScreen(EchoScreen.Activity) },
                    incomingPhotos = incomingPhotos,
                    onPhotosTaken = consumePhotos,
                )
            }
            selectedKey != null -> Column(content.imePadding()) {
                LazyColumn(Modifier.weight(1f).fillMaxWidth(), detailScroll, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) {
                if (feed.opening) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                // A search row can outlive its post. Never present one the relay has stopped listing.
                val removed = detail?.partial == true && feed.unlisted == detail.key
                if (detail == null || removed) {
                    if (!feed.opening) item {
                        EchoNotice(when {
                            removed || feed.unlisted == selectedKey -> "This item is no longer available on Echo."
                            state.loading -> "Loading…"
                            else -> "This item is no longer in your feed history."
                        })
                    }
                } else {
                    val receipt = receipts.firstOrNull { it.pollId == detail.id }
                    val voteJob = jobs.lastOrNull { it.kind == "vote" && it.target == detail.id }
                    val votable = canVote(detail, receipt)
                    item(key = "item") {
                        val link = echoUri(detail.kind, detail.id)
                        val isSaved = feed.saved.any { it.key == detail.key }
                        FeedCard(afterVoting(detail, receipt, voteJob, feed.loadedAt), spaceName = feed.spacesById[detail.communityId]?.name,
                            expanded = true, hideOptions = votable, reaction = reactions[detail.id],
                            onReact = { value -> act { services.react(detail.id, "post", value) } },
                            onTag = ::browseTag, onOpenWeb = ::openWeb) { openWeb(link) }
                        if (votable) VotePanel(detail) { picked ->
                            act {
                                if (services.vote(detail, picked) == null) {
                                    Toast.makeText(context, "This phone already voted in this poll.", Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                        if (receipt != null) ReceiptPanel(receipt, voteJob, services::retry, { services.outbox.discard(it.id) }) {
                            copyText(context, "Echo vote receipt", receipt.code, secret = true)
                        } else if (voteJob?.state == JobState.Failed) {
                            EchoNotice("Your vote wasn’t counted. " + refusalText(voteJob.error))
                        }
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (detail.kind == "poll" && detail.voting == Voting.Web && receipt == null &&
                                (detail.expiresAt <= 0 || detail.expiresAt > System.currentTimeMillis())
                            ) EchoButton(onClick = { openWeb(link) }) { Text("Vote on the web") }
                            if (!detail.sealed) EchoOutlinedButton(
                                onClick = { feed.toggleSaved(detail) },
                                enabled = feed.savedLoaded && !feed.saving,
                            ) { Text(if (isSaved) "Saved ✓" else "Save") }
                            EchoOutlinedButton(onClick = { shareLink(context, link) }) { Text("Share") }
                            EchoOutlinedButton(onClick = { openWeb(link) }) { Text("Open on the web") }
                            if (detail.authorId.isNotEmpty() && detail.authorId != me) EchoOutlinedButton(onClick = {
                                appearance.hide(detail.authorId)
                                closeDetail()
                                Toast.makeText(context, "You won’t see this person anymore. Undo it in App settings.", Toast.LENGTH_LONG).show()
                            }) { Text("Hide this person") }
                        }
                        if (feed.saveError) EchoNotice("The device couldn’t store your changes.")
                    }
                    threadItems(
                        arrangeComments(withPending(thread.comments, jobs, detail.id, me, thread.loadedAt)
                            // Anybody can write to the relay, but only members can encrypt for a private space.
                            .filter { it.authorId !in appearance.hidden && (!detail.sealed || it.sealed || it.deleted) }),
                        thread, detail.authorId, me, reactions,
                        onReply = { replyMode = ReplyMode.To(it) },
                        onEdit = { replyMode = ReplyMode.Edit(it); replyText = it.content },
                        onDelete = { deleting = it },
                        onLike = { comment -> act { services.react(comment.id, "comment", "up") } },
                        onMute = { appearance.hide(it.authorId) },
                        onMessage = { chatWith = it.authorId; closeDetail(); tab = EchoTab.Messages },
                        onRetry = services::retry, onDiscard = { services.outbox.discard(it.id) },
                    )
                }
                }
                if (detail != null && !detail.partial && !(feed.unlisted == detail.key)) ReplyBar(
                    replyText, { replyText = it }, replyMode,
                    onCancelMode = { if (replyMode is ReplyMode.Edit) replyText = ""; replyMode = ReplyMode.New },
                    onSend = {
                        act {
                            when (val mode = replyMode) {
                                is ReplyMode.Edit -> services.editComment(mode.comment.id, replyText.trim())
                                is ReplyMode.To -> services.comment(detail, replyText.trim(), mode.comment.id)
                                ReplyMode.New -> {
                                    services.comment(detail, replyText.trim(), null)
                                    // New replies appear first, which may be below the post.
                                    scope.launch { detailScroll.animateScrollToItem(1) }
                                }
                            }
                            detailKeyboard?.hide()
                            replyText = ""
                            replyMode = ReplyMode.New
                        }
                    },
                    name = if (profile.showName && profile.displayName.isNotBlank()) profile.displayName
                        else me?.let { generatePseudonym(detail.id, it) } ?: "a random name",
                )
            }

            feed.activeSpace != null -> {
                val space = checkNotNull(feed.activeSpace)
                val page = feed.spaceFeed
                PullToRefreshBox(
                    isRefreshing = page.loading && page.entries.isNotEmpty() && !feed.retrySpaceOlder,
                    onRefresh = { feed.loadSpaceFeed() },
                    modifier = content,
                ) {
                LazyColumn(
                    Modifier.fillMaxSize(),
                    spaceScroll,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    item {
                        Column(Modifier.padding(horizontal = 12.dp)) {
                        if (space.description.isNotBlank()) Text(space.description)
                        if (!space.sealed) Text(
                            spaceCount(space.memberCount, "member") + " · " + spaceCount(space.postCount, "post"),
                            Modifier.padding(top = 4.dp), color = colors.onSurfaceVariant,
                            style = MaterialTheme.typography.labelMedium,
                        )
                        if (space.rules.isNotEmpty()) {
                            Text("Space rules", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.titleMedium)
                            space.rules.take(10).forEach { rule -> Text("• " + rule) }
                        }
                        if (space.sealed) PrivateSpaceActions(space, onPost = {
                            context.getSharedPreferences("post-draft", 0).edit().putString("space", space.id).putString("space-name", space.name).apply()
                            draftRevision++
                            openScreen(EchoScreen.Drafts)
                        }, onLeft = feed::closeSpace)
                        else Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val following = space.id in feed.followedSpaceIds
                            if (following) EchoOutlinedButton(onClick = { feed.toggleFollowSpace(space) }) { Text("Following ✓") }
                            else EchoButton(onClick = { feed.toggleFollowSpace(space) }) { Text("Follow") }
                            EchoOutlinedButton(onClick = { openWeb(echoUri("community", space.id)) }) { Text("Open on Echo") }
                        }
                        }
                    }
                    if (page.loading && page.entries.isEmpty()) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    if (page.failed && !feed.retrySpaceOlder) item {
                        EchoNotice("Couldn’t reach this space’s feed.", "Retry") { feed.loadSpaceFeed() }
                    } else if (page.entries.isEmpty() && !page.loading) {
                        item { EchoNotice(if (space.sealed) "Nothing here yet." else "No public posts or polls in this space.") }
                    }
                    val visible = page.entries.filter(::matchesFilters)
                    if (filterCount > 0 && visible.isEmpty() && page.entries.isNotEmpty()) {
                        item { EchoNotice("No loaded items match these filters.", "Clear filters", ::clearFilters) }
                    }
                    items(visible, key = { it.key }, contentType = { it.kind }) { entry ->
                        FeedCard(seen(entry), reaction = reactions[entry.id], onReact = { value -> act { services.react(entry.id, "post", value) } }, onOpenWeb = ::openWeb) { select(entry) }
                    }
                    if (page.unreadable > 0) item(key = "unreadable") {
                        EchoNotice(plural(page.unreadable.toLong(), "item") + " left out, because this key doesn’t open it or its author couldn’t be confirmed.")
                    }
                    if (page.olderThan != null && page.entries.isNotEmpty()) item(key = "older") {
                        OlderItems(page, automatic = filterCount == 0) { feed.loadSpaceFeed(older = true) }
                    }
                }
                }
            }

            tab == EchoTab.Feed -> PullToRefreshBox(
                isRefreshing = state.loading && state.entries.isNotEmpty() && !feed.retryOlder,
                onRefresh = { feed.load() },
                modifier = content,
            ) {
                LazyColumn(Modifier.fillMaxSize(), feedScroll, contentPadding = PaddingValues(start = 10.dp, end = 10.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {

                stickyHeader {
                    Column(
                        Modifier.fillMaxWidth().background(colors.background).echoLines(stripes).padding(vertical = 3.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("Mine", "Relay", "Explore", "Nearby").forEach { scope ->
                                FeedSelector(scope, scope == if (mineOnly) "Mine" else "Relay", Modifier.weight(1f)) {
                                    when (scope) {
                                        "Mine" -> { mineOnly = true; feed.loadSpaces() }
                                        "Relay" -> mineOnly = false
                                        else -> openWeb(echoUri("home").buildUpon()
                                            .appendQueryParameter("scope", scope.lowercase(java.util.Locale.ROOT)).build())
                                    }
                                }
                            }
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            FeedSelector(
                                if (filterCount == 0) "All topics" else "Filters ($filterCount)",
                                filterCount > 0, Modifier.weight(1.45f), dropdown = true,
                            ) { showFilters = true }
                            FeedSelector("\u2726 For You", forYou, Modifier.weight(1f)) { appearance.setFeedOrder(true) }
                            FeedSelector("Latest", !forYou, Modifier.weight(.83f)) { appearance.setFeedOrder(false) }
                        }
                    }
                }
                if (showIntro) item {
                    EchoPanel(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically) {
                                Text("Polls you can verify", style = MaterialTheme.typography.titleMedium)
                                TextButton(onClick = { appearance.setFeedIntro(false) }) { Text("Hide") }
                            }
                            Text("Echo connects communities through peer-to-peer relays. Open a poll to see how its vote can be verified.",
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                EchoButton(onClick = { openScreen(EchoScreen.Drafts) }) { Text("Create a poll") }
                                EchoOutlinedButton(onClick = { tab = EchoTab.Spaces }) { Text("Browse Spaces") }
                            }
                        }
                    }
                }

                if (state.loading && state.entries.isEmpty()) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                if (state.failed && !feed.retryOlder) item {
                    EchoNotice(
                        if (state.cached) "You’re offline. Showing posts and polls from your last visit." else "Couldn’t reach the feed.",
                        "Retry",
                    ) { feed.load() }
                } else if (state.entries.isEmpty() && !state.loading) {
                    item { EchoNotice("No public posts or polls yet.") }
                }
                if (mineOnly && feedItems.isEmpty() && filterCount == 0 && !state.loading) item {
                    EchoNotice(
                        if (feed.followedSpaceIds.isEmpty()) "Follow spaces to fill your Mine feed."
                        else "No loaded posts from followed spaces. Load older items to keep looking.",
                        "Browse spaces",
                    ) { tab = EchoTab.Spaces }
                }
                if (filterCount > 0 && feedItems.isEmpty() && state.entries.isNotEmpty()) {
                    item { EchoNotice("No loaded items match these filters.", "Clear filters", ::clearFilters) }
                }
                items(feedItems, key = { it.key }, contentType = { it.kind }) { entry ->
                    FeedCard(seen(entry), spaceName = feed.spacesById[entry.communityId]?.name, reaction = reactions[entry.id], onReact = { value -> act { services.react(entry.id, "post", value) } }, onOpenWeb = ::openWeb) { select(entry) }
                }
                if (state.olderThan != null && state.entries.isNotEmpty()) item(key = "older") {
                    // With a narrow filter this could walk the whole history, so wait for a tap there.
                    OlderItems(state, automatic = filterCount == 0 && !mineOnly) { feed.load(older = true) }
                }
            }
            }
            tab == EchoTab.Search -> {
                val search = feed.search
                val matches = remember(query, state.entries, feed.saved, search.results) {
                    if (query.isBlank()) emptyList() else {
                        val local = (state.entries + feed.saved).filter { it.matchesSearch(query) }
                        // Loaded copies come first when de-duplicating because they are complete.
                        val known = local.associateBy(FeedEntry::key)
                        (search.results.map { known[it.key] ?: it } + local).distinctBy(FeedEntry::key)
                    }
                }
                val focus = remember { FocusRequester() }
                val keyboard = LocalSoftwareKeyboardController.current
                LaunchedEffect(Unit) { if (query.isBlank()) focus.requestFocus() }
                Column(content.imePadding()) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = {
                            query = it.take(200)
                            feed.searchEcho(query)
                        },
                        placeholder = { Text("Posts, polls or #tags") },
                        leadingIcon = { EchoLineIcon(EchoShortcut.Search.path, colors.onSurfaceVariant, 19.dp) },
                        trailingIcon = {
                            if (query.isNotEmpty()) IconButton(
                                onClick = { query = ""; feed.searchEcho(""); focus.requestFocus() },
                                modifier = Modifier.semantics { contentDescription = "Clear search" },
                            ) { EchoLineIcon("M6 6l12 12 M18 6 6 18", colors.onSurfaceVariant, 18.dp) }
                        },
                        singleLine = true,
                        shape = RoundedCornerShape(10.dp),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = {
                            keyboard?.hide()
                            feed.searchEcho(query, immediately = true)
                        }),
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp).focusRequester(focus),
                    )
                    Box(Modifier.fillMaxWidth().height(4.dp)) {
                        if (search.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    LazyColumn(Modifier.fillMaxSize(), searchScroll,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (query.isBlank()) item { EchoNotice("Search every public post and poll on Echo.") }
                        else if (search.failed) item {
                            EchoNotice(if (matches.isEmpty()) "Couldn’t reach search." else "Couldn’t reach search. Showing loaded and saved items.",
                                "Retry") { feed.searchEcho(query, immediately = true) }
                        } else if (matches.isEmpty() && !search.loading) item {
                            EchoNotice(if (query.trim().length < 2) "Type at least two characters." else "No matches.")
                        }
                        items(matches, key = { it.key }, contentType = { it.kind }) { entry ->
                            FeedCard(seen(entry), spaceName = feed.spacesById[entry.communityId]?.name, reaction = reactions[entry.id],
                                onReact = { value -> act { services.react(entry.id, "post", value) } }, onOpenWeb = ::openWeb) {
                                keyboard?.hide()
                                select(entry)
                            }
                        }
                    }
                }
            }
            tab == EchoTab.Spaces -> directoryState.SaveableStateProvider("spaces-directory") {
                MobileSpaces(
                    state = feed.spaces,
                    onRetry = { feed.loadSpaces(refresh = true) },
                    onOpenSpace = feed::openSpace,
                    modifier = content,
                    followedIds = feed.followedSpaceIds,
                    onToggleFollow = feed::toggleFollowSpace,
                    privateSpaces = feed.privateSpaces,
                    onJoinPrivate = { joining = "" },
                    onCreate = { openScreen(EchoScreen.CreateSpace) },
                )
            }
            tab == EchoTab.Orbit -> MobileOrbit(
                spaces = feed.spaces,
                feed = state,
                onOpenSpace = feed::openSpace,
                onOpenSpaces = { tab = EchoTab.Spaces },
                onOpenNetwork = { openScreen(EchoScreen.Network) },
                onOpenWeb = ::openWeb,
                modifier = content,
                followedIds = feed.followedSpaceIds,
            )
            tab == EchoTab.Messages -> MobileMessages(
                openWith = chatWith,
                onOpened = { chatWith = it },
                hidden = appearance.hidden,
                onHide = appearance::hide,
                modifier = content,
                onThreadVisibility = { localThreadOpen = it },
            )

            tab == EchoTab.Saved -> LazyColumn(
                content.imePadding(), savedScroll, contentPadding = padding, verticalArrangement = spacing,
            ) {
                if (!feed.savedLoaded) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                if (feed.savedLoaded && feed.saved.isEmpty()) {
                    item { Text("Save a post or poll to read it later on this device.") }
                }
                if (feed.saveError) item { Text("The device couldn’t store your changes.") }
                if (feed.saved.isNotEmpty()) item {
                    OutlinedTextField(
                        value = savedQuery,
                        onValueChange = { savedQuery = it },
                        label = { Text("Search saved posts and polls") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("all" to "All", "post" to "Posts", "poll" to "Polls").forEach { (kind, label) ->
                            EchoFilterChip(selected = savedKind == kind, onClick = { savedKind = kind },
                                label = { Text(label) })
                        }
                    }
                }
                val visible = feed.saved.filter { entry ->
                    (savedKind == "all" || entry.kind == savedKind) && entry.matchesSearch(savedQuery)
                }
                if (feed.saved.isNotEmpty() && visible.isEmpty()) item {
                    Text("No saved items match.")
                }
                items(visible, key = { it.key }, contentType = { it.kind }) { entry ->
                    FeedCard(seen(entry), spaceName = feed.spacesById[entry.communityId]?.name, reaction = reactions[entry.id], onReact = { value -> act { services.react(entry.id, "post", value) } }, onOpenWeb = ::openWeb) { select(entry) }
                }
            }

            else -> LazyColumn(content, contentPadding = padding, verticalArrangement = spacing) {
                item { EchoButton(onClick = { openScreen(EchoScreen.Drafts) }, modifier = Modifier.fillMaxWidth()) { Text("Create a post or poll") } }
                item { EchoOutlinedButton(onClick = { openScreen(EchoScreen.CreateSpace) }, modifier = Modifier.fillMaxWidth()) { Text("Create a space") } }
                item { EchoOutlinedButton(onClick = { openScreen(EchoScreen.Activity) }, modifier = Modifier.fillMaxWidth()) { Text("Sent items") } }
                item { EchoOutlinedButton(onClick = { openScreen(EchoScreen.Receipts) }, modifier = Modifier.fillMaxWidth()) { Text("Vote receipts") } }
                item { EchoOutlinedButton(onClick = { openScreen(EchoScreen.Resilience) }, modifier = Modifier.fillMaxWidth()) { Text("Resilience Center") } }
                item { EchoOutlinedButton(onClick = { openScreen(EchoScreen.Network) }, modifier = Modifier.fillMaxWidth()) { Text("Network") } }
                item { EchoOutlinedButton(onClick = { openScreen(EchoScreen.Settings) }, modifier = Modifier.fillMaxWidth()) { Text("App settings and relay status") } }
                item { Text("Continue on the Echo website", style = MaterialTheme.typography.titleLarge) }
                items(listOf(
                    "Your profile" to "profile",
                    "Chain explorer" to "chain-explorer",
                    "Calls and group chats" to "chat",
                    "Chat rooms" to "chatrooms",
                    "Account recovery and settings" to "settings",
                )) { (label, route) ->
                    EchoOutlinedButton(onClick = { openWeb(echoUri(route)) }, modifier = Modifier.fillMaxWidth()) {
                        Text(label)
                    }
                }
            }
        }
    }
}



private fun FeedEntry.matchesSearch(query: String): Boolean =
    query.trim().split(Regex("\\s+")).filter(String::isNotEmpty).all { term ->
        if (term.startsWith('#')) normalizeTag(term) in tags
        else title.contains(term, ignoreCase = true) ||
            body.contains(term, ignoreCase = true) ||
            author.contains(term, ignoreCase = true) ||
            category?.contains(term, ignoreCase = true) == true ||
            tags.any { it.contains(term, ignoreCase = true) }
    }


private fun shareLink(context: Context, link: Uri) {
    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, link.toString())
    context.startActivity(Intent.createChooser(send, "Share from Echo"))
}

/** Last row of a feed. Loads the next page once it scrolls into view, or on tap. */
@Composable
private fun OlderItems(page: FeedState, automatic: Boolean, load: () -> Unit) {
    if (automatic) LaunchedEffect(page.olderThan, page.loading, page.failed) {
        if (!page.loading && !page.failed) load()
    }
    when {
        page.failed -> EchoNotice("Couldn’t load older items.", "Retry", load)
        automatic || page.loading -> Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
        }
        else -> EchoOutlinedButton(onClick = load, modifier = Modifier.fillMaxWidth()) { Text("Load older posts and polls") }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FeedCard(
    entry: FeedEntry,
    spaceName: String? = null,
    expanded: Boolean = false,
    hideOptions: Boolean = false,
    reaction: String? = null,
    onReact: ((String) -> Unit)? = null,
    onTag: ((String) -> Unit)? = null,
    onOpenWeb: (Uri) -> Unit,
    open: () -> Unit,
) {
    val isPoll = entry.kind == "poll"
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val link = echoUri(entry.kind, entry.id)
    // Counts from the relay, plus what this person changed since they were read.
    val before = rememberSaveable(entry.key, entry.upvotes, entry.downvotes) { mutableStateOf(reaction) }.value
    fun shown(count: Long, value: String) =
        (count + (if (reaction == value) 1 else 0) - (if (before == value) 1 else 0)).coerceAtLeast(0)
    Column(Modifier.fillMaxWidth()) {
        Column(
            Modifier.fillMaxWidth()
                .then(if (expanded) Modifier else Modifier.clip(RoundedCornerShape(10.dp))
                    .clickable(onClickLabel = if (isPoll) "View poll" else "Read post", onClick = open))
                .padding(start = 12.dp, top = 10.dp, end = 12.dp, bottom = 2.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                val initial = entry.author.firstOrNull(Char::isLetterOrDigit)?.uppercaseChar()?.toString() ?: "?"
                Box(Modifier.size(32.dp).background(colors.primary, CircleShape).clearAndSetSemantics {},
                    contentAlignment = Alignment.Center) {
                    Text(initial, color = colors.onPrimary, style = MaterialTheme.typography.labelLarge)
                }
                Column(Modifier.weight(1f)) {
                    Text(entry.author.ifBlank { "Anonymous" }, color = colors.onSurface,
                        style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val age = if (entry.createdAt <= 0) null else ageLabel(entry.createdAt)
                    val subtitle = listOfNotNull(spaceName, age).joinToString(" · ")
                    if (subtitle.isNotEmpty()) Text(subtitle, color = colors.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (isPoll) Row(
                    Modifier.background(colors.surfaceVariant, EchoControlShape)
                        .border(1.dp, colors.outline, EchoControlShape)
                        .padding(horizontal = 7.dp, vertical = 3.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    EchoLineIcon("M3 20h18 M6 17v-5 M10 17V7 M14 17V4 M18 17V9", colors.onSurfaceVariant, 13.dp)
                    Text("Poll", color = colors.onSurface, style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace)
                }
            }

            if (entry.title.isNotBlank()) {
                Text(entry.title, color = colors.onSurface,
                    style = if (expanded) MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleMedium,
                    maxLines = if (expanded) Int.MAX_VALUE else 3, overflow = TextOverflow.Ellipsis)
            }
            if (entry.body.isNotBlank()) {
                if (expanded) SelectionContainer {
                    Text(linkedText(entry.body, colors.primary, onOpenWeb), color = colors.onSurface,
                        style = MaterialTheme.typography.bodyLarge)
                } else Text(entry.body, color = colors.onSurface.copy(alpha = .86f), style = MaterialTheme.typography.bodyMedium,
                    maxLines = 4, overflow = TextOverflow.Ellipsis)
            }

            val tallies = entry.results
            val total = tallies?.sumOf { it.votes }
            val options = if (expanded && tallies != null) {
                tallies.sortedByDescending { it.votes }.map { it.label to it }
            } else {
                (if (expanded) entry.options else entry.options.take(3))
                    .mapIndexed { index, option -> option to tallies?.getOrNull(index) }
            }
            if (options.isNotEmpty() && !hideOptions) Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                options.forEach { (option, tally) -> PollOption(option, tally, total, entry.multipleChoices, expanded) }
            }
            if (isPoll && tallies == null && entry.resultsStatus != null && expanded && !hideOptions) {
                Text(entry.resultsStatus, color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
            }
            if (isPoll && !expanded && entry.options.size > 3) {
                val more = entry.options.size - 3
                Text(
                    if (more == 1) "+1 more option" else "+$more more options",
                    color = colors.primary, style = MaterialTheme.typography.labelMedium,
                )
            }
            if (expanded) PostMedia(entry, openWeb = open)
            else PostMediaPreview(entry, onOpen = open)
            val tags = if (expanded) entry.tags else entry.tags.take(3)
            if (onTag != null) {
                if (tags.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    tags.forEach { tag -> AssistChip(onClick = { onTag(tag) }, label = { Text("#$tag") }) }
                }
            } else {
                val labels = listOfNotNull(entry.category?.replace('-', ' ')) + tags.map { "#$it" }
                if (labels.isNotEmpty()) Text(labels.joinToString("  "), color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Row(
                    Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    entry.upvotes?.let { shown(it, "up") }?.let { count ->
                        FeedCardAction("M12 20.5 4 13C-1 8.5 5.5 2.5 10 6L12 8 14 6C18.5 2.5 25 8.5 20 13Z",
                            count.toString(), "$count likes. " + if (reaction == "up") "Remove like" else "Like", if (reaction == "up") colors.primary else colors.onSurfaceVariant,
                            onReact?.let { { it("up") } })
                    }
                    entry.downvotes?.let { shown(it, "down") }?.let { count ->
                        FeedCardAction("M17 4h4v11h-4z M15 4H6L2 12v3h7l-1 5 2 2 5-7z",
                            count.toString(), "$count dislikes. " + if (reaction == "down") "Remove dislike" else "Dislike", if (reaction == "down") colors.primary else colors.onSurfaceVariant,
                            onReact?.let { { it("down") } })
                    }
                    entry.replyCount?.let { count ->
                        FeedCardAction("M21 5H3v16l4-4h14z", count.toString(), "$count replies", colors.onSurfaceVariant,
                            if (expanded) null else open)
                    }
                    if (total != null) {
                        val votes = plural(total, if (entry.multipleChoices) "selection" else "vote")
                        FeedCardAction("M12 11a3 3 0 1 0 0-6 3 3 0 0 0 0 6z M5 20v-2a4 4 0 0 1 4-4h6a4 4 0 0 1 4 4v2",
                            votes, votes, colors.onSurfaceVariant)
                    }
                    if (isPoll && entry.expiresAt > 0) {
                        val remaining = entry.expiresAt - System.currentTimeMillis()
                        val time = remainingLabel(remaining)
                        val soon = if (colors.background.luminance() < .2f) Color(0xFFFFC42C) else Color(0xFF8A5A00)
                        FeedCardAction("M12 2a10 10 0 1 0 0 20 10 10 0 0 0 0-20z M12 6v6l4 2", time,
                            "Poll deadline: $time", if (remaining in 1 until 6 * 3_600_000L) soon else colors.onSurfaceVariant)
                    }
                    entry.views?.let { count ->
                        Text(plural(count, "view"), Modifier.padding(start = 4.dp), color = colors.onSurfaceVariant,
                            style = MaterialTheme.typography.labelSmall, maxLines = 1)
                    }
                }
                if (!expanded) IconButton(onClick = { shareLink(context, link) },
                    modifier = Modifier.semantics { contentDescription = "Share" }) {
                    EchoLineIcon("M21 12l-7-7v4C7 10 4 15 3 21c2.5-3.5 6-5 11-5v4z", colors.onSurfaceVariant, 18.dp)
                }
            }
        }
        HorizontalDivider(color = colors.outlineVariant)
    }
}

@Composable
private fun PollOption(option: String, tally: PollTally?, total: Long?, multiple: Boolean, expanded: Boolean) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(10.dp)
    val fraction = if (tally != null && total != null && total > 0) {
        (tally.votes.toDouble() / total).toFloat().coerceIn(0f, 1f)
    } else 0f
    Column(
        Modifier.fillMaxWidth().border(1.dp, colors.outlineVariant, shape).padding(horizontal = 12.dp, vertical = 9.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (tally == null) {
                Box(Modifier.size(16.dp).border(1.dp, colors.primary.copy(alpha = .62f),
                    if (multiple) RoundedCornerShape(4.dp) else CircleShape))
            }
            Text(option, modifier = Modifier.weight(1f), color = colors.onSurface, style = MaterialTheme.typography.bodyMedium,
                maxLines = if (expanded) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis)
            if (tally != null) Text("${(fraction * 100).roundToInt()}%", color = colors.primary,
                style = MaterialTheme.typography.labelMedium, fontFamily = FontFamily.Monospace)
        }
        if (tally != null) {
            val track = RoundedCornerShape(4.dp)
            Box(Modifier.fillMaxWidth().padding(top = 6.dp).height(5.dp)
                .semantics { progressBarRangeInfo = ProgressBarRangeInfo(fraction, 0f..1f) }
                .background(colors.surfaceVariant, track)) {
                Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().background(colors.primary, track))
            }
            if (expanded) Text(plural(tally.votes, if (multiple) "selection" else "vote"),
                Modifier.padding(top = 4.dp), color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
        }
    }
}

private val webLink = Regex("https?://[^\\s<>\"]+", RegexOption.IGNORE_CASE)

private fun linkedText(text: String, color: Color, open: (Uri) -> Unit): AnnotatedString = buildAnnotatedString {
    var end = 0
    webLink.findAll(text).forEach { match ->
        // Sentence punctuation right after a link is not part of it.
        val url = match.value.trimEnd('.', ',', ';', ':', '!', '?', ')', ']', '\'')
        append(text.substring(end, match.range.first))
        withLink(LinkAnnotation.Clickable(url, TextLinkStyles(SpanStyle(color = color))) { open(Uri.parse(url)) }) { append(url) }
        end = match.range.first + url.length
    }
    append(text.substring(end))
}

@Composable
private fun FeedCardAction(path: String, text: String, label: String, tint: Color, click: (() -> Unit)? = null) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier.heightIn(min = 44.dp)
            .then(if (click == null) Modifier else Modifier.clickable(role = Role.Button, onClick = click))
            .clearAndSetSemantics {
                contentDescription = label
                if (click != null) {
                    role = Role.Button
                    onClick { click(); true }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier.background(colors.surfaceVariant.copy(alpha = .55f), EchoControlShape)
                .heightIn(min = 30.dp).padding(horizontal = 8.dp, vertical = 3.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            EchoLineIcon(path, tint, 14.dp)
            Text(text, color = tint, style = MaterialTheme.typography.labelMedium, maxLines = 1)
        }
    }
}

@Composable
private fun FeedSelector(
    text: String, active: Boolean, modifier: Modifier = Modifier, dropdown: Boolean = false, onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = if (dropdown) RoundedCornerShape(12.dp) else EchoControlShape
    val tint = if (active) colors.onPrimary else colors.onSurfaceVariant
    Row(
        modifier.heightIn(min = 44.dp)
            .selectable(active, role = if (dropdown) Role.Button else Role.Tab, onClick = onClick)
            .padding(vertical = 6.dp)
            .background(if (active) colors.primary else Color.Transparent, shape)
            .border(1.dp, if (active) colors.primary else colors.outlineVariant, shape)
            .padding(horizontal = if (dropdown) 12.dp else 4.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f, fill = dropdown)) {
            FixedRowText {
                Text(text, color = tint, style = MaterialTheme.typography.labelLarge, maxLines = 1,
                    overflow = TextOverflow.Ellipsis)
            }
        }
        if (dropdown) EchoLineIcon("M6 9l6 6 6-6", tint, 15.dp)
    }
}