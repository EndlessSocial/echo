package social.endless.echo.mobile

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.view.WindowCompat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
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
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    private val feed: FeedViewModel by viewModels()
    private val account: MobileAccountViewModel by viewModels()
    private var pendingDraft by mutableStateOf<IncomingPollDraft?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) receiveIntent(intent)
        enableEdgeToEdge()
        setContent {
            val appearance = rememberMobileAppearance()
            val dark = appearance.dark
            SideEffect {
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }
            MaterialTheme(
                colorScheme = if (dark) darkColorScheme(
                    primary = Color(0xFF3DFF7A),
                    onPrimary = Color.Black,
                    background = Color.Black,
                    surface = Color.Black,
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
                    surface = Color(0xFFF0F6F0),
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
                    EchoFeed(feed, account, appearance, pendingDraft) { pendingDraft = null }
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
        if (intent?.action != Intent.ACTION_SEND || intent.type != "text/plain") return
        val title = intent.getStringExtra(Intent.EXTRA_SUBJECT).orEmpty().trim().take(200)
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty().trim().take(500)
        if (title.isNotBlank() || text.isNotBlank()) pendingDraft = IncomingPollDraft(title, text)
    }
}

private data class IncomingPollDraft(val title: String, val text: String)

private enum class EchoTab { Feed, Orbit, Spaces, Messages, Saved, More, Search }
private enum class EchoScreen(val title: String) {
    Drafts("Drafts"), Account("Account"), Settings("App settings"), Network("Network"), Resilience("Resilience"),
}
private val echoWordmark = FontFamily(Font(R.font.grand_hotel))

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun EchoFeed(feed: FeedViewModel, account: MobileAccountViewModel, appearance: MobileAppearance, incoming: IncomingPollDraft?, consumeShare: () -> Unit) {
    val state = feed.state
    val context = LocalContext.current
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
                    draftStore.edit().putString("question", heading).putString("description", body)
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
    val liveDetail = (state.entries.asSequence() + feed.spaceFeed.entries.asSequence())
        .firstOrNull { it.key == selectedKey }
    val detail = liveDetail ?: selected?.copy(results = null) ?: feed.saved.firstOrNull { it.key == selectedKey }
    val feedScroll = rememberLazyListState()
    var mineOnly by rememberSaveable { mutableStateOf(false) }
    val forYou = appearance.forYou
    val showIntro = appearance.showFeedIntro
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
            (selectedTags.isEmpty() || entry.tags.any { it in selectedTags })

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
    }

    fun select(entry: FeedEntry) {
        selected = entry
        selectedKey = entry.key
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
    val canGoBack = screen != null || selectedKey != null || feed.activeSpace != null || tab == EchoTab.Search
    BackHandler(enabled = canGoBack || tab != EchoTab.Feed, onBack = ::navigateBack)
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
            if (!localThreadOpen && selectedKey == null && tab != EchoTab.Search && screen != EchoScreen.Settings && screen != EchoScreen.Resilience && screen != EchoScreen.Account) {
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
                        EchoDestination.Feed -> tab = EchoTab.Feed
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
                    val title = screen?.title ?: when (tab) {
                        EchoTab.Search -> "Search"
                        EchoTab.Saved -> "Saved"
                        EchoTab.More -> "More"
                        else -> null
                    }
                    if (title != null || canGoBack) Text(title ?: "Echo")
                    else Text("Echo", fontFamily = echoWordmark, fontSize = 32.sp)
                },
                expandedHeight = 56.dp,
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                navigationIcon = {
                    if (canGoBack) TextButton(onClick = ::navigateBack) { Text("Back") }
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

                    if (screen == null && selectedKey == null && feed.activeSpace != null) {
                        TextButton(onClick = { if (feed.activeSpace == null) feed.loadSpaces(refresh = true) else feed.loadSpaceFeed() }, enabled = !feed.spaces.loading && !feed.spaceFeed.loading) {
                            Text("Refresh")
                        }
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
            screen == EchoScreen.Account -> MobileAccount(account, onOpenWeb = ::openWeb, modifier = content)
            screen == EchoScreen.Settings -> MobileSettings(appearance = appearance, onEditTabs = { editingSlot = 0 }, onOpenWebSettings = { openWeb(echoUri("settings")) }, modifier = content)
            screen == EchoScreen.Drafts -> key(draftRevision) {
                DraftEditor(
                    modifier = content,
                    spaces = feed.spaces.items,
                    onLoadSpaces = { feed.loadSpaces(refresh = true) },
                    onOpenWeb = ::openWeb,
                )
            }
            selectedKey != null -> LazyColumn(content, contentPadding = padding) {
                if (detail == null) {
                    item { Text(if (state.loading) "Loading…" else "This item is no longer in your feed history.") }
                } else {
                    item {
                        val link = echoUri(detail.kind, detail.id)
                        FeedCard(detail, expanded = true, onTag = ::browseTag, onOpenWeb = ::openWeb) { openWeb(link) }
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            EchoOutlinedButton(
                                onClick = { feed.toggleSaved(detail) },
                                enabled = feed.savedLoaded && !feed.saving,
                            ) {
                                Text(if (feed.saved.any { it.key == detail.key }) "Remove saved item" else "Save for later")
                            }
                            TextButton(onClick = {
                                val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                                    .putExtra(Intent.EXTRA_TEXT, link.toString())
                                context.startActivity(Intent.createChooser(send, "Share from Echo"))
                            }) { Text("Share") }
                        }
                        if (feed.saveError) Text("The device couldn’t store your changes.")
                    }
                }
            }

            feed.activeSpace != null -> {
                val space = checkNotNull(feed.activeSpace)
                val page = feed.spaceFeed
                LazyColumn(
                    content,
                    contentPadding = padding,
                    verticalArrangement = spacing,
                ) {
                    item {
                        Text(space.name, style = MaterialTheme.typography.headlineSmall)
                        if (space.description.isNotBlank()) Text(space.description)
                        if (space.rules.isNotEmpty()) {
                            Text("Space rules", style = MaterialTheme.typography.titleMedium)
                            space.rules.take(10).forEach { rule -> Text("• " + rule) }
                        }
                        TextButton(onClick = { feed.toggleFollowSpace(space) }) {
                            Text(if (space.id in feed.followedSpaceIds) "Unfollow space" else "Follow space")
                        }
                        TextButton(onClick = { openWeb(echoUri("community", space.id)) }) {
                            Text("Visit space on Echo")
                        }
                    }
                    if (page.loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    if (page.failed) item {
                        Text("Couldn’t reach this space’s feed.")
                        TextButton(onClick = { feed.loadSpaceFeed(feed.retrySpaceOlder) }) { Text("Retry") }
                    } else if (page.entries.isEmpty() && !page.loading) {
                        item { Text("No public posts or polls in this space.") }
                    }
                    val visible = page.entries.filter(::matchesFilters)
                    if (filterCount > 0 && visible.isEmpty() && page.entries.isNotEmpty()) {
                        item { Text("No loaded items match these filters.") }
                    }
                    items(visible, key = { it.key }) { entry -> FeedCard(entry, onOpenWeb = ::openWeb) { select(entry) } }
                    if (page.olderThan != null && !page.failed) item {
                        EchoOutlinedButton(onClick = { feed.loadSpaceFeed(older = true) }, enabled = !page.loading) {
                            Text("Load older posts and polls")
                        }
                    }
                }
            }

            tab == EchoTab.Feed -> PullToRefreshBox(
                isRefreshing = state.loading && state.entries.isNotEmpty(),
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

                if (state.loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                if (state.cached) item { Text("Showing saved posts and polls from your last visit.") }
                if (state.failed) item {
                    Text("Couldn’t reach the feed.")
                    TextButton(onClick = { feed.load(feed.retryOlder) }) { Text("Retry") }
                } else if (state.entries.isEmpty() && !state.loading) {
                    item { Text("No public posts or polls on this page.") }
                }
                val loaded = state.entries.filter { matchesFilters(it) && (!mineOnly || it.communityId in feed.followedSpaceIds) }
                val visible = if (forYou) loaded.sortedWith(
                    compareByDescending<FeedEntry> { it.communityId in feed.followedSpaceIds }
                        .thenByDescending { it.views ?: 0L }
                        .thenByDescending { it.createdAt }
                ) else loaded
                if (mineOnly && loaded.isEmpty() && !state.loading) {
                    item {
                        Text(if (feed.followedSpaceIds.isEmpty()) "Follow spaces to fill your Mine feed."
                            else "No loaded posts from followed spaces. Load older items to keep looking.")
                        TextButton(onClick = { tab = EchoTab.Spaces }) { Text("Browse followed spaces") }
                    }
                }
                if (filterCount > 0 && visible.isEmpty() && state.entries.isNotEmpty()) {
                    item { Text("No loaded items match these filters.") }
                }
                items(visible, key = { it.key }) { entry -> FeedCard(entry, onOpenWeb = ::openWeb) { select(entry) } }
                if (state.olderThan != null && !state.failed) item {
                    EchoOutlinedButton(onClick = { feed.load(older = true) }, enabled = !state.loading) {
                        Text("Load older posts and polls")
                    }
                }
            }
            }
            tab == EchoTab.Search -> {
                val matches = if (query.isBlank()) emptyList() else
                    (state.entries + feed.saved).distinctBy(FeedEntry::key).filter { it.matchesSearch(query) }
                LazyColumn(content.imePadding(), contentPadding = padding, verticalArrangement = spacing) {
                    item {
                        OutlinedTextField(
                            value = query,
                            onValueChange = { query = it },
                            label = { Text("Search feed and saved items") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        TextButton(onClick = {
                            openWeb(echoUri("search").buildUpon().appendQueryParameter("q", query.trim()).build())
                        }) { Text("Search all of Echo on the web") }
                        if (query.isNotBlank() && matches.isEmpty()) Text("No matches in loaded or saved items.")
                    }
                    items(matches, key = { it.key }) { entry -> FeedCard(entry, onOpenWeb = ::openWeb) { select(entry) } }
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
                onOpenWeb = ::openWeb,
                modifier = content,
                onThreadVisibility = { localThreadOpen = it },
            )

            tab == EchoTab.Saved -> LazyColumn(
                content.imePadding(), contentPadding = padding, verticalArrangement = spacing,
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
                items(visible, key = { it.key }) { entry -> FeedCard(entry, onOpenWeb = ::openWeb) { select(entry) } }
            }

            else -> LazyColumn(content, contentPadding = padding, verticalArrangement = spacing) {
                item {
                    EchoButton(onClick = { openScreen(EchoScreen.Drafts) }, modifier = Modifier.fillMaxWidth()) {
                        Text("Drafts")
                    }
                }
                item { EchoOutlinedButton(onClick = { openScreen(EchoScreen.Resilience) }, modifier = Modifier.fillMaxWidth()) { Text("Resilience Center") } }
                item { EchoOutlinedButton(onClick = { openScreen(EchoScreen.Network) }, modifier = Modifier.fillMaxWidth()) { Text("Network") } }
                item { EchoOutlinedButton(onClick = { openScreen(EchoScreen.Settings) }, modifier = Modifier.fillMaxWidth()) { Text("App settings and relay status") } }
                item { Text("Continue on the Echo website", style = MaterialTheme.typography.titleLarge) }
                items(listOf(
                    "Create a post or poll" to "create",
                    "Your profile" to "profile",
                    "Chain explorer" to "chain-explorer",
                    "Direct messages and calls" to "chat",
                    "Chat rooms" to "chatrooms",
                    "Create a space" to "create-community",
                    "Find or verify a vote receipt" to "receipt",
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


@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FeedCard(
    entry: FeedEntry,
    expanded: Boolean = false,
    onTag: ((String) -> Unit)? = null,
    onOpenWeb: (Uri) -> Unit,
    open: () -> Unit,
) {
    val isPoll = entry.kind == "poll"
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val link = echoUri(entry.kind, entry.id)
    val openReactions = { onOpenWeb(link) }
    val share = {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, link.toString())
        context.startActivity(Intent.createChooser(send, "Share from Echo"))
    }
    Column(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (isPoll) {
                Row(
                    Modifier.background(colors.surfaceVariant, RoundedCornerShape(5.dp))
                        .border(1.dp, colors.outline, RoundedCornerShape(5.dp))
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    EchoLineIcon("M3 20h18 M6 17v-5 M10 17V7 M14 17V4 M18 17V9", colors.onSurfaceVariant, 14.dp)
                    Text("Poll", color = colors.onSurface, style = MaterialTheme.typography.labelMedium,
                        fontFamily = FontFamily.Monospace)
                }
            }
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                val initial = entry.author.firstOrNull(Char::isLetterOrDigit)?.uppercaseChar()?.toString() ?: "?"
                Box(Modifier.size(30.dp).background(colors.primary, CircleShape), contentAlignment = Alignment.Center) {
                    Text(initial, color = colors.onPrimary, style = MaterialTheme.typography.labelLarge)
                }
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(entry.author.ifBlank { "Anonymous" }, color = colors.onSurface,
                            style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (entry.createdAt > 0) {
                            Text(
                                android.text.format.DateUtils.getRelativeTimeSpanString(
                                    entry.createdAt, System.currentTimeMillis(),
                                    android.text.format.DateUtils.MINUTE_IN_MILLIS,
                                ).toString(),
                                color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                            )
                        }
                    }
                    Text("interpoll.endless.social",
                        modifier = Modifier.background(colors.surfaceVariant, RoundedCornerShape(5.dp))
                            .border(1.dp, colors.outlineVariant, RoundedCornerShape(5.dp))
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                        color = colors.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace)
                }
            }

            if (entry.title.isNotBlank()) {
                Text(entry.title, modifier = if (expanded) Modifier else Modifier.clickable(onClick = open),
                    style = if (expanded) MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleMedium, maxLines = if (expanded) Int.MAX_VALUE else 3, overflow = TextOverflow.Ellipsis)
            }
            if (entry.body.isNotBlank()) {
                Text(entry.body, style = MaterialTheme.typography.bodyMedium, maxLines = if (expanded) Int.MAX_VALUE else 4, overflow = TextOverflow.Ellipsis)
            }

            val tallies = entry.results
            val total = tallies?.sumOf { it.votes }
            val options = if (expanded && tallies != null) {
                tallies.sortedByDescending { it.votes }.map { it.label to it }
            } else {
                (if (expanded) entry.options else entry.options.take(3))
                    .mapIndexed { index, option -> option to tallies?.getOrNull(index) }
            }
            options.forEach { (option, tally) ->
                val shape = RoundedCornerShape(12.dp)
                Column(
                    Modifier.fillMaxWidth()
                        .background(if (expanded) Color.Transparent else colors.surface, shape)
                        .then(if (expanded) Modifier else Modifier.border(1.dp, colors.outlineVariant, shape))
                        .clickable(role = Role.Button, onClickLabel = if (expanded) "Open voting on Echo" else "View poll", onClick = open)
                        .padding(horizontal = if (expanded) 0.dp else 12.dp, vertical = 9.dp),
                ) {
                    val fraction = if (tally != null && total != null && total > 0) {
                        (tally.votes.toDouble() / total).toFloat().coerceIn(0f, 1f)
                    } else 0f
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (!expanded || tally == null) {
                            Box(Modifier.size(16.dp).border(1.dp, colors.primary.copy(alpha = .62f),
                                if (entry.multipleChoices) RoundedCornerShape(4.dp) else CircleShape))
                        }
                        Text(option, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                            maxLines = if (expanded) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis)
                        tally?.let {
                            Text(if (expanded) "${(fraction * 100).roundToInt()}%" else it.votes.toString(),
                                color = if (expanded) colors.primary else colors.onSurfaceVariant,
                                style = MaterialTheme.typography.labelMedium, fontFamily = FontFamily.Monospace)
                        }
                    }
                    if (tally != null) {
                        val animated by animateFloatAsState(fraction, tween(durationMillis = 500), label = "Poll result")
                        val track = RoundedCornerShape(if (expanded) 8.dp else 4.dp)
                        Box(Modifier.fillMaxWidth().padding(top = 6.dp).height(if (expanded) 8.dp else 5.dp)
                            .semantics { progressBarRangeInfo = ProgressBarRangeInfo(fraction, 0f..1f) }
                            .background(colors.surfaceVariant, track)) {
                            Box(Modifier.fillMaxWidth(animated).fillMaxHeight().background(colors.primary, track))
                        }
                        if (expanded) {
                            Text(if (entry.multipleChoices) {
                                if (tally.votes == 1L) "1 selection" else "${tally.votes} selections"
                            } else if (tally.votes == 1L) "1 vote" else "${tally.votes} votes",
                                Modifier.padding(top = 4.dp), color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
            if (isPoll && tallies == null && entry.resultsStatus != null) {
                Text(entry.resultsStatus, color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
            }
            if (isPoll && !expanded && entry.options.size > 3) {
                val more = entry.options.size - 3
                Text(
                    if (more == 1) "+1 more option" else "+$more more options",
                    Modifier.clickable(onClick = open),
                    color = colors.primary, style = MaterialTheme.typography.labelMedium,
                )
            }
            if (expanded) PostMedia(entry, openWeb = open)
            else PostMediaPreview(entry, onOpen = open)
            if (entry.category != null) {
                Text(entry.category.replace('-', ' '), style = MaterialTheme.typography.labelMedium)
            }
            val tags = if (expanded) entry.tags else entry.tags.take(3)
            if (tags.isNotEmpty()) {
                if (onTag != null) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        tags.forEach { tag ->
                            AssistChip(onClick = { onTag(tag) }, label = { Text("#$tag") })
                        }
                    }
                } else {
                    Text(tags.joinToString(" ") { "#$it" }, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            HorizontalDivider(color = colors.outlineVariant)
            Row(
                Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FeedCardAction("M12 20.5 4 13C-1 8.5 5.5 2.5 10 6L12 8 14 6C18.5 2.5 25 8.5 20 13Z",
                    entry.upvotes?.toString() ?: "—", "Like on Echo", colors.primary, openReactions)
                FeedCardAction("M17 4h4v11h-4z M15 4H6L2 12v3h7l-1 5 2 2 5-7z",
                    entry.downvotes?.toString() ?: "—", "Dislike on Echo", colors.onSurfaceVariant, openReactions)
                if (isPoll) {
                    if (total != null) {
                        FeedCardAction("M12 11a3 3 0 1 0 0-6 3 3 0 0 0 0 6z M5 20v-2a4 4 0 0 1 4-4h6a4 4 0 0 1 4 4v2",
                            if (entry.multipleChoices) {
                                if (total == 1L) "1 selection" else "$total selections"
                            } else if (total == 1L) "1 vote" else "$total votes",
                            "Open poll results", colors.onSurfaceVariant, open)
                    }
                    if (entry.expiresAt > 0) {
                        val remaining = entry.expiresAt - System.currentTimeMillis()
                        val minutes = remaining / 60_000
                        val time = when {
                            remaining <= 0 -> "Ended"
                            minutes >= 1_440 -> "${minutes / 1_440}d left"
                            minutes >= 60 -> "${minutes / 60}h ${minutes % 60}m left"
                            minutes >= 1 -> "${minutes}m left"
                            else -> "<1m left"
                        }
                        FeedCardAction("M12 2a10 10 0 1 0 0 20 10 10 0 0 0 0-20z M12 6v6l4 2", time,
                            "Poll deadline", if (remaining in 1 until 6 * 3_600_000L) Color(0xFFFFC42C) else colors.onSurfaceVariant)
                    }
                } else {
                    FeedCardAction("M21 5H3v16l4-4h14z", entry.replyCount?.toString() ?: "—",
                        "Replies", colors.onSurfaceVariant, open)
                }
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val count = entry.views
                Text(
                    when (count) {
                        null -> "\u2014 views"
                        1L -> "1 view"
                        else -> "${java.text.NumberFormat.getIntegerInstance().format(count)} views"
                    },
                    Modifier.weight(1f), color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.labelMedium, fontFamily = FontFamily.Monospace,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                val openLabel = when {
                    expanded && isPoll -> "Open voting on Echo"
                    expanded -> "Open replies on Echo"
                    isPoll -> "View poll"
                    else -> "Read post"
                }
                Row(
                    Modifier.weight(2.4f, fill = false).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FeedCardAction(null, openLabel, openLabel, colors.onSurfaceVariant, open)
                    FeedCardAction("M21 12l-7-7v4C7 10 4 15 3 21c2.5-3.5 6-5 11-5v4z",
                        "Share", "Share", colors.onSurfaceVariant, share)
                }
            }
        }
        HorizontalDivider(color = colors.outlineVariant)
    }
}

@Composable
private fun FeedCardAction(path: String?, text: String, label: String, tint: Color, click: (() -> Unit)? = null) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier.heightIn(min = 44.dp)
            .then(if (click == null) Modifier else Modifier.clickable(role = Role.Button, onClick = click))
            .semantics(mergeDescendants = true) { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier.background(colors.surfaceVariant.copy(alpha = .55f), EchoControlShape)
                .border(1.dp, colors.outline, EchoControlShape)
                .heightIn(min = 30.dp).padding(horizontal = 8.dp, vertical = 3.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (path != null) EchoLineIcon(path, tint, 14.dp)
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
        Text(text, color = tint, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = dropdown))
        if (dropdown) EchoLineIcon("M6 9l6 6 6-6", tint, 15.dp)
    }
}