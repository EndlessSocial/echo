package social.endless.echo.mobile

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import social.endless.echo.mobile.core.SpaceCrypto
import social.endless.echo.mobile.core.randomId
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

private const val MAX_PHOTOS = 8
private const val MAX_PHOTO_EDGE = 900
/** The relay keeps photos inside graph nodes, so they have to stay small. */
private const val MAX_PHOTO_BYTES = 80 * 1024

private val durations = listOf("1 hour" to 3_600_000L, "1 day" to 86_400_000L, "3 days" to 3 * 86_400_000L,
    "1 week" to 7 * 86_400_000L, "30 days" to 30 * 86_400_000L)

/** Shrinks a photo and writes it again as plain JPEG, which also leaves out where and when it was taken. */
internal fun preparePhoto(
    context: Context, source: Uri, folder: File, edge: Int = MAX_PHOTO_EDGE, bytes: Int = MAX_PHOTO_BYTES,
): String {
    val resolver = context.contentResolver
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    (resolver.openInputStream(source) ?: throw IOException("No photo")).use { BitmapFactory.decodeStream(it, null, bounds) }
    val longest = maxOf(bounds.outWidth, bounds.outHeight)
    if (longest <= 0) throw IOException("Not a photo")
    var sample = 1
    while (longest / (sample * 2) >= edge) sample *= 2
    val rough = (resolver.openInputStream(source) ?: throw IOException("No photo")).use {
        BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
    } ?: throw IOException("Not a photo")
    val turn = try {
        resolver.openInputStream(source)?.use {
            when (ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, 0)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
        } ?: 0f
    } catch (_: IOException) {
        0f
    }
    var size = edge
    while (true) {
        val scale = minOf(1f, size.toFloat() / maxOf(rough.width, rough.height))
        val ready = Bitmap.createBitmap(rough, 0, 0, rough.width, rough.height,
            Matrix().apply { postScale(scale, scale); postRotate(turn) }, true)
        for (quality in listOf(82, 70, 58, 46)) {
            val out = ByteArrayOutputStream()
            ready.compress(Bitmap.CompressFormat.JPEG, quality, out)
            if (out.size() <= bytes || (size <= 300 && quality == 46)) {
                val name = "photo-" + randomId(12) + ".jpg"
                File(folder, name).writeBytes(out.toByteArray())
                return name
            }
        }
        size = size * 3 / 4
    }
}

internal fun parseTags(text: String): List<String> =
    text.split(',', ' ', '#').map(::normalizeTag).filter { it.isNotEmpty() && it.length <= 64 }.distinct().take(10)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun Composer(
    modifier: Modifier = Modifier,
    spaces: List<Space>,
    onLoadSpaces: () -> Unit,
    onOpenWeb: (Uri) -> Unit,
    onCreateSpace: () -> Unit,
    onPublished: () -> Unit,
    incomingPhotos: List<Uri>,
    onPhotosTaken: () -> Unit,
) {
    val context = LocalContext.current
    val services = context.echo
    val haptics = LocalHapticFeedback.current
    val profile by services.profile.collectAsState()
    val scope = rememberCoroutineScope()
    val pollStore = remember(context) { context.getSharedPreferences("poll-draft", 0) }
    val postStore = remember(context) { context.getSharedPreferences("post-draft", 0) }
    var poll by rememberSaveable { mutableStateOf(postStore.getBoolean("poll-selected", true)) }
    var question by rememberSaveable { mutableStateOf(pollStore.getString("question", "").orEmpty().let(services.local::open).orEmpty()) }
    var description by rememberSaveable { mutableStateOf(pollStore.getString("description", "").orEmpty().let(services.local::open).orEmpty()) }
    var options by remember { mutableStateOf(readOptions(pollStore.getString("options", null)?.let(services.local::open))) }
    var duration by rememberSaveable { mutableStateOf(pollStore.getLong("duration", 7 * 86_400_000L)) }
    var multiple by rememberSaveable { mutableStateOf(pollStore.getBoolean("multiple", false)) }
    var resultsFirst by rememberSaveable { mutableStateOf(pollStore.getBoolean("results-first", false)) }
    var title by rememberSaveable { mutableStateOf(postStore.getString("title", "").orEmpty().let(services.local::open).orEmpty()) }
    var body by rememberSaveable { mutableStateOf(postStore.getString("body", "").orEmpty().let(services.local::open).orEmpty()) }
    var tags by rememberSaveable { mutableStateOf(postStore.getString("tags", "").orEmpty()) }
    var photos by remember { mutableStateOf(postStore.getString("photos", "").orEmpty().split(',').filter { it.isNotEmpty() && File(services.photos, it).exists() }) }
    var spaceId by rememberSaveable { mutableStateOf(postStore.getString("space", "").orEmpty()) }
    var spaceName by rememberSaveable { mutableStateOf(postStore.getString("space-name", "").orEmpty()) }
    var choosingSpace by rememberSaveable { mutableStateOf(false) }
    var preparing by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }

    fun savePhotos(next: List<String>) {
        photos = next
        postStore.edit().putString("photos", next.joinToString(",")).apply()
    }

    fun saveOptions(changes: List<String>) {
        options = changes
        pollStore.edit().putString("options", services.local.seal(JSONArray(changes).toString())).apply()
    }

    fun addPhotos(sources: List<Uri>) {
        if (sources.isEmpty()) return
        poll = false
        preparing = true
        problem = null
        scope.launch {
            val added = ArrayList<String>()
            withContext(Dispatchers.IO) {
                sources.take(MAX_PHOTOS - photos.size).forEach { source ->
                    try {
                        added += preparePhoto(context, source, services.photos)
                    } catch (_: IOException) {
                        problem = "One of the photos couldn’t be opened."
                    } catch (_: SecurityException) {
                        problem = "One of the photos couldn’t be opened."
                    }
                }
            }
            if (sources.size > MAX_PHOTOS - photos.size) problem = "A post can have $MAX_PHOTOS photos. The rest were left out."
            savePhotos(photos + added)
            preparing = false
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_PHOTOS)) { addPhotos(it) }
    androidx.compose.runtime.LaunchedEffect(incomingPhotos) {
        if (incomingPhotos.isNotEmpty()) {
            addPhotos(incomingPhotos)
            onPhotosTaken()
        }
    }

    val filledOptions = options.map(String::trim).filter(String::isNotEmpty)
    val duplicates = filledOptions.size != filledOptions.map(String::lowercase).distinct().size
    val vault by services.vault.collectAsState()
    val keys by vault.spaces.collectAsState()
    val sealed = vault.isPrivate(spaceId)
    val missing = when {
        sealed && keys.none { it.id == spaceId } -> "You left this space. Choose another one."
        sealed && !poll && photos.isNotEmpty() -> "Photos can’t be encrypted yet. Remove them to post in a private space."
        spaceId.isBlank() -> "Choose a space."
        poll && question.isBlank() -> "Write a question."
        poll && filledOptions.size < 2 -> "Add at least two options."
        poll && duplicates -> "Two options are the same."
        !poll && title.isBlank() -> "Write a title."
        else -> null
    }

    fun publish() {
        try {
            if (poll) {
                services.publishPoll(spaceId, question.trim(), description.trim(), filledOptions, duration, multiple, resultsFirst)
                pollStore.edit().remove("question").remove("description").remove("options").apply()
                question = ""
                description = ""
                options = listOf("", "")
            } else {
                services.publishPost(spaceId, title.trim(), body.trim(), if (sealed) emptyList() else parseTags(tags), photos)
                postStore.edit().remove("title").remove("body").remove("tags").remove("photos").apply()
                title = ""
                body = ""
                tags = ""
                photos = emptyList()
            }
            haptics.performHapticFeedback(HapticFeedbackType.Confirm)
            onPublished()
        } catch (_: java.security.GeneralSecurityException) {
            problem = "Your account on this phone can’t be opened. Restore it on the Account screen."
        } catch (_: IOException) {
            problem = "There is no room to save this on the phone."
        }
    }

    LazyColumn(modifier.imePadding(), contentPadding = PaddingValues(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(true to "Poll", false to "Post").forEach { (kind, label) ->
                    EchoFilterChip(selected = poll == kind, onClick = {
                        poll = kind
                        postStore.edit().putBoolean("poll-selected", kind).apply()
                    }, label = { Text(label) })
                }
            }
        }
        item {
            EchoOutlinedButton(onClick = {
                choosingSpace = true
                if (spaces.isEmpty()) onLoadSpaces()
            }, modifier = Modifier.fillMaxWidth()) { Text(if (spaceName.isBlank()) "Choose a space" else "Space: $spaceName") }
        }
        val sentences = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences)
        if (poll) {
            item {
                OutlinedTextField(question, {
                    question = it.take(200)
                    pollStore.edit().putString("question", services.local.seal(question)).apply()
                }, Modifier.fillMaxWidth(), label = { Text("Question") }, keyboardOptions = sentences)
            }
            item {
                OutlinedTextField(description, {
                    description = it.take(500)
                    pollStore.edit().putString("description", services.local.seal(description)).apply()
                }, Modifier.fillMaxWidth(), label = { Text("Description (optional)") }, minLines = 2, keyboardOptions = sentences)
            }
            items(options.size) { index ->
                OutlinedTextField(
                    options[index],
                    { value -> saveOptions(options.mapIndexed { position, option -> if (position == index) value.take(100) else option }) },
                    Modifier.fillMaxWidth(), label = { Text("Option " + (index + 1)) }, singleLine = true, keyboardOptions = sentences,
                    trailingIcon = if (options.size <= 2) null else {
                        {
                            TextButton(onClick = { saveOptions(options.filterIndexed { position, _ -> position != index }) },
                                modifier = Modifier.semantics { contentDescription = "Remove option ${index + 1}" }) { Text("✕") }
                        }
                    },
                )
            }
            item { TextButton(enabled = options.size < 10, onClick = { saveOptions(options + "") }) { Text("Add option") } }
            item {
                Text("Open for", style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    durations.forEach { (label, millis) ->
                        EchoFilterChip(selected = duration == millis, onClick = {
                            duration = millis
                            pollStore.edit().putLong("duration", millis).apply()
                        }, label = { Text(label) })
                    }
                }
                ComposerSwitch("People can pick several options", multiple) {
                    multiple = it
                    pollStore.edit().putBoolean("multiple", it).apply()
                }
                ComposerSwitch("Show results before voting", resultsFirst) {
                    resultsFirst = it
                    pollStore.edit().putBoolean("results-first", it).apply()
                }
            }
        } else {
            item {
                OutlinedTextField(title, {
                    title = it.take(300)
                    postStore.edit().putString("title", services.local.seal(title)).apply()
                }, Modifier.fillMaxWidth(), label = { Text("Title") }, keyboardOptions = sentences)
            }
            item {
                OutlinedTextField(body, {
                    body = it.take(10_000)
                    postStore.edit().putString("body", services.local.seal(body)).apply()
                }, Modifier.fillMaxWidth(), label = { Text("Text (optional)") }, minLines = 5, keyboardOptions = sentences)
            }
            item {
                if (photos.isNotEmpty()) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    photos.forEachIndexed { index, name ->
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            AsyncImage(File(services.photos, name), "Photo ${index + 1}", contentScale = ContentScale.Crop,
                                modifier = Modifier.size(96.dp).clip(RoundedCornerShape(8.dp)))
                            TextButton(onClick = {
                                savePhotos(photos - name)
                                File(services.photos, name).delete()
                            }) { Text("Remove") }
                        }
                    }
                }
                if (preparing) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (!sealed) EchoOutlinedButton(onClick = {
                    picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                }, enabled = photos.size < MAX_PHOTOS && !preparing) { Text(if (photos.isEmpty()) "Add photos" else "Add more photos") }
            }
            if (!sealed) item {
                OutlinedTextField(tags, {
                    tags = it.take(200)
                    postStore.edit().putString("tags", tags).apply()
                }, Modifier.fillMaxWidth(), label = { Text("Tags, separated by commas") }, singleLine = true)
            }
        }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(if (profile.showName && profile.displayName.isNotBlank()) "Publishing as ${profile.displayName}."
                    else "Publishing under a random name. You can show your own name on the Account screen.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
                if (sealed) Text("Encrypted for the members of $spaceName. Relays can’t read the text. They see when something was posted, who wrote a poll, and the number of votes.",
                    color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
                problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                EchoButton(onClick = ::publish, enabled = missing == null && !preparing, modifier = Modifier.fillMaxWidth()) {
                    Text(if (poll) "Publish poll" else "Publish post")
                }
                missing?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium) }
                Text("Posts and polls can’t be edited after publishing.", color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelMedium)
                if (!sealed) TextButton(enabled = if (poll) question.isNotBlank() else title.isNotBlank() && spaceId.isNotBlank(), onClick = {
                    val draft = if (poll) JSONObject().put("kind", "poll").put("title", question).put("body", description).put("options", JSONArray(options))
                    else JSONObject().put("kind", "post").put("title", title).put("body", body)
                    val editor = if (poll) echoUri("create-poll") else echoUri("community", spaceId, "create-post")
                    val payload = Base64.encodeToString(draft.toString().toByteArray(Charsets.UTF_8),
                        Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
                    onOpenWeb(editor.buildUpon().encodedFragment("echo-draft=$payload").build())
                }) { Text("More options in the web editor") }
            }
        }
    }

    if (choosingSpace) {
        androidx.compose.runtime.LaunchedEffect(Unit) { onLoadSpaces() }
        var search by rememberSaveable { mutableStateOf("") }
        val matching = spaces.filter { it.name.contains(search, ignoreCase = true) }
        AlertDialog(
            onDismissRequest = { choosingSpace = false },
            title = { Text("Choose a space") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(search, onValueChange = { search = it }, label = { Text("Find a space") }, singleLine = true)
                    LazyColumn(Modifier.heightIn(max = 280.dp)) {
                        items(matching, key = Space::id) { space ->
                            TextButton(onClick = {
                                spaceId = space.id
                                spaceName = space.name
                                postStore.edit().putString("space", spaceId).putString("space-name", spaceName).apply()
                                choosingSpace = false
                            }) { Text(if (space.sealed) space.name + " · private" else space.name) }
                        }
                    }
                    if (spaces.isEmpty()) {
                        Text("No spaces loaded yet.")
                        TextButton(onClick = onLoadSpaces) { Text("Load spaces") }
                    } else if (matching.isEmpty()) Text("No spaces match that name.")
                }
            },
            confirmButton = { TextButton(onClick = { choosingSpace = false }) { Text("Cancel") } },
            dismissButton = { TextButton(onClick = { choosingSpace = false; onCreateSpace() }) { Text("Create a space") } },
        )
    }
}

@Composable
internal fun ComposerSwitch(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(checked, role = Role.Switch, onValueChange = onChange).padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked, onCheckedChange = null)
    }
}

private fun readOptions(stored: String?): List<String> {
    val array = stored?.let { runCatching { JSONArray(it) }.getOrNull() }
    return if (array == null || array.length() !in 2..10) listOf("", "") else List(array.length()) { array.optString(it).take(100) }
}

private val spaceCategories = listOf("technology", "science", "politics", "gaming", "music", "sports", "art", "movies-tv",
    "food", "travel", "health", "education", "business", "news", "local", "other")

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CreateSpace(onCreated: () -> Unit, modifier: Modifier = Modifier) {
    val services = LocalContext.current.echo
    var display by rememberSaveable { mutableStateOf("") }
    var name by rememberSaveable { mutableStateOf("") }
    var nameTouched by rememberSaveable { mutableStateOf(false) }
    var description by rememberSaveable { mutableStateOf("") }
    var rules by rememberSaveable { mutableStateOf("") }
    var category by rememberSaveable { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }
    var private by rememberSaveable { mutableStateOf(false) }
    // Not saved with the screen: a password does not belong in the system's saved state.
    var password by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val weak = password.isNotBlank() && password.trim().length < SpaceCrypto.MIN_PASSWORD
    fun address(text: String) = text.lowercase().map { if (it in 'a'..'z' || it in '0'..'9') it else '-' }.joinToString("")
        .replace(Regex("-+"), "-").trimStart('-').take(21)
    LazyColumn(modifier.imePadding(), contentPadding = PaddingValues(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            OutlinedTextField(display, {
                display = it.take(50)
                if (!nameTouched) name = address(display)
            }, Modifier.fillMaxWidth(), label = { Text("Name") }, singleLine = true)
        }
        item { ComposerSwitch("Private, end-to-end encrypted", private) { private = it } }
        if (private) item {
            OutlinedTextField(password, { password = it.take(200) }, Modifier.fillMaxWidth(), label = { Text("Password (optional)") }, singleLine = true,
                isError = weak, supportingText = { Text(if (weak) "Use at least ${SpaceCrypto.MIN_PASSWORD} characters."
                    else "People can always join with an invite link. With a password they can also join by typing it.") },
                visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Password))
        } else item {
            OutlinedTextField(name, { nameTouched = true; name = address(it) }, Modifier.fillMaxWidth(),
                label = { Text("Address") }, prefix = { Text("c/") }, singleLine = true)
        }
        item {
            OutlinedTextField(description, { description = it.take(500) }, Modifier.fillMaxWidth(), label = { Text("What is it about?") }, minLines = 3)
        }
        item {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                spaceCategories.forEach { key ->
                    EchoFilterChip(category == key, { category = if (category == key) "" else key }, { Text(key.replace('-', ' ')) })
                }
            }
        }
        item {
            OutlinedTextField(rules, { rules = it.take(2_000) }, Modifier.fillMaxWidth(), label = { Text("Rules, one per line (optional)") }, minLines = 3)
        }
        item {
            Text(if (private) "Only people with the key can read this space, and nobody can restore a lost key. The category is public, the name and description are not."
                else "Public spaces are open to everybody.",
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
            problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            EchoButton(enabled = !working && !weak && (private || name.trim('-').length >= 3) && display.isNotBlank() && description.isNotBlank(), modifier = Modifier.fillMaxWidth(), onClick = {
                val ruleList = rules.lines().map { it.trim().take(200) }.filter(String::isNotEmpty).take(10)
                if (private) {
                    working = true
                    scope.launch {
                        try {
                            services.createPrivateSpace(display.trim(), description.trim(), ruleList, category, password)
                            onCreated()
                        } catch (_: java.security.GeneralSecurityException) {
                            problem = "Your account or its space keys can’t be opened on this phone."
                        } catch (_: IOException) {
                            problem = "There is no room to save this on the phone."
                        }
                        working = false
                    }
                } else try {
                    services.createSpace(name.trim('-'), display.trim(), description.trim(),
                        ruleList, category)
                    onCreated()
                } catch (_: java.security.GeneralSecurityException) {
                    problem = "Your account on this phone can’t be opened. Restore it on the Account screen."
                } catch (_: IOException) {
                    problem = "There is no room to save this on the phone."
                }
            }) { Text("Create space") }
        }
    }
}
