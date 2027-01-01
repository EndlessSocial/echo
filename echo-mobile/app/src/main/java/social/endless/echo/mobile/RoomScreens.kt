package social.endless.echo.mobile

import android.content.Intent
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import social.endless.echo.mobile.core.ChatException
import social.endless.echo.mobile.core.Messenger
import social.endless.echo.mobile.core.Room
import social.endless.echo.mobile.core.RoomItem
import social.endless.echo.mobile.core.RoomKeeper
import social.endless.echo.mobile.core.memberOf
import social.endless.echo.mobile.core.text
import java.io.IOException

private val emojis = listOf("👍", "❤️", "😂", "🎉", "😮", "😢")

internal fun roomPreview(item: RoomItem): String = when {
    item.deleted -> "Deleted message"
    item.poll != null -> "Poll: " + item.poll.question
    item.media != null -> (if (item.media.isImage) "Photo" else "File: " + item.media.name) + if (item.text.isBlank()) "" else " · " + item.text
    else -> item.text
}

internal fun roomInvite(id: String) = echoUri("join", "chatroom", id).buildUpon().encodedFragment("epoch-v1").build()

/** Runs something that needs the relay and returns what to tell the person, or null. */
private suspend fun attempt(action: suspend () -> Unit): String? = try {
    action()
    null
} catch (_: IOException) {
    "Couldn’t reach the relay. Try again."
} catch (error: ChatException) {
    error.message
}

@Composable
internal fun RoomRowView(keeper: RoomKeeper, room: Room, onOpen: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val last = room.items.lastOrNull()
    val unread = keeper.unread(room)
    Row(Modifier.fillMaxWidth().clickable(onClick = onOpen).padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(11.dp)) {
        ChatAvatar(room.name)
        Column(Modifier.weight(1f)) {
            Text(room.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(when {
                room.owner && room.requests.isNotEmpty() -> plural(room.requests.size.toLong(), "person wants to join").replace("joins", "join").replace("person", if (room.requests.size == 1) "person" else "people").replace("wants", if (room.requests.size == 1) "wants" else "want")
                !room.member -> if (room.state?.members?.isEmpty() == true) "Closed" else "Waiting to be let in"
                last == null -> "No messages yet"
                else -> last.row.senderName + ": " + roomPreview(last)
            }, color = if (unread > 0) colors.onSurface else colors.onSurfaceVariant, fontWeight = if (unread > 0) FontWeight.Bold else FontWeight.Normal,
                style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (unread > 0) UnreadBadge(unread)
    }
}

@Composable
internal fun CreateRoomDialog(keeper: RoomKeeper, onDone: (String?) -> Unit) {
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    AlertDialog({ if (!busy) onDone(null) }, title = { Text("New group room") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it.take(60) }, label = { Text("Name") }, singleLine = true)
                OutlinedTextField(description, { description = it.take(300) }, label = { Text("What is it for? (optional)") }, maxLines = 3)
                Text("Up to 64 people. This phone decides who gets in, so new people have to wait until you’re online.", style = MaterialTheme.typography.bodySmall)
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(enabled = name.isNotBlank() && !busy, onClick = {
                busy = true
                scope.launch {
                    problem = attempt { onDone(keeper.create(name, description)) }
                    busy = false
                }
            }) { Text("Create") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = { onDone(null) }) { Text("Cancel") } })
}

@Composable
private fun JoinRoom(keeper: RoomKeeper, id: String, room: Room?, modifier: Modifier, onClose: () -> Unit) {
    val services = LocalContext.current.echo
    val scope = rememberCoroutineScope()
    var name by rememberSaveable { mutableStateOf(services.roomName()) }
    var password by remember { mutableStateOf("") }
    var wantsPassword by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var asked by rememberSaveable { mutableStateOf(room != null) }
    var problem by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(id) { attempt { wantsPassword = keeper.wantsPassword(id) } }
    Column(modifier.padding(18.dp).imePadding(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Join a group room", style = MaterialTheme.typography.titleLarge)
        if (room?.state?.members?.isEmpty() == true) Text("This room was closed by its owner.")
        else {
            Text(if (asked) "You asked to join. The owner’s device lets you in once it’s online." else "The owner sees your name and account, and decides. Messages from before you join stay hidden from you.")
            OutlinedTextField(name, { name = it.take(60) }, Modifier.fillMaxWidth(), label = { Text("Your name in this room") }, singleLine = true)
            if (wantsPassword) OutlinedTextField(password, { password = it.take(256) }, Modifier.fillMaxWidth(), label = { Text("Room password") }, singleLine = true)
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            EchoButton(enabled = name.isNotBlank() && !busy, onClick = {
                busy = true
                services.saveRoomName(name)
                scope.launch {
                    problem = attempt { keeper.join(id, name.trim(), password) }
                    asked = problem == null
                    busy = false
                }
            }) { Text(if (asked) "Ask again" else "Ask to join") }
        }
        problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        TextButton(onClick = onClose) { Text("Back") }
        if (room != null) TextButton(onClick = { scope.launch { attempt { keeper.leave(id) }; onClose() } }) { Text("Remove from my list") }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RoomThread(keeper: RoomKeeper, id: String, room: Room?, modifier: Modifier, onClose: () -> Unit, onMessage: (String) -> Unit) {
    val context = LocalContext.current
    val services = context.echo
    BackHandler(onBack = onClose)
    if (room?.member != true) return JoinRoom(keeper, id, room, modifier, onClose)
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var draft by rememberSaveable(id) { mutableStateOf("") }
    var replying by remember { mutableStateOf<RoomItem?>(null) }
    var editing by remember { mutableStateOf<RoomItem?>(null) }
    var menu by remember { mutableStateOf(false) }
    var dialog by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val me = services.accountId
    val items = remember(room.items) { room.items.asReversed() }
    val pinned = remember(room.items) { room.items.lastOrNull(RoomItem::pinned) }
    val list = rememberLazyListState()
    val lifecycle = LocalLifecycleOwner.current.lifecycle

    fun run(action: suspend () -> Unit) {
        scope.launch {
            busy = true
            problem = attempt(action)
            busy = false
        }
    }
    fun write(text: String, extra: Map<String, Any?>? = null) {
        services.scope.launch { problem = attempt { keeper.send(id, text, services.roomName(), extra) } }
    }
    LaunchedEffect(items.firstOrNull()?.row?.id) {
        if (items.firstOrNull()?.row?.sender == me || list.firstVisibleItemIndex <= 2) list.animateScrollToItem(0)
    }
    LaunchedEffect(keeper.unread(room), lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            Notices.clearChat(context, id)
            keeper.markRead(id)
        }
    }
    DisposableEffect(id) {
        services.openChat = id
        onDispose { services.openChat = null }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { source ->
        if (source != null) run {
            val sent = services.uploadPhoto(source)
            keeper.send(id, "", services.roomName(), mapOf("k" to "msg", "media" to sent.fields))
        }
    }

    Column(modifier.navigationBarsPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().background(colors.background).padding(horizontal = 4.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ChatIcon("Back", "M20 12H4 M10 6l-6 6 6 6", onClick = onClose)
            ChatAvatar(room.name)
            Column(Modifier.weight(1f).clickable(onClickLabel = "Show members") { dialog = "members" }) {
                Text(room.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(plural(room.state?.members?.size?.toLong() ?: 0, "member") + " · encrypted", color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
            }
            Box {
                ChatIcon("Room options", "M12 5v1 M12 11.5v1 M12 18v1") { menu = true }
                DropdownMenu(menu, { menu = false }) {
                    listOf("invite" to "Share invite link", "members" to "Members", "name" to "Your name here", "leave" to if (room.owner) "Close room" else "Leave room").forEach { (key, label) ->
                        DropdownMenuItem(text = { Text(label) }, onClick = {
                            menu = false
                            if (key == "invite") context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                                .putExtra(Intent.EXTRA_TEXT, roomInvite(id).toString()), "Invite to " + room.name)) else dialog = key
                        })
                    }
                }
            }
        }
        HorizontalDivider(color = colors.primary.copy(alpha = .16f))
        if (room.unpublished) Text("The new member list hasn’t reached the relay yet. Until then, everybody on the old list can read along.",
            Modifier.padding(horizontal = 14.dp, vertical = 6.dp), color = colors.error, style = MaterialTheme.typography.labelMedium)
        room.requests.forEach { request ->
            EchoPanel(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp)) {
                Column(Modifier.padding(12.dp)) {
                    Text(request.name.ifBlank { "Somebody" } + " wants to join", fontWeight = FontWeight.Bold)
                    Text("Account " + request.binding.text("accountId").take(16) + "…", color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
                    Row {
                        TextButton(enabled = !busy, onClick = { run { keeper.answer(id, request, accept = true) } }) { Text("Let in") }
                        TextButton(enabled = !busy, onClick = { run { keeper.answer(id, request, accept = false) } }) { Text("Decline") }
                    }
                }
            }
        }
        if (pinned != null) Text("Pinned: " + roomPreview(pinned), Modifier.fillMaxWidth().clickable {
            scope.launch { list.animateScrollToItem(items.indexOf(pinned).coerceAtLeast(0)) }
        }.padding(horizontal = 14.dp, vertical = 8.dp), color = colors.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), list, reverseLayout = true, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (items.isEmpty()) item { EchoNotice("No messages yet. Share the invite link from the menu to bring people in.") }
            items(items, key = { it.row.id }) { item ->
                RoomBubble(item, item.row.sender == me,
                    onReact = { emoji -> write("", mapOf("k" to "react", "target" to item.row.id, "emoji" to if (item.reactions[emoji]?.second == true) "" else emoji)) },
                    onVote = { choices -> write("", mapOf("k" to "vote", "target" to item.row.id, "choices" to choices.map(Int::toLong))) },
                    onAction = { action ->
                        when (action) {
                            "reply" -> { editing = null; replying = item }
                            "edit" -> { replying = null; editing = item; draft = item.text }
                            "copy" -> copyText(context, "Echo message", item.text, secret = true)
                            "private" -> onMessage(item.row.sender)
                            else -> write("", mapOf("k" to action, "target" to item.row.id))
                        }
                    })
            }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        problem?.let { Text(it, Modifier.padding(horizontal = 14.dp, vertical = 4.dp), color = colors.error, style = MaterialTheme.typography.labelMedium) }
        HorizontalDivider(color = colors.primary.copy(alpha = .16f))
        val context2 = editing?.let { "Editing" to it } ?: replying?.let { "Reply to " + it.row.senderName to it }
        if (context2 != null) Row(Modifier.fillMaxWidth().padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(context2.first + ": " + roomPreview(context2.second), Modifier.weight(1f), color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            TextButton(onClick = { if (editing != null) draft = ""; editing = null; replying = null }) { Text("Cancel") }
        }
        Row(Modifier.fillMaxWidth().background(colors.background).padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ChatIcon("Send a photo", "M3 5h18v14H3z M3 16l5-5 4 4 3-3 6 6 M15 9v.5", enabled = !busy) { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
            ChatIcon("Start a poll", "M5 20V10 M12 20V4 M19 20v-7") { dialog = "poll" }
            OutlinedTextField(draft, { draft = it.take(Messenger.MAX_TEXT) }, Modifier.weight(1f), placeholder = { Text("Message") }, maxLines = 5,
                shape = RoundedCornerShape(20.dp), keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences))
            ChatIcon("Send", "M4 12l16-8-6 16-3-6z", active = draft.isNotBlank(), enabled = draft.isNotBlank()) {
                val edited = editing
                val target = replying
                write(draft.trim(), when {
                    edited != null -> mapOf("k" to "edit", "target" to edited.row.id)
                    target != null -> mapOf("k" to "msg", "replyTo" to target.row.id)
                    else -> null
                })
                draft = ""
                editing = null
                replying = null
            }
        }
    }

    when (dialog) {
        "members" -> AlertDialog({ dialog = null }, title = { Text("Members") }, text = {
            LazyColumn(Modifier.heightIn(max = 360.dp)) {
                items(room.state?.members.orEmpty(), key = ::memberOf) { member ->
                    val account = member.text("accountId")
                    val name = room.items.lastOrNull { it.row.sender == account }?.row?.senderName
                    val owner = memberOf(member) == memberOf(room.state?.owner.orEmpty())
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
                            Text((if (account == me) "You" else name ?: "Member") + if (owner) " · owner" else "", fontWeight = FontWeight.Bold)
                            Text(account.take(16) + "…", color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
                        }
                        if (account != me) TextButton(onClick = { dialog = null; onMessage(account) }) { Text("Message") }
                        if (room.owner && !owner) TextButton(enabled = !busy, onClick = { run { keeper.remove(id, memberOf(member)) } }) { Text("Remove") }
                    }
                }
            }
        }, confirmButton = { TextButton(onClick = { dialog = null }) { Text("Done") } })
        "name" -> {
            var name by remember { mutableStateOf(services.roomName()) }
            AlertDialog({ dialog = null }, title = { Text("Your name in rooms") }, text = { OutlinedTextField(name, { name = it.take(60) }, singleLine = true) },
                confirmButton = { TextButton(enabled = name.isNotBlank(), onClick = { services.saveRoomName(name); dialog = null }) { Text("Save") } },
                dismissButton = { TextButton(onClick = { dialog = null }) { Text("Cancel") } })
        }
        "leave" -> AlertDialog({ dialog = null }, title = { Text(if (room.owner) "Close this room?" else "Leave this room?") },
            text = { Text(if (room.owner) "Nobody can write in it any more. This can’t be undone." else "Your copy of the messages is deleted. To return you have to be let in again.") },
            confirmButton = { TextButton(onClick = { dialog = null; run { keeper.leave(id); onClose() } }) { Text(if (room.owner) "Close room" else "Leave") } },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text("Cancel") } })
        "poll" -> {
            var question by remember { mutableStateOf("") }
            var options by remember { mutableStateOf("") }
            var multiple by remember { mutableStateOf(false) }
            val lines = options.lines().map { it.trim().take(200) }.filter(String::isNotEmpty).distinct()
            AlertDialog({ dialog = null }, title = { Text("New poll") }, text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(question, { question = it.take(300) }, label = { Text("Question") })
                    OutlinedTextField(options, { options = it }, label = { Text("Options, one per line") }, minLines = 3)
                    EchoFilterChip(multiple, { multiple = !multiple }, { Text("Several answers") })
                    Text("Everybody in the room can see who voted for what.", style = MaterialTheme.typography.bodySmall)
                }
            }, confirmButton = {
                TextButton(enabled = question.isNotBlank() && lines.size in 2..12, onClick = {
                    dialog = null
                    write("", mapOf("k" to "poll", "question" to question.trim(), "options" to lines, "multi" to multiple))
                }) { Text("Start poll") }
            }, dismissButton = { TextButton(onClick = { dialog = null }) { Text("Cancel") } })
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RoomBubble(item: RoomItem, mine: Boolean, onReact: (String) -> Unit, onVote: (List<Int>) -> Unit, onAction: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    var menu by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = if (mine) Alignment.End else Alignment.Start) {
        Box {
            Surface(color = if (mine) colors.primary else colors.surfaceContainerHigh, contentColor = if (mine) colors.onPrimary else colors.onSurface,
                shape = RoundedCornerShape(16.dp, 16.dp, if (mine) 4.dp else 16.dp, if (mine) 16.dp else 4.dp),
                modifier = Modifier.widthIn(max = 310.dp).combinedClickable(onLongClickLabel = "Message options", onLongClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    menu = !item.deleted
                }) { }) {
                Column(Modifier.padding(horizontal = 12.dp, vertical = 7.dp)) {
                    if (!mine) Text(item.row.senderName.ifBlank { "Member" }, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelLarge, color = colors.primary)
                    item.replyTo?.let { Text(it.senderName + ": " + it.text, maxLines = 2, overflow = TextOverflow.Ellipsis, fontStyle = FontStyle.Italic, style = MaterialTheme.typography.bodySmall) }
                    item.media?.let { AttachmentView(it) }
                    if (item.deleted) Text("Deleted message", fontStyle = FontStyle.Italic)
                    else if (item.text.isNotBlank()) Text(item.text, style = MaterialTheme.typography.bodyLarge)
                    item.poll?.let { poll ->
                        Text(poll.question, fontWeight = FontWeight.Bold)
                        poll.options.forEachIndexed { index, option ->
                            val chosen = index in poll.mine
                            Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).clickable(onClickLabel = if (chosen) "Take back" else "Vote") {
                                onVote(if (chosen) poll.mine - index else if (poll.multiple) (poll.mine + index).sorted() else listOf(index))
                            }, verticalAlignment = Alignment.CenterVertically) {
                                Text((if (chosen) "✓ " else "") + option, Modifier.weight(1f), fontWeight = if (chosen) FontWeight.Bold else FontWeight.Normal)
                                Text(poll.votes[index].toString())
                            }
                        }
                        Text(plural(poll.voters.toLong(), "person").replace("persons", "people") + " voted", style = MaterialTheme.typography.labelMedium)
                    }
                    Text(DateUtils.formatDateTime(context, item.row.at, DateUtils.FORMAT_SHOW_TIME or if (DateUtils.isToday(item.row.at)) 0 else DateUtils.FORMAT_SHOW_DATE) +
                        (if (item.edited && !item.deleted) " · edited" else "") + if (!item.row.sent) " · waiting" else "",
                        Modifier.align(Alignment.End), style = MaterialTheme.typography.labelSmall, color = if (mine) colors.onPrimary.copy(alpha = .75f) else colors.onSurfaceVariant)
                }
            }
            DropdownMenu(menu, { menu = false }) {
                Row { emojis.forEach { emoji -> TextButton(onClick = { menu = false; onReact(emoji) }) { Text(emoji) } } }
                buildList {
                    add("reply" to "Reply")
                    if (item.text.isNotBlank()) add("copy" to "Copy")
                    add(if (item.pinned) "unpin" to "Unpin" else "pin" to "Pin")
                    if (mine && item.poll == null && item.media == null) add("edit" to "Edit")
                    if (mine) add("delete" to "Delete") else add("private" to "Message privately")
                }.forEach { (key, label) -> DropdownMenuItem(text = { Text(label) }, onClick = { menu = false; onAction(key) }) }
            }
        }
        if (item.reactions.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            item.reactions.forEach { (emoji, count) -> EchoFilterChip(count.second, { onReact(emoji) }, { Text(emoji + " " + count.first) }) }
        }
    }
}
