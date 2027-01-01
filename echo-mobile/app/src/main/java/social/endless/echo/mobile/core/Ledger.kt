package social.endless.echo.mobile.core

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.GeneralSecurityException
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** A small JSON document replaced as a whole, so a crash leaves either the old or the new copy. */
/** Protects what is kept on this phone with a key that the caller keeps safe. */
internal class LocalCipher(key: ByteArray) {
    private val key = SecretKeySpec(key, "AES")

    fun seal(text: String): String {
        val iv = randomBytes(12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        return PREFIX + (iv + cipher.doFinal(text.toByteArray(Charsets.UTF_8))).base64()
    }

    /** Text from before 1.1.2 was stored readable and comes back as it is. Null when it cannot be opened. */
    fun open(stored: String): String? = if (!isSealed(stored)) stored else try {
        val bytes = Base64.getDecoder().decode(stored.removePrefix(PREFIX))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
        String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8)
    } catch (_: GeneralSecurityException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    fun isSealed(stored: String) = stored.startsWith(PREFIX)

    private companion object { const val PREFIX = "echo-sealed-1:" }
}

internal class JsonFile(private val file: File, private val cipher: LocalCipher? = null) {
    fun read(): Map<String, Any?>? = try {
        if (file.exists()) {
            val stored = file.readText()
            val text = if (cipher == null) stored else cipher.open(stored)
            if (text == null) keepDamaged() else Js.parseObject(text).also { value ->
                if (cipher?.isSealed(stored) == false) write(value)
            }
        } else null
    } catch (_: IOException) {
        null
    } catch (_: Js.ParseException) {
        keepDamaged()
    }

    /** Keeps what is there for recovery instead of overwriting it with an empty document. */
    private fun keepDamaged(): Map<String, Any?>? {
        file.copyTo(File(file.path + ".damaged"), overwrite = true)
        return null
    }

    fun write(value: Map<String, Any?>) {
        file.parentFile?.mkdirs()
        val next = File(file.path + ".new")
        FileOutputStream(next).use { out ->
            val text = Js.stringify(value)
            out.write((cipher?.seal(text) ?: text).toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        Files.move(next.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }
}

internal data class Receipt(
    val pollId: String,
    val question: String,
    val choice: String,
    val optionIds: List<String>,
    val code: String,
    val blockIndex: Long,
    val at: Long,
)

/** This device's own hash-linked vote history, and the receipts that point into it. */
internal class Ledger(private val file: JsonFile) {
    private val blocks = ArrayList<Block>()
    private val kept = ArrayList<Receipt>()

    init {
        val stored = file.read()
        (stored?.get("blocks") as? List<*>).orEmpty().forEach { row -> blocks += readBlock(row.asFields() ?: return@forEach) }
        (stored?.get("receipts") as? List<*>).orEmpty().forEach { row ->
            val fields = row.asFields() ?: return@forEach
            kept += Receipt(
                fields.text("pollId"), fields.text("question"), fields.text("choice"),
                (fields["optionIds"] as? List<*>).orEmpty().filterIsInstance<String>(),
                fields.text("code"), fields.long("blockIndex"), fields.long("at"),
            )
        }
    }

    @get:Synchronized val receipts: List<Receipt> get() = kept.sortedByDescending(Receipt::at)
    @get:Synchronized val size: Int get() = blocks.size

    @Synchronized
    fun receipt(pollId: String): Receipt? = kept.firstOrNull { it.pollId == pollId }

    /** Adds a vote. Returns null when this device already voted in the poll. */
    @Synchronized
    fun vote(signer: RecordSigner, pollId: String, question: String, choice: String, optionIds: List<String>, deviceId: String, code: String, now: Long): Pair<Block, Receipt>? {
        if (kept.any { it.pollId == pollId }) return null
        val payload = mapOf("pollId" to pollId, "choice" to choice, "timestamp" to now, "deviceId" to deviceId, "optionIds" to optionIds)
        val block = signer.block(blocks.lastOrNull() ?: Block.genesis, payload, choice.take(200), now)
        val receipt = Receipt(pollId, question, choice, optionIds, code, block.index, now)
        blocks += block
        kept += receipt
        try {
            save()
        } catch (error: IOException) {
            blocks.removeAt(blocks.lastIndex)
            kept.removeAt(kept.lastIndex)
            throw error
        }
        return block to receipt
    }

    /** Takes back a vote that no relay ever accepted. The block stays: history is only ever added to. */
    @Synchronized
    fun release(pollId: String) {
        if (kept.removeAll { it.pollId == pollId }) save()
    }

    /** Index of the first block that was changed or does not follow from the one before, or null. */
    @Synchronized
    fun firstBroken(): Long? {
        var previous = Block.genesis
        blocks.forEach { block ->
            if (!block.follows(previous)) return block.index
            previous = block
        }
        return null
    }

    private fun save() = file.write(mapOf(
        "blocks" to blocks.map(Block::toFields),
        "receipts" to kept.map {
            mapOf("pollId" to it.pollId, "question" to it.question, "choice" to it.choice, "optionIds" to it.optionIds,
                "code" to it.code, "blockIndex" to it.blockIndex, "at" to it.at)
        },
    ))

    private fun readBlock(fields: Map<String, Any?>) = Block(
        fields.long("index"), fields.long("timestamp"), fields.text("previousHash"), fields.text("voteHash"),
        fields.text("signature"), fields.text("pubkey").ifEmpty { null }, fields.text("actionType").ifEmpty { null },
        fields.text("actionLabel").ifEmpty { null },
    )
}

@Suppress("UNCHECKED_CAST")
internal fun Any?.asFields(): Map<String, Any?>? = this as? Map<String, Any?>
