package social.endless.echo.mobile

import android.app.Application
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import social.endless.echo.mobile.core.Job
import social.endless.echo.mobile.core.JobState
import social.endless.echo.mobile.core.NAMESPACE
import social.endless.echo.mobile.core.SignatureState
import social.endless.echo.mobile.core.SpaceCrypto
import social.endless.echo.mobile.core.asFields
import social.endless.echo.mobile.core.commentIndexSoul
import social.endless.echo.mobile.core.commentSignature
import social.endless.echo.mobile.core.deletionSignature
import social.endless.echo.mobile.core.long
import social.endless.echo.mobile.core.text

internal data class Comment(
    val id: String,
    val parentId: String?,
    val authorId: String,
    val author: String,
    val content: String,
    val createdAt: Long,
    val edited: Boolean = false,
    val deleted: Boolean = false,
    val signature: SignatureState = SignatureState.Verified,
    val job: Job? = null,
    /** Encrypted for the members of a private space. */
    val sealed: Boolean = false,
)

internal data class CommentRow(val comment: Comment, val depth: Int)

/** Newest threads first, replies under their parent in the order they were written. */
internal fun arrangeComments(comments: List<Comment>): List<CommentRow> {
    val known = comments.associateBy(Comment::id)
    val children = comments.groupBy { it.parentId?.takeIf(known::containsKey) }
    val rows = ArrayList<CommentRow>(comments.size)
    val placed = HashSet<String>()
    fun place(comment: Comment, depth: Int) {
        // Two comments that name each other as parent must not loop.
        if (!placed.add(comment.id)) return
        val replies = children[comment.id].orEmpty().sortedBy(Comment::createdAt)
        if (comment.deleted && replies.isEmpty()) return
        rows += CommentRow(comment, depth)
        replies.forEach { place(it, depth + 1) }
    }
    children[null].orEmpty().sortedByDescending(Comment::createdAt).forEach { place(it, 0) }
    // What is left only refers to itself in circles. Show it rather than hide it.
    comments.filterNot { it.id in placed }.sortedByDescending(Comment::createdAt).forEach { place(it, 0) }
    return rows
}

/** [space] is where the thread is. Somebody with the key of another private space must not be able to write into this one. */
internal fun readComment(stored: Map<String, Any?>, threadId: String, space: String = "", key: (String) -> ByteArray? = { null }): Comment? {
    val sealed = stored["isEncrypted"] == true
    if (sealed && stored.text("communityId") != space) return null
    val fields = if (!sealed) stored else SpaceCrypto.openComment(stored, key(space) ?: return null) ?: return null
    val id = fields.text("id")
    if (id.isBlank() || fields.text("postId") != threadId) return null
    val deleted = fields["deleted"] == true
    val content = fields.text("content")
    if (content.isBlank() && !deleted) return null
    val signature = if (deleted) deletionSignature(stored) else commentSignature(fields)
    // Text that does not match its signature was changed by somebody other than its author.
    if (signature == SignatureState.Invalid) return null
    val authorId = fields.text("authorId")
    return Comment(
        id = id, parentId = fields.text("parentId").ifEmpty { null }, authorId = authorId,
        author = if (fields["authorShowRealName"] == true) fields.text("authorName") else generatePseudonym(threadId, authorId),
        content = if (deleted) "" else content, createdAt = fields.long("createdAt"),
        edited = fields["edited"] == true, deleted = deleted, signature = signature, sealed = sealed,
    )
}

internal class ThreadViewModel(application: Application) : AndroidViewModel(application) {
    private val services = application.echo
    private var target: String? = null
    private var space = ""
    private var request: kotlinx.coroutines.Job? = null
    var comments by mutableStateOf<List<Comment>>(emptyList())
        private set
    var loading by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set
    var truncated by mutableStateOf(false)
        private set
    var loadedAt by mutableStateOf(0L)
        private set

    fun open(id: String, space: String) {
        if (target == id && this.space == space) return
        target = id
        this.space = space
        comments = emptyList()
        refresh()
    }

    fun close() {
        request?.cancel()
        target = null
        comments = emptyList()
        loading = false
        failed = false
    }

    fun refresh() {
        val id = target ?: return
        request?.cancel()
        loading = true
        failed = false
        request = viewModelScope.launch {
            try {
                val started = System.currentTimeMillis()
                comments = load(id)
                loadedAt = started
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed = true
            }
            loading = false
        }
    }

    private suspend fun load(id: String): List<Comment> = coroutineScope {
        val reply = services.relays.nodes(commentIndexSoul(id) + "/")
        if (!reply.ok) throw java.io.IOException(reply.error)
        val index = (reply.body["results"] as? List<*>).orEmpty()
            .mapNotNull { it.asFields()?.get("data").asFields() }
            .filter { it.text("commentId").isNotEmpty() }.sortedByDescending { it.long("createdAt") }
        truncated = index.size > MAX_COMMENTS
        val slots = Semaphore(6)
        index.take(MAX_COMMENTS).map { entry ->
            async {
                slots.withPermit { services.relays.node("$NAMESPACE/comments/" + entry.text("commentId")) }
                    // A relay must not pass one comment off as another.
                    ?.takeIf { it.text("id") == entry.text("commentId") }?.let { readComment(it, id, space, services.vault.value::key) }
            }
        }.awaitAll().filterNotNull()
    }

    private companion object {
        const val MAX_COMMENTS = 150
    }
}

/** Comments of this person that relays have not confirmed, merged into what the relay returned. */
internal fun withPending(comments: List<Comment>, jobs: List<Job>, threadId: String, me: String?, loadedAt: Long = 0): List<Comment> {
    // A change that had arrived before the thread was read is already part of it, or was replaced since.
    val edits = jobs.filter { (it.kind == "edit" || it.kind == "delete") && (it.state != JobState.Sent || it.createdAt > loadedAt) }
        .groupBy(Job::target)
    val stored = comments.map { comment ->
        val latest = edits[comment.id]?.lastOrNull { it.state != JobState.Failed } ?: return@map comment
        when {
            latest.kind == "delete" -> comment.copy(content = "", deleted = true)
            else -> comment.copy(content = latest.input.text("content"), edited = true)
        }
    }
    val known = comments.mapTo(HashSet(), Comment::id)
    val own = jobs.filter { it.kind == "comment" && it.target == threadId && it.recordId !in known && it.account == me }.map { job ->
        val id = job.recordId.ifEmpty { job.id }
        val removed = edits[id]?.any { it.kind == "delete" && it.state != JobState.Failed } == true
        Comment(id, job.input.text("parentId").ifEmpty { null }, me.orEmpty(),
            job.input.text("publicName").ifEmpty { generatePseudonym(threadId, me.orEmpty()) },
            if (removed) "" else edits[id]?.lastOrNull { it.kind == "edit" }?.input?.text("content") ?: job.input.text("content"),
            job.createdAt, deleted = removed, job = job, sealed = job.input["private"] == true)
    }
    return stored + own
}

internal fun LazyListScope.threadItems(
    rows: List<CommentRow>,
    thread: ThreadViewModel,
    threadAuthor: String,
    me: String?,
    reactions: Map<String, String>,
    onReply: (Comment) -> Unit,
    onEdit: (Comment) -> Unit,
    onDelete: (Comment) -> Unit,
    onLike: (Comment) -> Unit,
    onMute: (Comment) -> Unit,
    onMessage: (Comment) -> Unit,
    onRetry: (Job) -> Unit,
    onDiscard: (Job) -> Unit,
) {
    item(key = "thread-heading") {
        val count = rows.count { !it.comment.deleted }
        Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (count == 0) "Replies" else plural(count.toLong(), "reply").replace("replys", "replies"),
                Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            TextButton(onClick = thread::refresh, enabled = !thread.loading) { Text("Refresh") }
        }
    }
    if (thread.loading) item(key = "thread-loading") { LinearProgressIndicator(Modifier.fillMaxWidth()) }
    if (thread.failed) item(key = "thread-failed") { EchoNotice("Couldn’t load the replies.", "Retry", thread::refresh) }
    else if (rows.isEmpty() && !thread.loading) item(key = "thread-empty") { EchoNotice("No replies yet.") }
    items(rows, key = { "comment:" + it.comment.id }, contentType = { "comment" }) { (comment, depth) ->
        CommentItem(comment, depth, comment.authorId == threadAuthor && threadAuthor.isNotEmpty(), comment.authorId == me,
            reactions[comment.id] == "up", onReply, onEdit, onDelete, onLike, onMute, onMessage, onRetry, onDiscard)
    }
    if (thread.truncated) item(key = "thread-truncated") { EchoNotice("Only the newest replies are shown here.") }
}

@Composable
private fun CommentItem(
    comment: Comment, depth: Int, byThreadAuthor: Boolean, mine: Boolean, liked: Boolean,
    onReply: (Comment) -> Unit, onEdit: (Comment) -> Unit, onDelete: (Comment) -> Unit, onLike: (Comment) -> Unit,
    onMute: (Comment) -> Unit, onMessage: (Comment) -> Unit, onRetry: (Job) -> Unit, onDiscard: (Job) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var menu by remember { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    val sent = comment.job == null || comment.job.state == JobState.Sent
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)
        .combinedClickable(enabled = sent && !comment.deleted, onClickLabel = "Reply", onLongClickLabel = "More",
            onLongClick = { haptics.performHapticFeedback(HapticFeedbackType.LongPress); menu = true }) { onReply(comment) }
        .padding(start = 12.dp, end = 4.dp)) {
        repeat(depth.coerceAtMost(5)) {
            Box(Modifier.width(12.dp).fillMaxHeight()) {
                Box(Modifier.width(1.dp).fillMaxHeight().background(colors.outline))
            }
        }
        Column(Modifier.weight(1f).padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            if (comment.deleted) {
                Text("This reply was deleted.", color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            } else {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(comment.author.ifBlank { "Anonymous" }, Modifier.weight(1f, fill = false),
                        style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold,
                        color = if (mine) colors.primary else colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (byThreadAuthor) Text("Author", color = colors.primary, style = MaterialTheme.typography.labelSmall)
                    Text(ageLabel(comment.createdAt) + if (comment.edited) " · edited" else "", color = colors.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall, maxLines = 1)
                }
                Text(comment.content, style = MaterialTheme.typography.bodyMedium)
                if (comment.signature == SignatureState.Unsigned) {
                    Text("Unsigned: the author is not verified", color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
                }
            }
            comment.job?.let { JobStatus(it, onRetry, onDiscard) }
        }
        if (sent && !comment.deleted) {
            IconButton(onClick = { onLike(comment) }, modifier = Modifier.semantics {
                contentDescription = if (liked) "Remove like" else "Like this reply"
            }) { EchoLineIcon(HEART, if (liked) colors.primary else colors.onSurfaceVariant, 16.dp) }
            Box {
                IconButton(onClick = { menu = true }, modifier = Modifier.semantics { contentDescription = "Reply options" }) {
                    EchoLineIcon("M12 5v1 M12 11.5v1 M12 18v1", colors.onSurfaceVariant, 16.dp)
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    fun action(run: () -> Unit): () -> Unit = { menu = false; run() }
                    DropdownMenuItem(text = { Text("Reply") }, onClick = action { onReply(comment) })
                    if (mine) {
                        if (!comment.sealed) DropdownMenuItem(text = { Text("Edit") }, onClick = action { onEdit(comment) })
                        DropdownMenuItem(text = { Text("Delete") }, onClick = action { onDelete(comment) })
                    } else {
                        DropdownMenuItem(text = { Text("Send a message") }, onClick = action { onMessage(comment) })
                        DropdownMenuItem(text = { Text("Hide this person") }, onClick = action { onMute(comment) })
                    }
                }
            }
        }
    }
}

internal const val HEART = "M12 20.5 4 13C-1 8.5 5.5 2.5 10 6L12 8 14 6C18.5 2.5 25 8.5 20 13Z"

/** Where something this person did is on its way to the relay. */
@Composable
internal fun JobStatus(job: Job, onRetry: (Job) -> Unit, onDiscard: (Job) -> Unit) {
    val colors = MaterialTheme.colorScheme
    when (job.state) {
        JobState.Sent -> Unit
        JobState.Sending -> Text("Sending…", color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
        JobState.Waiting -> Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (job.error.isEmpty()) "Waiting to be sent" else job.error + " It will be sent automatically.",
                Modifier.weight(1f), color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
            if (job.attempts > 0) TextButton(onClick = { onRetry(job) }) { Text("Send now") }
        }
        JobState.Failed -> Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Not sent. " + refusalText(job.error), Modifier.weight(1f), color = colors.error, style = MaterialTheme.typography.labelSmall)
            TextButton(onClick = { onRetry(job) }) { Text("Retry") }
            TextButton(onClick = { onDiscard(job) }) { Text("Discard") }
        }
    }
}

/** Relays answer with codes. Say what the person can do about them. */
internal fun refusalText(error: String): String = when {
    "state-too-far-ahead" in error || "stale" in error.lowercase() -> "Check that your phone’s clock is set automatically."
    "blocked" in error -> "The relay’s moderators blocked this."
    "content-pow" in error -> "The relay didn’t accept the proof of work. Retry to make a new one."
    "signature" in error -> "The relay couldn’t confirm that this is from your account."
    error.isBlank() -> "The relay refused it."
    else -> error.trimEnd('.') + "."
}

internal sealed interface ReplyMode {
    data object New : ReplyMode
    data class To(val comment: Comment) : ReplyMode
    data class Edit(val comment: Comment) : ReplyMode
}

@Composable
internal fun ReplyBar(
    text: String,
    onText: (String) -> Unit,
    mode: ReplyMode,
    onCancelMode: () -> Unit,
    onSend: () -> Unit,
    name: String,
) {
    val colors = MaterialTheme.colorScheme
    val focus = remember { FocusRequester() }
    var field by remember { mutableStateOf(TextFieldValue(text, TextRange(text.length))) }
    // Text set from outside, such as the reply being edited, continues at its end.
    if (field.text != text) field = TextFieldValue(text, TextRange(text.length))
    LaunchedEffect(mode) { if (mode != ReplyMode.New) focus.requestFocus() }
    Column(Modifier.fillMaxWidth().background(colors.background)) {
        HorizontalDivider(color = colors.primary.copy(alpha = .16f))
        if (mode != ReplyMode.New) Row(Modifier.fillMaxWidth().padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(when (mode) {
                is ReplyMode.To -> "Replying to " + mode.comment.author
                else -> "Editing your reply"
            }, Modifier.weight(1f), color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            TextButton(onClick = onCancelMode) { Text("Cancel") }
        } else Spacer(Modifier.height(6.dp))
        Row(Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, bottom = 8.dp),
            verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(field, { field = it.copy(text = it.text.take(MAX_COMMENT)); onText(field.text) }, Modifier.weight(1f).focusRequester(focus),
                placeholder = { Text("Reply as $name", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                maxLines = 5, shape = RoundedCornerShape(18.dp))
            EchoButton(onClick = onSend, modifier = Modifier.height(52.dp), enabled = text.isNotBlank()) {
                Text(if (mode is ReplyMode.Edit) "Save" else "Send")
            }
        }
    }
}

internal const val MAX_COMMENT = 5_000
