package social.endless.echo.mobile.core

import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** The web client's private spaces: encryptionService.ts and the redaction in post, poll and comment services. */
internal object SpaceCrypto {
    const val MIN_PASSWORD = 12
    const val SPACE_NAME = "🔒 Private Community"
    const val SPACE_DESCRIPTION = "This community is encrypted. Use an invite link or password to access."
    const val POST_TITLE = "🔒 Encrypted Post"
    const val COMMENT_TEXT = "🔒 Encrypted comment"
    // pollService.ts holds these two mis-encoded; they are copied as they are stored.
    const val POLL_QUESTION = "\u0440\u045f\u201d\u2019 Encrypted Poll"
    const val POLL_OPTION = "\u0440\u045f\u201d\u2019 Encrypted option"

    fun passwordKey(password: String, space: String): ByteArray {
        val trimmed = password.trim()
        require(trimmed.length >= MIN_PASSWORD) { "Use at least $MIN_PASSWORD characters" }
        val spec = PBEKeySpec(trimmed.toCharArray(), (space + "interpoll-v2").toByteArray(), 600_000, 256)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } catch (_: java.security.NoSuchAlgorithmException) {
            // Android 7.
            pbkdf2(trimmed.toByteArray(), spec.salt, spec.iterationCount)
        }
    }

    /** The first 32 bytes of PBKDF2 with HMAC-SHA256. */
    fun pbkdf2(password: ByteArray, salt: ByteArray, rounds: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(password, "HmacSHA256")) }
        var block = mac.doFinal(salt + byteArrayOf(0, 0, 0, 1))
        val out = block.copyOf()
        repeat(rounds - 1) {
            block = mac.doFinal(block)
            for (i in out.indices) out[i] = (out[i].toInt() xor block[i].toInt()).toByte()
        }
        return out
    }

    private fun hmac(key: ByteArray, text: String): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        doFinal(text.toByteArray(Charsets.UTF_8))
    }

    private fun authKey(key: ByteArray) = hkdf(key, null, "interpoll-hmac-auth-v1", 64)

    fun authTag(key: ByteArray, vararg fields: String): String =
        hmac(authKey(key), fields.joinToString("|") { "${it.length}:$it" }).hex()

    /**
     * base64(iv || AES-256-GCM). The IV is derived from the key and the text, so signing a record again for a
     * retry gives the same bytes, and two different texts never share an IV.
     */
    fun encrypt(key: ByteArray, text: String): String {
        val iv = hmac(authKey(key), "echo/iv/v1|$text").copyOf(12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        return (iv + cipher.doFinal(text.toByteArray(Charsets.UTF_8))).base64()
    }

    /** Null for a wrong key or changed bytes. */
    fun decrypt(key: ByteArray, sealed: String): String? = try {
        val bytes = Base64.getDecoder().decode(sealed)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, bytes, 0, 12))
        String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8)
    } catch (_: Exception) {
        null
    }

    fun inviteLink(space: String, key: ByteArray): String = "https://endless.social/join/community/" +
        java.net.URLEncoder.encode(space, "UTF-8").replace("+", "%20") + "#" + Base64.getUrlEncoder().withoutPadding().encodeToString(key)

    /** Space id and key from an invite link, or null. */
    fun parseInvite(link: String): Pair<String, ByteArray>? = try {
        val url = java.net.URI(link.trim())
        val path = url.path.orEmpty()
        val space = path.removePrefix("/join/community/").trimEnd('/')
        val key = Base64.getUrlDecoder().decode(url.fragment.orEmpty().trimEnd('='))
        (space to key).takeIf { path.startsWith("/join/community/") && space.isNotEmpty() && '/' !in space && key.size == 32 }
    } catch (_: Exception) {
        null
    }

    /** Id of the space an invite, a link to the space or a bare id names. */
    fun spaceFrom(text: String): String? = (parseInvite(text)?.first
        ?: Regex("/(?:join/)?community/([^/?#]+)").find(text)?.groupValues?.get(1)?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrNull() }
        ?: text.trim()).takeIf { Regex("c-[\\w-]{1,125}").matches(it) }

    /** The space as its members see it, or null for a wrong key. */
    fun openSpace(fields: Map<String, Any?>, key: ByteArray, byPassword: Boolean): PrivateSpace? {
        val meta = decrypt(key, fields.text("encryptedMeta"))?.let { runCatching { Js.parseObject(it) }.getOrNull() } ?: return null
        val name = (meta["displayName"] as? String)?.ifBlank { null } ?: meta["name"] as? String ?: return null
        return PrivateSpace(fields.text("id"), key.base64(), name.take(100), meta.text("description").take(5_000),
            (meta["rules"] as? List<*>).orEmpty().filterIsInstance<String>().take(50), byPassword)
    }

    // ── Writing ──

    /** [record] as signed by [RecordSigner.post], with everything readable moved into the ciphertext. */
    fun sealPost(record: SignedRecord, key: ByteArray): SignedRecord {
        val clear = record.fields
        require("tags" !in clear) { "Tags are public" }
        val secret = LinkedHashMap<String, Any>()
        listOf("title", "content", "authorId", "authorName", "authorShowRealName", "authorPubkey", "contentSignature",
            "imageIPFS", "imageThumbnail").forEach { name -> clear[name]?.let { secret[name] = it } }
        secret["imageCids"] = clear["imageCids"] ?: ""
        val encrypted = encrypt(key, Js.stringify(secret))
        val tag = authTag(key, record.id, clear["createdAt"].toString(), clear["authorId"] as String)
        val fields = LinkedHashMap(clear)
        fields.remove("imageCids")
        listOf("content", "authorPubkey", "contentSignature", "imageIPFS", "imageThumbnail").forEach { fields[it] = "" }
        fields["title"] = POST_TITLE
        fields["authorId"] = "encrypted"
        fields["authorName"] = "encrypted"
        fields["authorShowRealName"] = false
        fields["isEncrypted"] = true
        fields["encryptedContent"] = encrypted
        fields["authTag"] = tag
        // Relays check the proof of work against the author they can see.
        fields["powNonce"] = ProofOfWork.solve(
            ProofOfWork.contentPrefix("post", record.id, clear["createdAt"] as Long, "encrypted"), ProofOfWork.CONTENT_BITS)
        val souls = listOf("$NAMESPACE/posts/${record.id}", "$NAMESPACE/communities/${clear["communityId"]}/posts/${record.id}")
        return SignedRecord(record.id, fields, souls.map { graphOf(it, fields) },
            souls.associateWith { mapOf("encryptedContent" to encrypted, "authTag" to tag) })
    }

    fun sealPoll(record: SignedRecord, draft: PollDraft, authorName: String, key: ByteArray): SignedRecord {
        val clear = record.fields
        val options = draft.options.mapIndexed { index, text ->
            linkedMapOf("id" to "${record.id}-option-$index", "text" to text, "votes" to 0L, "voters" to emptyList<String>())
        }
        val encrypted = encrypt(key, Js.stringify(linkedMapOf(
            "question" to draft.question, "description" to draft.description, "options" to options, "authorName" to authorName,
        )))
        val tag = authTag(key, record.id, clear["createdAt"].toString(), clear["authorId"] as String)
        val public = mapOf<String, Any>("authorName" to "encrypted", "question" to POLL_QUESTION, "description" to "",
            "isEncrypted" to true, "encryptedContent" to encrypted, "authTag" to tag)
        val puts = record.puts.map { graph ->
            graph.mapValues { (soul, node) ->
                when {
                    "question" in node -> node + public
                    "/options/" in soul && "text" in node -> node + ("text" to POLL_OPTION)
                    else -> node
                }
            }
        }
        val expected = record.expected.mapValues { (soul, proof) ->
            if ("/options/" in soul) proof else mapOf("encryptedContent" to encrypted, "authTag" to tag)
        }
        return SignedRecord(record.id, clear + public, puts, expected)
    }

    fun sealComment(record: SignedRecord, key: ByteArray): SignedRecord {
        val clear = record.fields
        val author = clear["authorId"] as String
        val encrypted = encrypt(key, Js.stringify(linkedMapOf(
            "content" to clear["content"], "authorId" to author, "authorName" to clear["authorName"],
        )))
        val tag = authTag(key, record.id, clear["createdAt"].toString(), author)
        val fields = clear + mapOf<String, Any>("content" to COMMENT_TEXT, "authorName" to "encrypted",
            "isEncrypted" to true, "encryptedContent" to encrypted, "authTag" to tag)
        val soul = "$NAMESPACE/comments/${record.id}"
        val puts = record.puts.map { graph -> graph.mapValues { (at, node) -> if (at == soul) fields else node } }
        return SignedRecord(record.id, fields, puts,
            record.expected.mapValues { (at, proof) -> if (at == soul) mapOf("encryptedContent" to encrypted, "authTag" to tag) else proof })
    }

    // ── Reading. Each returns the readable fields, or null unless both the tag and the signature hold. ──

    private fun opened(fields: Map<String, Any?>, key: ByteArray): Map<String, Any?>? =
        decrypt(key, fields.text("encryptedContent"))?.let { runCatching { Js.parseObject(it) }.getOrNull() }

    private fun tagged(fields: Map<String, Any?>, key: ByteArray, author: String) = java.security.MessageDigest.isEqual(
        fields.text("authTag").toByteArray(),
        authTag(key, fields.text("id"), fields.long("createdAt").toString(), author).toByteArray(),
    )

    fun openPost(fields: Map<String, Any?>, key: ByteArray): Map<String, Any?>? {
        val post = fields + (opened(fields, key) ?: return null).filterKeys {
            it in listOf("title", "content", "authorId", "authorName", "authorShowRealName", "authorPubkey",
                "contentSignature", "imageIPFS", "imageThumbnail", "imageCids")
        }
        val signed = Js.canonical(mapOf(
            "authorId" to post.text("authorId"), "communityId" to post.text("communityId"), "content" to post.text("content"),
            "createdAt" to post.long("createdAt"), "title" to post.text("title"),
        ))
        return post.takeIf {
            tagged(fields, key, post.text("authorId")) && post.text("authorId") == post.text("authorPubkey") &&
                verifyText(signed, post.text("contentSignature"), post.text("authorPubkey"))
        }
    }

    /** [options] are the ids and live vote counts from the graph; their text comes from the ciphertext. */
    fun openPoll(fields: Map<String, Any?>, options: List<Map<String, Any?>>, key: ByteArray): Pair<Map<String, Any?>, List<Map<String, Any?>>>? {
        val secret = opened(fields, key) ?: return null
        if (!tagged(fields, key, fields.text("authorId"))) return null
        val texts = (secret["options"] as? List<*>).orEmpty().mapNotNull { it.asFields() }.associate { it.text("id") to it.text("text") }
        val poll = fields + listOf("question", "description", "authorName").associateWith { secret.text(it) }
        val binding = Js.canonical(mapOf(
            "v" to 2, "id" to poll.text("id"), "question" to poll.text("question"), "description" to poll.text("description"),
            "communityId" to poll.text("communityId"), "createdAt" to poll.long("createdAt"), "expiresAt" to poll.long("expiresAt"),
            "allowMultipleChoices" to (poll["allowMultipleChoices"] == true),
            "showResultsBeforeVoting" to (poll["showResultsBeforeVoting"] == true), "requireLogin" to (poll["requireLogin"] == true),
            "options" to texts.entries.sortedBy { it.key }.map { mapOf("id" to it.key, "text" to it.value) },
            "voteTrustPolicy" to (fields["voteTrustPolicy"] as? String)?.let { text -> runCatching { Js.parseObject(text) }.getOrNull() },
        ))
        if (poll.text("authorId") != poll.text("authorPubkey") ||
            !verifyText(binding, poll.text("bindingSignature"), poll.text("authorPubkey"))) return null
        val shown = options.filter { it.text("id") in texts }.map { it + ("text" to texts.getValue(it.text("id"))) }
        return if (shown.size == texts.size) poll to shown else null
    }

    fun openComment(fields: Map<String, Any?>, key: ByteArray): Map<String, Any?>? {
        val comment = fields + (opened(fields, key) ?: return null).filterKeys { it in listOf("content", "authorId", "authorName") }
        return comment.takeIf { tagged(fields, key, comment.text("authorId")) && commentSignature(comment) == SignatureState.Verified }
    }
}

internal data class PrivateSpace(
    val id: String, val key: String, val name: String, val description: String, val rules: List<String>, val byPassword: Boolean,
) {
    val secret: ByteArray get() = Base64.getDecoder().decode(key)
}

/**
 * Keys of the private spaces one account is in. [read] and [write] keep them encrypted on this phone.
 * A key that is lost here is lost, so a vault that cannot be read is never written over.
 */
internal class SpaceVault(read: () -> ByteArray?, private val write: (ByteArray) -> Unit) {
    private var left: Set<String> = emptySet()
    var broken = false
        private set
    private val state = kotlinx.coroutines.flow.MutableStateFlow<List<PrivateSpace>>(emptyList())
    val spaces: kotlinx.coroutines.flow.StateFlow<List<PrivateSpace>> = state

    init {
        try {
            read()?.let { Js.parseObject(String(it, Charsets.UTF_8)) }?.let { stored ->
                left = (stored["left"] as? List<*>).orEmpty().filterIsInstance<String>().toSet()
                state.value = (stored["spaces"] as? List<*>).orEmpty().mapNotNull { it.asFields() }.map { f ->
                    PrivateSpace(f.text("id"), f.text("key"), f.text("name"), f.text("description"),
                        (f["rules"] as? List<*>).orEmpty().filterIsInstance<String>(), f["byPassword"] == true)
                }
            }
        } catch (_: Exception) {
            broken = true
        }
    }

    fun key(id: String): ByteArray? = state.value.firstOrNull { it.id == id }?.secret

    /** Also true after leaving, so that a draft for a private space never goes out in the open. */
    fun isPrivate(id: String) = id.startsWith(PREFIX) || id in left || state.value.any { it.id == id }

    @Synchronized
    private fun save(spaces: List<PrivateSpace>, gone: Set<String>) {
        if (broken) throw java.security.GeneralSecurityException("The space keys on this phone cannot be read")
        write(Js.stringify(mapOf("left" to gone.toList(), "spaces" to spaces.map {
            mapOf("id" to it.id, "key" to it.key, "name" to it.name, "description" to it.description, "rules" to it.rules, "byPassword" to it.byPassword)
        })).toByteArray(Charsets.UTF_8))
        left = gone
        state.value = spaces
    }

    fun add(space: PrivateSpace) = save(state.value.filterNot { it.id == space.id } + space, left - space.id)
    companion object {
        /** Spaces made here are recognisable even when the vault cannot be read. */
        const val PREFIX = "c-private-"
    }

    fun remove(id: String) = save(state.value.filterNot { it.id == id }, left + id)
}
