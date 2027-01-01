package social.endless.echo.mobile

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import social.endless.echo.mobile.core.SpaceCrypto

/** [start] is an invite the app was opened with. It holds the key, so it is never saved or logged. */
@Composable
internal fun JoinPrivateSpace(start: String, onJoined: (String) -> Unit, onClose: () -> Unit) {
    val services = LocalContext.current.echo
    val scope = rememberCoroutineScope()
    var link by remember { mutableStateOf(start) }
    var password by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }
    var working by remember { mutableStateOf(false) }
    val space = SpaceCrypto.spaceFrom(link)
    val invited = SpaceCrypto.parseInvite(link) != null
    AlertDialog(
        onDismissRequest = { if (!working) onClose() },
        title = { Text("Join a private space") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (start.isEmpty() || !invited) OutlinedTextField(link, { link = it.take(2_000); problem = null }, Modifier.fillMaxWidth(),
                    label = { Text("Invite link or space link") }, maxLines = 3,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false))
                if (invited) Text("This invite holds the key to the space. The key is stored on this phone only.")
                else if (space != null) OutlinedTextField(password, { password = it.take(200); problem = null }, Modifier.fillMaxWidth(),
                    label = { Text("Password of the space") }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
                problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(enabled = !working && space != null && (invited || password.isNotBlank()), onClick = {
                working = true
                scope.launch {
                    problem = services.joinPrivateSpace(link, password)
                    working = false
                    if (problem == null) onJoined(checkNotNull(space))
                }
            }) { Text("Join") }
        },
        dismissButton = { TextButton(enabled = !working, onClick = onClose) { Text("Cancel") } },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PrivateSpaceActions(space: Space, onPost: () -> Unit, onLeft: () -> Unit) {
    val context = LocalContext.current
    val services = context.echo
    val vault by services.vault.collectAsState()
    val keys by vault.spaces.collectAsState()
    val held = keys.firstOrNull { it.id == space.id } ?: return
    var dialog by remember { mutableStateOf("") }
    Text("End-to-end encrypted. Only people with the key can read this space.", Modifier.padding(top = 4.dp),
        color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
    FlowRow(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        EchoButton(onClick = onPost) { Text("Post here") }
        EchoOutlinedButton(onClick = { dialog = "invite" }) { Text("Invite") }
        EchoOutlinedButton(onClick = { dialog = "leave" }) { Text("Leave") }
    }
    when (dialog) {
        "invite" -> AlertDialog(
            onDismissRequest = { dialog = "" },
            title = { Text("Invite to " + space.name) },
            text = { Text("The link holds the key. Whoever has it can read everything in this space, older posts too, and it can’t be taken back. Send it in a private message.") },
            confirmButton = { TextButton(onClick = { dialog = ""; share(context, SpaceCrypto.inviteLink(space.id, held.secret)) }) { Text("Share invite link") } },
            dismissButton = {
                if (held.byPassword) TextButton(onClick = { dialog = ""; share(context, echoUri("community", space.id).toString()) }) { Text("Share without the key") }
                else TextButton(onClick = { dialog = "" }) { Text("Cancel") }
            },
        )
        "leave" -> AlertDialog(
            onDismissRequest = { dialog = "" },
            title = { Text("Leave " + space.name + "?") },
            text = { Text("The key is deleted from this phone. Without an invite link" + (if (held.byPassword) " or the password" else "") +
                " you can’t read this space again. If nobody else has the key, it is lost for good.") },
            confirmButton = { TextButton(onClick = {
                dialog = ""
                try {
                    services.leavePrivateSpace(space.id)
                    onLeft()
                } catch (_: java.io.IOException) {
                    android.widget.Toast.makeText(context, "The phone couldn’t store this change.", android.widget.Toast.LENGTH_LONG).show()
                }
            }) { Text("Leave") } },
            dismissButton = { TextButton(onClick = { dialog = "" }) { Text("Stay") } },
        )
    }
}

private fun share(context: Context, text: String) = context.startActivity(
    Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null))
