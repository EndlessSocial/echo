package social.endless.echo.mobile.core

import social.endless.echo.mobile.generatePseudonym
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException

internal enum class JobState { Waiting, Sending, Sent, Failed }

/** One thing the person did that relays still have to hear about. */
internal data class Job(
    val id: String,
    /** post, poll, comment, edit, delete, react, vote, space or profile. */
    val kind: String,
    val input: Map<String, Any?>,
    val createdAt: Long,
    val state: JobState = JobState.Waiting,
    val attempts: Int = 0,
    val nextAt: Long = 0,
    val error: String = "",
    /** Id and time the signed record carries. Kept so that a retry repeats the same record. */
    val recordId: String = "",
    val recordAt: Long = 0,
    /** Account that did this. Switching accounts must never sign one person's words as another. */
    val account: String = "",
) {
    val target get() = input.text("target")
}

/**
 * Sends signed records, and keeps them until a relay really holds them. Everything is written to
 * disk before the first attempt, so closing the app, losing signal or a restart never loses work.
 */
internal class Outbox(
    private val relays: Relays,
    private val ledger: Ledger,
    private val file: JsonFile,
    private val photos: File,
    private val deviceId: String,
    private val signer: () -> RecordSigner?,
    private val clock: () -> Long = System::currentTimeMillis,
    /** The key of a private space this account belongs to. */
    private val spaceKey: (String) -> ByteArray? = { null },
) {
    private val running = Mutex()
    private val jobs = MutableStateFlow(load())
    val state: StateFlow<List<Job>> = jobs

    private fun load(): List<Job> = (file.read()?.get("jobs") as? List<*>).orEmpty().mapNotNull { row ->
        val fields = row.asFields() ?: return@mapNotNull null
        val stored = JobState.entries.firstOrNull { it.name == fields.text("state") } ?: JobState.Waiting
        Job(
            fields.text("id"), fields.text("kind"), fields.obj("input").orEmpty(), fields.long("createdAt"),
            if (stored == JobState.Sending) JobState.Waiting else stored,
            fields.long("attempts").toInt(), fields.long("nextAt"), fields.text("error"),
            fields.text("recordId"), fields.long("recordAt"), fields.text("account"),
        )
    }

    private fun update(change: (List<Job>) -> List<Job>) = synchronized(this) {
        val next = change(jobs.value)
        file.write(mapOf("jobs" to next.map { job ->
            mapOf("id" to job.id, "kind" to job.kind, "input" to job.input, "createdAt" to job.createdAt,
                "state" to job.state.name, "attempts" to job.attempts, "nextAt" to job.nextAt, "error" to job.error,
                "recordId" to job.recordId, "recordAt" to job.recordAt, "account" to job.account)
        }))
        jobs.value = next
    }

    private fun replace(job: Job) = update { list -> list.map { if (it.id == job.id) job else it } }

    fun add(kind: String, input: Map<String, Any?>): Job {
        val now = clock()
        val account = checkNotNull(signer()) { "No account" }.accountId
        val job = Job("job-$now-" + randomId(), kind, input, now, account = account)
        update { list ->
            // Only the latest like, profile or comment text matters, so replace one that has not left yet.
            val replaced = when (kind) {
                "react", "edit" -> list.filterNot { it.kind == kind && it.target == job.target && it.account == account && it.state != JobState.Sending }
                "profile" -> list.filterNot { it.kind == kind && it.account == account && it.state != JobState.Sending }
                else -> list
            }
            replaced.filterNot { it.state == JobState.Sent && now - it.createdAt > KEEP_SENT_MILLIS } + job
        }
        return job
    }

    fun retry(id: String) = update { list ->
        list.map { if (it.id == id && it.state != JobState.Sending) it.copy(state = JobState.Waiting, attempts = 0, nextAt = 0, error = "") else it }
    }

    fun discard(id: String) {
        val job = jobs.value.firstOrNull { it.id == id && it.state != JobState.Sending } ?: return
        update { list -> list.filterNot { it.id == id } }
        if (job.state != JobState.Sent) {
            if (job.kind == "vote") ledger.release(job.target)
            photoNames(job).forEach { File(photos, it).delete() }
        }
    }

    /** Drops what was written in a private space this person left. Votes hold no text and still get sent. */
    fun forget(space: String) {
        val gone = jobs.value.filter { it.input.text("communityId") == space && it.kind != "vote" && it.state != JobState.Sending }
        gone.flatMap(::photoNames).forEach { File(photos, it).delete() }
        val ids = gone.mapTo(HashSet(), Job::id)
        if (ids.isNotEmpty()) update { list -> list.filterNot { it.id in ids } }
    }

    /** True while something still has to be sent. */
    val unfinished: Boolean get() {
        val account = signer()?.accountId
        return jobs.value.any { it.account == account && (it.state == JobState.Waiting || it.state == JobState.Sending) }
    }

    /** Sends what is due. Returns true when nothing is left waiting. */
    suspend fun run(): Boolean = running.withLock {
        val key = signer() ?: return@withLock !unfinished
        while (true) {
            val now = clock()
            val job = jobs.value.firstOrNull { it.state == JobState.Waiting && it.account == key.accountId && it.nextAt <= now } ?: break
            var current = job.copy(state = JobState.Sending)
            replace(current)
            val result = try {
                send(key, current) { changed -> current = changed; replace(changed) }
                photoNames(current).forEach { File(photos, it).delete() }
                current.copy(state = JobState.Sent, error = "", attempts = current.attempts + 1)
            } catch (cancelled: CancellationException) {
                replace(current.copy(state = JobState.Waiting))
                throw cancelled
            } catch (refused: RefusedException) {
                if (current.kind == "vote") ledger.release(current.target)
                current.copy(state = JobState.Failed, error = refused.message.orEmpty(), attempts = current.attempts + 1)
            } catch (problem: Exception) {
                val attempts = current.attempts + 1
                val wait = if (problem is BusyException) 30_000L else minOf(30 * 60_000L, 15_000L shl (attempts - 1).coerceAtMost(7))
                current.copy(
                    state = if (attempts >= MAX_ATTEMPTS) JobState.Failed else JobState.Waiting,
                    attempts = attempts, nextAt = clock() + wait,
                    error = if (problem is BusyException) "The relay is busy. Echo will try again shortly."
                    else if (problem is IOException) "Couldn’t reach the relay." else "Something went wrong while sending.",
                )
            }
            replace(result)
        }
        !unfinished
    }

    private suspend fun <T> compute(block: () -> T): T = runInterruptible(Dispatchers.Default, block)

    private suspend fun send(key: RecordSigner, job: Job, save: (Job) -> Unit) {
        val input = job.input
        when (job.kind) {
            "post", "poll", "comment", "space" -> {
                var current = job
                val fresh = clock() - job.recordAt < STAMP_LIFETIME_MILLIS
                // An earlier attempt may have arrived without this phone hearing about it.
                val space = input.text("communityId")
                if (job.kind != "space" && spaceKey(space) == null) {
                    val node = relays.node("$NAMESPACE/communities/$space")
                    if (input["private"] == true || node?.get("isEncrypted") == true) {
                        throw RefusedException("This space is private and its key isn’t on this phone. Nothing was sent.")
                    }
                    // Whether it is private is unknown then, and guessing wrong would publish a secret.
                    if (node == null) throw IOException("The relay does not have this space")
                }
                if (job.recordId.isNotEmpty() && relays.holds(compute { record(key, job) }.expected, attempts = 1)) return finish(key, job)
                if (job.recordId.isEmpty() || !fresh) {
                    val now = clock()
                    val id = when (job.kind) {
                        "comment" -> "comment_${now}_" + randomId()
                        "space" -> "c-" + input.text("name")
                        else -> "${job.kind}-$now-" + randomId()
                    }
                    current = job.copy(recordId = id, recordAt = now)
                    save(current)
                }
                if (job.kind == "space") {
                    val owner = relays.node("$NAMESPACE/communities/${current.recordId}")
                    if (owner != null && owner.text("creatorPubkey") != key.accountId) throw RefusedException("A space with this name already exists.")
                }
                val record = compute { record(key, current) }
                if (job.kind == "post" && spaceKey(space) == null) relays.put(photoGraphs(current))
                relays.put(record.puts)
                if (!relays.holds(record.expected)) throw IOException("The relay did not store this yet")
                finish(key, current)
            }
            "edit", "delete" -> {
                val node = relays.node("$NAMESPACE/comments/${job.target}") ?: throw RefusedException("This comment no longer exists.")
                val sealed = node["isEncrypted"] == true
                if (sealed && job.kind == "edit") throw RefusedException("Replies in private spaces can’t be edited, only deleted.")
                val stored = if (!sealed) node else spaceKey(node.text("communityId"))?.let { SpaceCrypto.openComment(node, it) }
                    ?: throw RefusedException("The key for this space is gone.")
                // Everything signed again below comes from the relay, so it has to be this person's own words.
                if (stored.text("id") != job.target || stored.text("authorPubkey") != key.accountId ||
                    commentSignature(stored) != SignatureState.Verified) throw RefusedException("Only its author can change this comment.")
                val original = CommentFields(
                    job.target, stored.text("postId"), stored.text("communityId"), stored.text("authorId"),
                    // What replaces an encrypted reply is readable for everybody.
                    if (sealed) "encrypted" else stored.text("authorName"), stored["authorShowRealName"] == true, stored.text("content"),
                    stored.text("parentId").ifEmpty { null }, stored.long("createdAt"), stored["powNonce"] as? Long,
                )
                val at = maxOf(clock(), stored.long("editedAt") + 1)
                val record = if (job.kind == "edit") key.editedComment(original, input.text("content"), at) else key.deletedComment(original, at)
                relays.put(record.puts.take(1))
                if (!relays.holds(record.expected)) throw IOException("The relay did not store this yet")
            }
            "react" -> {
                val action = key.engagement("reaction", input.text("targetType"), job.target, input.text("value"), clock())
                accept(relays.post("/api/content-vote", mapOf("action" to action)))
            }
            "vote" -> vote(key, job, save)
            "profile" -> {
                val record = key.profile(profileFields(input))
                relays.put(record.puts)
                if (!relays.holds(record.expected)) throw IOException("The relay did not store this yet")
            }
            else -> throw RefusedException("Unknown action")
        }
    }

    private fun accept(reply: RelayReply) {
        if (reply.ok) return
        // Too many requests and a clock that is briefly off both pass with time.
        if (reply.status == 429) throw BusyException()
        if (reply.status == 409 || reply.status >= 500) throw IOException(reply.error)
        throw RefusedException(reply.error)
    }

    private fun record(key: RecordSigner, job: Job): SignedRecord {
        val input = job.input
        val id = job.recordId
        val space = input.text("communityId")
        val publicName = input.text("publicName")
        val named = publicName.isNotEmpty()
        val secret = if (job.kind == "space") null else spaceKey(space)
        if (secret == null && input["private"] == true && job.kind != "space") throw RefusedException("The key for this space is gone. Nothing was sent.")
        if (secret != null && job.kind == "post" && photoNames(job).isNotEmpty()) {
            throw RefusedException("Photos can’t be encrypted yet, so they can’t be posted in a private space.")
        }
        val record = when (job.kind) {
            "post" -> key.post(
                id, space, input.text("title"), input.text("content"), publicName.ifEmpty { generatePseudonym(id, key.accountId) }, named,
                photoNames(job).indices.map { photoId(job, it) },
                photoNames(job).firstOrNull()?.let { dataUrl(File(photos, it)) }, job.recordAt,
                if (secret != null) emptyList() else (input["tags"] as? List<*>).orEmpty().filterIsInstance<String>(),
            )
            "poll" -> key.poll(id, draft(job), publicName.ifEmpty { generatePseudonym(id, key.accountId) }, named, job.recordAt)
            "comment" -> key.comment(
                id, job.target, space, input.text("content"), input.text("parentId").ifEmpty { null },
                // Inside one thread a person keeps one pseudonym, so it is derived from the thread.
                publicName.ifEmpty { generatePseudonym(job.target, key.accountId) }, named, job.recordAt,
            )
            else -> if (input["private"] == true) key.privateSpace(
                input.text("name"), input.text("displayName"), input.text("description"),
                (input["rules"] as? List<*>).orEmpty().filterIsInstance<String>(), input.text("category").ifEmpty { null },
                checkNotNull(spaceKey("c-" + input.text("name"))) { "No space key" }, input["password"] == true, job.recordAt,
            ) else key.space(
                input.text("name"), input.text("displayName"), input.text("description"),
                (input["rules"] as? List<*>).orEmpty().filterIsInstance<String>(), input.text("category").ifEmpty { null }, job.recordAt,
            )
        }
        if (secret == null) return record
        return when (job.kind) {
            "post" -> SpaceCrypto.sealPost(record, secret)
            "poll" -> SpaceCrypto.sealPoll(record, draft(job), record.fields["authorName"] as String, secret)
            else -> SpaceCrypto.sealComment(record, secret)
        }
    }

    private fun draft(job: Job) = job.input.let { input ->
        PollDraft(
            input.text("communityId"), input.text("question"), input.text("description"),
            (input["options"] as? List<*>).orEmpty().filterIsInstance<String>(),
            input.long("duration"), input["multiple"] == true, input["resultsFirst"] == true,
        )
    }

    /** Small follow-ups that make the new item show up correctly. The item itself is already stored. */
    private suspend fun finish(key: RecordSigner, job: Job) {
        when (job.kind) {
            "poll" -> {
                // The relay learns the voting rules from the stored poll, which its database gets a moment later.
                for (wait in listOf(0L, 1_500L, 5_000L)) {
                    delay(wait)
                    val request = compute { key.seal(linkedMapOf("type" to "poll-policy", "pollId" to job.recordId, "requireLogin" to false), 18, clock()) }
                    try {
                        if (relays.post("/api/poll-policy", request).ok) break
                    } catch (_: IOException) {
                        // Votes still count without it.
                    }
                }
            }
            "comment" -> if (!job.target.startsWith("poll-")) try {
                val rows = relays.nodes(commentIndexSoul(job.target) + "/").body["results"] as? List<*> ?: return
                val count = mapOf("commentCount" to rows.size.toLong())
                relays.put(listOf(
                    mapOf("$NAMESPACE/posts/${job.target}" to count),
                    mapOf("$NAMESPACE/communities/${job.input.text("communityId")}/posts/${job.target}" to count),
                ))
            } catch (_: IOException) {
                // Only the number on the card is behind.
            }
        }
    }

    private suspend fun vote(key: RecordSigner, job: Job, save: (Job) -> Unit) {
        val pollId = job.target
        val receipt = ledger.receipt(pollId) ?: throw RefusedException("The receipt for this vote is missing.")
        val space = job.input.text("communityId")
        val root = "$NAMESPACE/polls/$pollId"
        val poll = relays.node(root) ?: throw IOException("The poll is not available")
        val expiresAt = poll.long("expiresAt")
        if (expiresAt in 1..clock()) throw RefusedException("This poll ended before the vote could be sent.")
        val base = linkedMapOf<String, Any?>("pollId" to pollId, "deviceId" to deviceId, "requireLogin" to false)
        val authorize = relays.post("/api/vote-authorize", compute { key.seal(linkedMapOf<String, Any?>("type" to "vote-authorize") + base, 18, clock()) })
        val reason = authorize.error
        if (authorize.status == 401 || authorize.status == 403) throw RefusedException(reason)
        val counted = reason.contains("already", ignoreCase = true)
        // An earlier attempt holds the reservation, so "already" then means this same vote.
        if (counted && job.recordId.isEmpty()) throw RefusedException("The relay already counted a vote from you in this poll.")
        val token = authorize.body.text("reservationToken").ifEmpty { job.recordId }
        // 409: the relay has no rules for this poll. The vote then rests on its signature alone, as on the web.
        if (token.isEmpty() && authorize.status != 409) throw IOException(reason)
        if (token.isNotEmpty() && token != job.recordId) save(job.copy(recordId = token))

        val indexes = (job.input["optionIndexes"] as? List<*>).orEmpty().filterIsInstance<Long>()
        val account = key.accountId
        val entries = (0 until maxOf(job.input.long("optionCount"), (indexes.maxOrNull() ?: 0) + 1))
            .associateWith { relays.node("$root/options/$it/voters")?.get(account) == true }
        if (entries.any { (index, voted) -> voted && index !in indexes }) {
            throw RefusedException("You already voted for something else in this poll.")
        }
        if (!counted && token.isNotEmpty()) {
            val confirm = relays.post("/api/vote-confirm", compute {
                key.seal(linkedMapOf<String, Any?>("type" to "vote-confirm") + base + ("reservationToken" to token), 18, clock())
            })
            if (confirm.status == 401 || confirm.status == 403) throw RefusedException(confirm.error)
            if (!confirm.ok && !confirm.error.contains("already", ignoreCase = true)) {
                // The reservation is gone, so the next attempt has to ask for a new one.
                save(job.copy(recordId = ""))
                throw IOException(confirm.error)
            }
        }
        val missing = indexes.filterNot { entries[it] == true }
        if (missing.isNotEmpty()) {
            val copies = listOf(root) + if (space.isEmpty()) emptyList() else listOf("$NAMESPACE/communities/$space/polls/$pollId")
            val totals = missing.associateWith { (relays.node("$root/options/$it") ?: emptyMap()).long("votes") + 1 }
            // Everybody writes only their own voter entry, so votes sent at the same time do not clash.
            relays.put(copies.flatMap { copy ->
                missing.map { index ->
                    val option = "$copy/options/$index"
                    mapOf(option to mapOf("voters" to Link("$option/voters")), "$option/voters" to mapOf(account to true))
                }
            })
            if (!relays.holds(missing.associate { "$root/options/$it/voters" to mapOf(account to true) })) {
                throw IOException("The relay did not store this yet")
            }
            val total = poll.long("totalVotes") + missing.size
            relays.put(copies.map { copy ->
                LinkedHashMap<String, Map<String, Any>>().apply {
                    put(copy, mapOf("totalVotes" to total))
                    totals.forEach { (index, votes) -> put("$copy/options/$index", mapOf("votes" to votes)) }
                }
            })
        }
        val event = compute {
            val choice = if (poll["isEncrypted"] == true) SpaceCrypto.POLL_OPTION else receipt.choice
            key.voteEvent(pollId, choice, receipt.optionIds.singleOrNull(), deviceId, job.input["work"] == true, clock())
        }
        // Other peers use this to audit the count. The vote itself is stored by now.
        try {
            relays.broadcast(key, "new-event", event)
        } catch (_: IOException) {
        }
    }

    private fun photoNames(job: Job): List<String> = (job.input["photos"] as? List<*>).orEmpty().filterIsInstance<String>()

    private fun photoId(job: Job, index: Int): String = "img-${job.recordAt + index}-" + sha256Hex(job.id + index).take(9)

    private fun photoGraphs(job: Job): List<Graph> = photoNames(job).mapIndexed { index, name ->
        val id = photoId(job, index)
        val photo = File(photos, name)
        mapOf("images/$id" to mapOf("id" to id, "thumbnail" to dataUrl(photo), "size" to photo.length(), "uploadedAt" to job.recordAt, "hasFull" to false))
    }

    private fun dataUrl(file: File): String = "data:image/jpeg;base64," + java.util.Base64.getEncoder().encodeToString(file.readBytes())

    private fun profileFields(input: Map<String, Any?>): Map<String, Any> =
        input.filterValues { it != null && it !== Js.Undefined }.mapValues { it.value!! }

    private companion object {
        const val MAX_ATTEMPTS = 12
        const val KEEP_SENT_MILLIS = 7 * 86_400_000L
        /** Relays accept a proof-of-work stamp for six hours. Sign again a little earlier. */
        const val STAMP_LIFETIME_MILLIS = 5 * 3_600_000L
    }
}
