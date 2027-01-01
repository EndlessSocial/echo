package social.endless.echo.mobile.core

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** A small JSON document replaced as a whole, so a crash leaves either the old or the new copy. */
internal class JsonFile(private val file: File) {
    fun read(): Map<String, Any?>? = try {
        if (file.exists()) Js.parseObject(file.readText()) else null
    } catch (_: IOException) {
        null
    } catch (_: Js.ParseException) {
        // Keep what is there for recovery instead of overwriting it with an empty document.
        file.copyTo(File(file.path + ".damaged"), overwrite = true)
        null
    }

    fun write(value: Map<String, Any?>) {
        file.parentFile?.mkdirs()
        val next = File(file.path + ".new")
        FileOutputStream(next).use { out ->
            out.write(Js.stringify(value).toByteArray(Charsets.UTF_8))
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
