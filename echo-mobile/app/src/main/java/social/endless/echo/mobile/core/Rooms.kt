package social.endless.echo.mobile.core

import java.security.GeneralSecurityException
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Encrypted group rooms, a port of src/services/groupSecurity.ts. The device that created a room
 * decides who is in it: every change of members is a new signed epoch with a new key. Members sign
 * and send messages without that device.
 */

internal typealias Fields = Map<String, Any?>

private val uuidPattern = Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
private val hashPattern = Regex("[0-9a-f]{64}")
private const val MAX_RECORD = 524_288
private const val MAX_MEMBERS = 64
private const val MAX_KEYS = 8
private const val REPLAY = 128L

private fun require(condition: Boolean, problem: String) { if (!condition) throw RejectedMessage(problem) }
private fun exact(fields: Fields?, vararg keys: String): Fields =
    fields?.takeIf { it.keys == keys.toSet() } ?: throw RejectedMessage("Unsupported room fields")
private fun Any?.positive(): Long = (this as? Long)?.takeIf { it > 0 } ?: throw RejectedMessage("Invalid number")
private fun Fields.list(key: String): List<Fields> = (this[key] as? List<*>)?.map { it.asFields() ?: throw RejectedMessage("Malformed room") }
    ?: throw RejectedMessage("Malformed room")

internal fun parseRecord(text: String): Fields {
    require(text.length <= MAX_RECORD, "Room record is too large")
    return try {
        Js.parseObject(text)
    } catch (_: Js.ParseException) {
        throw RejectedMessage("Malformed room record")
    }
}

internal fun memberOf(binding: Fields): String = binding.text("accountId") + ":" + binding.text("deviceId")
private fun sameBinding(a: Fields, b: Fields) = Bundle.bindingText(a) == Bundle.bindingText(b) && a["signature"] == b["signature"]

private fun checkBinding(b: Fields) {
    require(b["version"] == 1L && b["capabilities"] == "dm-auth-v1" && isAccountId(b.text("accountId")) && uuidPattern.matches(b.text("deviceId")), "Invalid member")
    b["generation"].positive()
    P256.public(b.text("ik"))
    P256.public(b.text("ikSignPub"))
    require(verifyText(Bundle.bindingText(b), b.text("signature"), b.text("accountId")), "The account did not authorize this device")
}

private fun gcm(mode: Int, key: ByteArray, iv: ByteArray, data: ByteArray, context: String): ByteArray = try {
    Cipher.getInstance("AES/GCM/NoPadding").run {
        init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        updateAAD(context.toByteArray())
        doFinal(data)
    }
} catch (_: javax.crypto.AEADBadTagException) {
    throw RejectedMessage("The room data was changed on its way")
}

private fun lock(key: ByteArray, text: String, context: String): Fields {
    val iv = randomBytes(12)
    return linkedMapOf("iv" to iv.base64(), "ciphertext" to gcm(Cipher.ENCRYPT_MODE, key, iv, text.toByteArray(), context).base64())
}

private fun unlock(key: ByteArray, value: Fields, context: String): String {
    val iv = canonicalBase64(value.text("iv"))
    val body = canonicalBase64(value.text("ciphertext"))
    require(iv.size == 12 && body.size >= 16, "Invalid encryption")
    return String(gcm(Cipher.DECRYPT_MODE, key, iv, body, context))
}

/** Encrypts something that only one device can open. */
internal fun sealTo(binding: Fields, text: String, context: String): Fields {
    val once = P256.generate()
    return linkedMapOf<String, Any?>("ephemeral" to once.public) +
        lock(hkdf(P256.agree(once.private, binding.text("ik")), null, context, 32), text, context)
}

internal fun openSeal(own: OwnIdentity, seal: Fields, context: String): String {
    exact(seal, "ephemeral", "iv", "ciphertext")
    return unlock(hkdf(P256.agree(own.identityPrivate, seal.text("ephemeral")), null, context, 32), seal, context)
}

internal fun joinContext(room: String, id: String) = Js.stringify(listOf("interpoll/group/join", 1, room, id))
internal fun proposalContext(room: String, id: String) = Js.stringify(listOf("interpoll/group/proposal", 1, room, id))
internal fun isRoomId(room: String): Boolean = room.split(':').let {
    it.size == 4 && it[0] == "g1" && hashPattern.matches(it[1]) && uuidPattern.matches(it[2]) && uuidPattern.matches(it[3])
}

private fun epochText(e: Fields): String = Js.stringify(listOf("interpoll/group/epoch", 1, e["roomId"],
    Bundle.bindingText(e.obj("owner").orEmpty()), e.obj("owner").orEmpty()["signature"], e["membershipEpoch"], e["keyEpoch"], e["previous"],
    e.list("members").map { listOf(Bundle.bindingText(it), it["signature"]) }, e.obj("metadata").orEmpty()["iv"], e.obj("metadata").orEmpty()["ciphertext"],
    e["createdAt"], e["keyCommitment"],
    e.list("distributions").map { d -> d.obj("seal").orEmpty().let { listOf(d["member"], it["ephemeral"], it["iv"], it["ciphertext"]) } }))

internal fun epochHash(e: Fields): String = sha256Hex(epochText(e))
private fun metadataContext(e: Fields) = Js.stringify(listOf("interpoll/group/metadata", 1, e["roomId"], e["membershipEpoch"], e["keyEpoch"]))
private fun keyContext(e: Fields, member: Fields) = Js.stringify(listOf("interpoll/group/key", 1, e["roomId"], e["membershipEpoch"], e["keyEpoch"],
    memberOf(member), sha256Hex(Bundle.bindingText(member))))
private fun headerText(h: Fields) = Js.stringify(listOf("interpoll/group/message", 1, h["roomId"], h["membershipEpoch"], h["keyEpoch"], h["epochHash"],
    h["messageId"], h["senderAccount"], h["senderDevice"], h["sequence"], h["timestamp"]))
private fun authorshipText(e: Fields) = Js.stringify(listOf("interpoll/group/authorship", 1, headerText(e.obj("header").orEmpty()), e["iv"], e["ciphertext"]))
private fun receiptText(e: Fields) = Js.stringify(listOf("interpoll/group/accepted", 1, sha256Hex(authorshipText(e)), e["signature"], e["publication"]))

/** Checks that the device named in the room's own id signed these members. */
internal fun verifyEpoch(e: Fields, room: String) {
    require(isRoomId(room), "This room uses an old format")
    exact(e, "version", "roomId", "owner", "membershipEpoch", "keyEpoch", "previous", "members", "metadata", "createdAt", "keyCommitment", "distributions", "signature")
    val number = e["membershipEpoch"].positive()
    val members = e.list("members")
    val previous = e["previous"]
    require(e["version"] == 1L && e["roomId"] == room && e["keyEpoch"] == number && members.size <= MAX_MEMBERS &&
        hashPattern.matches(e.text("keyCommitment")) && (if (number == 1L) previous == null else hashPattern.matches(previous as? String ?: "")), "Malformed room")
    e["createdAt"].positive()
    exact(e.obj("metadata"), "iv", "ciphertext")
    val owner = e.obj("owner") ?: throw RejectedMessage("Malformed room")
    checkBinding(owner)
    require("g1:" + memberOf(owner) == room.substringBeforeLast(':'), "Somebody else’s room")
    val distributions = e.list("distributions")
    require(distributions.size == members.size, "Malformed room")
    var last = ""
    members.forEachIndexed { index, member ->
        checkBinding(member)
        val id = memberOf(member)
        require(id > last && distributions[index]["member"] == id, "Malformed member list")
        last = id
        exact(distributions[index], "member", "seal")
        exact(distributions[index].obj("seal"), "ephemeral", "iv", "ciphertext")
    }
    require(members.isEmpty() || members.any { sameBinding(it, owner) }, "Malformed room")
    require(P256.verify(owner.text("ikSignPub"), epochText(e).toByteArray(), e.text("signature")), "The room owner did not sign this")
}

internal data class RoomRow(
    val id: String, val sender: String, val senderName: String, val text: String, val at: Long, val sequence: Long,
    /** Reply, reaction, edit, poll and so on. Null for plain text. */
    val extra: Fields? = null, val sent: Boolean = true,
) {
    fun toFields(): Fields = mapOf("id" to id, "sender" to sender, "senderName" to senderName, "text" to text, "at" to at, "sequence" to sequence, "extra" to extra, "sent" to sent)

    companion object {
        fun from(f: Fields) = RoomRow(f.text("id"), f.text("sender"), f.text("senderName"), f.text("text"), f.long("at"), f.long("sequence"), f.obj("extra"), f["sent"] == true)
    }
}

/** Everything this phone knows about a room. Immutable, so that a refused message changes nothing. */
internal data class RoomState(
    val epoch: Fields, val name: String, val description: String, val key: String?, val counter: Long = 0,
    val received: Map<String, String> = emptyMap(), val highWater: Long = 0, val senders: Map<String, Map<String, String>> = emptyMap(),
    val outbox: List<Fields> = emptyList(), val rows: List<RoomRow> = emptyList(),
    /** The member list before this one with its key, for messages that were on their way when it changed. */
    val previous: Fields? = null,
) {
    val id get() = epoch.text("roomId")
    val members get() = epoch.list("members")
    val owner get() = epoch.obj("owner").orEmpty()

    fun toFields(): Fields = mapOf("epoch" to epoch, "name" to name, "description" to description, "key" to key, "counter" to counter, "received" to received,
        "highWater" to highWater, "senders" to senders, "outbox" to outbox, "previous" to previous, "rows" to rows.takeLast(3_000).map(RoomRow::toFields))

    companion object {
        @Suppress("UNCHECKED_CAST")
        fun from(f: Fields) = RoomState(f.obj("epoch").orEmpty(), f.text("name"), f.text("description"), f["key"] as? String, f.long("counter"),
            f.obj("received").orEmpty() as Map<String, String>, f.long("highWater"), f.obj("senders").orEmpty() as Map<String, Map<String, String>>,
            f.list("outbox"), f.list("rows").map(RoomRow::from), f.obj("previous"))
    }
}

internal class RoomSecurity(private val own: OwnIdentity, private val clock: () -> Long = System::currentTimeMillis) {
    val binding: Fields get() = own.bundle.binding
    private val self get() = memberOf(binding)

    fun isOwner(state: RoomState) = sameBinding(state.owner, binding)
    fun isMember(state: RoomState) = state.members.any { sameBinding(it, binding) }
    fun sign(text: String): String = P256.sign(own.signingPrivate, text.toByteArray())
    fun open(seal: Fields, context: String) = openSeal(own, seal, context)

    private fun makeEpoch(room: String, members: List<Fields>, name: String, description: String, before: Fields?): Pair<Fields, String> {
        require(name.length <= 256 && description.length <= 4096, "The name or description is too long")
        require(members.size <= MAX_MEMBERS, "A room can have $MAX_MEMBERS members")
        val key = randomBytes(32)
        val number = (before?.long("membershipEpoch") ?: 0) + 1
        val sorted = members.onEach(::checkBinding).sortedBy(::memberOf)
        val epoch = linkedMapOf<String, Any?>("version" to 1L, "roomId" to room, "owner" to binding, "membershipEpoch" to number, "keyEpoch" to number,
            "previous" to before?.let(::epochHash), "members" to sorted, "metadata" to null,
            "createdAt" to (before?.long("createdAt") ?: System.currentTimeMillis()), "keyCommitment" to sha256Hex(key.base64()))
        epoch["metadata"] = lock(key, Js.stringify(linkedMapOf("name" to name, "description" to description)), metadataContext(epoch))
        epoch["distributions"] = sorted.map { linkedMapOf("member" to memberOf(it), "seal" to sealTo(it, key.base64(), keyContext(epoch, it))) }
        epoch["signature"] = sign(epochText(epoch))
        // The stored form, so that what is compared later is what was parsed.
        val stored = parseRecord(Js.stringify(epoch))
        verifyEpoch(stored, room)
        return stored to key.base64()
    }

    fun create(name: String, description: String): RoomState {
        val (epoch, key) = makeEpoch("g1:$self:" + UUID.randomUUID(), listOf(binding), name, description, null)
        return RoomState(epoch, name, description, key)
    }

    fun add(state: RoomState, member: Fields): RoomState {
        require(state.members.none { memberOf(it) == memberOf(member) }, "Already in the room")
        return change(state, state.members + member)
    }

    fun remove(state: RoomState, member: String): RoomState {
        require(member != self && state.members.any { memberOf(it) == member }, "Not in the room")
        return change(state, state.members.filterNot { memberOf(it) == member })
    }

    fun close(state: RoomState) = change(state, emptyList())

    private fun last(state: RoomState?): Fields? = state?.key?.let { mapOf("epoch" to state.epoch, "key" to it) }

    private fun change(state: RoomState, members: List<Fields>): RoomState {
        require(isOwner(state) && state.members.isNotEmpty(), "Only the device that created the room can do this")
        val (epoch, key) = makeEpoch(state.id, members, state.name, state.description, state.epoch)
        return state.copy(epoch = epoch, key = key, senders = emptyMap(), previous = last(state))
    }

    /** Accepts a newer member list, or returns [before] when nothing changed. */
    fun adopt(before: RoomState?, epoch: Fields, room: String): RoomState {
        verifyEpoch(epoch, room)
        if (before != null) {
            val number = epoch.long("membershipEpoch")
            val known = before.epoch.long("membershipEpoch")
            require(sameBinding(before.owner, epoch.obj("owner").orEmpty()), "The room owner changed")
            require(number >= known, "An old member list was replayed")
            if (number == known) {
                require(epochHash(epoch) == epochHash(before.epoch), "Two member lists for one step")
                // After leaving, the list is still known but its key is not. Coming back opens it again.
                if (before.key != null || epoch.list("members").none { memberOf(it) == self }) return before
            }
            require(number != known + 1 || epoch["previous"] == epochHash(before.epoch), "A member list does not follow the last one")
        } else require(!sameBinding(epoch.obj("owner").orEmpty(), binding), "The keys of this room are gone")
        val member = epoch.list("members").firstOrNull { memberOf(it) == self }
        val next = before ?: RoomState(epoch, "Room", "", null)
        if (member == null) return next.copy(epoch = epoch, key = null, senders = emptyMap(), previous = null)
        require(sameBinding(member, binding), "This device’s identity was changed")
        val seal = epoch.list("distributions").first { it["member"] == self }.obj("seal").orEmpty()
        val key = open(seal, keyContext(epoch, member))
        require(canonicalBase64(key).size == 32 && sha256Hex(key) == epoch["keyCommitment"], "Wrong room key")
        val info = exact(parseRecord(unlock(canonicalBase64(key), epoch.obj("metadata").orEmpty(), metadataContext(epoch))), "name", "description")
        require(info.text("name").length <= 256 && info.text("description").length <= 4096, "Invalid room name")
        return next.copy(epoch = epoch, key = key, name = info.text("name"), description = info.text("description"),
            senders = if (before != null && epochHash(before.epoch) == epochHash(epoch)) before.senders else emptyMap(), previous = last(before))
    }

    private fun key(state: RoomState): ByteArray = canonicalBase64(state.key?.takeIf { isMember(state) } ?: throw RejectedMessage("You are no longer in this room"))

    /** Adds a message of this device to the room's queue. */
    fun write(state: RoomState, text: String, name: String, extra: Fields?, now: Long): RoomState {
        val body = linkedMapOf<String, Any?>("text" to text, "senderName" to name)
        if (extra != null) body["x"] = extra
        readContent(Js.stringify(body))
        require(state.outbox.size < 128, "Too many messages are waiting")
        val header = linkedMapOf<String, Any?>("version" to 1L, "roomId" to state.id, "membershipEpoch" to state.epoch["membershipEpoch"], "keyEpoch" to state.epoch["keyEpoch"],
            "epochHash" to epochHash(state.epoch), "messageId" to UUID.randomUUID().toString(), "senderAccount" to binding["accountId"],
            "senderDevice" to binding["deviceId"], "sequence" to state.counter + 1, "timestamp" to now)
        val envelope = linkedMapOf<String, Any?>("header" to header)
        envelope += lock(key(state), Js.stringify(body), headerText(header))
        envelope["signature"] = sign(authorshipText(envelope))
        envelope["publication"] = 0L
        envelope["receipt"] = ""
        val row = RoomRow(header.text("messageId"), binding.text("accountId"), name, text, now, state.counter + 1, extra, sent = false)
        return state.copy(counter = state.counter + 1, outbox = state.outbox + envelope, rows = state.rows + row)
    }

    /** Throws [DuplicateMessage] for a message that is already there. */
    fun receive(state: RoomState, envelope: Fields): RoomState {
        exact(envelope, "header", "iv", "ciphertext", "signature", "publication", "receipt")
        val h = exact(envelope.obj("header"), "version", "roomId", "membershipEpoch", "keyEpoch", "epochHash", "messageId", "senderAccount", "senderDevice", "sequence", "timestamp")
        if (state.rows.any { it.id == h["messageId"] }) throw DuplicateMessage()
        val late = state.previous?.takeIf { h["epochHash"] == epochHash(it.obj("epoch").orEmpty()) }
        if (late != null && isMember(state)) {
            // Only from somebody who is still a member. Whoever was removed cannot use the old list to get in a word.
            require(state.members.any { it["accountId"] == h["senderAccount"] && it["deviceId"] == h["senderDevice"] }, "Not a member any more")
            val old = receive(state.copy(epoch = late.obj("epoch").orEmpty(), key = late.text("key"), previous = null), envelope)
            return state.copy(rows = old.rows)
        }
        if (h.long("membershipEpoch") > state.epoch.long("membershipEpoch")) throw RetryMessage("The member list is not here yet")
        require(h["version"] == 1L && h["roomId"] == state.id && h["membershipEpoch"] == state.epoch["membershipEpoch"] && h["keyEpoch"] == state.epoch["keyEpoch"] &&
            h["epochHash"] == epochHash(state.epoch) && uuidPattern.matches(h.text("messageId")), "The message belongs to an older member list")
        val sequence = h["sequence"].positive()
        // A message from the future would stay the newest forever, and hide that later ones are unread.
        val at = minOf(h["timestamp"].positive(), clock())
        val member = state.members.firstOrNull { it["accountId"] == h["senderAccount"] && it["deviceId"] == h["senderDevice"] } ?: throw RejectedMessage("Not a member")
        require(P256.verify(member.text("ikSignPub"), authorshipText(envelope).toByteArray(), envelope.text("signature")), "The sender did not sign this")
        val publication = envelope["publication"] as? Long ?: -1
        val direct = publication == 0L && envelope["receipt"] == ""
        if (!direct) require(publication > 0 && P256.verify(state.owner.text("ikSignPub"), receiptText(envelope).toByteArray(), envelope.text("receipt")), "Invalid receipt")
        val (text, name, extra) = readContent(unlock(key(state), envelope, headerText(h)))
        val row = RoomRow(h.text("messageId"), member.text("accountId"), name, text, at, if (direct) sequence else publication, extra)
        return if (direct) {
            val id = memberOf(member)
            val seen = state.senders[id].orEmpty()
            val high = maxOf(seen.keys.maxOfOrNull(String::toLong) ?: 0, sequence)
            require(sequence > high - REPLAY && sequence.toString() !in seen, "Replayed message")
            state.copy(senders = state.senders + (id to (seen + (sequence.toString() to sha256Hex(authorshipText(envelope)))).filterKeys { it.toLong() > high - REPLAY }), rows = state.rows + row)
        } else {
            require(publication > state.highWater - REPLAY && publication.toString() !in state.received, "Replayed message")
            val high = maxOf(state.highWater, publication)
            state.copy(highWater = high, received = (state.received + (publication.toString() to sha256Hex(receiptText(envelope)))).filterKeys { it.toLong() > high - REPLAY }, rows = state.rows + row)
        }
    }

    private fun readContent(text: String): Triple<String, String, Fields?> {
        val c = parseRecord(text)
        require(c.keys == setOf("text", "senderName") || c.keys == setOf("text", "senderName", "x"), "Unsupported message")
        val extra = if ("x" in c) checkExtra(c.obj("x") ?: throw RejectedMessage("Unsupported message")) else null
        val needsText = extra == null || extra["k"] == "edit" || (extra["k"] == "msg" && "media" !in extra)
        val body = c["text"] as? String ?: throw RejectedMessage("Unsupported message")
        val name = c["senderName"] as? String ?: throw RejectedMessage("Unsupported message")
        require((!needsText || body.isNotBlank()) && body.toByteArray().size <= 65_536 && name.length <= 256, "Invalid message")
        return Triple(body, name, extra)
    }

    private fun checkExtra(x: Fields): Fields {
        fun target(value: Any?) = require(value is String && uuidPattern.matches(value), "Invalid target")
        fun text(value: Any?, max: Int, min: Int = 1) = require(value is String && value.length in min..max, "Invalid text")
        when (x["k"]) {
            "msg" -> {
                require((x.keys - setOf("k", "replyTo", "mentions", "media", "forwarded")).isEmpty(), "Unsupported message")
                if ("replyTo" in x) target(x["replyTo"])
                if ("mentions" in x) require((x["mentions"] as? List<*>)?.let { all -> all.size <= MAX_MEMBERS && all.all { it is String && Regex("[0-9a-f]{64,130}").matches(it) } } == true, "Invalid mentions")
                if ("media" in x) {
                    val m = exact(x.obj("media"), "version", "context", "mediaId", "mediaKey", "mediaIV", "mediaType", "mediaSize", "mediaName")
                    require(m["version"] == 1L && (m["mediaSize"] as? Long ?: -1) in 0..100L * 1024 * 1024 && Regex("[a-zA-Z0-9-]{1,64}").matches(m.text("mediaId")), "Invalid file")
                    text(m["context"], 64); text(m["mediaKey"], 64); text(m["mediaIV"], 32); text(m["mediaType"], 128); text(m["mediaName"], 256, 0)
                }
                if ("forwarded" in x) require(x["forwarded"] == true, "Invalid message")
            }
            "react" -> { exact(x, "k", "target", "emoji"); target(x["target"]); text(x["emoji"], 16, 0) }
            "edit", "delete", "pin", "unpin" -> { exact(x, "k", "target"); target(x["target"]) }
            "poll" -> {
                exact(x, "k", "question", "options", "multi")
                text(x["question"], 300)
                require((x["options"] as? List<*>)?.size in 2..12 && x["multi"] is Boolean, "Invalid poll")
                (x["options"] as List<*>).forEach { text(it, 200) }
            }
            "vote" -> {
                exact(x, "k", "target", "choices")
                target(x["target"])
                val choices = x["choices"] as? List<*>
                require(choices != null && choices.size <= 12 && choices.toSet().size == choices.size && choices.all { it is Long && it in 0..11 }, "Invalid vote")
            }
            else -> throw RejectedMessage("Unsupported message")
        }
        return x
    }
}

private operator fun IntRange.contains(value: Int?): Boolean = value != null && value >= first && value <= last

internal class RoomPoll(val question: String, val options: List<String>, val multiple: Boolean, val votes: List<Int>, val voters: Int, val mine: List<Int>)
internal class RoomItem(
    val row: RoomRow, val text: String, val edited: Boolean, val deleted: Boolean, val pinned: Boolean,
    /** Emoji to how many people, and whether this person is one of them. */
    val reactions: Map<String, Pair<Int, Boolean>>, val replyTo: RoomRow?, val poll: RoomPoll?, val media: Attachment?,
)

/** Applies edits, reactions, votes and pins: src/utils/groupTimeline.ts. */
internal fun foldRoom(rows: List<RoomRow>, me: String): List<RoomItem> {
    class Draft(val row: RoomRow) {
        var text = row.text
        var edited = false
        var deleted = false
        var pinned = false
        val reactions = LinkedHashMap<String, String>()
        val votes = LinkedHashMap<String, List<Int>>()
    }
    val drafts = LinkedHashMap<String, Draft>()
    val (content, actions) = rows.sortedWith(compareBy(RoomRow::at, RoomRow::sequence, RoomRow::id))
        .partition { it.extra == null || it.extra["k"] == "msg" || it.extra["k"] == "poll" }
    // Clocks differ, so a reaction can carry an earlier time than what it belongs to.
    (content + actions).forEach { row ->
        val x = row.extra
        if (x == null || x["k"] == "msg" || x["k"] == "poll") {
            drafts[row.id] = Draft(row)
            return@forEach
        }
        val target = drafts[x.text("target")] ?: return@forEach
        // Everybody can react, but only its author can change a message.
        val author = row.sender == target.row.sender
        when (x["k"]) {
            "edit" -> if (author && !target.deleted && target.row.extra?.get("k") != "poll") { target.text = row.text; target.edited = true }
            "delete" -> if (author) { target.deleted = true; target.text = "" }
            "react" -> if (x.text("emoji").isEmpty()) target.reactions.remove(row.sender) else target.reactions[row.sender] = x.text("emoji")
            "pin" -> target.pinned = true
            "unpin" -> target.pinned = false
            "vote" -> target.votes[row.sender] = (x["choices"] as List<*>).map { (it as Long).toInt() }
        }
    }
    return drafts.values.map { d ->
        val x = d.row.extra.takeUnless { d.deleted }
        val poll = x?.takeIf { it["k"] == "poll" }?.let { fields ->
            val options = (fields["options"] as List<*>).map { it as String }
            val multiple = fields["multi"] == true
            val valid = d.votes.mapValues { (_, chosen) -> chosen.filter { it < options.size }.let { if (multiple) it else it.take(1) } }
            RoomPoll(fields.text("question"), options, multiple, options.indices.map { option -> valid.values.count { option in it } },
                valid.values.count { it.isNotEmpty() }, valid[me].orEmpty())
        }
        RoomItem(d.row, d.text, d.edited, d.deleted, d.pinned && !d.deleted,
            if (d.deleted) emptyMap() else d.reactions.values.groupingBy { it }.eachCount().mapValues { (emoji, count) -> count to (d.reactions[me] == emoji) },
            x?.text("replyTo")?.ifEmpty { null }?.let { drafts[it]?.let { target -> target.row.copy(text = target.text) } },
            poll, x?.obj("media")?.let(Attachment::of))
    }
}
