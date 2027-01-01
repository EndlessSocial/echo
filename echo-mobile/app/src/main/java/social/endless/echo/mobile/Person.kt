package social.endless.echo.mobile

import android.app.Activity
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PersistableBundle
import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import social.endless.echo.mobile.core.Job
import social.endless.echo.mobile.core.text

internal fun copyText(context: Context, label: String, text: String, secret: Boolean = false) {
    val clip = ClipData.newPlainText(label, text)
    if (secret) clip.description.extras = PersistableBundle().apply {
        putBoolean(if (android.os.Build.VERSION.SDK_INT >= 33) ClipDescription.EXTRA_IS_SENSITIVE else "android.content.extra.IS_SENSITIVE", true)
    }
    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
}

/** Asks for the phone's fingerprint, face, PIN or pattern. Runs the action directly when none is set up. */
@Composable
internal fun rememberDeviceCheck(title: String, onConfirmed: () -> Unit): () -> Unit {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == Activity.RESULT_OK) onConfirmed()
    }
    return {
        @Suppress("DEPRECATION") // The replacement needs Android 11, and this covers fingerprint and PIN everywhere.
        val ask: Intent? = context.getSystemService(KeyguardManager::class.java)
            ?.createConfirmDeviceCredentialIntent(title, "Confirm that it’s you to continue.")
        if (ask == null) onConfirmed() else launcher.launch(ask)
    }
}

/** Keeps the current screen out of screenshots, recordings and the recent apps list. */
@Composable
internal fun SecureScreen() {
    val window = LocalActivity.current?.window ?: return
    DisposableEffect(window) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PersonScreen(
    oauth: MobileAccountViewModel,
    onOpenWeb: (Uri) -> Unit,
    onOpenActivity: () -> Unit,
    onOpenReceipts: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val services = context.echo
    val scope = rememberCoroutineScope()
    val account by services.account.collectAsState()
    val profile by services.profile.collectAsState()
    val jobs by services.outbox.state.collectAsState()
    val receipts by services.receipts.collectAsState()
    var name by rememberSaveable(profile.displayName) { mutableStateOf(profile.displayName) }
    var bio by rememberSaveable(profile.bio) { mutableStateOf(profile.bio) }
    var showName by rememberSaveable(profile.showName) { mutableStateOf(profile.showName) }
    var phrase by remember { mutableStateOf<String?>(null) }
    var restoring by rememberSaveable { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(oauth) { oauth.checkAvailability() }

    fun attempt(action: () -> Unit) {
        scope.launch {
            problem = null
            try {
                withContext(Dispatchers.IO) { action() }
            } catch (_: java.security.GeneralSecurityException) {
                problem = "This phone couldn’t open or store your account key."
            } catch (_: java.io.IOException) {
                problem = "There is no room to save this on the phone."
            }
        }
    }
    val showPhrase = rememberDeviceCheck("Show recovery phrase") {
        attempt { phrase = services.phrases.encode(services.requireAccount().privateKey) }
    }

    LazyColumn(modifier.imePadding(), contentPadding = PaddingValues(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        if (services.accountUnreadable) item {
            EchoPanel(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("This phone can’t open your account", style = MaterialTheme.typography.titleMedium)
                    Text("The key that protected it is gone. Your recovery phrase brings it back.")
                    EchoButton(onClick = { restoring = true }) { Text("Enter recovery phrase") }
                }
            }
        }
        item {
            Text("Profile", style = MaterialTheme.typography.titleLarge)
            OutlinedTextField(name, { name = it.take(40) }, Modifier.fillMaxWidth(), label = { Text("Name") }, singleLine = true)
            OutlinedTextField(bio, { bio = it.take(300) }, Modifier.fillMaxWidth().padding(top = 8.dp), label = { Text("About you") }, maxLines = 4)
            ComposerSwitch("Show this name on what I publish", showName) { showName = it }
            Text(if (showName) "New posts, polls and replies carry your name."
                else "New posts, polls and replies each get a random name. They are still signed with the same account.",
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
            EchoButton(
                enabled = EchoProfile(name.trim(), bio.trim(), showName) != profile && (!showName || name.isNotBlank()),
                onClick = { attempt { services.saveProfile(EchoProfile(name.trim(), bio.trim(), showName)) } },
                modifier = Modifier.padding(top = 8.dp),
            ) { Text("Save profile") }
        }
        item {
            Text("Activity", style = MaterialTheme.typography.titleLarge)
            val waiting = jobs.count { it.state != social.endless.echo.mobile.core.JobState.Sent }
            FlowRow(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                EchoOutlinedButton(onClick = onOpenActivity) { Text(if (waiting == 0) "Sent items" else "Waiting to send ($waiting)") }
                EchoOutlinedButton(onClick = onOpenReceipts) { Text("Vote receipts (${receipts.size})") }
            }
        }
        item {
            Text("Account", style = MaterialTheme.typography.titleLarge)
            val current = account
            if (current == null) {
                Text("Your account is created on this phone the first time you vote, post or reply. There is nothing to sign up for.")
            } else {
                Text(current.publicKey, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                FlowRow(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    EchoOutlinedButton(onClick = { copyText(context, "Echo account ID", current.publicKey) }) { Text("Copy ID") }
                    EchoOutlinedButton(onClick = {
                        context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                            .putExtra(Intent.EXTRA_TEXT, echoUri("user", current.publicKey).toString()), "Share your profile"))
                    }) { Text("Share profile") }
                }
            }
            problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
        item {
            Text("Recovery phrase", style = MaterialTheme.typography.titleLarge)
            Text(if (services.phraseSaved) "You saved your phrase. It also signs you in on the web under Settings."
                else "24 words are the only way to keep this account if you lose the phone. Nobody at Echo can reset it.")
            FlowRow(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                EchoButton(onClick = showPhrase, enabled = !services.accountUnreadable) { Text("Show phrase") }
                EchoOutlinedButton(onClick = { restoring = true }) { Text("Use another account") }
            }
        }
        if (oauth.supported || oauth.profile != null) item { MobileAccount(oauth, onOpenWeb) }
        item { TextButton(onClick = { onOpenWeb(echoUri("settings")) }) { Text("Account settings on the web") } }
    }

    phrase?.let { words ->
        SecureScreen()
        AlertDialog(
            onDismissRequest = { phrase = null },
            title = { Text("Your recovery phrase") },
            text = {
                LazyColumn {
                    item {
                        Text("Write these words down in order. Anyone who has them can act as you.")
                        Text(words.split(' ').mapIndexed { index, word -> "${index + 1}. $word" }.chunked(2)
                            .joinToString("\n") { row -> row.joinToString("   ") { it.padEnd(13) } },
                            Modifier.padding(top = 10.dp), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            },
            confirmButton = { TextButton(onClick = { services.phraseSaved = true; phrase = null }) { Text("I wrote it down") } },
            dismissButton = { TextButton(onClick = { copyText(context, "Echo recovery phrase", words, secret = true) }) { Text("Copy") } },
        )
    }

    if (restoring) {
        SecureScreen()
        var entered by remember { mutableStateOf("") }
        var invalid by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { restoring = false },
            title = { Text("Use another account") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (account != null) Text(if (services.phraseSaved) "This replaces the account on this phone."
                        else "This replaces the account on this phone, and you have not saved its recovery phrase yet. It can’t be brought back without it.",
                        color = if (services.phraseSaved) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error)
                    // A password keyboard does not learn or suggest what is typed.
                    OutlinedTextField(entered, { entered = it.take(400); invalid = false }, label = { Text("24-word recovery phrase") },
                        minLines = 4, isError = invalid, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false))
                    if (invalid) Text("These words are not a valid phrase. Check the spelling and the order.", color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = {
                TextButton(enabled = entered.trim().split(Regex("\\s+")).size == 24, onClick = {
                    attempt { if (services.restoreAccount(entered)) restoring = false else invalid = true }
                }) { Text("Use this account") }
            },
            dismissButton = { TextButton(onClick = { restoring = false }) { Text("Cancel") } },
        )
    }
}

private fun jobTitle(job: Job): String = when (job.kind) {
    "post" -> "Post: " + job.input.text("title")
    "poll" -> "Poll: " + job.input.text("question")
    "comment" -> "Reply: " + job.input.text("content")
    "edit" -> "Edited reply: " + job.input.text("content")
    "delete" -> "Deleted reply"
    "vote" -> "Vote: " + job.input.text("title")
    "react" -> if (job.input.text("value") == "none") "Removed a reaction" else "Reaction"
    "space" -> "Space: " + job.input.text("displayName")
    "profile" -> "Profile update"
    else -> job.kind
}

@Composable
internal fun ActivityScreen(onOpen: (Job) -> Unit, modifier: Modifier = Modifier) {
    val services = LocalContext.current.echo
    val jobs by services.outbox.state.collectAsState()
    LazyColumn(modifier, contentPadding = PaddingValues(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Text("Everything you do is kept here until a relay has it. Sent items disappear after a week.",
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (jobs.isEmpty()) item { EchoNotice("Nothing yet.") }
        items(jobs.sortedByDescending(Job::createdAt), key = Job::id) { job ->
            EchoPanel(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(if (job.account == services.accountId) jobTitle(job) else "Something from another account", style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(ageLabel(job.createdAt) + if (job.state == social.endless.echo.mobile.core.JobState.Sent) " · sent" else "",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
                    if (job.account == services.accountId) JobStatus(job, services::retry) { services.outbox.discard(it.id) }
                    else if (job.state != social.endless.echo.mobile.core.JobState.Sent) Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Belongs to another account.", Modifier.weight(1f), style = MaterialTheme.typography.labelSmall)
                        TextButton(onClick = { services.outbox.discard(job.id) }) { Text("Discard") }
                    }
                    if (job.account == services.accountId && job.state == social.endless.echo.mobile.core.JobState.Sent && job.kind in listOf("post", "poll", "comment", "vote")) {
                        TextButton(onClick = { onOpen(job) }) { Text("Open") }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ReceiptsScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val services = context.echo
    val receipts by services.receipts.collectAsState()
    var check by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LazyColumn(modifier, contentPadding = PaddingValues(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Text("Each vote is a signed link in a chain on this phone. Changing one vote breaks every link after it.",
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            EchoOutlinedButton(enabled = services.ledger.size > 0, modifier = Modifier.padding(top = 8.dp), onClick = {
                scope.launch {
                    val broken = withContext(Dispatchers.Default) { services.ledger.firstBroken() }
                    check = if (broken == null) "All ${services.ledger.size} links are intact." else "Link $broken has been changed."
                }
            }) { Text("Check my vote history") }
            check?.let { Text(it, Modifier.padding(top = 6.dp)) }
        }
        if (receipts.isEmpty()) item { EchoNotice("You haven’t voted on this phone yet.") }
        items(receipts, key = { it.pollId }) { receipt ->
            EchoPanel(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(receipt.question, style = MaterialTheme.typography.titleSmall)
                    Text("You voted: " + receipt.choice)
                    Text("Link ${receipt.blockIndex} · " + ageLabel(receipt.at), color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall)
                    TextButton(onClick = { copyText(context, "Echo vote receipt", receipt.code, secret = true) }) { Text("Copy receipt code") }
                }
            }
        }
    }
}

/** Shown instead of the app while it is locked. */
@Composable
internal fun LockScreen(onUnlock: () -> Unit) {
    val unlock = rememberDeviceCheck("Unlock Echo", onUnlock)
    LaunchedEffect(Unit) { unlock() }
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text("Echo is locked", color = MaterialTheme.colorScheme.onBackground, style = MaterialTheme.typography.titleLarge)
            EchoButton(onClick = unlock) { Text("Unlock") }
        }
    }
}
