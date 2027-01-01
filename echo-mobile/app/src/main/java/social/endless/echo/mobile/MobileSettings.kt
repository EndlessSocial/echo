package social.endless.echo.mobile

import android.content.Context
import android.content.SharedPreferences
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material3.TextButton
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

    var appLock by mutableStateOf(preferences.getBoolean("app-lock", false))
        private set
    /** Accounts whose posts and replies this person does not want to see. Kept on this phone only. */
    var hidden by mutableStateOf(preferences.getStringSet("hidden-people", emptySet()).orEmpty().toSet())
        private set

    fun changeAppLock(enabled: Boolean) {
        appLock = enabled
        preferences.edit().putBoolean("app-lock", enabled).apply()
    }

    fun hide(account: String) {
        if (account.isBlank()) return
        hidden = hidden + account
        preferences.edit().putStringSet("hidden-people", hidden).apply()
    }

    fun showEverybody() {
        hidden = emptySet()
        preferences.edit().remove("hidden-people").apply()
    }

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

@Composable
internal fun MobileSettings(
    appearance: MobileAppearance,
    onOpenWebSettings: () -> Unit,
    onEditTabs: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var health by remember { mutableStateOf<NetworkHealth?>(null) }
    var checking by remember { mutableStateOf(true) }
    var check by remember { mutableIntStateOf(0) }
    LaunchedEffect(check) {
        checking = true
        health = probeNativeRelay()
        checking = false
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
            val context = LocalContext.current
            val watch = context.echo.watch
            var notices by remember { mutableStateOf(watch.enabled && Notices.allowed(context)) }
            val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
                watch.enabled = granted
                notices = granted
            }
            Text("Notifications and privacy", style = MaterialTheme.typography.titleLarge)
            SettingSwitch(
                "Messages, replies and poll results",
                "The phone looks for news about every 30 minutes. No push company is involved.",
                notices,
            ) { on ->
                if (on && !Notices.allowed(context)) ask.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                else { watch.enabled = on; notices = on }
            }
            val lock = rememberDeviceCheck("Change app lock") { appearance.changeAppLock(!appearance.appLock) }
            val secure = remember { context.getSystemService(android.app.KeyguardManager::class.java)?.isDeviceSecure == true }
            SettingSwitch(
                "App lock",
                if (secure || appearance.appLock) "Ask for your fingerprint, face or PIN when you open Echo."
                else "Set a screen lock in Android’s settings first.",
                appearance.appLock,
            ) { if (secure || appearance.appLock) lock() }
            val widgets = android.appwidget.AppWidgetManager.getInstance(context)
            if (android.os.Build.VERSION.SDK_INT >= 26 && widgets.isRequestPinAppWidgetSupported) EchoOutlinedButton(onClick = {
                widgets.requestPinAppWidget(android.content.ComponentName(context, FeedWidget::class.java), null, null)
            }) { Text("Add newest posts to the home screen") }
            if (appearance.hidden.isNotEmpty()) EchoOutlinedButton(onClick = appearance::showEverybody) {
                Text("Show ${appearance.hidden.size} hidden " + if (appearance.hidden.size == 1) "person" else "people")
            }
        }
        item {
            Text("Relay status", style = MaterialTheme.typography.titleLarge)
            Card(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                Column(
                    Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(android.net.Uri.parse(NETWORK_RELAY).host.orEmpty(), style = MaterialTheme.typography.titleMedium)
                    val result = health
                    Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
                        when {
                            checking -> {
                                Text("Checking the relay API…")
                                LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
                            }
                            result == null -> Text("Couldn’t reach the relay API.")
                            else -> {
                                Text(
                                    when {
                                        !result.healthy -> "The relay API returned an unexpected response."
                                        result.database == "unavailable" -> "The relay API is reachable. Its database is unavailable."
                                        else -> "The relay API is reachable."
                                    },
                                )
                                Text("Response time: " + result.latencyMillis + " ms")
                            }
                        }
                    }
                    EchoOutlinedButton(
                        onClick = { check++ },
                        enabled = !checking,
                    ) { Text("Check again") }
                }
            }
        }
        item {
            TextButton(onClick = onOpenWebSettings) { Text("All settings on the web") }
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
