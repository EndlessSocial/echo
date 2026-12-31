package social.endless.echo.mobile

import android.app.Application
import android.content.pm.verify.domain.DomainVerificationManager
import android.content.pm.verify.domain.DomainVerificationUserState
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.Base64
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom

private const val RELAY_ORIGIN = "https://interpoll.endless.social"
private const val APP_LINK_HOST = "endless.social"
private const val APP_LINK_PATH = "/auth/mobile/callback"
private const val APP_LINK = "https://endless.social/auth/mobile/callback"
private const val SIGN_IN_TIMEOUT = 10 * 60_000L

internal data class NativeProfile(val name: String, val email: String?)
private data class PendingSignIn(val verifier: String, val expiresAt: Long)
private data class AccountResponse(val status: Int, val json: JSONObject)

internal class MobileAccountViewModel(application: Application) : AndroidViewModel(application) {
    private var pending: PendingSignIn? = null
    private var token: String? = null
    var profile by mutableStateOf<NativeProfile?>(null)
        private set
    var availability by mutableStateOf<String?>(null)
        private set
    var checking by mutableStateOf(false)
        private set
    var supported by mutableStateOf(false)
        private set
    var waiting by mutableStateOf(false)
        private set
    var busy by mutableStateOf(false)
        private set
    var feedback by mutableStateOf<String?>(null)
        private set

    fun checkAvailability() {
        if (checking) return
        checking = true
        supported = false
        viewModelScope.launch {
            try {
                val verified = isAppLinkVerified()
                if (!verified) {
                    availability = "Android has not verified this app’s Echo sign-in link. Use the web account for now."
                } else {
                    val response = withContext(Dispatchers.IO) { requestAccount("/auth/native/capabilities") }
                    supported = response.status == 200 &&
                        response.json.optString("composeRedirect") == APP_LINK &&
                        response.json.optBoolean("nativeLogout")
                    availability = if (supported) null else "The relay has not enabled native sign-in."
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                availability = "Couldn’t check sign-in availability. You can retry or open Echo on the web."
            } finally {
                checking = false
            }
        }
    }

    private fun isAppLinkVerified(): Boolean {
        if (Build.VERSION.SDK_INT < 31) return false
        val app = getApplication<Application>()
        val manager = app.getSystemService(DomainVerificationManager::class.java) ?: return false
        val state = manager.getDomainVerificationUserState(app.packageName) ?: return false
        return state.isLinkHandlingAllowed &&
            state.hostToStateMap[APP_LINK_HOST] == DomainVerificationUserState.DOMAIN_STATE_VERIFIED
    }

    fun beginSignIn(provider: String): Uri? {
        if (!supported || busy || waiting || token != null || provider !in listOf("google", "microsoft")) return null
        if (!isAppLinkVerified()) {
            checkAvailability()
            return null
        }
        val verifier = base64Url(ByteArray(32).also(SecureRandom()::nextBytes))
        val challenge = base64Url(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
        pending = PendingSignIn(verifier, SystemClock.elapsedRealtime() + SIGN_IN_TIMEOUT)
        waiting = true
        feedback = null
        return Uri.parse("$RELAY_ORIGIN/auth/$provider/start").buildUpon()
            .appendQueryParameter("platform", "native")
            .appendQueryParameter("redirect_uri", APP_LINK)
            .appendQueryParameter("code_challenge", challenge)
            .appendQueryParameter("code_challenge_method", "S256")
            .build()
    }

    fun receiveCallback(uri: Uri): Boolean {
        if (uri.scheme != "https" || uri.encodedAuthority != APP_LINK_HOST ||
            uri.encodedPath != APP_LINK_PATH || uri.fragment != null) return false
        val code = uri.getQueryParameters("code").singleOrNull()
        val request = pending
        if (busy || request == null) return true
        pending = null
        waiting = false
        if (request.expiresAt <= SystemClock.elapsedRealtime() ||
            code == null || !code.matches(Regex("[A-Za-z0-9_-]{43}"))) {
            feedback = "The sign-in expired or returned an invalid response. Start again."
            return true
        }
        busy = true
        viewModelScope.launch {
            try {
                val response = withContext(Dispatchers.IO) {
                    requestAccount("/auth/native/exchange", JSONObject().put("code", code).put("verifier", request.verifier))
                }
                val session = response.json.optString("token")
                val user = response.json.optJSONObject("user")
                if (response.status != 200 || user == null ||
                    !session.matches(Regex("[A-Za-z0-9_-]{20,64}(\\.[A-Za-z0-9_-]+){3}")) || session.length > 8192) {
                    feedback = "Echo couldn’t complete sign-in. Start a new sign-in."
                } else {
                    val email = user.optString("email").takeIf(String::isNotBlank)
                    token = session
                    profile = NativeProfile(user.optString("name").ifBlank { email ?: "Echo account" }, email)
                    feedback = null
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                feedback = "Couldn’t connect to Echo to complete sign-in. Start again."
            } finally {
                busy = false
            }
        }
        return true
    }

    fun cancelSignIn() {
        pending = null
        waiting = false
        feedback = "Sign-in canceled."
    }

    fun signOut() {
        val session = token ?: return
        if (busy) return
        busy = true
        viewModelScope.launch {
            try {
                val response = withContext(Dispatchers.IO) {
                    requestAccount("/auth/native/logout", JSONObject(), session)
                }
                if ((response.status == 200 && response.json.optBoolean("ok")) || response.status == 401) {
                    token = null
                    profile = null
                    feedback = "Signed out of Echo Mobile."
                } else {
                    feedback = "The relay couldn’t revoke this session. Try sign-out again."
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                feedback = "Couldn’t reach the relay to sign out. Try again when connected."
            } finally {
                busy = false
            }
        }
    }
}

private fun base64Url(bytes: ByteArray): String =
    Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)

private fun requestAccount(path: String, body: JSONObject? = null, token: String? = null): AccountResponse {
    val connection = URL(RELAY_ORIGIN + path).openConnection() as HttpURLConnection
    return try {
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.connectTimeout = 8_000
        connection.readTimeout = 8_000
        connection.setRequestProperty("Accept", "application/json")
        if (token != null) connection.setRequestProperty("Authorization", "Session $token")
        if (body != null) {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        }
        val status = connection.responseCode
        if (status != 200) return AccountResponse(status, JSONObject())
        val raw = connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
            val output = StringBuilder()
            val buffer = CharArray(1024)
            while (true) {
                val read = reader.read(buffer)
                if (read < 0) break
                if (output.length + read > 16_384) throw IOException("Oversized account response")
                output.append(buffer, 0, read)
            }
            output.toString()
        }
        AccountResponse(status, JSONObject(raw))
    } finally {
        connection.disconnect()
    }
}

@Composable
internal fun MobileAccount(account: MobileAccountViewModel, onOpenWeb: (Uri) -> Unit, modifier: Modifier = Modifier) {
    LaunchedEffect(account) { account.checkAvailability() }
    Column(
        modifier.verticalScroll(rememberScrollState()).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("Echo account", style = MaterialTheme.typography.headlineSmall)
        if (account.checking || account.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        val profile = account.profile
        when {
            profile != null -> {
                Text(profile.name, style = MaterialTheme.typography.titleLarge)
                profile.email?.let { Text(it) }
                EchoButton(onClick = account::signOut, enabled = !account.busy) { Text("Sign out of Echo Mobile") }
            }
            account.waiting -> {
                Text("Finish sign-in in your browser, then return to Echo Mobile.")
                EchoOutlinedButton(onClick = account::cancelSignIn) { Text("Cancel sign-in") }
            }
            account.supported -> {
                listOf("google" to "Google", "microsoft" to "Microsoft").forEach { (provider, name) ->
                    EchoButton(
                        onClick = { account.beginSignIn(provider)?.let(onOpenWeb) },
                        enabled = !account.busy,
                    ) { Text("Continue with $name") }
                }
            }
            else -> {
                account.availability?.let { Text(it) }
                EchoOutlinedButton(onClick = account::checkAvailability, enabled = !account.checking) {
                    Text("Check native sign-in")
                }
            }
        }
        account.feedback?.let { Text(it) }
        Text("Private chat still uses the device identity in your synced Echo client.")
        EchoOutlinedButton(onClick = { onOpenWeb(echoUri("profile")) }) { Text("Open web account") }
        TextButton(onClick = { onOpenWeb(echoUri("settings")) }) { Text("Account recovery on Echo") }
    }
}
