package social.endless.echo.mobile

import android.net.Uri
import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.NumberFormat
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.json.JSONException
import org.json.JSONObject

internal const val NETWORK_RELAY = "https://interpoll.endless.social"
private const val MAX_NETWORK_RESPONSE_CHARS = 32768

internal data class NetworkHealth(
    val latencyMillis: Long,
    val healthy: Boolean,
    val database: String?,
    val clients: Long?,
    val uptimeSeconds: Long?,
)

private data class NetworkDay(val day: LocalDate, val posts: Long, val polls: Long)

private data class NetworkTotals(val posts: Long, val polls: Long, val spaces: Long, val topics: Long)

private data class NetworkSnapshot(
    val health: NetworkHealth?,
    val totals: NetworkTotals?,
    val days: List<NetworkDay>?,
)

@Composable
internal fun MobileNetwork(
    refresh: Int,
    onOpenWeb: (Uri) -> Unit,
    modifier: Modifier = Modifier,
) {
    var showActivity by rememberSaveable { mutableStateOf(false) }
    var range by rememberSaveable { mutableIntStateOf(7) }
    val colors = MaterialTheme.colorScheme
    var loading by remember { mutableStateOf(true) }
    var snapshot by remember { mutableStateOf<NetworkSnapshot?>(null) }
    val current = snapshot
    val number = remember { NumberFormat.getIntegerInstance() }
    val date = remember { DateTimeFormatter.ofPattern("MMM d") }

    LaunchedEffect(range, refresh) {
        loading = true
        snapshot = loadNetwork(range)
        loading = false
    }

    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {

        val checked = current?.health.takeUnless { loading }
        val relayHost = Uri.parse(NETWORK_RELAY).host.orEmpty()
        item {
            EchoPanel(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth().padding(vertical = 13.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    val separator = colors.onSurfaceVariant.copy(alpha = .18f)
                    RelayMetric("Gun peers", "—", Modifier.weight(1f))
                    VerticalDivider(Modifier.height(47.dp), color = separator)
                    RelayMetric("Relay API", when {
                        loading -> "…"
                        checked?.healthy == true -> "Online"
                        checked != null -> "Degraded"
                        else -> "Offline"
                    }, Modifier.weight(1f), highlight = checked?.healthy == true)
                    VerticalDivider(Modifier.height(47.dp), color = separator)
                    RelayMetric("Anonymity", "Web", Modifier.weight(1f))
                    VerticalDivider(Modifier.height(47.dp), color = separator)
                    RelayMetric("P2P peers", "—", Modifier.weight(1f))
                }
            }
        }
        item {
            EchoPanel(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(14.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Box(Modifier.size(38.dp).background(colors.primary.copy(alpha = .12f), RoundedCornerShape(10.dp)),
                        contentAlignment = Alignment.Center) {
                        EchoLineIcon("M12 3 5 6v5c0 5 3 8 7 10 4-2 7-5 7-10V6z", colors.primary, 20.dp)
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text("Anonymity mode", style = MaterialTheme.typography.titleMedium)
                        Text("Manage WebRTC and anonymity settings in Echo on the web.",
                            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        TextButton(onClick = { onOpenWeb(echoUri("network")) }) { Text("Open anonymity settings") }
                    }
                }
            }
        }
        item {
            EchoPanel(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Active relay", style = MaterialTheme.typography.titleMedium)
                    Column(
                        Modifier.fillMaxWidth()
                            .background(colors.primary.copy(alpha = .08f), RoundedCornerShape(10.dp))
                            .border(1.dp, colors.primary.copy(alpha = .26f), RoundedCornerShape(10.dp))
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Text("Public API relay", style = MaterialTheme.typography.labelSmall)
                        Text(relayHost, style = MaterialTheme.typography.titleMedium)
                        Text(NETWORK_RELAY, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                        Text(
                            if (loading) "Checking…" else checked?.let {
                                if (it.healthy) "API reachable · " + number.format(it.latencyMillis) + " ms"
                                else "API degraded"
                            } ?: "API unreachable",
                            Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }
        }
        item {
            EchoPanel(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically) {
                        Text("Relay servers", style = MaterialTheme.typography.titleMedium)
                        TextButton(onClick = { onOpenWeb(echoUri("network")) }) { Text("+ Add relay on Echo") }
                    }
                    Row(
                        Modifier.fillMaxWidth().background(colors.primary.copy(alpha = .07f), RoundedCornerShape(8.dp))
                            .border(1.dp, colors.primary.copy(alpha = .26f), RoundedCornerShape(8.dp)).padding(10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(relayHost, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                        Text("Active", color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }
        item {
            EchoPanel(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp)) {
                    Text("Gun mesh peers", style = MaterialTheme.typography.titleMedium)
                    Text("Open Echo on the web to see your mesh peer list.", style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = { onOpenWeb(echoUri("network")) }) { Text("Open peer controls") }
                }
            }
        }
        item {
            EchoPanel(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp)) {
                    Text("Transport strategy", style = MaterialTheme.typography.titleMedium)
                    TextButton(onClick = { onOpenWeb(echoUri("network")) }) { Text("Open transport settings") }
                }
            }
        }
        item {
            EchoOutlinedButton(onClick = { showActivity = !showActivity }) {
                Text(if (showActivity) "Hide relay activity" else "Show relay activity")
            }
        }


        if (showActivity) {
        item {
            Text("Relay totals", style = MaterialTheme.typography.titleLarge)
            val totals = current?.totals
            if (totals == null) {
                Text(if (loading) "Loading totals…" else "Relay totals are unavailable.", Modifier.padding(top = 8.dp))
            } else {
                Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        NetworkTotal("Spaces", number.format(totals.spaces), Modifier.weight(1f))
                        NetworkTotal("Posts", number.format(totals.posts), Modifier.weight(1f))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        NetworkTotal("Polls", number.format(totals.polls), Modifier.weight(1f))
                        NetworkTotal("Topics", number.format(totals.topics), Modifier.weight(1f))
                    }
                }
            }
        }

        item {
            Text("Daily activity", style = MaterialTheme.typography.titleLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(7, 30).forEach { days ->
                    EchoFilterChip(
                        selected = range == days,
                        onClick = {
                            if (range != days) {
                                loading = true
                                snapshot = snapshot?.copy(days = null)
                                range = days
                            }
                        },
                        label = { Text("$days days") },
                    )
                }
            }
            Text("New posts and polls by UTC date.", style = MaterialTheme.typography.bodySmall)
        }

        val days = current?.days
        if (days.isNullOrEmpty()) {
            item { Text(if (loading) "Loading activity…" else "Daily activity is unavailable.") }
        } else {
            val maxCount = days.maxOf { maxOf(it.posts, it.polls) }.coerceAtLeast(1L)
            items(days.sortedByDescending(NetworkDay::day), key = { it.day.toString() }) { day ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(date.format(day.day), style = MaterialTheme.typography.titleSmall)
                    Text("Posts: " + number.format(day.posts) + "  ·  Polls: " + number.format(day.polls))
                    if (day.posts > 0 || day.polls > 0) {
                        if (day.posts > 0) {
                            LinearProgressIndicator(
                                progress = { day.posts.toFloat() / maxCount },
                                modifier = Modifier.fillMaxWidth(),
                                trackColor = MaterialTheme.colorScheme.surfaceVariant,
                            )
                        }
                        if (day.polls > 0) {
                            LinearProgressIndicator(
                                progress = { day.polls.toFloat() / maxCount },
                                modifier = Modifier.fillMaxWidth(),
                                color = MaterialTheme.colorScheme.primary,
                                trackColor = MaterialTheme.colorScheme.surfaceVariant,
                            )
                        }
                    }
                }
            }
        }

        }
        item {
            Text("Web network tools", style = MaterialTheme.typography.titleLarge)
            Text("Manage Gun peers, anonymity and transport settings in the web app.", Modifier.padding(vertical = 8.dp))
            listOf(
                "Network controls on Echo" to "network",
                "Resilience Center" to "resilience",
                "Chain Explorer" to "chain-explorer",
            ).forEach { (label, path) ->
                EchoOutlinedButton(onClick = { onOpenWeb(echoUri(path)) }, modifier = Modifier.fillMaxWidth()) { Text(label) }
            }
        }
    }
}

@Composable
private fun RelayMetric(label: String, value: String, modifier: Modifier, highlight: Boolean = false) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(value, color = MaterialTheme.colorScheme.primary, maxLines = 1,
            style = MaterialTheme.typography.labelLarge)
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelSmall)
    }
}
@Composable
private fun NetworkTotal(label: String, value: String, modifier: Modifier) {
    EchoPanel(modifier) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(value, style = MaterialTheme.typography.titleLarge)
            Text(label, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

private suspend fun loadNetwork(range: Int): NetworkSnapshot = coroutineScope {
    val health = async { probeNativeRelay() }
    val totals = async(Dispatchers.IO) {
        networkReply("/api/stats/overview")?.let { response ->
            NetworkTotals(
                posts = response.nonNegative("posts") ?: return@let null,
                polls = response.nonNegative("polls") ?: return@let null,
                spaces = response.nonNegative("spaces") ?: return@let null,
                topics = response.nonNegative("topics") ?: return@let null,
            )
        }
    }
    val days = async(Dispatchers.IO) {
        networkReply("/api/stats/daily?days=$range")?.optJSONArray("days")?.let { rows ->
            (0 until rows.length().coerceAtMost(range)).mapNotNull { index ->
                val row = rows.optJSONObject(index) ?: return@mapNotNull null
                val day = runCatching { LocalDate.parse(row.optString("day")) }.getOrNull() ?: return@mapNotNull null
                val posts = row.nonNegative("posts") ?: return@mapNotNull null
                val polls = row.nonNegative("polls") ?: return@mapNotNull null
                NetworkDay(day, posts, polls)
            }.distinctBy(NetworkDay::day)
        }
    }
    NetworkSnapshot(health.await(), totals.await(), days.await())
}

internal suspend fun probeNativeRelay(): NetworkHealth? = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val start = SystemClock.elapsedRealtime()
        networkReply("/api/health")?.let { response ->
            NetworkHealth(
                latencyMillis = SystemClock.elapsedRealtime() - start,
                healthy = response.optBoolean("ok") && response.optString("status") == "ok",
                database = response.optString("mysql").takeIf(String::isNotBlank),
                clients = response.nonNegative("clients"),
                uptimeSeconds = response.nonNegative("uptime"),
            )
        }
    }

private fun JSONObject.nonNegative(key: String): Long? = optLong(key, -1).takeIf { it >= 0 }

private fun networkReply(path: String): JSONObject? {
    val connection = URL(NETWORK_RELAY + path).openConnection() as HttpURLConnection
    return try {
        connection.connectTimeout = 5_000
        connection.readTimeout = 5_000
        connection.instanceFollowRedirects = false
        connection.setRequestProperty("Accept", "application/json")
        if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
        val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
            val buffer = CharArray(MAX_NETWORK_RESPONSE_CHARS + 1)
            var length = 0
            while (length < buffer.size) {
                val count = reader.read(buffer, length, buffer.size - length)
                if (count < 0) break
                length += count
            }
            if (length == buffer.size) return null
            String(buffer, 0, length)
        }
        JSONObject(body)
    } catch (_: IOException) {
        null
    } catch (_: JSONException) {
        null
    } finally {
        connection.disconnect()
    }
}
