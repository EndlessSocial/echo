package social.endless.echo.mobile

import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

internal enum class EchoShortcut(val label: String, val path: String) {
    Search("Search", "M11 4a7 7 0 1 0 0 14a7 7 0 1 0 0-14zM16 16l5 5"),
    Account("Account menu", "M12 3a9 9 0 1 0 0 18a9 9 0 1 0 0-18zM12 7a3 3 0 1 0 0 6a3 3 0 1 0 0-6zM6 18a6 5 0 0 1 12 0"),
    Resilience("Resilience Center", "M12 21C8 18 2.5 14 2.5 8.5a4.5 4.5 0 0 1 9.5-.5 4.5 4.5 0 0 1 9.5.5C21.5 14 16 18 12 21zM5 12h4l1.2-3 2 6 1.5-3H19"),
    Relay("Relay and network", "M12 20v-8M8.5 16.5a6 6 0 1 1 7 0M5.7 19a9.5 9.5 0 1 1 12.6 0M12 10a1 1 0 1 0 0 2a1 1 0 1 0 0-2z"),
}

@Composable
internal fun EchoHeaderButton(shortcut: EchoShortcut, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.semantics { contentDescription = shortcut.label }) {
        EchoLineIcon(shortcut.path, MaterialTheme.colorScheme.onSurface)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RelayQuickSheet(
    onClose: () -> Unit,
    onOpenNetwork: () -> Unit,
    onOpenWeb: (Uri) -> Unit,
) {
    var health by remember { mutableStateOf<NetworkHealth?>(null) }
    var checking by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        health = probeNativeRelay()
        checking = false
    }
    val colors = MaterialTheme.colorScheme
    val relayHost = Uri.parse(NETWORK_RELAY).host.orEmpty()
    val settings = { onOpenWeb(echoUri("network")) }
    ModalBottomSheet(onDismissRequest = onClose, containerColor = colors.background) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(Modifier.size(38.dp).background(colors.primary.copy(alpha = .12f), RoundedCornerShape(8.dp)),
                    contentAlignment = Alignment.Center) {
                    EchoLineIcon("M12 2a10 10 0 1 0 0 20 10 10 0 0 0 0-20z M2 12h20 M12 2q-9 10 0 20 9-10 0-20z", colors.primary, 20.dp)
                }
                Column(Modifier.weight(1f)) {
                    Text("Network", style = MaterialTheme.typography.titleMedium)
                    Text(relayHost, color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
                }
                IconButton(onClick = onClose, modifier = Modifier.semantics { contentDescription = "Close network shortcuts" }) {
                    EchoLineIcon("M6 6l12 12 M18 6 6 18", colors.onSurfaceVariant, 18.dp)
                }
            }
            HorizontalDivider(color = colors.onSurfaceVariant.copy(alpha = .18f))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                RelayShortcut("Anonymity", "M12 3 5 6v5c0 5 3 8 7 10 4-2 7-5 7-10V6z", Modifier.weight(1f), settings)
                RelayShortcut("My Relay", "M5 10h14v11H5z M8 10V7a4 4 0 0 1 8 0v3", Modifier.weight(1f), settings)
            }
            Text("Relay servers", color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
            Surface(
                Modifier.fillMaxWidth(), shape = RoundedCornerShape(7.dp),
                color = colors.primary.copy(alpha = .08f), border = BorderStroke(1.dp, colors.primary.copy(alpha = .28f)),
            ) {
                Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    EchoLineIcon("M12 3a9 9 0 1 0 0 18 9 9 0 0 0 0-18z M12 9a3 3 0 1 0 0 6 3 3 0 0 0 0-6z", colors.primary, 17.dp)
                    Column(Modifier.weight(1f)) {
                        Text(relayHost, style = MaterialTheme.typography.titleSmall)
                        Text(when {
                            checking -> "Checking API"
                            health?.healthy == true -> "API reachable \u00B7 ${health?.latencyMillis} ms"
                            health != null -> "API degraded"
                            else -> "API unreachable"
                        }, color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
                    }
                    if (health?.healthy == true) Box(Modifier.size(7.dp).background(colors.primary, CircleShape))
                    EchoLineIcon("M4 12l5 5L20 6", colors.primary, 17.dp)
                }
            }
            EchoOutlinedButton(onClick = settings, modifier = Modifier.fillMaxWidth()) {
                Text("+ Add relay on Echo")
            }
            HorizontalDivider(color = colors.onSurfaceVariant.copy(alpha = .18f))
            TextButton(onClick = onOpenNetwork, modifier = Modifier.fillMaxWidth()) {
                Text("Full network settings \u2192")
            }
        }
    }
}

@Composable
private fun RelayShortcut(label: String, path: String, modifier: Modifier, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    EchoOutlinedButton(onClick, modifier, contentPadding = PaddingValues(horizontal = 7.dp)) {
        EchoLineIcon(path, colors.onSurfaceVariant, 15.dp)
        Spacer(Modifier.width(5.dp))
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, maxLines = 1)
        Text("Web", color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
    }
}
