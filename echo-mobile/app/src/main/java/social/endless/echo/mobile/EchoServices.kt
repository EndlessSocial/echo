package social.endless.echo.mobile

import android.app.Application
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import social.endless.echo.mobile.core.AccountKey
import social.endless.echo.mobile.core.Attachment
import social.endless.echo.mobile.core.Call
import social.endless.echo.mobile.core.CallRecord
import social.endless.echo.mobile.core.Calls
import social.endless.echo.mobile.core.Chat
import social.endless.echo.mobile.core.GraphCallSignals
import social.endless.echo.mobile.core.asFields
import social.endless.echo.mobile.core.callServers
import social.endless.echo.mobile.core.ChatMessage
import social.endless.echo.mobile.core.EncryptedStore
import social.endless.echo.mobile.core.Job
import social.endless.echo.mobile.core.JobState
import social.endless.echo.mobile.core.JsonFile
import social.endless.echo.mobile.core.LocalCipher
import social.endless.echo.mobile.core.Ledger
import social.endless.echo.mobile.core.Messenger
import social.endless.echo.mobile.core.Outbox
import social.endless.echo.mobile.core.PhraseBook
import social.endless.echo.mobile.core.PrivateSpace
import social.endless.echo.mobile.core.Receipt
import social.endless.echo.mobile.core.RecordSigner
import social.endless.echo.mobile.core.RelayAddresses
import social.endless.echo.mobile.core.Relays
import social.endless.echo.mobile.core.Room
import social.endless.echo.mobile.core.RoomKeeper
import social.endless.echo.mobile.core.RoomRow
import social.endless.echo.mobile.core.SpaceCrypto
import social.endless.echo.mobile.core.SpaceVault
import social.endless.echo.mobile.core.base64
import social.endless.echo.mobile.core.hex
import social.endless.echo.mobile.core.long
import social.endless.echo.mobile.core.randomBytes
import social.endless.echo.mobile.core.text
import social.endless.echo.mobile.core.verifiedProfile
import social.endless.echo.mobile.core.visible
import java.io.File
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class EchoApplication : Application() {
    internal val services by lazy { EchoServices(this) }

    override fun onCreate() {
        super.onCreate()
        // Android 7.0 only speaks TLS with P-256 keys, and the relays' certificates use P-384.
        if (android.os.Build.VERSION.SDK_INT < 26) {
            val modern = org.conscrypt.Conscrypt.newProvider()
            java.security.Security.insertProviderAt(modern, 1)
            // The built-in client keeps the system's own TLS otherwise. Certificates are still checked by the system.
            javax.net.ssl.HttpsURLConnection.setDefaultSSLSocketFactory(
                javax.net.ssl.SSLContext.getInstance("TLS", modern).apply { init(null, null, null) }.socketFactory)
        }
        Notices.createChannels(this)
    }
}

internal val Context.echo: EchoServices get() = (applicationContext as EchoApplication).services

/** Encrypts small files with a key that never leaves the phone's Keystore. */
internal class SealedFile(context: Context, name: String, private val alias: String) {
    private val file = AtomicFile(File(context.noBackupFilesDir, name))
    val exists get() = file.baseFile.exists()
    fun delete() = file.delete()

    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        if (!create) throw GeneralSecurityException("The key that protects this file is gone")
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(spec)
            generateKey()
        }
    }

    fun read(): ByteArray? {
        if (!exists) return null
        val stored = JSONObject(file.readFully().toString(Charsets.UTF_8))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(create = false),
            GCMParameterSpec(128, Base64.decode(stored.getString("iv"), Base64.NO_WRAP)))
        return cipher.doFinal(Base64.decode(stored.getString("body"), Base64.NO_WRAP))
    }

    fun write(content: ByteArray) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(create = true))
        val body = cipher.doFinal(content)
        val sealed = JSONObject().put("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .put("body", Base64.encodeToString(body, Base64.NO_WRAP))
        val stream = file.startWrite()
        try {
            stream.write(sealed.toString().toByteArray(Charsets.UTF_8))
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }
}

internal data class EchoProfile(
    val displayName: String = "",
    val bio: String = "",
    /** Posts carry the name only when the person asked for that. Otherwise every item gets a pseudonym. */
    val showName: Boolean = false,
)

/** Everything that acts for the person using this phone. One instance lives as long as the process. */
internal class EchoServices(private val app: Application) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val relays = Relays(RelayAddresses(NETWORK_RELAY, GRAPH_RELAY))
    private val preferences = app.getSharedPreferences("echo-person", Context.MODE_PRIVATE)
    private val private = app.noBackupFilesDir
    val photos = File(private, "outgoing-photos").apply { mkdirs() }

    private val sealedKey = SealedFile(app, "account-v1.json", "echo-mobile-account-v1")
    /** True when an account exists but this phone can no longer read it. Only a recovery phrase helps then. */
    var accountUnreadable = false
        private set
    private val accountState = MutableStateFlow(readAccount())
    val account: StateFlow<AccountKey?> = accountState
    val accountId: String? get() = accountState.value?.publicKey

    val phrases by lazy {
        PhraseBook(app.assets.open("bip39-english.txt").bufferedReader().use { it.readText() }.trim().split("\n"))
    }

    private val deviceId: String = preferences.getString("device", null)
        ?: randomBytes(32).hex().also { preferences.edit().putString("device", it).apply() }

    private val vaultState = MutableStateFlow(openVault(accountId))
    /** Keys of this account's private spaces. */
    val vault: StateFlow<SpaceVault> = vaultState

    private fun openVault(account: String?): SpaceVault {
        val file = account?.let { SealedFile(app, "spaces-${it.take(16)}.json", "echo-mobile-spaces-v1") }
        return SpaceVault({ file?.read() }) { checkNotNull(file).write(it) }
    }

    /** For drafts, unsent items, receipts and watched threads, which can hold text from private spaces. */
    val local: LocalCipher = SealedFile(app, "local-key-v1.json", "echo-mobile-local-v1").let { sealed ->
        val key = try {
            sealed.read()
        } catch (_: Exception) {
            // The Keystore lost its key, and with it the account. Files of the old key are kept as ".damaged".
            null
        }
        LocalCipher(key ?: randomBytes(32).also(sealed::write))
    }

    val ledger = Ledger(JsonFile(File(private, "votes-v1.json"), local))
    val outbox = Outbox(relays, ledger, JsonFile(File(private, "outbox-v1.json"), local), photos, deviceId, ::signer, spaceKey = { vaultState.value.key(it) })
    val watch = ReplyWatch(app, this, JsonFile(File(private, "watch-v1.json"), local))

    private val profileFile = JsonFile(File(private, "profile-v1.json"))
    private val profileState = MutableStateFlow(profileFile.read()?.takeIf { it["account"] == accountId }?.let {
        EchoProfile(it.text("displayName"), it.text("bio"), it["showName"] == true)
    } ?: EchoProfile())
    val profile: StateFlow<EchoProfile> = profileState

    private val reactionState = MutableStateFlow(
        app.getSharedPreferences("my-reactions", 0).all.mapNotNull { (id, value) -> (value as? String)?.let { id to it } }.toMap(),
    )
    val reactions: StateFlow<Map<String, String>> = reactionState

    val attachmentCache = File(app.cacheDir, "chat-attachments")
    private val messengerState = MutableStateFlow<Messenger?>(null)
    /** Null until the person turned messages on and their keys were opened. */
    val messenger: StateFlow<Messenger?> = messengerState
    private val roomsState = MutableStateFlow<RoomKeeper?>(null)
    val rooms: StateFlow<RoomKeeper?> = roomsState
    private val callState = MutableStateFlow<Calls?>(null)
    /** Open together with the messages, because only people one writes with can call. */
    val calls: StateFlow<Calls?> = callState
    private var callSignals: GraphCallSignals? = null
    val callSound by lazy { CallSound(app) }
    private val callLogState = MutableStateFlow<List<CallRecord>>(emptyList())
    val callLog: StateFlow<List<CallRecord>> = callLogState
    private var callStore: EncryptedStore? = null
    private val messengerLock = Mutex()
    private var messengerTasks: kotlinx.coroutines.Job? = null
    /** The conversation on screen, which needs no notification. */
    @Volatile var openChat: String? = null
    @Volatile var visible = false
    /** App lock. Kept for the process, because rotating or a new text size recreates the activity. */
    var unlocked by androidx.compose.runtime.mutableStateOf(false)
    var leftAt = 0L
    val messagesOn: Boolean get() = preferences.getBoolean("messages-on", false)

    /** Returns what went wrong, or null. */
    suspend fun openMessages(): String? = withContext(Dispatchers.IO) {
        messengerLock.withLock {
            try {
                val account = requireAccount()
                if (messengerState.value != null) return@withLock null
                val short = account.publicKey.take(16)
                val sealed = SealedFile(app, "messages-key-$short.json", "echo-mobile-messages-v1")
                val key = sealed.read() ?: randomBytes(32).also(sealed::write)
                val store = EncryptedStore(File(private, "messages-$short"), key)
                val opened = Messenger(relays, account, store, scope)
                val keeper = RoomKeeper(relays, opened.identity, store, scope)
                importOldDrafts(app, opened)
                preferences.edit().putBoolean("messages-on", true).apply()
                messengerTasks = scope.launch {
                    launch { keeper.received.collect { (room, row) -> announceRoom(room, row) } }
                    opened.received.collect { (chat, message) -> announce(chat, message) }
                }
                openCalls(account, opened, store)
                roomsState.value = keeper
                messengerState.value = opened
                if (visible) {
                    opened.start()
                    keeper.start()
                    callSignals?.start()
                }
                null
            } catch (_: java.security.GeneralSecurityException) {
                "This phone couldn’t open your message keys."
            } catch (_: java.io.IOException) {
                "Your messages couldn’t be opened. Nothing was deleted."
            }
        }
    }

    private fun openCalls(account: AccountKey, messenger: Messenger, store: EncryptedStore) {
        callStore = store
        callLogState.value = (store.read("calls")?.get("calls") as? List<*>).orEmpty().mapNotNull { it.asFields() }.map { f ->
            CallRecord(f.text("peer"), f.text("kind"), f.long("at"), f.long("seconds"), f["video"] == true, f["outgoing"] == true)
        }
        // Only people this person has written to can make the phone ring.
        fun contacts(): Set<String> {
            val hidden = app.getSharedPreferences("echo-mobile-settings", 0).getStringSet("hidden-people", emptySet()).orEmpty()
            return messenger.chats.value.values.filter { chat -> !chat.removed && chat.peer !in hidden && chat.messages.any { it.outgoing && it.visible } }
                .mapTo(HashSet()) { it.peer }
        }
        val signals = GraphCallSignals(relays, account, scope, ::contacts)
        val calls = Calls(account.publicKey, signals, scope, { video, events -> RtcLine(app, video, events) }, { callServers(relays, account) },
            allowed = { it in contacts() }, log = ::remember)
        callSignals = signals
        callState.value = calls
        callTasks = scope.launch {
            launch { signals.received.collect(calls::receive) }
            launch(Dispatchers.Main) {
                calls.call.collect { call ->
                    callSound.follow(call)
                    if (!call.live && !visible) signals.stop()
                }
            }
            calls.line.collect { if (it != null) CallForeground.start(app) }
        }
    }
    private var callTasks: kotlinx.coroutines.Job? = null

    private fun remember(record: CallRecord) {
        saveCalls((callLogState.value + record).takeLast(300))
        if (record.outgoing || record.kind != "missed" || (visible && openChat == record.peer)) return
        val locked = app.getSharedPreferences("echo-mobile-settings", 0).getBoolean("app-lock", false)
        val name = messengerState.value?.chats?.value?.get(record.peer)?.title().orEmpty()
        Notices.show(app, Notices.MESSAGES, "chat:" + record.peer, if (locked) "Missed call" else name.ifEmpty { "Echo" },
            if (locked) "Open Echo to see who called." else "Missed call", echoUri("app", "messages", record.peer))
    }

    private fun saveCalls(records: List<CallRecord>) {
        callLogState.value = records
        try {
            callStore?.write("calls", mapOf("calls" to records.map {
                mapOf("peer" to it.peer, "kind" to it.kind, "at" to it.at, "seconds" to it.seconds, "video" to it.video, "outgoing" to it.outgoing)
            }))
        } catch (_: java.io.IOException) {
            // Only the list of calls is behind.
        }
    }

    fun forgetCalls(peer: String) = saveCalls(callLogState.value.filterNot { it.peer == peer })

    private fun announceRoom(room: Room, row: RoomRow) {
        // Joining a room brings older messages with it. Those are not news.
        if (visible && openChat == room.id || row.at < System.currentTimeMillis() - 86_400_000L || row.at <= room.readAt) return
        val settings = app.getSharedPreferences("echo-mobile-settings", 0)
        if (row.sender in settings.getStringSet("hidden-people", emptySet()).orEmpty()) return
        val locked = settings.getBoolean("app-lock", false)
        val item = room.items.firstOrNull { it.row.id == row.id } ?: return
        Notices.show(app, Notices.MESSAGES, "chat:" + room.id, if (locked) "New message" else room.name,
            if (locked) "Open Echo to read it." else row.senderName + ": " + roomPreview(item), echoUri("app", "messages", room.id))
    }

    /** Shown to the members of group rooms only. */
    fun roomName(): String = preferences.getString("room-name", null) ?: profileState.value.displayName.ifBlank { "Guest " + accountId.orEmpty().take(4) }
    fun saveRoomName(name: String) = preferences.edit().putString("room-name", name.trim()).apply()

    private fun announce(chat: Chat, message: ChatMessage) {
        val hidden = app.getSharedPreferences("echo-mobile-settings", 0).getStringSet("hidden-people", emptySet()).orEmpty()
        if (chat.peer in hidden || (visible && openChat == chat.peer)) return
        val link = echoUri("app", "messages", chat.peer)
        // With the app lock on, a notification must not show what the lock is there to protect.
        if (app.getSharedPreferences("echo-mobile-settings", 0).getBoolean("app-lock", false)) {
            Notices.show(app, Notices.MESSAGES, "chat:" + chat.peer, "New message", "Open Echo to read it.", link)
        } else Notices.show(app, Notices.MESSAGES, "chat:" + chat.peer, chat.title(), messagePreview(message.text), link, chat.peer)
    }

    /** Sockets stay open only while the app is on screen. */
    fun onVisible(visible: Boolean) {
        this.visible = visible
        if (visible) {
            roomsState.value?.start()
            callSignals?.start()
            if (messengerState.value != null) messengerState.value?.start() else if (messagesOn) scope.launch { openMessages() }
            if (outbox.unfinished) sendNow()
        } else messengerState.value?.let {
            it.stop()
            roomsState.value?.stop()
            if (callState.value?.call?.value?.live != true) callSignals?.stop()
            if (it.unsent || roomsState.value?.unsent == true) MessageWorker.schedule(app)
        }
    }

    suspend fun checkMessages() {
        if (!messagesOn || visible) return
        if (messengerState.value == null) openMessages()
        val messenger = messengerState.value ?: return
        messenger.poll()
        roomsState.value?.poll()
        // The app may have been opened in the meantime.
        if (visible) {
            messenger.start()
            roomsState.value?.start()
        }
    }

    suspend fun uploadPhoto(source: android.net.Uri): Attachment = withContext(Dispatchers.IO) {
        val name = preparePhoto(app, source, photos, edge = 1_600, bytes = 600 * 1024)
        val file = File(photos, name)
        try {
            Attachment.send(relays, checkNotNull(signer()), file.readBytes(), "image/jpeg", name)
        } finally {
            file.delete()
        }
    }

    suspend fun sendPhoto(peer: String, source: android.net.Uri): String? = withContext(Dispatchers.IO) {
        try {
            messengerState.value?.send(peer, uploadPhoto(source).toMessage())
            null
        } catch (_: java.io.IOException) {
            "The photo couldn’t be sent. Check your connection and try again."
        } catch (_: SecurityException) {
            "The photo couldn’t be opened."
        }
    }

    private val receiptState = MutableStateFlow(ledger.receipts)
    val receipts: StateFlow<List<Receipt>> = receiptState

    init {
        // Drafts from before 1.1.2 were stored readable.
        for ((name, keys) in listOf("poll-draft" to listOf("question", "description", "options"), "post-draft" to listOf("title", "body"))) {
            val drafts = app.getSharedPreferences(name, 0)
            keys.forEach { key ->
                drafts.getString(key, null)?.takeIf { it.isNotEmpty() && !local.isSealed(it) }?.let { drafts.edit().putString(key, local.seal(it)).apply() }
            }
        }
        scope.launch {
            var knownSpaces: Set<String>? = null
            outbox.state.collect { jobs ->
                val spaces = jobs.filter { it.kind == "space" && it.state == JobState.Sent }.associateBy { it.recordId }
                // Whoever creates a space wants to write in it. Not before the relay has confirmed that the name was free.
                knownSpaces?.let { known -> spaces.keys - known }?.firstOrNull()?.let { id ->
                    app.getSharedPreferences("post-draft", 0).edit().putString("space", id)
                        .putString("space-name", spaces.getValue(id).input.text("displayName")).apply()
                }
                knownSpaces = spaces.keys
                // A refused vote takes its receipt back.
                receiptState.value = ledger.receipts
                watch.remember(jobs)
            }
        }
    }

    private fun readAccount(): AccountKey? = try {
        sealedKey.read()?.let(::AccountKey)
    } catch (_: Exception) {
        accountUnreadable = true
        null
    }

    fun signer(): RecordSigner? = accountState.value?.let(::RecordSigner)

    /** The account, created on first use. Never replaces an account that exists but cannot be read. */
    @Synchronized
    fun requireAccount(): AccountKey {
        accountState.value?.let { return it }
        if (accountUnreadable) throw GeneralSecurityException("Restore your account with its recovery phrase first")
        return AccountKey.generate().also {
            sealedKey.write(it.privateKey)
            vaultState.value = openVault(it.publicKey)
            accountState.value = it
        }
    }

    /** Switches to the account a recovery phrase stands for. Returns false when the phrase is not valid. */
    @Synchronized
    fun restoreAccount(phrase: String): Boolean {
        val bytes = phrases.decode(phrase)?.takeIf(AccountKey::isValid) ?: return false
        sealedKey.write(bytes)
        accountUnreadable = false
        preferences.edit().putBoolean("phrase-saved", true).apply()
        // Never let the name of one account end up on what another one publishes.
        val next = AccountKey(bytes)
        store(EchoProfile(), next.publicKey)
        messengerState.value?.stop()
        messengerTasks?.cancel()
        messengerState.value = null
        roomsState.value?.stop()
        roomsState.value = null
        callState.value?.close()
        callState.value = null
        callSignals?.stop()
        callSignals = null
        callTasks?.cancel()
        scope.launch(Dispatchers.Main) { callSound.follow(Call()) }
        callLogState.value = emptyList()
        callStore = null
        preferences.edit().remove("room-name").apply()
        preferences.edit().putBoolean("messages-on", false).apply()
        Notices.clearAll(app)
        // A draft for a private space of the old account must not be published by the new one.
        app.getSharedPreferences("post-draft", 0).edit().remove("space").remove("space-name").apply()
        vaultState.value = openVault(next.publicKey)
        accountState.value = next
        scope.launch { loadProfile() }
        return true
    }

    var phraseSaved: Boolean
        get() = preferences.getBoolean("phrase-saved", false)
        set(value) = preferences.edit().putBoolean("phrase-saved", value).apply()

    private suspend fun loadProfile() {
        val id = accountId ?: return
        val stored = ownProfile(id) ?: return
        if (accountId == id) store(EchoProfile(
            stored.text("customUsername").ifBlank { stored.text("displayName") }.takeIf { !it.startsWith("User ") }.orEmpty(),
            stored.text("bio"), stored["showRealName"] == true,
        ))
    }

    private suspend fun ownProfile(id: String): Map<String, Any?>? = try {
        verifiedProfile(relays.node("v5/users/$id"), id)
    } catch (_: java.io.IOException) {
        null
    }

    private fun store(profile: EchoProfile, account: String? = accountId) {
        profileFile.write(mapOf("account" to account, "displayName" to profile.displayName, "bio" to profile.bio, "showName" to profile.showName))
        profileState.value = profile
    }

    /** Name to put on new items, or empty for a pseudonym. */
    private fun publicName(): String = profileState.value.let { if (it.showName) it.displayName.trim() else "" }

    private fun submit(kind: String, input: Map<String, Any?>): Job {
        requireAccount()
        return outbox.add(kind, input).also { sendNow() }
    }

    /** Sends straight away while the app is open, and leaves a background job in case that does not finish. */
    fun sendNow() {
        OutboxWorker.schedule(app)
        scope.launch { outbox.run() }
    }

    fun retry(job: Job) {
        outbox.retry(job.id)
        sendNow()
    }

    fun publishPost(space: String, title: String, content: String, tags: List<String>, photoNames: List<String>): Job =
        submit("post", mapOf("communityId" to space, "title" to title, "content" to content, "tags" to tags,
            "photos" to photoNames, "publicName" to publicName(), "private" to vaultState.value.isPrivate(space)))

    fun publishPoll(
        space: String, question: String, description: String, options: List<String>, durationMillis: Long,
        multiple: Boolean, resultsFirst: Boolean,
    ): Job = submit("poll", mapOf("communityId" to space, "question" to question, "description" to description,
        "options" to options, "duration" to durationMillis, "multiple" to multiple, "resultsFirst" to resultsFirst,
        "publicName" to publicName(), "private" to vaultState.value.isPrivate(space)))

    fun comment(target: FeedEntry, content: String, parentId: String?): Job =
        submit("comment", mapOf("target" to target.id, "title" to target.title, "communityId" to target.communityId.orEmpty(),
            "content" to content, "parentId" to parentId, "publicName" to publicName(),
            "private" to (target.sealed || vaultState.value.isPrivate(target.communityId.orEmpty()))))

    fun editComment(id: String, content: String): Job = submit("edit", mapOf("target" to id, "content" to content))
    fun deleteComment(id: String): Job = submit("delete", mapOf("target" to id))

    fun react(id: String, targetType: String, value: String) {
        val next = if (reactionState.value[id] == value) "none" else value
        val store = app.getSharedPreferences("my-reactions", 0).edit()
        if (next == "none") store.remove(id) else store.putString(id, next)
        store.apply()
        reactionState.value = if (next == "none") reactionState.value - id else reactionState.value + (id to next)
        submit("react", mapOf("target" to id, "targetType" to targetType, "value" to next))
    }

    /** Returns the receipt, or null when this phone already voted in the poll. */
    fun vote(poll: FeedEntry, indexes: List<Int>): Receipt? {
        requireAccount()
        val choice = indexes.joinToString(", ") { poll.options[it] }
        val (_, receipt) = ledger.vote(
            checkNotNull(signer()), poll.id, poll.title, choice, indexes.map { poll.optionIds[it] }, deviceId,
            phrases.encode(randomBytes(16)), System.currentTimeMillis(),
        ) ?: return null
        receiptState.value = ledger.receipts
        submit("vote", mapOf("target" to poll.id, "title" to poll.title, "communityId" to poll.communityId.orEmpty(),
            "optionIndexes" to indexes.map(Int::toLong), "optionCount" to poll.options.size, "work" to (poll.voting == Voting.Work), "expiresAt" to poll.expiresAt))
        return receipt
    }

    fun createSpace(name: String, displayName: String, description: String, rules: List<String>, category: String): Job =
        submit("space", mapOf("name" to name, "displayName" to displayName, "description" to description,
            "rules" to rules, "category" to category))

    /** The key is stored before anything is sent: without it nobody could ever read the space. */
    suspend fun createPrivateSpace(displayName: String, description: String, rules: List<String>, category: String, password: String): Job =
        withContext(Dispatchers.Default) {
            requireAccount()
            // The address is public, so it says nothing about the space.
            val name = "private-" + randomBytes(8).hex()
            val id = "c-$name"
            val key = if (password.isBlank()) randomBytes(32) else SpaceCrypto.passwordKey(password, id)
            vaultState.value.add(PrivateSpace(id, key.base64(), displayName, description, rules, password.isNotBlank()))
            submit("space", mapOf("name" to name, "displayName" to displayName, "description" to description,
                "rules" to rules, "category" to category, "private" to true, "password" to password.isNotBlank()))
        }

    /** Returns what went wrong, or null. */
    suspend fun joinPrivateSpace(link: String, password: String): String? = withContext(Dispatchers.Default) {
        val id = SpaceCrypto.spaceFrom(link) ?: return@withContext "This isn’t a link to a space."
        val invited = SpaceCrypto.parseInvite(link)?.second
        if (invited == null && password.trim().length < SpaceCrypto.MIN_PASSWORD) {
            return@withContext "The password has at least ${SpaceCrypto.MIN_PASSWORD} characters."
        }
        try {
            requireAccount()
            val node = relays.node("v5/communities/$id") ?: return@withContext "The relay doesn’t have this space."
            if (node["isEncrypted"] != true) return@withContext "This space isn’t private. You can find it in the directory."
            val key = invited ?: SpaceCrypto.passwordKey(password, id)
            val space = SpaceCrypto.openSpace(node + ("id" to id), key, byPassword = invited == null)
                ?: return@withContext if (invited == null) "That password is wrong." else "This invite doesn’t open the space."
            // A second key for the same space would make everything written with the first one unreadable.
            vaultState.value.key(id)?.let { if (!it.contentEquals(key)) return@withContext "You’re already in this space with a different key. Leave it first if you want to use this one." }
            vaultState.value.add(space)
            null
        } catch (_: java.security.GeneralSecurityException) {
            "This phone can’t open your account or its space keys."
        } catch (_: java.io.IOException) {
            "Couldn’t reach the relay. Try again."
        }
    }

    fun leavePrivateSpace(id: String) {
        vaultState.value.remove(id)
        outbox.forget(id)
        watch.forget(id)
        app.getSharedPreferences("post-draft", 0).let { if (it.getString("space", "") == id) it.edit().remove("space").remove("space-name").apply() }
    }

    fun saveProfile(profile: EchoProfile) {
        val id = requireAccount().publicKey
        store(profile)
        val short = id.take(8)
        val name = profile.displayName.trim()
        scope.launch {
            // Keep what other devices of this account wrote, such as an avatar.
            val existing = ownProfile(id).orEmpty().filterValues { it is String || it is Number || it is Boolean }
            submit("profile", existing + buildMap {
                put("id", id)
                put("publicKey", id)
                put("username", existing.text("username").ifBlank { "user_$short" })
                put("displayName", name.ifEmpty { "User $short" })
                put("customUsername", name)
                put("bio", profile.bio.trim())
                put("showRealName", profile.showName)
                put("createdAt", existing.long("createdAt").takeIf { it > 0 } ?: System.currentTimeMillis())
                put("deviceId", existing.text("deviceId").ifBlank { deviceId })
                listOf("karma", "postCount", "commentCount").forEach { put(it, existing.long(it)) }
            })
        }
    }
}

/** Finishes sending when the app is closed or the phone was offline. */
class OutboxWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result =
        if (applicationContext.echo.outbox.run()) Result.success() else Result.retry()

    companion object {
        fun schedule(context: Context) {
            val request = OneTimeWorkRequestBuilder<OutboxWorker>()
                .setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED))
                .setInitialDelay(20, TimeUnit.SECONDS)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("outbox", ExistingWorkPolicy.REPLACE, request)
        }
    }
}
