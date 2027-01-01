package social.endless.echo.mobile

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.PersistableBundle
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.security.KeyStore
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private val deviceIdPattern = Regex("[0-9a-fA-F]{64}")
private const val MAX_DRAFT = 4000
private const val KEY_ALIAS = "echo-mobile-chat-drafts-v1"

private data class LocalConversation(
    val id: String,
    val name: String,
    val draft: String = "",
    val updatedAt: Long = 0,
)

private class ChatDraftStore(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "chat-drafts-v1.json"))

    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = store.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        check(create) { "Missing local encryption key" }
        val spec = KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(spec)
            generateKey()
        }
    }

    fun read(): List<LocalConversation> {
        val bytes = try {
            file.readFully()
        } catch (_: FileNotFoundException) {
            return emptyList()
        }
        val envelope = JSONObject(bytes.toString(Charsets.UTF_8))
        val iv = Base64.decode(envelope.getString("iv"), Base64.NO_WRAP)
        val body = Base64.decode(envelope.getString("body"), Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(create = false), GCMParameterSpec(128, iv))
        val rows = JSONArray(cipher.doFinal(body).toString(Charsets.UTF_8))
        return List(rows.length()) { index ->
            val row = rows.getJSONObject(index)
            LocalConversation(row.getString("id"), row.getString("name"), row.getString("draft"), row.optLong("updatedAt"))
        }
    }

    fun write(conversations: List<LocalConversation>) {
        val rows = JSONArray(conversations.map {
            JSONObject().put("id", it.id).put("name", it.name).put("draft", it.draft).put("updatedAt", it.updatedAt)
        })
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(create = true))
        val body = cipher.doFinal(rows.toString().toByteArray(Charsets.UTF_8))
        val encrypted = JSONObject()
            .put("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .put("body", Base64.encodeToString(body, Base64.NO_WRAP))
        val stream = file.startWrite()
        try {
            stream.write(encrypted.toString().toByteArray(Charsets.UTF_8))
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }
}

@Composable
internal fun MobileMessages(
    onOpenWeb: (Uri) -> Unit,
    modifier: Modifier = Modifier,
    onThreadVisibility: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    val store = remember(context) { ChatDraftStore(context.applicationContext) }
    val scope = rememberCoroutineScope()
    var conversations by remember { mutableStateOf<List<LocalConversation>>(emptyList()) }
    var selected by remember { mutableStateOf<LocalConversation?>(null) }
    var filter by remember { mutableStateOf("") }
    var draft by remember { mutableStateOf("") }
    var loaded by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var readFailed by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var newChat by remember { mutableStateOf(false) }
    var confirmDiscard by remember { mutableStateOf(false) }
    var confirmRemove by remember { mutableStateOf(false) }
    var recipient by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var threadMenu by remember { mutableStateOf(false) }
    var composerMenu by remember { mutableStateOf(false) }
    var emojiOpen by remember { mutableStateOf(false) }
    var searchOpen by remember { mutableStateOf(false) }
    var threadQuery by remember { mutableStateOf("") }
    val colors = MaterialTheme.colorScheme

    LaunchedEffect(store) {
        try {
            conversations = withContext(Dispatchers.IO) { store.read() }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            readFailed = true
        } finally {
            loaded = true
        }
    }

    fun select(conversation: LocalConversation) {
        threadMenu = false
        composerMenu = false
        emojiOpen = false
        searchOpen = false
        threadQuery = ""
        selected = conversation
        draft = conversation.draft
        status = null
    }

    fun closeThread() {
        if (saving) return
        if (selected?.draft != draft) confirmDiscard = true
        else selected = null
    }

    fun persist(next: List<LocalConversation>, after: () -> Unit) {
        if (saving || readFailed) return
        saving = true
        status = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) { store.write(next) }
                conversations = next
                after()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                status = "The draft could not be saved on this device."
            } finally {
                saving = false
            }
        }
    }

    BackHandler(enabled = selected != null) {
        when {
            emojiOpen -> emojiOpen = false
            searchOpen -> { searchOpen = false; threadQuery = "" }
            else -> closeThread()
        }
    }
    val onThreadChange by rememberUpdatedState(onThreadVisibility)
    val conversation = selected
    SideEffect { onThreadChange(conversation != null) }
    DisposableEffect(Unit) { onDispose { onThreadChange(false) } }
    if (conversation == null) {
        val visible = conversations.sortedByDescending { it.updatedAt }.filter {
            it.name.contains(filter.trim(), ignoreCase = true) || it.draft.contains(filter.trim(), ignoreCase = true)
        }
        LazyColumn(
            modifier, contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = filter,
                        onValueChange = { filter = it },
                        placeholder = { Text("Search by draft or name", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        leadingIcon = { EchoLineIcon(CHAT_SEARCH, colors.onSurfaceVariant, 19.dp) },
                        trailingIcon = {
                            if (filter.isNotEmpty()) {
                                ChatIcon("Clear search", CHAT_CLOSE, onClick = { filter = "" })
                            }
                        },
                        colors = OutlinedTextFieldDefaults.colors(
                            unfocusedContainerColor = colors.surface,
                            focusedContainerColor = colors.surface,
                            unfocusedBorderColor = colors.outline,
                        ),
                        shape = RoundedCornerShape(8.dp),
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    EchoOutlinedButton(onClick = { newChat = true }, enabled = loaded && !readFailed && !saving) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            EchoLineIcon("M3 4h18v13H9l-6 4z M8 10h8 M12 6v8", colors.primary, 15.dp)
                            Text("New", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
            if (!loaded) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            if (readFailed) item { Text("Encrypted local chats could not be opened. Your files were kept.") }
            if (loaded && !readFailed && visible.isEmpty()) item {
                Text(if (filter.isBlank()) "Add a contact using their public device ID." else "No matching local chats.")
            }
            status?.let { message -> item { Text(message) } }
            items(visible, key = { it.id }) { contact ->

                Row(
                    Modifier.fillMaxWidth().clickable(onClick = { select(contact) }).padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    ChatAvatar(contact.name)
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(contact.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (contact.updatedAt > 0) {
                                Text(
                                    android.text.format.DateUtils.getRelativeTimeSpanString(
                                        contact.updatedAt, System.currentTimeMillis(), android.text.format.DateUtils.MINUTE_IN_MILLIS,
                                    ).toString(),
                                    color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelSmall,
                                )
                            }
                        }
                        Text(
                            if (contact.draft.isBlank()) "Local contact" else "Draft: " + contact.draft,
                            color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            item {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    EchoOutlinedButton(
                        onClick = { onOpenWeb(echoUri("home").buildUpon().appendQueryParameter("tab", "chat").build()) },
                        modifier = Modifier.weight(1f),
                    ) { Text("Synced inbox") }
                    EchoOutlinedButton(
                        onClick = { onOpenWeb(echoUri("chatrooms")) },
                        modifier = Modifier.weight(1f),
                    ) { Text("Chat rooms") }
                }
            }
        }
    } else {
        fun openSynced() = onOpenWeb(echoUri("chat").buildUpon().encodedFragment("id=" + conversation.id).build())

        fun copyDraft() {
            val clip = ClipData.newPlainText("Echo message draft", draft)
            clip.description.extras = PersistableBundle().apply {
                putBoolean("android.content.extra.IS_SENSITIVE", true)
            }
            context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
            status = "Draft copied."
        }

        Column(modifier.navigationBarsPadding().imePadding()) {
            Row(
                Modifier.fillMaxWidth().background(colors.background).padding(horizontal = 8.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                ChatIcon("Back", "M15 5l-7 7 7 7", onClick = ::closeThread)
                ChatAvatar(conversation.name)
                Column(Modifier.weight(1f)) {
                    Text(conversation.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("Local draft", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                }
                ChatIcon("Find in draft", CHAT_SEARCH, active = searchOpen) {
                    searchOpen = !searchOpen
                    threadQuery = ""
                }
                Box {
                    ChatIcon("Conversation options", "M12 5v1 M12 11.5v1 M12 18v1") { threadMenu = true }
                    DropdownMenu(expanded = threadMenu, onDismissRequest = { threadMenu = false }) {
                        DropdownMenuItem(text = { Text("Open synced conversation") }, onClick = { threadMenu = false; openSynced() })
                        DropdownMenuItem(text = { Text("Copy draft") }, enabled = draft.isNotBlank(),
                            onClick = { threadMenu = false; copyDraft() })
                        DropdownMenuItem(text = { Text("Remove local contact") }, enabled = !saving,
                            onClick = { threadMenu = false; confirmRemove = true })
                    }
                }
            }
            HorizontalDivider(color = colors.primary.copy(alpha = .16f))
            if (searchOpen) {
                OutlinedTextField(
                    value = threadQuery, onValueChange = { threadQuery = it.take(120) },
                    label = { Text("Find in saved draft") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
            val query = threadQuery.trim()
            val savedDraft = conversation.draft
            val searchMiss = searchOpen && query.isNotEmpty() && !savedDraft.contains(query, ignoreCase = true)
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                reverseLayout = true,
            ) {
                if (searchMiss) item { Text("No matches in the saved draft.", color = colors.onSurfaceVariant) }
                else if (savedDraft.isNotBlank()) item {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        Surface(color = colors.primary,
                            shape = RoundedCornerShape(topStart = 17.dp, topEnd = 17.dp, bottomStart = 17.dp, bottomEnd = 4.dp)) {
                            Column(Modifier.fillMaxWidth(.8f).widthIn(max = 320.dp).padding(horizontal = 12.dp, vertical = 8.dp)) {
                                Text(savedDraft, color = colors.onPrimary)
                                Text("Saved on this device", color = colors.onPrimary, modifier = Modifier.align(Alignment.End),
                                    style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                } else item {
                    Text("Write a draft here or open the synced conversation from the menu.",
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
            }
            status?.let { Text(it, Modifier.padding(horizontal = 12.dp, vertical = 3.dp), style = MaterialTheme.typography.labelSmall) }
            if (emojiOpen) {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    listOf("👍", "❤️", "🙂", "😂", "🎉", "🙏", "👋").forEach { symbol ->
                        TextButton(onClick = {
                            if (draft.length + symbol.length <= MAX_DRAFT) draft += symbol
                            emojiOpen = false
                        }) { Text(symbol, style = MaterialTheme.typography.titleLarge) }
                    }
                }
            }
            HorizontalDivider(color = colors.primary.copy(alpha = .16f))
            Row(
                Modifier.fillMaxWidth().background(colors.background).padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box {
                    ChatIcon("More composer actions", "M12 4v16 M4 12h16") { composerMenu = true }
                    DropdownMenu(expanded = composerMenu, onDismissRequest = { composerMenu = false }) {
                        DropdownMenuItem(text = { Text("Attachments in synced chat") },
                            onClick = { composerMenu = false; openSynced() })
                        DropdownMenuItem(text = { Text("Copy draft") }, enabled = draft.isNotBlank(),
                            onClick = { composerMenu = false; copyDraft() })
                    }
                }
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it.take(MAX_DRAFT); status = null },
                    placeholder = { Text("Message draft") },
                    trailingIcon = {
                        ChatIcon("Emoji", "M12 2a10 10 0 1 0 0 20 10 10 0 0 0 0-20z M8 10v1 M16 10v1 M8 14q4 5 8 0",
                            active = emojiOpen) { emojiOpen = !emojiOpen }
                    },
                    shape = RoundedCornerShape(22.dp),
                    maxLines = 4,
                    modifier = Modifier.weight(1f),
                )
                ChatIcon("Save draft", "M4 3h13l3 3v15H4z M8 3v6h8V3 M8 21v-8h8v8",
                    active = conversation.draft != draft, enabled = !saving && conversation.draft != draft,
                ) {
                    val updated = conversation.copy(draft = draft, updatedAt = System.currentTimeMillis())
                    persist(conversations.map { if (it.id == updated.id) updated else it }) {
                        selected = updated
                        status = "Draft saved on this device."
                    }
                }
            }
        }
    }
    if (newChat) {
        val normalized = recipient.trim().lowercase(Locale.ROOT)
        AlertDialog(
            onDismissRequest = { newChat = false },
            title = { Text("New message") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = name, onValueChange = { name = it.take(60) }, label = { Text("Local name") },
                        singleLine = true)
                    OutlinedTextField(value = recipient, onValueChange = { recipient = it.take(100) },
                        label = { Text("Recipient public device ID") }, singleLine = true)
                }
            },
            confirmButton = {
                TextButton(enabled = deviceIdPattern.matches(normalized) && !saving, onClick = {
                    val existing = conversations.firstOrNull { it.id == normalized }
                    if (existing != null) {
                        newChat = false
                        select(existing)
                    } else {
                        val contact = LocalConversation(normalized, name.trim().ifBlank { normalized.take(8) }, updatedAt = System.currentTimeMillis())
                        persist(listOf(contact) + conversations) {
                            newChat = false
                            name = ""
                            recipient = ""
                            select(contact)
                        }
                    }
                }) { Text("Open local composer") }
            },
            dismissButton = { TextButton(onClick = { newChat = false }) { Text("Cancel") } },
        )
    }
    if (confirmDiscard) {
        AlertDialog(onDismissRequest = { confirmDiscard = false }, title = { Text("Discard unsaved edits?") },
            confirmButton = {
                TextButton(onClick = { confirmDiscard = false; selected = null }) { Text("Discard edits") }
            }, dismissButton = { TextButton(onClick = { confirmDiscard = false }) { Text("Keep editing") } })
    }
    if (confirmRemove && conversation != null) {
        AlertDialog(onDismissRequest = { confirmRemove = false }, title = { Text("Remove local contact and draft?") },
            confirmButton = {
                TextButton(enabled = !saving, onClick = {
                    persist(conversations.filterNot { it.id == conversation.id }) {
                        confirmRemove = false
                        selected = null
                    }
                }) { Text("Remove") }
            }, dismissButton = { TextButton(onClick = { confirmRemove = false }) { Text("Cancel") } })
    }
}


@Composable
private fun ChatAvatar(name: String) {
    val colors = MaterialTheme.colorScheme
    val initials = name.trim().split(Regex("\\s+")).mapNotNull { word ->
        word.firstOrNull(Char::isLetterOrDigit)?.uppercaseChar()
    }.take(2).joinToString("").ifEmpty { "?" }
    Box(
        Modifier.size(42.dp).background(colors.primary, RoundedCornerShape(12.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Text(initials, color = colors.onPrimary, fontWeight = FontWeight.Bold,
            style = MaterialTheme.typography.titleMedium)
    }
}


private const val CHAT_SEARCH = "M10 3a7 7 0 1 0 0 14 7 7 0 0 0 0-14z M15 15l6 6"
private const val CHAT_CLOSE = "M5 5l14 14 M19 5 5 19"

@Composable
private fun ChatIcon(label: String, path: String, active: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val shape = EchoControlShape
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.size(44.dp)
            .background(if (active) colors.primary else Color.Transparent, shape)
            .border(1.dp, colors.outlineVariant, shape)
            .semantics { contentDescription = label },
    ) {
        EchoLineIcon(path, when {
            !enabled -> colors.onSurfaceVariant.copy(alpha = .42f)
            active -> colors.onPrimary
            else -> colors.onSurface
        }, 20.dp)
    }
}