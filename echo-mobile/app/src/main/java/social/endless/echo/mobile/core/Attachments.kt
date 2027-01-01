package social.endless.echo.mobile.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * A file in a private message. The relay stores only ciphertext; the key travels inside the
 * encrypted message. Same format as src/services/chatMediaService.ts.
 */
internal class Attachment private constructor(val fields: Map<String, Any?>) {
    val id get() = fields.text("mediaId")
    val type get() = fields.text("mediaType")
    val name get() = fields.text("mediaName")
    val size get() = fields.long("mediaSize")
    val isImage get() = type in setOf("image/jpeg", "image/png", "image/webp", "image/gif")

    fun toMessage(): String = Js.stringify(linkedMapOf("_file" to true, "_encryptedMedia" to 1, "media" to fields))

    private fun cipher(mode: Int): Cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, SecretKeySpec(canonicalBase64(fields.text("mediaKey")), "AES"), GCMParameterSpec(128, canonicalBase64(fields.text("mediaIV"))))
        // Name, type and size are covered too, so a relay cannot pass off one file as another.
        updateAAD(Js.stringify(listOf("interpoll-dm-media", 1, fields["context"], type, size, name)).toByteArray(Charsets.UTF_8))
    }

    /** Decrypted content. [cache] keeps the ciphertext, because relays delete files after a week. */
    suspend fun open(relays: Relays, cache: File): ByteArray = withContext(Dispatchers.IO) {
        val stored = File(cache, id)
        val sealed = if (stored.exists()) stored.readBytes() else {
            val request = Request.Builder().url(relays.apiOrigin + "/api/chat-media/" + urlEncode(id)).build()
            relays.client.newCall(request).execute().use { response ->
                if (response.code == 404) throw IOException("This file is no longer on the relay.")
                if (!response.isSuccessful) throw IOException("The relay answered " + response.code)
                val source = response.body.source()
                source.request(MAX_SIZE + 17L)
                if (source.buffer.size > MAX_SIZE + 16L) throw IOException("The file is too large")
                source.readByteArray()
            }
        }
        val plain = try {
            cipher(Cipher.DECRYPT_MODE).doFinal(sealed)
        } catch (error: GeneralSecurityException) {
            stored.delete()
            throw IOException("The file was changed on its way", error)
        }
        if (plain.size.toLong() != size) throw IOException("The file is incomplete")
        if (!stored.exists()) {
            cache.mkdirs()
            stored.writeBytes(sealed)
        }
        plain
    }

    companion object {
        /** The web allows 100 MB. A phone has to hold the whole file in memory, so it stays lower here. */
        const val MAX_SIZE = 25 * 1024 * 1024
        private val safeId = Regex("[A-Za-z0-9-]{8,64}")

        fun read(message: String): Attachment? {
            if (!message.startsWith("{\"_file\":true")) return null
            val fields = try {
                Js.parseObject(message)
            } catch (_: Js.ParseException) {
                return null
            }
            return if (fields["_encryptedMedia"] == 1L) fields.obj("media")?.let(::of) else null
        }

        /** The description of a file, as messages and rooms carry it. */
        fun of(media: Map<String, Any?>): Attachment? {
            if (media["version"] != 1L || !safeId.matches(media.text("mediaId"))) return null
            // Checked here, so that a broken key from somebody else can never fail later on screen.
            val usable = try {
                canonicalBase64(media.text("mediaKey")).size == 32 && canonicalBase64(media.text("mediaIV")).size == 12
            } catch (_: ChatException) {
                false
            }
            return Attachment(media).takeIf { usable && it.size in 0..100L * 1024 * 1024 }
        }

        suspend fun send(relays: Relays, signer: RecordSigner, content: ByteArray, type: String, name: String): Attachment = withContext(Dispatchers.IO) {
            if (content.size > MAX_SIZE) throw IOException("Files can be up to 25 MB")
            val fields = linkedMapOf<String, Any?>("mediaId" to "", "mediaKey" to randomBytes(32).base64(), "mediaIV" to randomBytes(12).base64(),
                "version" to 1L, "context" to UUID.randomUUID().toString(), "mediaType" to type, "mediaSize" to content.size.toLong(), "mediaName" to name)
            val sealed = Attachment(fields).cipher(Cipher.ENCRYPT_MODE).doFinal(content)
            val binary = "application/octet-stream".toMediaType()
            val form = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("file", "encrypted.bin", sealed.toRequestBody(binary)).build()
            val request = Request.Builder().url(relays.apiOrigin + "/api/chat-media").post(form)
                .header("Authorization", signer.requestAuthorization("chat-media", System.currentTimeMillis())).build()
            relays.client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IOException("The relay answered " + response.code)
                val id = try {
                    Js.parseObject(response.body.string()).text("mediaId")
                } catch (error: Js.ParseException) {
                    throw IOException(error)
                }
                if (!safeId.matches(id)) throw IOException("The relay sent an unexpected answer")
                fields["mediaId"] = id
                Attachment(fields)
            }
        }
    }
}
