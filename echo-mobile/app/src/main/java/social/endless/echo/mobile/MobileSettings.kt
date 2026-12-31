package social.endless.echo.mobile

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Switch
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject

internal enum class AppearanceMode(val label: String) {
    System("Use device setting"),
    Light("Light"),
    Dark("Dark"),
}

internal val LocalAutomaticMedia = staticCompositionLocalOf { true }

internal class MobileAppearance(private val preferences: SharedPreferences) {
    var mode by mutableStateOf(
        AppearanceMode.entries.firstOrNull { it.name == preferences.getString("theme", null) }
            ?: AppearanceMode.Dark,
    )
        private set

    var automaticMedia by mutableStateOf(preferences.getBoolean("automatic-media", true))
        private set
    var showFeedIntro by mutableStateOf(preferences.getBoolean("feed-intro", true))
        private set
    var forYou by mutableStateOf(preferences.getBoolean("feed-for-you", true))
        private set

    fun setMediaPreviews(enabled: Boolean) {
        automaticMedia = enabled
        preferences.edit().putBoolean("automatic-media", enabled).apply()
    }

    fun setFeedIntro(visible: Boolean) {
        showFeedIntro = visible
        preferences.edit().putBoolean("feed-intro", visible).apply()
    }

    fun setFeedOrder(recommended: Boolean) {
        forYou = recommended
        preferences.edit().putBoolean("feed-for-you", recommended).apply()
    }

    val dark: Boolean
        @Composable get() = when (mode) {
            AppearanceMode.System -> isSystemInDarkTheme()
            AppearanceMode.Light -> false
            AppearanceMode.Dark -> true
        }

    fun select(value: AppearanceMode) {
        if (mode == value) return
        mode = value
        preferences.edit().putString("theme", value.name).apply()
    }
}

@Composable
internal fun rememberMobileAppearance(): MobileAppearance {
    val context = LocalContext.current.applicationContext
    return remember(context) {
        MobileAppearance(context.getSharedPreferences("echo-mobile-settings", Context.MODE_PRIVATE))
    }
}

private sealed interface RelayHealth {
    data object Checking : RelayHealth
    data object Unreachable : RelayHealth
    data class Response(val latencyMillis: Long, val healthy: Boolean, val databaseAvailable: Boolean?) : RelayHealth
}

private const val relayHealthUrl = "https://interpoll.endless.social/api/health"

private fun probeRelay(): RelayHealth {
    val started = SystemClock.elapsedRealtime()
    val connection = URL(relayHealthUrl).openConnection() as HttpURLConnection
    return try {
        connection.connectTimeout = 5_000
        connection.readTimeout = 5_000
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.setRequestProperty("Accept", "application/json")
        if (connection.responseCode != HttpURLConnection.HTTP_OK) {
            RelayHealth.Response(SystemClock.elapsedRealtime() - started, healthy = false, databaseAvailable = null)
        } else {
            val response = connection.inputStream.bufferedReader(Charsets.UTF_8).use {
                val buffer = CharArray(4097)
                var length = 0
                while (length < buffer.size) {
                    val count = it.read(buffer, length, buffer.size - length)
                    if (count < 0) break
                    length += count
                }
                if (length == buffer.size) throw JSONException("Relay health response exceeds its limit")
                JSONObject(String(buffer, 0, length))
            }
            val databaseAvailable = when (response.optString("mysql")) {
                "connected" -> true
                "unavailable" -> false
                else -> null
            }
            RelayHealth.Response(
                latencyMillis = SystemClock.elapsedRealtime() - started,
                healthy = response.optBoolean("ok") && response.optString("status") == "ok",
                databaseAvailable = databaseAvailable,
            )
        }
    } catch (_: IOException) {
        RelayHealth.Unreachable
    } catch (_: JSONException) {
        RelayHealth.Response(SystemClock.elapsedRealtime() - started, healthy = false, databaseAvailable = null)
    } finally {
        connection.disconnect()
    }
}

@Composable
internal fun MobileSettings(
    appearance: MobileAppearance,
    onOpenWebSettings: () -> Unit,
    onEditTabs: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var health by remember { mutableStateOf<RelayHealth>(RelayHealth.Checking) }
    var check by remember { mutableIntStateOf(0) }
    LaunchedEffect(check) {
        health = withContext(Dispatchers.IO) { probeRelay() }
    }

    LazyColumn(modifier, contentPadding = PaddingValues(18.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item {
            Text("Appearance", style = MaterialTheme.typography.titleLarge)
            Column(Modifier.selectableGroup()) {
                AppearanceMode.entries.forEach { mode ->
                    val selected = appearance.mode == mode
                    Row(
                        Modifier.fillMaxWidth()
                            .selectable(
                                selected = selected,
                                role = Role.RadioButton,
                                onClick = { appearance.select(mode) },
                            )
                            .padding(vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = selected, onClick = null)
                        Text(mode.label)
                    }
                }
            }
        }
        item {
            Text("Navigation", style = MaterialTheme.typography.titleLarge)
            EchoOutlinedButton(onClick = onEditTabs) { Text("Customize bottom tabs") }
        }
        item {
            Text("Feed and media", style = MaterialTheme.typography.titleLarge)
            SettingSwitch(
                "Media previews",
                "Load image and video previews automatically. Video playback always requires a tap.",
                appearance.automaticMedia,
                appearance::setMediaPreviews,
            )
            SettingSwitch(
                "Show feed introduction",
                "Show the introduction above posts and polls.",
                appearance.showFeedIntro,
                appearance::setFeedIntro,
            )
            SettingSwitch(
                "For You by default",
                "Rank loaded items by followed spaces and views.",
                appearance.forYou,
                appearance::setFeedOrder,
            )
        }
        item {
            Text("Relay status", style = MaterialTheme.typography.titleLarge)
            Card(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                Column(
                    Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("interpoll.endless.social", style = MaterialTheme.typography.titleMedium)
                    val result = health
                    Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
                        when (result) {
                            RelayHealth.Checking -> {
                                Text("Checking the relay API…")
                                LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
                            }
                            RelayHealth.Unreachable -> Text("Couldn’t reach the relay API.")
                            is RelayHealth.Response -> {
                                Text(
                                    when {
                                        !result.healthy -> "The relay API returned an unexpected response."
                                        result.databaseAvailable == false -> "The relay API is reachable. Its database is unavailable."
                                        else -> "The relay API is reachable."
                                    },
                                )
                                Text("Response time: " + result.latencyMillis + " ms")
                            }
                        }
                    }
                    EchoOutlinedButton(
                        onClick = {
                            health = RelayHealth.Checking
                            check++
                        },
                        enabled = health != RelayHealth.Checking,
                    ) { Text("Check again") }
                }
            }
        }
        item {
            Text("Echo account", style = MaterialTheme.typography.titleLarge)
            EchoButton(onClick = onOpenWebSettings, modifier = Modifier.padding(top = 8.dp)) {
                Text("Open account and recovery on Echo")
            }
        }
    }
}

@Composable
private fun SettingSwitch(label: String, summary: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(value = checked, role = Role.Switch, onValueChange = onChange)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.titleMedium)
            Text(summary, style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}
