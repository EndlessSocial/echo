package social.endless.echo.mobile

import android.net.Uri
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import androidx.compose.foundation.layout.Row
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException

@Composable
internal fun MobileResilience(
    feed: FeedViewModel,
    onOpenNetwork: () -> Unit,
    onOpenWeb: (Uri) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var cacheCount by remember { mutableStateOf<Int?>(null) }
    var exporting by remember { mutableStateOf(false) }
    var exportStatus by remember { mutableStateOf<String?>(null) }
    var scanRequested by remember { mutableStateOf(0) }
    var scanning by remember { mutableStateOf(true) }
    var health by remember { mutableStateOf<NetworkHealth?>(null) }
    var reportCopied by remember { mutableStateOf(false) }

    LaunchedEffect(scanRequested) {
        scanning = true
        reportCopied = false
        health = probeNativeRelay()
        scanning = false
    }
    val status = when {
        scanning -> "Checking relay API…"
        health == null -> "Relay API unreachable"
        health?.healthy == true -> "Relay API reachable"
        else -> "Relay API degraded"
    }
    val report = buildString {
        appendLine("Echo network report")
        appendLine("API relay: interpoll.endless.social")
        appendLine(status)
        health?.let { result ->
            appendLine("Response time: " + result.latencyMillis + " ms")
            result.database?.let { appendLine("Relay database: " + it) }
        }
    }

    LaunchedEffect(feed.state.loading) {
        if (!feed.state.loading) {
            cacheCount = withContext(Dispatchers.IO) {
                cachedPublicCount(File(context.noBackupFilesDir, "public-feed-v1.json"))
            }
        }
    }

    val createDocument = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri != null) {
            exporting = true
            scope.launch {
                try {
                    snapshotFlow { feed.savedLoaded }.first { it }
                    val saved = feed.saved.toList()
                    val followed = feed.followedSpaceIds.toSet()
                    withContext(Dispatchers.IO) {
                        val stream = context.contentResolver.openOutputStream(uri, "wt")
                            ?: throw IOException("No writable document stream")
                        stream.bufferedWriter(Charsets.UTF_8).use {
                            it.write(publicResilienceExport(saved, followed).toString(2))
                            it.newLine()
                        }
                    }
                    exportStatus = "Export saved."
                } catch (_: IOException) {
                    exportStatus = "Couldn’t write the export to that destination."
                } catch (_: SecurityException) {
                    exportStatus = "The selected destination is no longer writable."
                } finally {
                    exporting = false
                }
            }
        }
    }

    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text("Resilience", style = MaterialTheme.typography.headlineMedium)
            Text("See what is available offline and export your reading list.")
        }
        item {
            EchoPanel(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Network status", style = MaterialTheme.typography.titleLarge)
                    Text(status, color = MaterialTheme.colorScheme.primary)
                    health?.let { result ->
                        Text("interpoll.endless.social · " + result.latencyMillis + " ms")
                        if (result.database == "connected") Text("Relay database connected")
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        EchoButton(onClick = { scanRequested++ }, enabled = !scanning) { Text("Scan relay") }
                        EchoOutlinedButton(onClick = {
                            val clipboard = context.getSystemService(ClipboardManager::class.java)
                            clipboard?.setPrimaryClip(ClipData.newPlainText("Echo network report", report))
                            reportCopied = clipboard != null
                        }, enabled = !scanning) { Text("Copy report") }
                    }
                    TextButton(
                        onClick = {
                            val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, report)
                            context.startActivity(Intent.createChooser(intent, "Share Echo network report"))
                        },
                        enabled = !scanning,
                    ) { Text("Share report") }
                    if (reportCopied) Text("Network report copied.")
                }
            }
        }
        item {
            EchoPanel(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("On this device", style = MaterialTheme.typography.titleLarge)
                    Text("Cached public feed items: " + (cacheCount?.toString() ?: "Unavailable"))
                    Text("Saved items: " + if (feed.savedLoaded) feed.saved.size.toString() else "Loading…")
                    Text("Followed spaces: " + feed.followedSpaceIds.size)
                    EchoOutlinedButton(onClick = onOpenNetwork) { Text("Check network") }
                }
            }
        }
        item {
            EchoPanel(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Export reading list", style = MaterialTheme.typography.titleLarge)
                    Text(
                        "The JSON file contains public saved item titles, links, tags, categories, and followed space IDs. " +
                            "It contains no post bodies, author names, account information, or keys.",
                    )
                    EchoButton(
                        enabled = feed.savedLoaded && !exporting &&
                            (feed.saved.isNotEmpty() || feed.followedSpaceIds.isNotEmpty()),
                        onClick = {
                            exportStatus = null
                            createDocument.launch("echo-mobile-reading-list.json")
                        },
                    ) { Text(if (exporting) "Saving…" else "Export JSON") }
                    exportStatus?.let { Text(it, style = MaterialTheme.typography.labelLarge) }
                }
            }
        }
        item {
            TextButton(onClick = { onOpenWeb(echoUri("resilience")) }) {
                Text("Open full Resilience Center on Echo")
            }
        }
    }
}

private fun cachedPublicCount(file: File): Int? {
    if (!file.exists()) return 0
    return try {
        JSONArray(file.readText(Charsets.UTF_8)).length()
    } catch (_: IOException) {
        null
    } catch (_: JSONException) {
        null
    }
}

internal fun publicResilienceExport(saved: List<FeedEntry>, followedSpaceIds: Set<String>): JSONObject {
    val entries = JSONArray()
    saved.forEach { entry ->
        if (entry.kind in listOf("post", "poll") && entry.id.isNotBlank()) {
            entries.put(
                JSONObject()
                    .put("id", entry.id)
                    .put("type", entry.kind)
                    .put("title", entry.title)
                    .put("url", echoUri(entry.kind, entry.id).toString())
                    .put("tags", JSONArray(entry.tags))
                    .put("category", entry.category ?: JSONObject.NULL),
            )
        }
    }
    return JSONObject()
        .put("schemaVersion", 1)
        .put("savedPublicItems", entries)
        .put("followedSpaceIds", JSONArray(followedSpaceIds.sorted()))
}
