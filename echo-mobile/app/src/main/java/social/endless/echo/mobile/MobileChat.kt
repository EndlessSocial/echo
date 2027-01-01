package social.endless.echo.mobile

import android.content.Context
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import social.endless.echo.mobile.core.Attachment
import social.endless.echo.mobile.core.CallRecord
import social.endless.echo.mobile.core.Chat
import social.endless.echo.mobile.core.ChatMessage
import social.endless.echo.mobile.core.Delivery
import social.endless.echo.mobile.core.Messenger
import social.endless.echo.mobile.core.Room
import social.endless.echo.mobile.core.RoomKeeper
import social.endless.echo.mobile.core.isAccountId
import social.endless.echo.mobile.core.isRoomId
import social.endless.echo.mobile.core.visible
import java.io.IOException

/** An account ID, or a profile or chat link that contains one. */
internal fun accountFrom(text: String): String? =
    Regex("(?<![0-9a-f])[0-9a-f]{64}(?![0-9a-f])").find(text.trim().lowercase())?.value?.takeIf(::isAccountId)

internal fun Chat.title(): String = name.ifBlank { peer.take(8) }

internal fun messagePreview(text: String): String =
    Attachment.read(text)?.let { if (it.isImage) "Photo" else "File: " + it.name } ?: text

@Composable
internal fun MobileMessages(
    openWith: String?,
    onOpened: (String?) -> Unit,
    hidden: Set<String>,
    onHide: (String) -> Unit,
    modifier: Modifier = Modifier,
    onThreadVisibility: (Boolean) -> Unit = {},
) {
    val services = LocalContext.current.echo
    val messenger by services.messenger.collectAsState()
    val scope = rememberCoroutineScope()
    val current = messenger
    val reportThread by rememberUpdatedState(onThreadVisibility)
    DisposableEffect(Unit) { onDispose { reportThread(false) } }
    if (current == null) {
        SideEffect { reportThread(false) }
        var problem by remember { mutableStateOf<String?>(null) }
        var busy by remember { mutableStateOf(services.messagesOn) }
        fun turnOn() {
            busy = true
            problem = null
            scope.launch {
                problem = services.openMessages()
                busy = false
            }
        }
        LaunchedEffect(Unit) { if (services.messagesOn) turnOn() }
        Column(modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Private messages", style = MaterialTheme.typography.titleLarge)
            Text("Messages are encrypted on your phone. Relays pass them on without being able to read them, and keep them for people who are offline.")
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            else EchoButton(onClick = ::turnOn) { Text("Turn on messages") }
            problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
        return
    }
    val chats by current.chats.collectAsState()
    val status by current.status.collectAsState()
    val keeper by services.rooms.collectAsState()
    val rooms by remember(keeper) { keeper?.rooms ?: kotlinx.coroutines.flow.MutableStateFlow(emptyMap()) }.collectAsState()
    val roomId = openWith?.takeIf(::isRoomId)
    LaunchedEffect(openWith, current) { if (openWith != null && roomId == null) current.open(openWith, "") }
    val chat = openWith?.let(chats::get)
    SideEffect { reportThread(chat != null || roomId != null) }
    val currentRooms = keeper
    if (roomId != null && currentRooms != null) {
        RoomThread(currentRooms, roomId, rooms[roomId], modifier, onClose = { onOpened(null) }, onMessage = { onOpened(it) })
    } else if (chat != null) {
        ChatThread(current, chat, status, modifier, onClose = { onOpened(null) }, onHide = { onHide(chat.peer); onOpened(null) })
    } else {
        ChatList(current, chats.values.filter { it.peer !in hidden && !it.removed }, currentRooms, rooms.values.toList(), status, onOpened, modifier)
    }
}

@Composable
private fun ChatList(
    messenger: Messenger, chats: List<Chat>, keeper: RoomKeeper?, rooms: List<Room>, status: Messenger.Status, onOpen: (String) -> Unit, modifier: Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var filter by rememberSaveable { mutableStateOf("") }
    var adding by rememberSaveable { mutableStateOf(false) }
    var creating by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val watch = context.echo.watch
    var notices by remember { mutableStateOf(watch.enabled && Notices.allowed(context)) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        watch.enabled = granted
        notices = granted
    }
    val sorted = remember(chats, filter) {
        chats.filter { chat ->
            filter.isBlank() || chat.title().contains(filter.trim(), true) || chat.messages.any { it.visible && messagePreview(it.text).contains(filter.trim(), true) }
        }.sortedByDescending { chat -> chat.messages.lastOrNull(ChatMessage::visible)?.at ?: 0 }
    }
    Column(modifier) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(filter, { filter = it }, Modifier.weight(1f), placeholder = { Text("Search messages") }, singleLine = true,
                leadingIcon = { EchoLineIcon(EchoShortcut.Search.path, colors.onSurfaceVariant, 19.dp) }, shape = RoundedCornerShape(10.dp))
            EchoButton(onClick = { adding = true }) { Text("New") }
        }
        StatusLine(messenger, status)
        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            if (!notices && chats.isNotEmpty()) item {
                EchoPanel(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
                    Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Get a notification when somebody writes to you", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        TextButton(onClick = {
                            if (Notices.allowed(context)) { watch.enabled = true; notices = true }
                            else ask.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                        }) { Text("Turn on") }
                    }
                }
            }
            if (keeper != null) {
                item {
                    Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Group rooms", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = colors.onSurfaceVariant)
                        TextButton(onClick = { creating = true }) { Text("New room") }
                    }
                }
                items(rooms.filter { filter.isBlank() || it.name.contains(filter.trim(), true) }.sortedByDescending { it.items.lastOrNull()?.row?.at ?: 0 }, key = Room::id) { room ->
                    RoomRowView(keeper, room) { onOpen(room.id) }
                }
                item { Text("People", Modifier.padding(start = 14.dp, top = 12.dp, bottom = 4.dp), style = MaterialTheme.typography.titleSmall, color = colors.onSurfaceVariant) }
            }
            if (sorted.isEmpty()) item {
                EchoNotice(if (filter.isBlank()) "No messages yet. Start one with a person’s profile link or account ID, or from a reply they wrote." else "No matches.")
            }
            items(sorted, key = Chat::peer) { chat ->
                val last = chat.messages.lastOrNull(ChatMessage::visible)
                Row(Modifier.fillMaxWidth().clickable { onOpen(chat.peer) }.padding(horizontal = 14.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(11.dp)) {
                    ChatAvatar(chat.title())
                    Column(Modifier.weight(1f)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(chat.title(), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (last != null) Text(ageLabel(last.at), color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
                        }
                        Text(
                            when {
                                chat.draft.isNotBlank() -> "Draft: " + chat.draft
                                last == null -> "No messages yet"
                                else -> (if (last.outgoing) "You: " else "") + messagePreview(last.text)
                            },
                            color = if (chat.unread > 0) colors.onSurface else colors.onSurfaceVariant,
                            fontWeight = if (chat.unread > 0) FontWeight.Bold else FontWeight.Normal,
                            style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (chat.unread > 0) UnreadBadge(chat.unread)
                }
            }
        }
    }
    if (creating && keeper != null) CreateRoomDialog(keeper) { id ->
        creating = false
        if (id != null) onOpen(id)
    }
    if (adding) {
        var who by remember { mutableStateOf("") }
        var name by remember { mutableStateOf("") }
        val invited = RoomKeeper.roomFrom(who)
        val account = if (invited == null) accountFrom(who) else null
        val mine = LocalContext.current.echo.accountId
        AlertDialog(
            onDismissRequest = { adding = false },
            title = { Text("New message") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(who, { who = it.take(300) }, label = { Text("Profile link, account ID or room invite") }, maxLines = 3)
                    OutlinedTextField(name, { name = it.take(60) }, label = { Text("Name, only for you") }, singleLine = true)
                    if (who.isNotBlank() && account == null && invited == null) Text("This contains no account ID or invite.", color = colors.error)
                    if (account != null && account == mine) Text("This is your own account.", color = colors.error)
                }
            },
            confirmButton = {
                TextButton(enabled = invited != null || (account != null && account != mine), onClick = {
                    if (invited != null) {
                        adding = false
                        onOpen(invited)
                    } else                     scope.launch {
                        messenger.open(checkNotNull(account), name)
                        adding = false
                        onOpen(account)
                    }
                }) { Text("Continue") }
            },
            dismissButton = { TextButton(onClick = { adding = false }) { Text("Cancel") } },
        )
    }
}

@Composable
internal fun UnreadBadge(count: Int) {
    Box(Modifier.background(MaterialTheme.colorScheme.primary, CircleShape).padding(horizontal = 8.dp, vertical = 3.dp)
        .semantics { contentDescription = plural(count.toLong(), "new message") }) {
        Text(count.coerceAtMost(99).toString(), color = MaterialTheme.colorScheme.onPrimary, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun StatusLine(messenger: Messenger, status: Messenger.Status) {
    val scope = rememberCoroutineScope()
    var moving by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf(false) }
    when (status) {
        Messenger.Status.Online -> Unit
        Messenger.Status.OtherDevice -> {
            EchoPanel(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Messages are active on another device", style = MaterialTheme.typography.titleSmall)
                    Text("This account gets its messages in a browser or on another phone. You can move them here. The other device then stops receiving, and people you wrote with are asked to confirm the change.")
                    EchoButton(onClick = { moving = true }) { Text("Use this phone") }
                    if (problem) Text("Couldn’t reach the relay. Try again.", color = MaterialTheme.colorScheme.error)
                }
            }
            if (moving) AlertDialog(
                onDismissRequest = { moving = false },
                title = { Text("Move messages to this phone?") },
                text = { Text("Older messages stay on the other device and can’t be copied.") },
                confirmButton = {
                    TextButton(onClick = {
                        moving = false
                        problem = false
                        scope.launch {
                            try {
                                messenger.useThisDevice()
                            } catch (_: IOException) {
                                problem = true
                            }
                        }
                    }) { Text("Move here") }
                },
                dismissButton = { TextButton(onClick = { moving = false }) { Text("Cancel") } },
            )
        }
        else -> Text(if (status == Messenger.Status.Connecting) "Connecting…" else "Offline. Messages are sent when you’re connected again.",
            Modifier.padding(horizontal = 14.dp, vertical = 2.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
    }
}

private fun rowTime(row: Any): Long = (row as? ChatMessage)?.at ?: (row as CallRecord).at

@Composable
private fun ChatThread(messenger: Messenger, chat: Chat, status: Messenger.Status, modifier: Modifier, onClose: () -> Unit, onHide: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val services = context.echo
    val scope = rememberCoroutineScope()
    val typing by messenger.typing.collectAsState()
    var draft by rememberSaveable(chat.peer) { mutableStateOf(chat.draft) }
    var menu by remember { mutableStateOf(false) }
    var dialog by remember { mutableStateOf<String?>(null) }
    var sending by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    var typedAt by remember { mutableLongStateOf(0L) }
    val messages = remember(chat.messages) { chat.messages.filter(ChatMessage::visible).asReversed() }
    val calls by services.calls.collectAsState()
    val log by services.callLog.collectAsState()
    val rows: List<Any> = remember(messages, log) {
        (messages + log.filter { it.peer == chat.peer }).sortedByDescending(::rowTime)
    }
    val startCall = rememberCallPermission { video -> calls?.start(chat.peer, video) }
    val list = rememberLazyListState()
    LaunchedEffect(messages.firstOrNull()?.id) {
        // Somebody reading older messages stays where they are, unless they wrote the new one.
        if (messages.firstOrNull()?.outgoing == true || list.firstVisibleItemIndex <= 2) list.animateScrollToItem(0)
    }

    fun close() {
        services.scope.launch { messenger.saveDraft(chat.peer, draft) }
        onClose()
    }
    BackHandler(onBack = ::close)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(chat.unread, lifecycle) {
        // An open conversation in the background has not been read by anybody.
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            Notices.clearChat(context, chat.peer)
            if (chat.unread > 0) messenger.markRead(chat.peer)
        }
    }
    DisposableEffect(chat.peer) {
        services.openChat = chat.peer
        onDispose { services.openChat = null }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { source ->
        if (source != null) scope.launch {
            sending = true
            problem = services.sendPhoto(chat.peer, source)
            sending = false
        }
    }

    Column(modifier.navigationBarsPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().background(colors.background).padding(horizontal = 4.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ChatIcon("Back", "M20 12H4 M10 6l-6 6 6 6", onClick = ::close)
            ChatAvatar(chat.title())
            Column(Modifier.weight(1f)) {
                Text(chat.title(), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(if (chat.peer in typing) "Typing…" else "End-to-end encrypted", color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
            }
            if (calls != null && messages.any { it.outgoing }) {
                ChatIcon("Voice call", HANDSET) { startCall(false) }
                ChatIcon("Video call", CAMERA) { startCall(true) }
            }
            Box {
                ChatIcon("Conversation options", "M12 5v1 M12 11.5v1 M12 18v1") { menu = true }
                DropdownMenu(menu, { menu = false }) {
                    listOf("name" to "Change name", "safety" to "Compare security code", "delete" to "Delete messages", "hide" to "Hide this person").forEach { (key, label) ->
                        DropdownMenuItem(text = { Text(label) }, onClick = { menu = false; dialog = key })
                    }
                }
            }
        }
        HorizontalDivider(color = colors.primary.copy(alpha = .16f))
        if (status != Messenger.Status.Online) StatusLine(messenger, status)
        if (chat.identityChanged) EchoPanel(Modifier.fillMaxWidth().padding(10.dp)) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("${chat.title()} uses a new device", style = MaterialTheme.typography.titleSmall)
                Text("That happens with a new phone or a cleared browser. It can also mean that somebody else has their recovery phrase. Ask them some other way if you’re not sure.")
                EchoButton(onClick = { scope.launch { messenger.acceptNewIdentity(chat.peer) } }) { Text("Accept the new device") }
            }
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), list, reverseLayout = true, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)) {
            if (rows.isEmpty()) item { EchoNotice("Nobody but the two of you can read what you write here.") }
            items(rows.size, key = { (rows[it] as? ChatMessage)?.id ?: ("call-" + rowTime(rows[it])) }) { index ->
                val row = rows[index]
                val older = rows.getOrNull(index + 1)
                val at = rowTime(row)
                Column(Modifier.fillMaxWidth()) {
                    if (older == null || !sameDay(rowTime(older), at)) Text(
                        DateUtils.formatDateTime(context, at, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_WEEKDAY),
                        Modifier.align(Alignment.CenterHorizontally).padding(vertical = 8.dp), color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
                    when (row) {
                        is ChatMessage -> MessageBubble(row, onRetry = { scope.launch { messenger.retry(chat.peer, row.id) } })
                        is CallRecord -> Text(callRecordText(row) + " · " + DateUtils.formatDateTime(context, at, DateUtils.FORMAT_SHOW_TIME),
                            Modifier.align(Alignment.CenterHorizontally).padding(vertical = 4.dp), style = MaterialTheme.typography.labelMedium,
                            color = if (row.kind == "missed" && !row.outgoing) colors.error else colors.onSurfaceVariant)
                    }
                }
            }
        }
        if (sending) LinearProgressIndicator(Modifier.fillMaxWidth())
        problem?.let { Text(it, Modifier.padding(horizontal = 14.dp, vertical = 4.dp), color = colors.error, style = MaterialTheme.typography.labelMedium) }
        HorizontalDivider(color = colors.primary.copy(alpha = .16f))
        Row(Modifier.fillMaxWidth().background(colors.background).padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ChatIcon("Send a photo", "M3 5h18v14H3z M3 16l5-5 4 4 3-3 6 6 M15 9v.5", enabled = !sending) {
                picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }
            OutlinedTextField(draft, {
                draft = it.take(Messenger.MAX_TEXT)
                val now = System.currentTimeMillis()
                if (draft.isNotBlank() && now - typedAt > 4_000) {
                    typedAt = now
                    messenger.sendTyping(chat.peer)
                }
            }, Modifier.weight(1f), placeholder = { Text("Message") }, maxLines = 5, shape = RoundedCornerShape(20.dp),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences))
            ChatIcon("Send", "M4 12l16-8-6 16-3-6z", active = draft.isNotBlank(), enabled = draft.isNotBlank()) {
                val text = draft
                draft = ""
                services.scope.launch { messenger.send(chat.peer, text) }
            }
        }
    }

    when (dialog) {
        "name" -> {
            var name by remember { mutableStateOf(chat.name) }
            AlertDialog({ dialog = null }, title = { Text("Name, only for you") },
                text = { OutlinedTextField(name, { name = it.take(60) }, singleLine = true) },
                confirmButton = { TextButton(onClick = { scope.launch { messenger.rename(chat.peer, name) }; dialog = null }) { Text("Save") } },
                dismissButton = { TextButton(onClick = { dialog = null }) { Text("Cancel") } })
        }
        "safety" -> AlertDialog({ dialog = null }, title = { Text("Security code") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    val code = chat.safetyNumber
                    if (code == null) Text("The code appears once the first message has been exchanged.")
                    else {
                        Text(code.split(' ').chunked(4).joinToString("\n") { it.joinToString("  ") }, fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.titleMedium)
                        Text("If ${chat.title()} sees the same numbers, nobody is listening in.")
                    }
                    Text(chat.peer, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                }
            },
            confirmButton = { TextButton(onClick = { dialog = null }) { Text("Done") } },
            dismissButton = { TextButton(onClick = { copyText(context, "Echo security code", chat.safetyNumber ?: chat.peer) }) { Text("Copy") } })
        "delete", "hide" -> {
            val hide = dialog == "hide"
            AlertDialog({ dialog = null }, title = { Text(if (hide) "Hide this person?" else "Delete these messages?") },
                text = { Text(if (hide) "You won’t see their messages, posts or replies. Undo it in App settings." else "They are deleted on this phone only.") },
                confirmButton = {
                    TextButton(onClick = {
                        dialog = null
                        if (hide) onHide() else {
                            draft = ""
                            services.scope.launch { messenger.delete(chat.peer); services.forgetCalls(chat.peer) }
                            onClose()
                        }
                    }) { Text(if (hide) "Hide" else "Delete") }
                },
                dismissButton = { TextButton(onClick = { dialog = null }) { Text("Cancel") } })
        }
    }
}

private fun sameDay(a: Long, b: Long): Boolean {
    val zone = java.time.ZoneId.systemDefault()
    fun day(time: Long) = java.time.Instant.ofEpochMilli(time).atZone(zone).toLocalDate()
    return day(a) == day(b)
}

@Composable
private fun MessageBubble(message: ChatMessage, onRetry: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val attachment = remember(message.id) { Attachment.read(message.text) }
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (message.outgoing) Arrangement.End else Arrangement.Start) {
        Box {
            Surface(
                color = if (message.outgoing) colors.primary else colors.surfaceContainerHigh,
                contentColor = if (message.outgoing) colors.onPrimary else colors.onSurface,
                shape = RoundedCornerShape(16.dp, 16.dp, if (message.outgoing) 4.dp else 16.dp, if (message.outgoing) 16.dp else 4.dp),
                modifier = Modifier.widthIn(max = 310.dp).combinedClickable(onLongClickLabel = "Message options", onLongClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    menu = true
                }) { },
            ) {
                Column(Modifier.padding(horizontal = 12.dp, vertical = 7.dp)) {
                    if (attachment != null) AttachmentView(attachment) else Text(message.text, style = MaterialTheme.typography.bodyLarge)
                    val state = when {
                        !message.outgoing -> ""
                        message.error.isNotEmpty() && message.delivery != Delivery.Delivered -> " · not sent"
                        message.delivery == Delivery.Waiting -> " · waiting"
                        message.delivery == Delivery.OnRelay -> " · sent"
                        message.delivery == Delivery.Delivered -> " · delivered"
                        else -> " · not sent"
                    }
                    Text(DateUtils.formatDateTime(context, message.at, DateUtils.FORMAT_SHOW_TIME) + state,
                        Modifier.align(Alignment.End), style = MaterialTheme.typography.labelSmall,
                        color = if (message.outgoing) colors.onPrimary.copy(alpha = .75f) else colors.onSurfaceVariant)
                }
            }
            DropdownMenu(menu, { menu = false }) {
                if (attachment == null) DropdownMenuItem(text = { Text("Copy") }, onClick = { menu = false; copyText(context, "Echo message", message.text, secret = true) })
                if (message.outgoing && message.delivery != Delivery.Delivered) DropdownMenuItem(text = { Text("Send again") }, onClick = { menu = false; onRetry() })
                DropdownMenuItem(text = { Text("Close") }, onClick = { menu = false })
            }
        }
    }
    if (message.error.isNotEmpty() && message.delivery != Delivery.Delivered) Text(message.error, Modifier.fillMaxWidth().padding(end = 4.dp),
        color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelSmall, textAlign = androidx.compose.ui.text.style.TextAlign.End)
}

@Composable
internal fun AttachmentView(attachment: Attachment) {
    val context = LocalContext.current
    val services = context.echo
    val scope = rememberCoroutineScope()
    var image by remember(attachment.id) { mutableStateOf<ImageBitmap?>(null) }
    var problem by remember(attachment.id) { mutableStateOf<String?>(null) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(attachment.type.ifBlank { "application/octet-stream" })) { target ->
        if (target != null) scope.launch {
            problem = withContext(Dispatchers.IO) {
                try {
                    val content = attachment.open(services.relays, services.attachmentCache)
                    context.contentResolver.openOutputStream(target)?.use { it.write(content) }
                    null
                } catch (error: IOException) {
                    error.message
                }
            }
        }
    }
    if (attachment.isImage) LaunchedEffect(attachment.id) {
        try {
            image = withContext(Dispatchers.IO) { decodeBounded(attachment.open(services.relays, services.attachmentCache)) }
            if (image == null) problem = "This photo can’t be shown."
        } catch (error: IOException) {
            problem = error.message
        }
    }
    val shown = image
    when {
        problem != null -> Text(problem.orEmpty())
        shown != null -> androidx.compose.foundation.Image(shown, attachment.name, Modifier.heightIn(max = 320.dp).clip(RoundedCornerShape(10.dp)))
        attachment.isImage -> CircularProgressIndicator(Modifier.padding(20.dp).size(24.dp), color = androidx.compose.material3.LocalContentColor.current, strokeWidth = 2.dp)
        else -> Column {
            Text(attachment.name.ifBlank { "File" }, fontWeight = FontWeight.Bold)
            Text(android.text.format.Formatter.formatShortFileSize(context, attachment.size), style = MaterialTheme.typography.labelMedium)
            TextButton(onClick = { save.launch(attachment.name.ifBlank { "file" }) }) { Text("Save", color = androidx.compose.material3.LocalContentColor.current) }
        }
    }
}

/** Decodes at screen size, so that a huge picture from somebody else cannot use up the memory. */
private fun decodeBounded(content: ByteArray): ImageBitmap? {
    val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
    android.graphics.BitmapFactory.decodeByteArray(content, 0, content.size, bounds)
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 1_600) sample *= 2
    return android.graphics.BitmapFactory.decodeByteArray(content, 0, content.size,
        android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
}

@Composable
internal fun ChatAvatar(name: String) {
    val colors = MaterialTheme.colorScheme
    val initials = name.trim().split(Regex("\\s+")).mapNotNull { word -> word.firstOrNull(Char::isLetterOrDigit)?.uppercaseChar() }
        .take(2).joinToString("").ifEmpty { "?" }
    Box(Modifier.size(42.dp).background(colors.primary, RoundedCornerShape(12.dp)), contentAlignment = Alignment.Center) {
        Text(initials, color = colors.onPrimary, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
internal fun ChatIcon(label: String, path: String, active: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(48.dp)
        .background(if (active) colors.primary else Color.Transparent, EchoControlShape)
        .then(if (active) Modifier else Modifier.border(1.dp, colors.outlineVariant, EchoControlShape))
        .semantics { contentDescription = label }) {
        EchoLineIcon(path, when {
            !enabled -> colors.onSurfaceVariant.copy(alpha = .42f)
            active -> colors.onPrimary
            else -> colors.onSurface
        }, 20.dp)
    }
}

/** Contacts and drafts from versions of the app that could not send messages yet. */
internal suspend fun importOldDrafts(context: Context, messenger: Messenger) = withContext(Dispatchers.IO) {
    val old = SealedFile(context, "chat-drafts-v1.json", "echo-mobile-chat-drafts-v1")
    if (!old.exists) return@withContext
    try {
        val rows = org.json.JSONArray(old.read()?.toString(Charsets.UTF_8) ?: return@withContext)
        for (index in 0 until rows.length()) {
            val row = rows.getJSONObject(index)
            val peer = accountFrom(row.getString("id")) ?: continue
            messenger.open(peer, row.optString("name"))
            messenger.saveDraft(peer, row.optString("draft"))
        }
        old.delete()
    } catch (_: java.security.GeneralSecurityException) {
        // The file stays where it is.
    } catch (_: org.json.JSONException) {
    }
}
