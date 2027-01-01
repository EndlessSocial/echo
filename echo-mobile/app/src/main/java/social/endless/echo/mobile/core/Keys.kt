package social.endless.echo.mobile.core

import fr.acinq.secp256k1.Secp256k1
import java.security.MessageDigest
import java.security.SecureRandom

internal val secureRandom = SecureRandom()

internal fun randomBytes(size: Int): ByteArray = ByteArray(size).also(secureRandom::nextBytes)

internal fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

internal fun sha256Hex(text: String): String = sha256(text.toByteArray(Charsets.UTF_8)).hex()

private const val HEX = "0123456789abcdef"

internal fun ByteArray.hex(): String {
    val out = StringBuilder(size * 2)
    forEach { out.append(HEX[(it.toInt() shr 4) and 15]).append(HEX[it.toInt() and 15]) }
    return out.toString()
}

internal fun String.unhex(): ByteArray {
    require(length % 2 == 0) { "Odd hex length" }
    return ByteArray(length / 2) {
        val high = Character.digit(this[it * 2], 16)
        val low = Character.digit(this[it * 2 + 1], 16)
        require(high >= 0 && low >= 0) { "Not hex" }
        (high * 16 + low).toByte()
    }
}

private val hexKey = Regex("[0-9a-f]{64}")

internal fun isAccountId(text: String): Boolean = hexKey.matches(text)

/** The account key. Everything Echo attributes to a person is signed with it (BIP-340 over secp256k1). */
internal class AccountKey(val privateKey: ByteArray) {
    val publicKey: String = Secp256k1.pubkeyCreate(privateKey).copyOfRange(1, 33).hex()

    /** `CryptoService.sign` on the web: the signature covers sha256(text). */
    fun sign(text: String): String = signHash(sha256(text.toByteArray(Charsets.UTF_8)))

    /** Repeatable, so a record that is signed again for a retry is the same record. */
    fun signHash(hash: ByteArray): String {
        val mask = sha256("echo/schnorr-aux/v1".toByteArray() + privateKey + hash)
        return Secp256k1.signSchnorr(hash, privateKey, mask).hex()
    }

    companion object {
        fun generate(): AccountKey {
            while (true) {
                val bytes = randomBytes(32)
                if (isValid(bytes)) return AccountKey(bytes)
            }
        }

        fun isValid(bytes: ByteArray): Boolean = bytes.size == 32 && Secp256k1.secKeyVerify(bytes)
    }
}

internal fun verifyHash(hash: ByteArray, signature: String, publicKey: String): Boolean = try {
    signature.length == 128 && publicKey.length == 64 &&
        Secp256k1.verifySchnorr(signature.unhex(), hash, publicKey.unhex())
} catch (_: Exception) {
    false
}

internal fun verifyText(text: String, signature: String, publicKey: String): Boolean =
    verifyHash(sha256(text.toByteArray(Charsets.UTF_8)), signature, publicKey)

/** BIP-39. The 24-word account backup is the key itself, as in `CryptoService.privateKeyToMnemonic`. */
internal class PhraseBook(private val words: List<String>) {
    init { require(words.size == 2048) { "Incomplete word list" } }

    fun encode(entropy: ByteArray): String {
        val data = entropy + sha256(entropy)
        return (0 until (entropy.size * 8 + entropy.size / 4) / 11).joinToString(" ") { word ->
            var index = 0
            for (bit in word * 11 until word * 11 + 11) {
                index = (index shl 1) or ((data[bit / 8].toInt() shr (7 - bit % 8)) and 1)
            }
            words[index]
        }
    }

    /** The entropy, or null when a word is unknown or the checksum does not match. */
    fun decode(phrase: String): ByteArray? {
        val parts = phrase.trim().lowercase().split(Regex("\\s+"))
        if (parts.size !in listOf(12, 15, 18, 21, 24)) return null
        val bits = ArrayList<Int>(parts.size * 11)
        parts.forEach { part ->
            val index = words.binarySearch(part)
            if (index < 0) return null
            for (shift in 10 downTo 0) bits += (index shr shift) and 1
        }
        val entropy = ByteArray((bits.size - parts.size / 3) / 8) { byte ->
            (0 until 8).fold(0) { value, bit -> (value shl 1) or bits[byte * 8 + bit] }.toByte()
        }
        return entropy.takeIf { encode(it) == parts.joinToString(" ") }
    }
}
