package social.endless.echo.mobile.core

import java.util.UUID

/** src/utils/namespace.ts. Every record names it, and relays drop records that do not. */
internal const val NAMESPACE = "v5"

/** A reference to another graph node, written as `{"#": soul}`. */
internal data class Link(val soul: String)

/** Graph nodes by soul, ready to be sent in one Gun put. */
internal typealias Graph = Map<String, Map<String, Any>>

/** A signed item and the graph writes that publish it. Each put is acknowledged on its own. */
internal class SignedRecord(
    val id: String,
    val fields: Map<String, Any>,
    val puts: List<Graph>,
    /** What the relay must hold before the item counts as published: node, then the fields to compare. */
    val expected: Map<String, Map<String, Any>>,
)

private const val ID_CHARS = "abcdefghijklmnopqrstuvwxyz0123456789"

internal fun randomId(length: Int = 9): String =
    String(CharArray(length) { ID_CHARS[secureRandom.nextInt(ID_CHARS.length)] })

/** Links every parent of [soul] down to it, the way Gun does, so clients that walk the graph find it. */
private fun parents(soul: String): MutableMap<String, Map<String, Any>> {
    val parts = soul.split('/')
    val out = LinkedHashMap<String, Map<String, Any>>()
    for (end in 1 until parts.size) {
        val parent = parts.take(end).joinToString("/")
        out[parent] = mapOf(parts[end] to Link("$parent/${parts[end]}"))
    }
    return out
}

internal fun graphOf(soul: String, fields: Map<String, Any>): Graph = parents(soul).apply { put(soul, fields) }

internal class PollDraft(
    val communityId: String,
    val question: String,
    val description: String,
    val options: List<String>,
    val durationMillis: Long,
    val multipleChoice: Boolean,
    val resultsBeforeVoting: Boolean,
)

internal class CommentFields(
    val id: String,
    val postId: String,
    val communityId: String,
    val authorId: String,
    val authorName: String,
    val authorShowRealName: Boolean,
    val content: String,
    val parentId: String?,
    val createdAt: Long,
    val powNonce: Long?,
)

/**
 * Builds and signs everything Echo Mobile writes. The formats mirror the web client
 * (postService.ts, pollService.ts, commentService.ts, chainStore.ts) and are checked against the
 * relay's own validators in `tools/check-records.mjs`.
 */
internal class RecordSigner(private val key: AccountKey) {
    val accountId: String get() = key.publicKey

    private fun stamp(kind: String, id: String, createdAt: Long): Long =
        ProofOfWork.solve(ProofOfWork.contentPrefix(kind, id, createdAt, accountId), ProofOfWork.CONTENT_BITS)

    fun post(
        id: String, communityId: String, title: String, content: String,
        authorName: String, showRealName: Boolean, images: List<String>, thumbnail: String?, createdAt: Long,
        tags: List<String> = emptyList(),
    ): SignedRecord {
        val signature = key.sign(Js.canonical(mapOf(
            "authorId" to accountId, "communityId" to communityId, "content" to content,
            "createdAt" to createdAt, "title" to title,
        )))
        val fields = LinkedHashMap<String, Any>()
        fields["id"] = id
        fields["communityId"] = communityId
        fields["authorId"] = accountId
        fields["authorName"] = authorName
        fields["authorShowRealName"] = showRealName
        fields["title"] = title
        fields["content"] = content
        fields["createdAt"] = createdAt
        listOf("upvotes", "downvotes", "score", "commentCount").forEach { fields[it] = 0L }
        fields["dataVersion"] = NAMESPACE
        images.firstOrNull()?.let { fields["imageIPFS"] = it }
        thumbnail?.let { fields["imageThumbnail"] = it }
        if (images.size > 1) fields["imageCids"] = images.joinToString(",")
        if (tags.isNotEmpty()) fields["tags"] = tags.joinToString(",")
        fields["powNonce"] = stamp("post", id, createdAt)
        fields["authorPubkey"] = accountId
        fields["contentSignature"] = signature
        fields["canonVersion"] = 2L
        val soul = "$NAMESPACE/posts/$id"
        val spaceSoul = "$NAMESPACE/communities/$communityId/posts/$id"
        val proof = fields.filterKeys { it == "authorPubkey" || it == "contentSignature" }
        return SignedRecord(id, fields, listOf(graphOf(soul, fields), graphOf(spaceSoul, fields)), mapOf(soul to proof, spaceSoul to proof))
    }

    fun poll(id: String, draft: PollDraft, authorName: String, showRealName: Boolean, createdAt: Long): SignedRecord {
        val expiresAt = createdAt + draft.durationMillis
        val options = draft.options.mapIndexed { index, text -> "$id-option-$index" to text }
        val contentHash = sha256Hex(Js.stringify(linkedMapOf(
            "question" to draft.question, "communityId" to draft.communityId,
            "timestamp" to createdAt, "voteTrustPolicy" to null,
        )))
        val binding = Js.canonical(mapOf(
            "v" to 2, "id" to id, "question" to draft.question, "description" to draft.description,
            "communityId" to draft.communityId, "createdAt" to createdAt, "expiresAt" to expiresAt,
            "allowMultipleChoices" to draft.multipleChoice, "showResultsBeforeVoting" to draft.resultsBeforeVoting,
            "requireLogin" to false,
            "options" to options.sortedBy { it.first }.map { (option, text) -> mapOf("id" to option, "text" to text) },
            "voteTrustPolicy" to null,
        ))
        val fields = linkedMapOf<String, Any>(
            "id" to id, "communityId" to draft.communityId, "authorId" to accountId, "authorName" to authorName,
            "authorShowRealName" to showRealName, "question" to draft.question, "description" to draft.description,
            "createdAt" to createdAt, "expiresAt" to expiresAt, "allowMultipleChoices" to draft.multipleChoice,
            "showResultsBeforeVoting" to draft.resultsBeforeVoting, "requireLogin" to false, "isPrivate" to false,
            "totalVotes" to 0L, "isExpired" to false, "authorPubkey" to accountId,
            "contentSignature" to key.sign(contentHash), "bindingSignature" to key.sign(binding),
            "powNonce" to stamp("poll", id, createdAt), "dataVersion" to NAMESPACE,
        )
        fun copy(soul: String): Graph = LinkedHashMap(parents(soul)).apply {
            put(soul, fields + ("options" to Link("$soul/options")))
            put("$soul/options", options.indices.associate { "$it" to Link("$soul/options/$it") })
            options.forEachIndexed { index, (option, text) ->
                put("$soul/options/$index", mapOf("id" to option, "text" to text, "votes" to 0L))
            }
        }
        val soul = "$NAMESPACE/polls/$id"
        val spaceSoul = "$NAMESPACE/communities/${draft.communityId}/polls/$id"
        val proof = fields.filterKeys { it == "authorPubkey" || it == "contentSignature" }
        val option = mapOf<String, Any>("id" to options.last().first)
        return SignedRecord(id, fields, listOf(copy(soul), copy(spaceSoul)), mapOf(
            soul to proof, spaceSoul to proof,
            "$soul/options/${options.lastIndex}" to option, "$spaceSoul/options/${options.lastIndex}" to option,
        ))
    }

    fun comment(
        id: String, postId: String, communityId: String, content: String, parentId: String?,
        authorName: String, showRealName: Boolean, createdAt: Long,
    ): SignedRecord = commentRecord(
        CommentFields(id, postId, communityId, accountId, authorName, showRealName, content, parentId, createdAt,
            stamp("comment", id, createdAt)),
        editedAt = null, deleted = false,
    )

    /** The same comment with new text. Relays accept it only with the author's edit signature. */
    fun editedComment(original: CommentFields, content: String, editedAt: Long): SignedRecord =
        commentRecord(original.with(content), editedAt, deleted = false)

    /** A tombstone: deleting the node itself would let peers that still hold it bring the text back. */
    fun deletedComment(original: CommentFields, editedAt: Long): SignedRecord =
        commentRecord(original.with("[deleted]"), editedAt, deleted = true)

    private fun CommentFields.with(content: String) = CommentFields(
        id, postId, communityId, authorId, authorName, authorShowRealName, content, parentId, createdAt, powNonce)

    private fun commentRecord(c: CommentFields, editedAt: Long?, deleted: Boolean): SignedRecord {
        val signature = key.sign(sha256Hex(Js.canonical(mapOf(
            "content" to c.content, "postId" to c.postId, "communityId" to c.communityId, "timestamp" to c.createdAt,
        ))))
        val fields = linkedMapOf<String, Any>(
            "id" to c.id, "postId" to c.postId, "communityId" to c.communityId, "authorId" to c.authorId,
            "authorName" to c.authorName, "authorShowRealName" to c.authorShowRealName, "content" to c.content,
            "createdAt" to c.createdAt, "authorPubkey" to accountId, "contentSignature" to signature,
            "canonVersion" to 2L, "dataVersion" to NAMESPACE, "edited" to (editedAt != null),
        )
        c.parentId?.let { fields["parentId"] = it }
        c.powNonce?.let { fields["powNonce"] = it }
        if (editedAt == null) {
            // An edit must leave the tallies alone: they have moved on since the comment was written.
            listOf("upvotes", "downvotes", "score").forEach { fields[it] = 0L }
        } else {
            fields["editedAt"] = editedAt
            if (deleted) fields["deleted"] = true
            fields["isEncrypted"] = false
            fields["encryptedContent"] = ""
            fields["authTag"] = ""
            fields["editSignature"] = key.sign(Js.canonical(mapOf(
                "purpose" to "interpoll/comment-edit/v1", "id" to c.id, "editedAt" to editedAt, "content" to c.content,
                "deleted" to deleted, "isEncrypted" to false, "encryptedContent" to "", "authTag" to "",
                "contentSignature" to signature,
            )))
        }
        val soul = "$NAMESPACE/comments/${c.id}"
        val index = commentIndexSoul(c.postId) + "/" + c.id
        val entry = linkedMapOf<String, Any>("commentId" to c.id, "createdAt" to c.createdAt)
        c.parentId?.let { entry["parentId"] = it }
        return SignedRecord(c.id, fields, listOf(graphOf(soul, fields), graphOf(index, entry)),
            mapOf(soul to fields.filterKeys { it == "authorPubkey" || it == "contentSignature" || it == "editSignature" }, index to mapOf("commentId" to c.id)))
    }

    fun space(name: String, displayName: String, description: String, rules: List<String>, category: String?, createdAt: Long): SignedRecord {
        val id = "c-$name"
        val hash = sha256Hex(Js.stringify(linkedMapOf(
            "name" to name, "displayName" to displayName, "description" to description,
            "creatorId" to accountId, "timestamp" to createdAt,
        )))
        val fields = linkedMapOf<String, Any>(
            "id" to id, "name" to name, "displayName" to displayName, "description" to description,
            "creatorId" to accountId, "createdAt" to createdAt, "memberCount" to 1L, "postCount" to 0L,
            "nsfw" to false, "isPrivate" to false, "dataVersion" to NAMESPACE,
            "creatorPubkey" to accountId, "creatorSignature" to key.sign(hash),
        )
        category?.let { fields["category"] = it }
        val soul = "$NAMESPACE/communities/$id"
        val puts = mutableListOf(graphOf(soul, fields))
        if (rules.isNotEmpty()) puts += graphOf("$soul/rules", rules.withIndex().associate { "${it.index}" to it.value })
        return SignedRecord(id, fields, puts, mapOf(soul to mapOf("creatorPubkey" to accountId)))
    }

    /** An encrypted space: `createPrivateCommunity` in communityService.ts. Only the ciphertext names it. */
    fun privateSpace(
        name: String, displayName: String, description: String, rules: List<String>, category: String?,
        spaceKey: ByteArray, byPassword: Boolean, createdAt: Long,
    ): SignedRecord {
        val open = space(name, displayName, description, emptyList(), category, createdAt)
        val fields = LinkedHashMap(open.fields)
        fields["name"] = SpaceCrypto.SPACE_NAME
        fields["displayName"] = SpaceCrypto.SPACE_NAME
        fields["description"] = SpaceCrypto.SPACE_DESCRIPTION
        fields["isPrivate"] = true
        fields["isEncrypted"] = true
        fields["encryptionHint"] = if (byPassword) "Password-protected" else "Invite-only"
        fields["encryptedMeta"] = SpaceCrypto.encrypt(spaceKey, Js.stringify(linkedMapOf(
            "name" to name, "displayName" to displayName, "description" to description, "rules" to rules,
        )))
        val soul = "$NAMESPACE/communities/${open.id}"
        return SignedRecord(open.id, fields, listOf(graphOf(soul, fields)), mapOf(soul to mapOf("creatorPubkey" to accountId)))
    }

    /** `signProfile` in userService.ts. */
    fun profile(fields: Map<String, Any>): SignedRecord {
        val canonical = Js.canonical(fields)
        val signed = LinkedHashMap(fields)
        signed["_sig"] = key.sign(canonical)
        signed["_pub"] = accountId
        signed["_hash"] = sha256Hex(canonical)
        val soul = "$NAMESPACE/users/$accountId"
        return SignedRecord(accountId, signed, listOf(graphOf(soul, signed)), mapOf(soul to mapOf("_hash" to sha256Hex(canonical))))
    }

    /** A like, dislike, cleared reaction or view: shared-validation/engagement.js. */
    fun engagement(kind: String, targetType: String, targetId: String, value: String, createdAt: Long): Map<String, Any?> {
        val nonce = randomBytes(16).hex()
        val id = sha256(Js.stringify(listOf(
            "interpoll.public-engagement.v1", 1, NAMESPACE, kind, accountId, targetType, targetId, value, createdAt, nonce,
        )).toByteArray(Charsets.UTF_8))
        return linkedMapOf(
            "version" to 1L, "namespace" to NAMESPACE, "actor" to accountId, "kind" to kind, "targetType" to targetType,
            "targetId" to targetId, "value" to value, "createdAt" to createdAt, "nonce" to nonce,
            "id" to id.hex(), "signature" to key.signHash(id),
        )
    }

    /** Signs, hashes and stamps an API request or broadcast: `IntegrityService.seal`. */
    fun seal(payload: Map<String, Any?>, bits: Int, now: Long): Map<String, Any?> {
        val sealed = LinkedHashMap(payload)
        sealed["_ts"] = now
        sealed["_nonce"] = UUID.randomUUID().toString()
        val canonical = Js.canonical(sealed)
        val hash = sha256Hex(canonical)
        sealed["_sig"] = key.sign(canonical)
        sealed["_pub"] = accountId
        sealed["_hash"] = hash
        sealed["_pow"] = ProofOfWork.solve("$hash:", bits, radix = 16).toString(16)
        return sealed
    }

    /** The public, independently countable proof of a vote (event kind 101). */
    fun voteEvent(pollId: String, choice: String, optionId: String?, deviceId: String, withWork: Boolean, now: Long): Map<String, Any?> {
        val seconds = now / 1000
        val tags = mutableListOf(listOf("poll_id", pollId))
        optionId?.let { tags += listOf("option", it) }
        if (withWork) {
            tags += listOf("pow", ProofOfWork.solve("votepow:$accountId:$pollId:$seconds:", ProofOfWork.VOTE_BITS).toString())
        }
        return event(101, seconds, tags, Js.stringify(linkedMapOf("choice" to choice, "deviceId" to deviceId)))
    }

    private fun event(kind: Long, seconds: Long, tags: List<List<String>>, content: String): Map<String, Any?> {
        val id = sha256(Js.stringify(listOf(0, accountId, seconds, kind, tags, content)).toByteArray(Charsets.UTF_8))
        return linkedMapOf(
            "pubkey" to accountId, "created_at" to seconds, "kind" to kind, "tags" to tags, "content" to content,
            "id" to id.hex(), "sig" to key.signHash(id),
        )
    }

    /** `Authorization` header for upload endpoints: relay-server/request-auth.js. */
    fun requestAuthorization(purpose: String, now: Long): String =
        "Signed $accountId:$now:" + key.sign("interpoll/http/v1:$purpose:$now")

    fun socketProof(nonce: String, peerId: String): String =
        key.sign("interpoll/ws-register/v1:$nonce:$peerId:$accountId")

    /** Next block of this device's own vote history: chainService.ts. */
    fun block(previous: Block, payload: Map<String, Any?>, label: String, now: Long): Block {
        // JSON.stringify(vote, sortedTopLevelKeys) also applies the key list to nested objects; votes have none.
        val voteHash = sha256Hex(Js.stringify(payload.toSortedMap()))
        val index = previous.index + 1
        val signature = key.sign(Js.stringify(linkedMapOf(
            "index" to index, "voteHash" to voteHash, "previousHash" to previous.hash,
        )))
        return Block(index, now, previous.hash, voteHash, signature, accountId, "vote", label)
    }
}

internal fun commentIndexSoul(targetId: String): String =
    "$NAMESPACE/" + (if (targetId.startsWith("poll-")) "polls" else "posts") + "/$targetId/comments"

internal data class Block(
    val index: Long,
    val timestamp: Long,
    val previousHash: String,
    val voteHash: String,
    val signature: String,
    val publicKey: String?,
    val actionType: String?,
    val actionLabel: String?,
) {
    val hash: String by lazy {
        val fields = linkedMapOf<String, Any?>(
            "index" to index, "timestamp" to timestamp, "previousHash" to previousHash,
            "voteHash" to voteHash, "signature" to signature, "nonce" to 0,
        )
        publicKey?.let { fields["pubkey"] = it }
        actionType?.let { fields["actionType"] = it }
        actionLabel?.let { fields["actionLabel"] = it }
        sha256Hex(Js.stringify(fields))
    }

    fun toFields(): Map<String, Any?> = linkedMapOf(
        "index" to index, "timestamp" to timestamp, "previousHash" to previousHash, "voteHash" to voteHash,
        "signature" to signature, "currentHash" to hash, "nonce" to 0L,
        "pubkey" to (publicKey ?: Js.Undefined), "actionType" to (actionType ?: Js.Undefined),
        "actionLabel" to (actionLabel ?: Js.Undefined),
    )

    /** Links to [previous] and is signed by the key it names. */
    fun follows(previous: Block): Boolean =
        index == previous.index + 1 && previousHash == previous.hash && publicKey != null &&
            verifyText(
                Js.stringify(linkedMapOf("index" to index, "voteHash" to voteHash, "previousHash" to previousHash)),
                signature, publicKey,
            )

    companion object {
        private val ZERO = "0".repeat(64)
        val genesis = Block(0, 1_700_000_000_000, ZERO, ZERO, "", null, null, null)
    }
}

/** A profile read from a relay, only if the account itself signed exactly these fields. */
internal fun verifiedProfile(fields: Map<String, Any?>?, account: String): Map<String, Any?>? {
    val signed = (fields ?: return null) - "_"
    val rest = signed - setOf("_sig", "_pub", "_hash")
    val canonical = Js.canonical(rest)
    return rest.takeIf {
        signed["_pub"] == account && rest["id"] == account && rest["publicKey"] == account &&
            signed["_hash"] == sha256Hex(canonical) && verifyText(canonical, signed.text("_sig"), account)
    }
}

internal enum class SignatureState { Verified, Invalid, Unsigned }

/** Whether the author deleted this comment. [stored] is the node as the relay holds it: commentEdit.js. */
internal fun deletionSignature(stored: Map<String, Any?>): SignatureState {
    val signature = stored.text("editSignature")
    // Deletions from before edit signatures replaced the text and signed that.
    // Without that text it is a living comment that somebody else marked as deleted.
    if (signature.isEmpty()) return if (stored.text("content") == "[deleted]") commentSignature(stored) else SignatureState.Invalid
    val publicKey = stored.text("authorPubkey")
    val named = stored.text("authorId")
    if (isAccountId(named.lowercase()) && !named.equals(publicKey, ignoreCase = true)) return SignatureState.Invalid
    val signed = Js.canonical(mapOf(
        "purpose" to "interpoll/comment-edit/v1", "id" to stored.text("id"), "editedAt" to stored.long("editedAt"),
        "content" to stored.text("content"), "deleted" to true, "isEncrypted" to (stored["isEncrypted"] == true),
        "encryptedContent" to stored.text("encryptedContent"), "authTag" to stored.text("authTag"),
        "contentSignature" to stored.text("contentSignature"),
    ))
    return if (verifyText(signed, signature, publicKey)) SignatureState.Verified else SignatureState.Invalid
}

/** Verified means: unchanged, and signed by the key that is named as the author. */
internal fun commentSignature(fields: Map<String, Any?>): SignatureState {
    val publicKey = fields.text("authorPubkey")
    val signature = fields.text("contentSignature")
    if (publicKey.isEmpty() || signature.isEmpty()) return SignatureState.Unsigned
    val payload = linkedMapOf(
        "content" to fields.text("content"), "postId" to fields.text("postId"),
        "communityId" to fields.text("communityId"), "timestamp" to fields.long("createdAt"),
    )
    val text = if (fields.long("canonVersion") == 2L) Js.canonical(payload) else Js.stringify(payload)
    if (!verifyText(sha256Hex(text), signature, publicKey)) return SignatureState.Invalid
    val named = fields.text("authorId")
    return when {
        named.equals(publicKey, ignoreCase = true) -> SignatureState.Verified
        // The text is intact, but an old-style author id says nothing about who holds the key.
        !isAccountId(named.lowercase()) -> SignatureState.Unsigned
        else -> SignatureState.Invalid
    }
}
