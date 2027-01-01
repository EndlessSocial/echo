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
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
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
            "voteTrustPolicy" to null,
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
