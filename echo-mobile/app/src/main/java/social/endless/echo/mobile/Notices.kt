package social.endless.echo.mobile

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import social.endless.echo.mobile.core.Job
import social.endless.echo.mobile.core.JobState
import social.endless.echo.mobile.core.JsonFile
import social.endless.echo.mobile.core.NAMESPACE
import social.endless.echo.mobile.core.SignatureState
import social.endless.echo.mobile.core.asFields
import social.endless.echo.mobile.core.commentIndexSoul
import social.endless.echo.mobile.core.long
import social.endless.echo.mobile.core.text
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Android notifications. Echo has no push server, so the phone itself looks for news. */
internal object Notices {
    const val REPLIES = "replies"
    const val POLLS = "polls"
    const val MESSAGES = "messages"
    const val CALLS = "calls"

    /** Before Android 8 there are no channels, so each notification says itself how loud it is. */
    fun builder(context: Context, channel: String): Notification.Builder =
        if (Build.VERSION.SDK_INT >= 26) Notification.Builder(context, channel)
        else @Suppress("DEPRECATION") Notification.Builder(context).apply {
            if (channel == CALLS) setPriority(Notification.PRIORITY_LOW) else setDefaults(Notification.DEFAULT_ALL)
            if (channel == MESSAGES) setPriority(Notification.PRIORITY_HIGH)
        }

    fun createChannels(context: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        context.getSystemService(NotificationManager::class.java).createNotificationChannels(listOf(
            NotificationChannel(REPLIES, "Replies", NotificationManager.IMPORTANCE_DEFAULT),
            NotificationChannel(POLLS, "Poll results", NotificationManager.IMPORTANCE_DEFAULT),
            NotificationChannel(MESSAGES, "Messages", NotificationManager.IMPORTANCE_HIGH),
            NotificationChannel(CALLS, "Ongoing call", NotificationManager.IMPORTANCE_LOW),
        ))
    }

    fun allowed(context: Context): Boolean = Build.VERSION.SDK_INT < 33 ||
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    fun clearAll(context: Context) = context.getSystemService(NotificationManager::class.java).cancelAll()

    fun clearChat(context: Context, peer: String) =
        context.getSystemService(NotificationManager::class.java).cancel("chat:$peer", 1)

    /** [replyTo] adds a field to answer a private message from the notification itself. */
    fun show(context: Context, channel: String, key: String, title: String, text: String, link: Uri, replyTo: String? = null) {
        if (!allowed(context)) return
        val open = Intent(Intent.ACTION_VIEW, link, context, MainActivity::class.java)
        val notification = builder(context, channel)
            .setSmallIcon(R.drawable.ic_notice)
            .setContentTitle(title.take(120)).setContentText(text.take(300))
            .setStyle(Notification.BigTextStyle().bigText(text.take(600)))
            // Words of other people stay off the lock screen when the person hides sensitive content.
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setContentIntent(PendingIntent.getActivity(context, key.hashCode(), open,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            .setAutoCancel(true)
            .apply {
                if (replyTo == null) return@apply
                setCategory(Notification.CATEGORY_MESSAGE)
                val answer = Intent(context, ReplyReceiver::class.java).setData(link).putExtra("peer", replyTo).putExtra("account", context.echo.accountId)
                // The system writes the typed text into this intent, so it has to be mutable. It names its receiver explicitly.
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                val action = Notification.Action.Builder(null, "Reply", PendingIntent.getBroadcast(context, 0, answer, flags))
                    .addRemoteInput(RemoteInput.Builder("text").setLabel("Message").build())
                if (Build.VERSION.SDK_INT >= 31) action.setAuthenticationRequired(true)
                addAction(action.build())
            }.build()
        context.getSystemService(NotificationManager::class.java).notify(key, 1, notification)
    }
}

/** Remembers the threads and polls this person took part in, and looks for news in them. */
internal class ReplyWatch(private val app: Application, private val services: EchoServices, private val file: JsonFile) {
    private data class Thread(val id: String, val title: String, val space: String, val checkedAt: Long, val endsAt: Long, val account: String)

    private val threads = LinkedHashMap<String, Thread>()
    private val preferences = app.getSharedPreferences("echo-mobile-settings", Context.MODE_PRIVATE)

    init {
        (file.read()?.get("threads") as? List<*>).orEmpty().forEach { row ->
            val fields = row.asFields() ?: return@forEach
            threads[fields.text("id")] = Thread(fields.text("id"), fields.text("title"), fields.text("space"),
                fields.long("checkedAt"), fields.long("endsAt"), fields.text("account"))
        }
    }

    var enabled: Boolean
        get() = preferences.getBoolean("reply-notices", false)
        set(value) {
            preferences.edit().putBoolean("reply-notices", value).apply()
            schedule()
        }

    fun schedule() {
        val work = WorkManager.getInstance(app)
        if (!enabled) {
            work.cancelUniqueWork("watch")
            return
        }
        work.enqueueUniquePeriodicWork("watch", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<WatchWorker>(30, TimeUnit.MINUTES)
                .setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED, requiresBatteryNotLow = true)).build())
    }

    @Synchronized
    fun remember(jobs: List<Job>) {
        var changed = false
        jobs.filter { it.state == JobState.Sent }.forEach { job ->
            val (id, title) = when (job.kind) {
                "post" -> job.recordId to job.input.text("title")
                "poll" -> job.recordId to job.input.text("question")
                "comment", "vote" -> job.target to job.input.text("title")
                else -> return@forEach
            }
            val endsAt = when (job.kind) {
                "poll" -> job.recordAt + job.input.long("duration")
                "vote" -> job.input.long("expiresAt")
                else -> 0
            }
            val known = threads[id]
            if (known != null && (known.endsAt > 0 || endsAt == 0L)) return@forEach
            threads[id] = Thread(id, title, job.input.text("communityId"), known?.checkedAt ?: maxOf(job.createdAt, job.recordAt), endsAt, job.account)
            changed = true
        }
        if (changed) save()
    }

    /** Forgets the threads of a private space this person left. */
    @Synchronized
    fun forget(space: String) {
        if (threads.values.removeAll { it.space == space }) save()
    }

    private fun save() {
        while (threads.size > 60) threads.remove(threads.keys.first())
        file.write(mapOf("threads" to threads.values.map {
            mapOf("id" to it.id, "title" to it.title, "space" to it.space, "checkedAt" to it.checkedAt, "endsAt" to it.endsAt, "account" to it.account)
        }))
    }

    private fun link(thread: Thread): Uri = echoUri(if (thread.id.startsWith("poll-")) "poll" else "post", thread.id).buildUpon()
        .appendQueryParameter("space", thread.space).build()

    /** Returns false when a relay could not be reached. */
    suspend fun check(): Boolean {
        val now = System.currentTimeMillis()
        val me = services.accountId ?: return true
        val due = synchronized(this) { threads.values.filter { it.account.isEmpty() || it.account == me }.takeLast(25) }
        var reached = true
        due.forEach { thread ->
            try {
                val rows = services.relays.nodes(commentIndexSoul(thread.id) + "/").body["results"] as? List<*>
                // A time far ahead would silence every later reply, so such entries do not count.
                val fresh = rows.orEmpty().mapNotNull { it.asFields()?.get("data").asFields() }
                    .filter { it.long("createdAt") in thread.checkedAt + 1..now + 120_000 }.sortedBy { it.long("createdAt") }
                val locked = services.vault.value.isPrivate(thread.space) && preferences.getBoolean("app-lock", false)
                val hidden = preferences.getStringSet("hidden-people", emptySet()).orEmpty()
                for (entry in fresh.takeLast(5)) {
                    val comment = services.relays.node("$NAMESPACE/comments/" + entry.text("commentId"))
                        ?.takeIf { it.text("id") == entry.text("commentId") }?.let { readComment(it, thread.id, thread.space, services.vault.value::key) } ?: continue
                    // In a private space only what its members encrypted counts.
                    if (services.vault.value.isPrivate(thread.space) && !comment.sealed) continue
                    if (comment.authorId == me || comment.authorId in hidden || comment.deleted ||
                        comment.signature != SignatureState.Verified || comment.createdAt <= thread.checkedAt) continue
                    Notices.show(app, Notices.REPLIES, "reply:" + comment.id, if (locked) "New reply" else "New reply: " + thread.title,
                        if (locked) "Open Echo to read it." else comment.content, link(thread))
                }
                val ended = thread.endsAt in 1..now
                if (ended) Notices.show(app, Notices.POLLS, "ended:" + thread.id, "Poll ended", if (locked) "Open Echo to see the result." else thread.title, link(thread))
                val latest = fresh.maxOfOrNull { it.long("createdAt") }?.coerceAtMost(now) ?: thread.checkedAt
                if (latest != thread.checkedAt || ended) synchronized(this) {
                    threads[thread.id] = thread.copy(checkedAt = latest, endsAt = if (ended) 0 else thread.endsAt)
                    save()
                }
            } catch (_: IOException) {
                reached = false
            }
        }
        return reached
    }
}

class WatchWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        applicationContext.echo.checkMessages()
        return if (applicationContext.echo.watch.check() || runAttemptCount >= 2) Result.success() else Result.retry()
    }
}

/** Sends what was typed into a message notification. */
class ReplyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence("text")?.toString().orEmpty()
        val peer = intent.getStringExtra("peer") ?: return
        val services = context.echo
        // The notification may be older than a switch to another account.
        if (!services.messagesOn || intent.getStringExtra("account") != services.accountId) return Notices.clearChat(context, peer)
        val pending = goAsync()
        services.scope.launch {
            try {
                services.openMessages()
                services.messenger.value?.run {
                    send(peer, text)
                    markRead(peer)
                }
                Notices.clearChat(context, peer)
                MessageWorker.schedule(context)
            } finally {
                pending.finish()
            }
        }
    }
}

/** Delivers messages that were written just before the app was closed. */
class MessageWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val services = applicationContext.echo
        services.checkMessages()
        return if ((services.messenger.value?.unsent == true || services.rooms.value?.unsent == true) && runAttemptCount < 8) Result.retry() else Result.success()
    }

    companion object {
        fun schedule(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork("messages", ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<MessageWorker>().setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED)).build())
        }
    }
}
