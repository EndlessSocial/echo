package social.endless.echo.mobile

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import android.util.Base64
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject

@Composable
internal fun DraftEditor(
    modifier: Modifier = Modifier,
    spaces: List<Space>,
    onLoadSpaces: () -> Unit,
    onOpenWeb: (Uri) -> Unit,
) {
    val context = LocalContext.current
    val pollStore = remember(context) { context.getSharedPreferences("poll-draft", 0) }
    val postStore = remember(context) { context.getSharedPreferences("post-draft", 0) }
    var poll by rememberSaveable { mutableStateOf(true) }
    var question by rememberSaveable { mutableStateOf(pollStore.getString("question", "").orEmpty()) }
    var description by rememberSaveable { mutableStateOf(pollStore.getString("description", "").orEmpty()) }
    var options by remember { mutableStateOf(readDraftOptions(pollStore.getString("options", null))) }
    var title by rememberSaveable { mutableStateOf(postStore.getString("title", "").orEmpty()) }
    var body by rememberSaveable { mutableStateOf(postStore.getString("body", "").orEmpty()) }
    var spaceId by rememberSaveable { mutableStateOf(postStore.getString("space", "").orEmpty()) }
    var spaceName by rememberSaveable { mutableStateOf(postStore.getString("space-name", "").orEmpty()) }
    var choosingSpace by rememberSaveable { mutableStateOf(false) }

    fun saveOptions(changes: List<String>) {
        options = changes
        pollStore.edit().putString("options", JSONArray(changes).toString()).apply()
    }

    fun copyDraft() {
        val content = if (poll) {
            listOf(question.trim(), description.trim(), options.filter(String::isNotBlank)
                .joinToString("\n") { "• " + it.trim() }).filter(String::isNotBlank).joinToString("\n\n")
        } else {
            listOf(title.trim(), body.trim()).filter(String::isNotBlank).joinToString("\n\n")
        }
        val clip = ClipData.newPlainText("Echo draft", content)
        if (Build.VERSION.SDK_INT >= 33) {
            clip.description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
    }

    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text("Create a draft", style = MaterialTheme.typography.headlineSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                EchoFilterChip(selected = poll, onClick = { poll = true }, label = { Text("Poll") })
                EchoFilterChip(selected = !poll, onClick = { poll = false }, label = { Text("Post") })
            }
            Text("Drafts stay on this device until you copy them or continue in the web editor.")
        }
        if (poll) {
            item {
                OutlinedTextField(
                    question,
                    onValueChange = {
                        question = it.take(200)
                        pollStore.edit().putString("question", question).apply()
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Question") },
                )
            }
            item {
                OutlinedTextField(
                    description,
                    onValueChange = {
                        description = it.take(500)
                        pollStore.edit().putString("description", description).apply()
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Description") },
                    minLines = 3,
                )
            }
            items(options.size) { index ->
                Column {
                    OutlinedTextField(
                        options[index],
                        onValueChange = { value ->
                            saveOptions(options.mapIndexed { position, option ->
                                if (position == index) value.take(100) else option
                            })
                        },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Option " + (index + 1)) },
                    )
                    if (options.size > 2) {
                        TextButton(onClick = { saveOptions(options.filterIndexed { position, _ -> position != index }) }) {
                            Text("Remove option " + (index + 1))
                        }
                    }
                }
            }
            item {
                TextButton(enabled = options.size < 10, onClick = { saveOptions(options + "") }) {
                    Text("Add option")
                }
            }
        } else {
            item {
                EchoOutlinedButton(
                    onClick = {
                        choosingSpace = true
                        if (spaces.isEmpty()) onLoadSpaces()
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (spaceName.isBlank()) "Choose a space" else spaceName) }
            }
            item {
                OutlinedTextField(
                    title,
                    onValueChange = {
                        title = it.take(300)
                        postStore.edit().putString("title", title).apply()
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Title") },
                )
            }
            item {
                OutlinedTextField(
                    body,
                    onValueChange = {
                        body = it.take(10_000)
                        postStore.edit().putString("body", body).apply()
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Post text") },
                    minLines = 6,
                )
            }
        }
        item {
            EchoButton(
                enabled = if (poll) question.isNotBlank() else title.isNotBlank() && spaceId.isNotBlank(),
                onClick = {
                    // Sign-in or first-run setup can swallow the link, so keep a pasteable copy too.
                    copyDraft()
                    Toast.makeText(context, "Draft copied too, in case the editor opens empty.", Toast.LENGTH_LONG).show()
                    val draft = if (poll) {
                        JSONObject().put("kind", "poll").put("title", question)
                            .put("body", description).put("options", JSONArray(options))
                    } else {
                        JSONObject().put("kind", "post").put("title", title).put("body", body)
                    }
                    val editor = if (poll) echoUri("create-poll") else echoUri("community", spaceId, "create-post")
                    val payload = Base64.encodeToString(
                        draft.toString().toByteArray(Charsets.UTF_8),
                        Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
                    )
                    onOpenWeb(editor.buildUpon().encodedFragment("echo-draft=$payload").build())
                },
            ) { Text("Continue in Echo editor") }
            TextButton(
                enabled = if (poll) question.isNotBlank() || description.isNotBlank() || options.any(String::isNotBlank)
                else title.isNotBlank() || body.isNotBlank(),
                onClick = ::copyDraft,
            ) { Text("Copy draft") }
        }
    }

    if (choosingSpace) {
        var search by rememberSaveable { mutableStateOf("") }
        val matchingSpaces = spaces.filter { it.name.contains(search, ignoreCase = true) }
        AlertDialog(
            onDismissRequest = { choosingSpace = false },
            title = { Text("Choose a public space") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(search, onValueChange = { search = it }, label = { Text("Find a space") })
                    LazyColumn(modifier = Modifier.heightIn(max = 280.dp)) {
                        items(matchingSpaces, key = Space::id) { space ->
                            TextButton(onClick = {
                                spaceId = space.id
                                spaceName = space.name
                                postStore.edit().putString("space", spaceId)
                                    .putString("space-name", spaceName).apply()
                                choosingSpace = false
                            }) { Text(space.name) }
                        }
                    }
                    if (spaces.isEmpty()) {
                        Text("No spaces loaded yet.")
                        TextButton(onClick = onLoadSpaces) { Text("Load spaces") }
                    } else if (matchingSpaces.isEmpty()) {
                        Text("No spaces match that name.")
                    }
                }
            },
            confirmButton = { TextButton(onClick = { choosingSpace = false }) { Text("Cancel") } },
        )
    }
}

private fun readDraftOptions(stored: String?): List<String> {
    val array = stored?.let { runCatching { JSONArray(it) }.getOrNull() }
    return if (array == null || array.length() !in 2..10) listOf("", "")
    else List(array.length()) { array.optString(it).take(100) }
}
